"""专项调度验收。使用受控临时目录，只在单测期间注册内存适配器。"""
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import uuid

import batch2 as b
import batch2_scenarios as s


class Fixture:
    SCENARIOS = {'04/cohort': dict(requires=[], fault=None)}

    @staticmethod
    def run_case(key, root, resources, emit):
        emit('ready', {'target': 'local'})
        emit('observed', {'values': [3, 2, 1]})

    @staticmethod
    def verify_case(spec, rows):
        return ('PASS' if rows[1]['data']['values']==[3,2,1] else 'FAIL', 'ORDER')

    @staticmethod
    def remaining_case(resources, rows):
        return []


class AdapterTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()/str(uuid.uuid4())
        self.plan = b.scenario_plan(['04'], 'cohort', self.root.name, 'a'*40)
        self.plan.update(jobs={'04/cohort': dict(driver='test', **Fixture.SCENARIOS['04/cohort'])},
                         sample={'usage':'SYNTHETIC_ONLY'}, previous=None, schema=3)
        self.resources = {k:self.plan[k] for k in ('sample','scope','runId','revision')}
        self.resources.update(docker='test')
        for mock in [patch.dict(s.ADAPTERS, test=Fixture, clear=True), patch.object(b,'cases_at',return_value=b.CASES),
                     patch.object(s,'preflight',return_value=self.resources),
                     patch.object(b,'local_docker',return_value='test')]:
            mock.start()
            self.addCleanup(mock.stop)

    def run_fixture(self):
        s.execute(b,self.root,self.plan,self.resources)
        return s.summarize(b,self.root,self.plan)['scenarios']['04/cohort']

    def test_offline_recomputes(self):
        self.assertEqual('PASS',self.run_fixture())
        path=self.root/'04/cohort/1/events.jsonl'
        path.write_text(path.read_text().replace('[3, 2, 1]','[1, 2, 3]'))
        with self.assertRaises(ValueError):
            s.summarize(b,self.root,self.plan)

    def test_failures_are_counted(self):
        with patch.object(Fixture,'run_case',side_effect=RuntimeError):
            self.assertEqual('FAIL',self.run_fixture())

    def test_unowned_resources_cannot_close(self):
        with patch.object(Fixture,'remaining_case',return_value=['unresolved']):
            with self.assertRaises(ValueError):
                self.run_fixture()
        self.assertFalse((self.root/'summary.json').exists())

    def test_prerequisite_block(self):
        def blocked(key, root, resources, emit):
            emit('blocked',{'reason':'NO_APPROVAL'})
        with patch.object(Fixture,'run_case',blocked):
            self.assertEqual('BLOCKED',self.run_fixture())

    def test_changed_revision_and_driver_identity(self):
        self.assertEqual('PASS',self.run_fixture())
        file=self.root/'resources.json'
        file.write_text(file.read_text().replace('a'*40,'b'*40))
        with self.assertRaises(ValueError):
            s.summarize(b,self.root,self.plan)

    def test_identity_drift(self):
        with patch.object(b,'local_docker',return_value='other'):
            with self.assertRaises(ValueError):
                self.run_fixture()
        self.assertFalse((self.root/'summary.json').exists())

    def test_skip_cannot_pass(self):
        with patch.object(Fixture,'verify_case',return_value=('SKIP','NO_INPUT')):
            with self.assertRaises(ValueError):
                self.run_fixture()

    def test_oversized_evidence_requires_bound_directory(self):
        def verify(spec, rows, directory):
            data = (directory/'proof').read_text()
            return ('PASS' if data == 'frozen' else 'FAIL', 'SNAPSHOT')

        def write(key, directory, resources, emit):
            (directory/'proof').write_text('frozen')
            Fixture.run_case(key, directory, resources, emit)

        from types import SimpleNamespace
        module = SimpleNamespace(SCENARIOS=Fixture.SCENARIOS, run_case=write, verify_case=verify)
        self.plan['jobs']['04/cohort']['driver'] = 'batch2_cvr'
        with patch.dict(s.ADAPTERS, batch2_cvr=module, clear=True):
            self.assertEqual('PASS', self.run_fixture())
            (self.root/'04/cohort/1/proof').write_text('changed')
            with self.assertRaises(ValueError):
                s.summarize(b, self.root, self.plan)

    def test_no_empty_driver(self):
        with patch.object(Fixture,'run_case',return_value=None):
            with self.assertRaises(ValueError):
                self.run_fixture()


if __name__=='__main__':
    unittest.main()
