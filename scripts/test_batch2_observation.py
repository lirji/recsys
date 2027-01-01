import unittest
from contextlib import ExitStack
from ipaddress import ip_network
from types import SimpleNamespace
from unittest.mock import Mock, patch

from batch2_observation import (
    check_processes,
    compare,
    identifier,
    monitor_network,
    sample_pages,
    verify_incident,
    verify_tree,
)


class PagesTest(unittest.TestCase):
    def test_empty_page_still_fails_without_retry(self):
        lab = Mock()
        lab.pages.side_effect = ValueError(dict(items=[], traceId='a' * 32, userId=7))
        with self.assertRaises(ValueError):
            sample_pages(lab, 'release', True)
        lab.pages.assert_called_once_with('test', 'release', [('a', 7), ('b', 10)])
        lab.log.assert_called_once_with('page-rejected', items=0, explain=False,
                                        traceLength=32, duplicate=False)

    @patch('ops1_capture.window')
    def test_full_window_is_unmodified(self, window):
        lab = Mock()
        sample_pages(lab, 'release', False)
        window.assert_called_once_with(lab, 'release')
        lab.pages.assert_not_called()


class NetworkTest(unittest.TestCase):
    def setUp(self):
        self.app = SimpleNamespace(nonce='a' * 14, label='recsys.authorized=' + 'a' * 14,
                                   stack=ExitStack(), remove=Mock())
        self.enterContext(patch.dict('os.environ', {}, clear=True))

    @patch('subprocess.run')
    @patch('batch2.local_docker')
    def test_retry_overlap_only_and_cleanup_by_id(self, local, run):
        network = 'f' * 64
        run.side_effect = [SimpleNamespace(returncode=1, stderr='Pool overlaps'),
                           SimpleNamespace(returncode=0, stdout=network + '\n')]
        with self.app.stack:
            self.assertEqual(monitor_network(self.app), network)
        local.assert_called_once()
        subnets = []
        for call in run.call_args_list:
            command = call.args[0]
            self.assertEqual(command[2], 'unix:///var/run/docker.sock')
            subnets.append(ip_network(command[command.index('--subnet') + 1]))
        self.assertTrue(all(s.prefixlen == 28 and s.is_private for s in subnets))
        self.assertFalse(subnets[0].overlaps(subnets[1]))
        self.app.remove.assert_called_once_with('network', network)

    @patch('subprocess.run')
    @patch('batch2.local_docker')
    def test_never_adopt_an_existing_name(self, _, run):
        run.return_value = SimpleNamespace(returncode=1, stderr='name already exists')
        with self.app.stack, self.assertRaises(RuntimeError):
            monitor_network(self.app)
        run.assert_called_once()
        self.app.remove.assert_not_called()

    @patch('subprocess.run')
    def test_reject_external_docker(self, run):
        for key in ('DOCKER_HOST', 'DOCKER_CONTEXT', 'DOCKER_CONFIG'):
            with patch.dict('os.environ', {key: 'tcp://example.invalid'}), self.assertRaises(ValueError):
                monitor_network(self.app)
        run.assert_not_called()


class BucketTest(unittest.TestCase):
    def setUp(self):
        self.window = {
            'instances': ['a', 'b'],
            'boundsMs': [10, 100],
            'fromMs': 1000,
            'toMs': 901000,
            'release': 'v1',
            'samples': [
                {
                    'instance': h,
                    'atMs': 1000 + i * 15000,
                    'release': 'v1',
                    'buckets': [90 * i] * 3 if h == 'a' else [0, 10 * i, 10 * i],
                    'errors': i if h == 'b' else 0,
                }
                for h in 'ab'
                for i in range(61)
            ],
            'observed': {'requests': 6000, 'qps': 6000 / 900, 'errorRate': 0.01, 'p95': 55, 'p99': 91},
        }

    def test_aggregate_before_percentiles(self):
        self.assertEqual(91, compare(self.window)['p99'])
        self.window['observed']['p99'] = (9.9 + 99.1) / 2
        with self.assertRaises(ValueError):
            compare(self.window)

    def test_empty_and_no_data(self):
        for row in self.window['samples']:
            row.update(buckets=[0, 0, 0], errors=0)
        self.window['observed'].update(requests=0, qps=0, errorRate=None, p95=None, p99=None)
        self.assertIsNone(compare(self.window)['p99'])
        self.window['samples'].pop()
        with self.assertRaises(ValueError):
            compare(self.window)

    def test_incomplete_window(self):
        for change in ({'buckets': [1, 1, 1]}, {'errors': 101}, {'release': 'v2'}, {'atMs': 1000}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                rows = list(self.window['samples'])
                rows[4] = dict(rows[4], **change)
                compare(dict(self.window, samples=rows))


class ObservationTests(unittest.TestCase):
    def setUp(self):
        self.trace = 'a' * 32
        self.tree = {}
        for i, name in enumerate(('gateway', 'rec-engine', 'rec-engine', 'content-service'), 1):
            self.tree[str(i) * 16] = {
                'parent': str(i - 1) * 16 if i > 1 else None,
                'service': 'recsys-' + name,
                'operation': 'BatchGetItems' if i >= 3 else 'GET /api/recommend',
                'startNs': 100 + i,
                'endNs': 120 - i,
            }

    def test_missing_parent_or_unattached_grpc(self):
        self.assertTrue(verify_tree(self.trace, self.tree))
        for change in (
            {'parent': None},
            {'parent': '3' * 16},
            {'parent': '4' * 16},
            {'parent': 'e' * 16},
            {'operation': 'untrusted'},
            {'startNs': 200},
            {'service': 'recsys-elsewhere'},
        ):
            tree = dict(self.tree)
            tree['3' * 16] = dict(tree['3' * 16], **change)
            with self.assertRaises(ValueError):
                verify_tree(self.trace, tree)
        del self.tree['4' * 16]
        self.assertFalse(verify_tree(self.trace, self.tree))

    def test_reject_short_id_and_excess_manifest(self):
        for invalid in ('0' * 32, '123456', 'a' * 16):
            with self.assertRaises(ValueError):
                identifier(invalid, 16)
        with self.assertRaises(ValueError):
            verify_tree(self.trace, {n: None for n in range(301)})

    def test_process_pairing(self):
        rows = [
            {'event': stage, 'name': name, 'pid': i}
            for stage in ('process', 'stopped')
            for i, name in enumerate(('a', 'b'), 1)
        ]
        check_processes(rows, 'ab')
        rows[-1]['pid'] = 1
        with self.assertRaises(ValueError):
            check_processes(rows, 'ab')

    def test_two_claims_and_original_command(self):
        health = [
            {
                'key': 'service:membership',
                'denied': bool(v),
                'status': 500 if v else 200,
                'at': (i + 1) * 60,
                'pid': 5,
                'gateway': 6,
                'boot': 'a',
                'release': 'x',
            }
            for i, v in enumerate((0, 1, 1, 1, 1, 0, 0, 1, 0, 0))
        ]
        for pos, index in enumerate([2, 4, 5, 7, 8]):
            health[index]['at'] = (pos + 1) * 60
        signals = [
            {'slot': i + 1, 'at_ms': (i + 1) * 60000, 'outcome': state}
            for i, state in enumerate(('FAIL', 'FAIL', 'PASS', 'FAIL', 'PASS'))
        ]
        audit = [
            {
                'actor': actor,
                'operation': op,
                'decision': decision,
                'command_id': actor + '-1',
                'resource': str(i // 7),
                'recorded_at': i,
            }
            for i, (actor, op, decision) in enumerate(
                zip(
                    'sabababsb',
                    ('OPEN', 'CLAIM', 'CLAIM', 'command', 'command', 'TRANSFER', 'RESOLVE', 'OPEN', 'RESOLVE'),
                    ['COMPLETED', 'COMPLETED', 'REJECTED', 'ALLOW', 'ALLOW'] + ['COMPLETED'] * 4,
                    strict=True,
                )
            )
        ]
        doc = {'key': 'service:membership', 'signals': signals, 'audit': audit}
        verify_incident(doc, health)
        for index, field, value in ((2, 'decision', 'COMPLETED'), (4, 'command_id', 'other'), (6, 'actor', 'a')):
            old = audit[index][field]
            audit[index][field] = value
            with self.assertRaises(ValueError):
                verify_incident(doc, health)
            audit[index][field] = old


if __name__ == '__main__':
    unittest.main()
