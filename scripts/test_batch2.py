"""只用临时目录与合成测试报告检查验收门禁。"""
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from xml.etree import ElementTree as ET

import batch2 as b


class GateTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.spec = dict(module='recsys-test', name='lab.Test', methods=['probe'])
        self.plan = dict(runId='one', revision='abc', scope='b2-one', items=['08'], suites={'Test': self.spec})
        self.xml = ET.fromstring(
            '<testsuite name="lab.Test" tests="1" skipped="0" failures="0" errors="0">'
            '<testcase name="probe" classname="lab.Test"/></testsuite>')

    def test_injected_arguments_do_not_hide_duplicates(self):
        self.assertTrue(b.complete(['probe(Path)', 'next(TestReporter)'], ['probe', 'next']))
        self.assertFalse(b.complete(['probe(Path)', 'probe'], ['probe']))
        self.assertFalse(b.complete(['probeOther(Path)'], ['probe']))

    def test_parameterized_denominator(self):
        spec = b.expected_methods('@ParameterizedTest @ValueSource(strings={"a","b,c"}) void probe(String x) {}')
        self.assertTrue(b.complete(['probe(String)[2]', 'probe(String)[1]'], spec))
        for names in (['probe(String)[1]'], ['probe(String)[1]']*2, ['probe[1]', 'probe[2]', 'extra']):
            self.assertFalse(b.complete(names, spec))
        with self.assertRaises(ValueError):
            b.expected_methods('@ParameterizedTest @MethodSource void probe(String x) {}')

    def test_archived_revision_and_missing_plan(self):
        with self.assertRaises(ValueError), patch.object(b, 'command') as command:
            b.manifest(['08'], '12223344-1234-4111-8111-123456789012', 'HEAD', archived=True)
        command.assert_not_called()
        with patch.object(b.sys, 'argv', ['batch2', 'run', '--root', str(self.root/'absent')]), \
                patch.object(b, 'launch') as launch, self.assertRaises(ValueError):
            b.main()
        launch.assert_not_called()

    def test_denominator(self):
        self.assertEqual(21, len(b.SUITES))
        self.assertEqual(set(b.SUITES), set(b.CASES))
        self.assertEqual(74, sum(len(set(c)) for c in b.CASES.values()))

    def test_no_skips_or_missing_methods(self):
        self.assertEqual(['probe'], b.report(self.xml, self.spec))
        for key in ('skipped', 'failures', 'errors', 'tests'):
            bad = ET.fromstring(ET.tostring(self.xml))
            bad.set(key, '0' if key == 'tests' else '1')
            with self.assertRaises(ValueError):
                b.report(bad, self.spec)
        for field in ('name', 'classname'):
            bad = ET.fromstring(ET.tostring(self.xml))
            bad[0].set(field, 'other')
            with self.assertRaises(ValueError):
                b.report(bad, self.spec)
        ET.SubElement(self.xml[0], 'skipped')
        with self.assertRaises(ValueError):
            b.report(self.xml, self.spec)

    def test_old_missing_duplicate(self):
        with patch.object(b, 'PROJECT', self.root):
            with self.assertRaises(ValueError):
                b.collect(self.plan, 0)
            for module in ('recsys-test', 'recsys-duplicate'):
                file = self.root / module / 'target/surefire-reports/TEST-lab.Test.xml'
                file.parent.mkdir(parents=True)
                file.write_bytes(ET.tostring(self.xml))
                if module == 'recsys-test':
                    self.assertEqual({'Test': ['probe']}, b.collect(self.plan, 0))
                    with self.assertRaises(ValueError):
                        b.collect(self.plan, file.stat().st_mtime_ns + 1)
            with self.assertRaises(ValueError):
                b.collect(self.plan, 0)

    def test_fresh_directory_and_failed_process(self):
        root = self.root / 'one'
        with patch.object(b, 'launch', return_value=1):
            self.assertEqual(1, b.run(root, self.plan, {}))
            self.assertFalse((root / 'summary.json').exists())
            with self.assertRaises(FileExistsError):
                b.run(root, self.plan, {})

    def test_evidence(self):
        root = self.root
        b.write(root / 'plan.json', self.plan)
        with self.assertRaises(FileExistsError):
            b.write(root / 'plan.json', {})
        for key in ('resources', 'intent', 'exit', 'methods'):
            b.write(root / (key + '.json'), dict(runId='one', scope='b2-one', code=0, methods={'Test': ['probe']}))
        log = root / 'build.log'
        log.write_text('ok')
        with self.assertRaises(ValueError):
            b.summary(root, self.plan)
        ET.ElementTree(self.xml).write(root / 'Test.xml')
        original = b.summary(root, self.plan)
        self.assertEqual(1, original['tests'])
        self.assertEqual('NOT_RUN', original['scenarios']['08']['cold'])
        log.write_text('modified')
        self.assertNotEqual(original, b.summary(root, self.plan))
        for bad in ('{"runId":"other"}', '{"runId":"one","scope":"wrong","methods":{}}', '{'):
            (root / 'methods.json').write_text(bad)
            with self.assertRaises(ValueError):
                b.summary(root, self.plan)

    def test_remote_endpoint_blocks_before_execution(self):
        with patch.object(b, 'command', return_value=''), patch.object(b, 'manifest', return_value=self.plan), \
                patch.dict(b.os.environ, DOCKER_HOST='tcp://example.invalid'), patch.object(b, 'launch') as launch:
            with self.assertRaises(ValueError):
                b.preflight(self.plan)
            launch.assert_not_called()



    def test_batch_binding(self):
        file = self.root / 'recsys-test/target/surefire-reports/TEST-lab.Test.xml'
        file.parent.mkdir(parents=True)
        tag = ET.SubElement(ET.SubElement(self.xml, 'properties'), 'property', name='batch2.runId')
        with patch.object(b, 'PROJECT', self.root):
            for value in ('other', 'one'):
                tag.set('value', value)
                file.write_bytes(ET.tostring(self.xml))
                if value == 'other':
                    with self.assertRaises(ValueError):
                        b.collect(self.plan, 0, self.root, bound=True)
                else:
                    b.collect(self.plan, 0, self.root, bound=True)
                    self.assertEqual(value, ET.parse(self.root / 'Test.xml').getroot().get('runId'))

    def test_history_uses_original_catalog(self):
        historical = b.LAB.read_text().replace('`cold`', '`previous`')
        with patch.object(b, 'command', return_value=historical):
            self.assertIn('previous', b.cases_at('a'*40)['08'])

    def test_exec_changes_command_only_at_launch(self):
        shell = dict(pid=22, started='then', commandSha256='launcher')
        jvm = dict(shell, commandSha256='java')
        with patch.object(b.time, 'sleep'), patch.object(b, 'subprocess') as child, \
                patch.object(b.batch2_resources, 'process_identity', side_effect=[shell, jvm]):
            child.poll.side_effect = [None, None, 0]
            self.assertEqual(jvm, b.started_process(child))

    def test_interrupted_and_pid_reused(self):
        b.write(self.root / 'build.process.json', dict(pid=21, started='then'))
        with patch.object(b.batch2_resources, 'process_identity', return_value=dict(pid=21, started='now')):
            self.assertEqual({'build': 'identity changed'}, b.outstanding(self.root, None))
        with patch.object(b.batch2_resources, 'process_identity', return_value=None):
            self.assertFalse(b.outstanding(self.root, None))

    def test_synthetic_attempt_cannot_pass_business(self):
        run = '12223344-1234-4111-8111-123456789012'
        with self.assertRaises(ValueError):
            b.scenario_plan(['08'], 'two-org', run, 'a'*40)
        plan = b.scenario_plan(['14'], 'two-org', run, 'a'*40)
        b.write(self.root/'plan.json', plan)
        created = [dict(kind='postgres', name='primary', scope=plan['scope'],
                        systemId='111', database='lab', schema='public')]
        identity = dict(item='14', case='two-org', attempt=1, runId=run, scope=plan['scope'],
                        revision='a'*40, inputSha256=b.digest(self.root/'plan.json'))
        events = [dict(identity, stage=stage, seq=i, atMs=1000+i,
                       resources=created if i < 3 else [dict(created[0], status='absent')])
                  for i, stage in enumerate(('ready', 'observed', 'closed'), 1)]
        raw = ''.join(b.json.dumps(e, sort_keys=True) + '\n' for e in events)
        result = dict(identity, denominator=1, skipped=0, errors=0,
                      eventsSha256=b.hashlib.sha256(raw.encode()).hexdigest())
        args = (plan, '14', 'two-org', created)
        self.assertEqual('NOT_RUN', b.check_attempt(*args, events, result))
        for bad in (dict(result, scope='other'), dict(result, skipped=1), dict(result, eventsSha256='a'*64)):
            with self.assertRaises(ValueError):
                b.check_attempt(*args, events, bad)
        for bad in (events[:-1], events[::-1], [dict(events[0], runId='other'), *events[1:]]):
            with self.assertRaises(ValueError):
                b.check_attempt(*args, bad, result)
        with patch.object(b.sys, 'argv', ['batch2', 'run', '--root', str(self.root/run),
                                         '--plan', str(self.root/'plan.json')]), \
                patch.object(b, 'launch') as launch, self.assertRaises(ValueError):
            b.main()
        launch.assert_not_called()

    def test_reuse_even_after_interruption(self):
        with patch.object(b, 'lock_path', return_value=self.root / 'lock'):
            b.reserve('one')
            with self.assertRaises(FileExistsError):
                b.reserve('one')

    def test_lock_is_shared(self):
        with patch.object(b, 'command', return_value=str(self.root)) as git:
            with b.lock_path().open('a') as first, b.lock_path().open('a') as second:
                b.fcntl.flock(first, b.fcntl.LOCK_EX)
                with self.assertRaises(BlockingIOError):
                    b.fcntl.flock(second, b.fcntl.LOCK_EX | b.fcntl.LOCK_NB)
            self.assertIn('--git-common-dir', git.call_args.args)


if __name__ == '__main__':
    unittest.main()
