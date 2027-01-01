import unittest
import os
from pathlib import Path
from tempfile import TemporaryDirectory

import check_isolated_feed_load as load
from check_isolated_feed_load import summarize


class WindowTest(unittest.TestCase):
    def test_gateway_method_signature(self):
        for cls in ('RecallGatewayProbe', 'MixedGatewayProbe'):
            xml = load.ElementTree.fromstring(f'<testsuite><testcase classname="com.recsys.recengine.{cls}" name="compare(Path)"/></testsuite>')
            self.assertTrue(load.matches_methods(xml, cls, 'compare'))
            self.assertFalse(load.matches_methods(xml, 'Other', 'compare'))
            xml[0].set('name', 'compare(String)')
            self.assertFalse(load.matches_methods(xml, cls, 'compare'))

    def setUp(self):
        self.rows = [
            {
                'seq': i,
                'status': 'success',
                'planUs': i * 500000,
                'sentUs': i * 500000 + 3,
                'endUs': i * 500000 + i + 4,
                'items': 3,
                'distinct': 3,
                'newExposures': 3,
            }
            for i in range(600)
        ]

    def test_probe_loads_engine_classes_before_dependencies(self):
        with TemporaryDirectory() as folder:
            target = Path(folder)
            (target / 'load-deps.txt').write_text('dependency.jar\n')
            self.assertEqual(load.probe_classpath(target).split(os.pathsep),
                             [str(target / 'classes'), 'dependency.jar'])

    def test_fixed_window_and_nearest_rank(self):
        result = summarize(self.rows)
        self.assertTrue(result['full'])
        self.assertEqual(2, result['successRps'])
        self.assertEqual({'50': 300, '95': 570, '99': 594}, result['successUs'])

    def test_failure_keeps_denominator(self):
        self.rows[0].update(status='notSent', sentUs=-1)
        self.rows[1].update(status='timeout', endUs=10_500_003)
        self.rows[2]['status'] = 'refused'
        result = summarize(self.rows)
        self.assertFalse(result['full'])
        self.assertEqual(599, result['sent'])
        self.assertEqual(597, result['terminal']['success'])
        self.assertEqual(600, sum(result['terminal'].values()))

    def test_response_classification(self):
        for row in self.rows:
            row.update(httpCode=200)
        self.rows[0].update(status='empty', items=0, distinct=0, newExposures=0)
        self.rows[1].update(status='refused', httpCode=503, items=0, distinct=0, newExposures=0)
        result = summarize(self.rows)
        self.assertEqual({200: 599, 503: 1}, result['http'])
        self.assertEqual(1, result['terminal']['empty'])
        self.rows[2].update(httpCode=500)
        with self.assertRaises(ValueError):
            summarize(self.rows)

    def test_correlate_empty_page(self):
        for row in self.rows:
            row.update(httpCode=200, path={'HOT.results': 12, 'merged': 12, 'filtered': 12, 'preRanked': 12})
        self.rows[244].update(
            status='empty',
            items=0,
            distinct=0,
            newExposures=0,
            path={'HOT.failed': -1, 'COLD.timeout': -1, 'merged': 0},
        )
        stages = summarize(self.rows)['stages']
        self.assertEqual({'recall': 1}, stages['failures'])
        self.assertEqual(1, stages['channels']['COLD.timeout'])
        self.rows[245]['path'] = {}
        with self.assertRaises(ValueError):
            summarize(self.rows)

    def test_no_duplicate_or_false_success(self):
        for mutation in (
            {'seq': 3},
            {'newExposures': 2},
            {'distinct': 1},
            {'items': 2},
            {'sentUs': -1},
            {'planUs': 77},
            {'status': 'unknown'},
        ):
            with self.assertRaises(ValueError):
                summarize([dict(self.rows[0], **mutation)] + self.rows[1:])
        with self.assertRaises(ValueError):
            summarize(self.rows[1:])


class CapacityTest(unittest.TestCase):
    def test_process_matrix(self):
        rows = []
        for mode in load.COLD_MODES:
            for sample, size in load.SAMPLES.items():
                state = (
                    'DISABLED'
                    if mode == 'off'
                    else {'empty': 'EMPTY', 'missing': 'UNAVAILABLE', 'timeout': 'TIMEOUT'}.get(sample, 'READY')
                )
                healthy = mode != 'require' or state == 'READY'
                row = {
                    'mode': mode,
                    'sample': sample,
                    'pid': 10 + len(rows),
                    'state': state,
                    'settled': state,
                    'health': 'UP' if healthy else 'OUT_OF_SERVICE',
                    'reads': int(mode != 'off'),
                    'peak': int(mode != 'off'),
                    'active': 0,
                    'before': 2,
                    'after': 2,
                    'elapsedMs': 5000 if state == 'TIMEOUT' else 60,
                }
                if healthy and sample != 'missing':
                    row.update(first=list(range(size)), second=list(range(size)))
                rows.append(row)
        load.verify_cold(rows)
        for bad in [
            {'active': 1},
            {'health': 'UP'},
            {'pid': 10},
            {'peak': 2},
            {'elapsedMs': 1},
            {'settled': 'READY'},
            {'after': 3},
        ]:
            with self.assertRaises(ValueError):
                load.verify_cold(rows[:-1] + [dict(rows[-1], **bad)])

    def test_ignoring_unsent_or_reused_exposure(self):
        rows = [
            {
                'seq': i,
                'member': 'ab'[i % 2],
                'planUs': i * 500000,
                'sentUs': i * 500000 + 10,
                'endUs': i * 500000 + 300,
                'status': 'success',
                'items': 3,
                'code': 200,
                'exposures': [f'{i * 3 + x:064x}' for x in range(3)],
            }
            for i in range(4)
        ]
        self.assertEqual(4, load.verify_window(rows, 2, 2, True))
        for bad in [
            {'exposures': rows[1]['exposures']},
            {'member': 'a'},
            {'planUs': 1},
            {'status': 'notSent', 'sentUs': -1},
        ]:
            with self.assertRaises(ValueError):
                load.verify_window(rows[:-1] + [dict(rows[-1], **bad)], 2, 2, True)

    def test_no_missing_engine_step(self):
        steps = [
            {'mode': m, 'concurrency': c, 'planned': 10 * c, 'full': 10 * c, 'empty': 0, 'p95': 3, 'p99': 5}
            for c in (1, 4, 8, 16)
            for m in ('distinct', 'hit', 'invalidate')
        ]
        r = {'full': 600, 'empty': 0, 'p95': 4, 'p99': 7, 'elapsed': 300000, 'recovered': 20, 'steps': steps}
        doc = {'alone': r, 'parallel': dict(r, parallelBuilds=3)}
        load.verify_engine(doc)
        for bad in [{'full': 599}, {'steps': steps[:-1]}, {'elapsed': 299999}, {'parallelBuilds': 0}]:
            with self.assertRaises(ValueError):
                load.verify_engine(dict(doc, parallel=dict(doc['parallel'], **bad)))

    def test_mixed_background_is_required(self):
        from check_batch2_mixed import KINDS

        rows = [
            {
                'kind': KINDS[i % 10],
                'seq': i,
                'status': 'success',
                'planUs': i * 500000,
                'sentUs': i * 500000,
                'endUs': i * 500000 + 20,
                'path': {'HOT.results': 4, 'merged': 4, 'filtered': 4, 'preRanked': 4},
            }
            for i in range(660)
        ]
        tick = {'advanced': 4, 'heartbeats': 33, 'maxGapMs': 9999}
        groups = {
            name: {
                'window': {'mode': name, 'warmup': 60, 'delayed': int(name == 'fault'), 'rows': rows},
                'probes': ['success'] * 20,
                'active': 0,
                'writes': 66,
                'activity': {'builds': tick, 'features': tick},
            }
            for name in ('alone', 'background', 'fault')
        }
        load.verify_mixed(groups)
        tick['maxGapMs'] = 10001
        with self.assertRaises(ValueError):
            load.verify_mixed(groups)


if __name__ == '__main__':
    unittest.main()
