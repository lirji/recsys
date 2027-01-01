"""仅合成资源与故障反例，不依赖 Docker。"""
from pathlib import Path
import json
import tempfile
import unittest
from unittest.mock import patch
import uuid

import batch2 as b
import batch2_scenarios as s


class ScenariosTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name).resolve()/str(uuid.uuid4())
        self.plan = s.frozen(b, b.scenario_plan(['14'], 'all', self.root.name, 'b'*40))
        self.resources = dict(blocked='IDENTITY_INPUTS_MISSING')

    @patch.object(b, 'cases_at', return_value=b.CASES)
    def test_all_mappings_reject_missing_inputs_and_incomplete_evidence(self, _):
        selection = b.scenario_plan(sorted(b.CASES), 'all', self.root.name, 'b'*40)
        plan = s.frozen(b, selection)
        self.assertEqual((21, 74), (len(b.CASES), len(plan['jobs'])))
        s.execute(b, self.root, plan, self.resources)
        summary = s.summarize(b, self.root, plan)
        self.assertEqual(74, summary['totals']['BLOCKED'])
        prior = set()
        for key in s.ordered(plan):
            item, case = key.split('/')
            with self.subTest(scenario=key):
                with self.assertRaises(ValueError):
                    b.scenario_plan([item], case + '/unknown', self.root.name, 'b'*40)
                spec = plan['jobs'][key]
                reason = summary['attempts'][key]['reason']
                self.assertIsNotNone(spec)
                self.assertIn(spec['driver'], s.ADAPTERS)
                self.assertTrue(set(spec['requires']) <= prior)
                self.assertEqual('MISSING_DEPENDENCY' if spec['requires'] else self.resources['blocked'], reason)
                prior.add(key)
                # 即使提供了貌似成功的输出，也不能缺少准备记录及真实故障阶段。
                with self.assertRaises(ValueError):
                    s.observed(spec, [dict(stage='observed', data={'success': True})])
                if spec['fault']:
                    rows = [dict(stage=x, data=dict(target='one', fault=spec['fault'],
                                                     effective=False, healthy=True))
                            for x in ('ready', 'fault', 'observed', 'disabled', 'recovered')]
                    with self.assertRaises(ValueError):
                        s.observed(spec, rows)

    def test_preflight_freezes_one_separate_personal_run(self):
        data = self.root.parent
        folder = data/'isolated'
        folder.mkdir()
        resources = dict(runId=self.root.name)
        s.bind_personal_source(b, data, resources)
        self.assertNotIn('personalSource', resources)
        path = folder/'experiment-input.json'
        pin = dict(runId=str(uuid.uuid4()), summary='d'*64)
        for bad in [dict(pin, runId=self.root.name), dict(pin, summary='d'), [pin], dict(pin, extra=1)]:
            path.write_text(json.dumps(bad))
            with self.assertRaises(ValueError):
                s.bind_personal_source(b, data, resources.copy())
        path.write_text(json.dumps(pin))
        s.bind_personal_source(b, data, resources)
        self.assertEqual(pin, resources['personalSource'])

    def test_failure_diagnostics_do_not_include_credentials(self):
        try:
            s.require(False, 'private-login-material')
        except ValueError as err:
            evidence = s.failure_location(err)
        self.assertEqual('ValueError', evidence['error'])
        self.assertEqual('require', evidence['locations'][-1]['function'])
        self.assertNotIn('private-login-material', json.dumps(evidence))
        self.assertNotIn(str(Path.home()), json.dumps(evidence))

    def test_capacity_requires_verified_functional_checks(self):
        spec = dict(driver='check_isolated_feed_load', requires=['08/cold'])
        result = dict(status='MEASURED', reason='FUNCTIONAL_CHECKS_PASS')
        prior = {'08/cold': result}
        self.assertIsNone(s.prerequisite(spec, {}, prior))
        self.assertEqual('MISSING_DEPENDENCY', s.prerequisite(dict(spec, driver='batch2_cvr'), {}, prior))
        for key, value in [('status', 'FAIL'), ('reason', 'LATENCY_ONLY')]:
            changed = {'08/cold': dict(result, **{key: value})}
            self.assertEqual('MISSING_DEPENDENCY', s.prerequisite(spec, {}, changed))

    def test_all_and_missing_prerequisite(self):
        with patch.object(b, 'cases_at', return_value=b.CASES):
            s.execute(b, self.root, self.plan, self.resources)
            summary = s.summarize(b, self.root, self.plan)
        self.assertEqual(74, len(summary['scenarios']))
        self.assertEqual(72, summary['totals']['NOT_RUN'])
        self.assertEqual(2, summary['totals']['BLOCKED'])
        self.assertEqual('MISSING_DEPENDENCY', summary['attempts']['14/revoke']['reason'])
        self.assertEqual('NO_DRIVER', s.prerequisite(None, {}, {}))
        with self.assertRaises(ValueError):
            b.scenario_plan(['14'], '../two-org', self.root.name, 'b'*40)

    @patch.object(b, 'cases_at', return_value=b.CASES)
    def test_cross_batch_and_false_success(self, _):
        s.execute(b, self.root, self.plan, self.resources)
        directory = self.root/'14/two-org/1'
        result = directory/'result.json'
        raw = result.read_bytes()
        for change in [dict(status='PASS'), dict(exitCode=0), dict(eventsSha256='0'*64), dict(scope='other')]:
            result.write_text(json.dumps(dict(json.loads(raw), **change)))
            with self.assertRaises(ValueError):
                s.summarize(b, self.root, self.plan)
        result.write_bytes(raw)
        log = directory/'events.jsonl'
        lines = log.read_text().splitlines(keepends=True)
        for bad in (lines[:-1], lines[::-1], lines+lines, [lines[0].replace(self.root.name, 'other'), *lines[1:]]):
            log.write_text(''.join(bad))
            with self.assertRaises(ValueError):
                s.summarize(b, self.root, self.plan)

    @patch.object(b, 'cases_at', return_value=b.CASES)
    def test_no_fault_or_recovery_never_upgrades(self, _):
        s.execute(b, self.root, self.plan, self.resources)
        log = self.root/'14/revoke/1/events.jsonl'
        rows = [json.loads(line) for line in log.read_text().splitlines()]
        for stages in (['begin','recovered','closed'], ['begin','fault','closed'], ['begin','blocked','pass']):
            log.write_text(''.join(json.dumps(dict(row, stage=stage))+'\n' for row,stage in zip(rows,stages)))
            with self.assertRaises(ValueError):
                s.summarize(b, self.root, self.plan)

    def test_replay_requires_observed_effect_disable_and_recovery(self):
        spec = dict(driver='fixture', fault='revoke')
        def verify(spec, rows):
            return ('PASS' if rows[2]['data']['code'] == 403 else 'FAIL', 'ACCESS')
        rows = [dict(stage=name, data=dict(target='local')) for name in
                ('ready','fault','observed','disabled','recovered')]
        rows[1]['data'].update(fault='revoke', effective=True)
        rows[2]['data'].update(code=403)
        rows[3]['data'].update(effective=False)
        rows[4]['data'].update(healthy=True)
        with self.assertRaises(ValueError):
            s.observed(spec, rows)
        with patch.dict(s.VERIFIERS, fixture=verify):
            self.assertEqual('PASS', s.observed(spec, rows)[0])
            rows[2]['data']['code'] = 200
            self.assertEqual('FAIL', s.observed(spec, rows)[0])
            for idx, change in [(1,dict(effective=False)),(4,dict(healthy=False)),
                                (3,dict(target='other')),(3,dict(effective=True))]:
                with patch.dict(rows[idx]['data'], change), self.assertRaises(ValueError):
                    s.observed(spec, rows)
            for idx in range(len(rows)):
                with self.assertRaises(ValueError):
                    s.observed(spec, rows[:idx]+rows[idx+1:])

    def test_lost_process_or_owned_resources_do_not_seal(self):
        # 回放旧身份 v1 准备阶段中断，不调用新版双组织登录驱动。
        self.plan['jobs']['14/two-org']['driver'] = 'identity-v1'
        def interrupted(command, expected, emit):
            emit('intent', dict(owner='a'*14))
            raise KeyboardInterrupt
        with patch.object(s, 'preflight', return_value={}), patch.dict(s.DRIVERS, {'identity-v1':interrupted}):
            with self.assertRaises(KeyboardInterrupt):
                s.execute(b, self.root, self.plan, {})
        self.assertFalse((self.root/'summary.json').exists())
        journal = self.root/'14/two-org/1/events.jsonl'
        data = [json.loads(line) for line in journal.read_text().splitlines()]
        with patch.object(b, 'local_docker', return_value='local'), patch.object(s.identity,'remaining',return_value=['id']):
            self.assertEqual(['id'], s.live(b, {'docker':'local'}, data))
            with self.assertRaises(ValueError):
                s.live(b, {'docker':'other'}, data)


if __name__ == '__main__':
    unittest.main()
