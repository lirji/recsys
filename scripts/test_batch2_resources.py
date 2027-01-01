import subprocess
import tempfile
from pathlib import Path
import unittest
from unittest.mock import Mock, patch
import batch2_resources as resources


class ContainersTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.log = Path(folder.name)/'build.log'
        self.key = 'a'*64
        self.line = 'INFO tc.redis - Container redis:7-alpine is starting: '+self.key+'\n'
        self.log.write_text(self.line*2)
        self.local = Mock(return_value='local')
        self.absent = subprocess.CompletedProcess([], 1, '', 'Error response from daemon: No such container: '+self.key+'\n')

    @patch.object(subprocess, 'run')
    def test_interrupt_inspection_is_read_only(self, run):
        run.return_value = subprocess.CompletedProcess([], 0, self.key+' running redis:7-alpine batch\n', '')
        self.assertEqual({self.key: 'running'}, resources.observe(self.log,'local',self.local,{}))
        self.assertEqual(['docker','container','inspect','--format',resources.FORMAT,self.key],run.call_args.args[0])
        run.return_value = self.absent
        self.assertEqual({self.key:'absent'}, resources.observe(self.log,'local',self.local,{}))

    @patch.object(subprocess, 'run')
    def test_unknown_is_not_absent(self, run):
        for code, out, err in [(1,'','daemon unavailable'), (0,'',''), (1,'',self.absent.stderr*2),
                               (1,'',self.absent.stderr.replace(self.key,'b'*64)),
                               (0,self.key+' running postgres:16 batch',''),
                               (0,self.key+' absent redis:7-alpine batch','')]:
            run.return_value = subprocess.CompletedProcess([],code,out,err)
            with self.assertRaises(ValueError):
                resources.observe(self.log,'local',self.local,{})

    @patch.object(subprocess, 'run')
    def test_wrong_host_and_bad_record(self, run):
        with self.assertRaises(ValueError):
            resources.observe(self.log,'other',self.local,{})
        for other in (self.line.replace('redis','postgres'),self.line.replace(self.key,'short')):
            self.log.write_text(self.line+other)
            with self.assertRaises(ValueError):
                resources.observe(self.log,'local',self.local,{})
        run.assert_not_called()

    @patch.object(subprocess, 'run')
    def test_host_changed_during_read(self, run):
        self.local.side_effect = ['local','changed']
        run.return_value = self.absent
        with self.assertRaises(ValueError):
            resources.observe(self.log,'local',self.local,{})



class ResourceContractTest(unittest.TestCase):
    def setUp(self):
        self.plan = dict(scope='b2-run')
        self.created = [
            dict(kind='postgres', name='source', systemId='101', database='lab', schema='public'),
            dict(kind='redis', name='cache', instance='rx', prefix='b2-run:1'),
            dict(kind='kafka', name='events', clusterId='one', topic='events', topicId='id', partitions=2),
            dict(kind='flink', name='projector', jobId='job', checkpoint='cp1'),
            dict(kind='process', name='engine', pid=28, started='then', commandSha256='f'*64, port=9080),
            dict(kind='container', name='pg', id='a'*64, docker='local', label='b2-run',
                 imageDigest='c'*64, network='nw', volumes=['v']),
            dict(kind='network', name='net', id='nw', docker='local', label='b2-run'),
            dict(kind='volume', name='data', id='v', docker='local', label='b2-run')]
        for row in self.created:
            row.update(self.plan)

    def test_identity_and_cleanup(self):
        rows = self.created
        resources.reconcile(self.plan, rows, rows[::-1])
        resources.reconcile(self.plan, rows, [dict(r, status='absent') for r in rows], closing=True)
        with self.assertRaises(ValueError):
            resources.reconcile(self.plan, rows, rows, closing=True)
        for partial in ([], rows[:-1], rows + rows[:1]):
            with self.assertRaises(ValueError):
                resources.reconcile(self.plan, partial, partial)
        for i, row in enumerate(rows):
            for field in row:
                with self.subTest(field=field), self.assertRaises(ValueError):
                    observed = list(rows)
                    observed[i] = {**row, field: 'wrong'}
                    resources.reconcile(self.plan, rows, observed)

    def test_missing_start_line_and_orphan_volume(self):
        before = dict(container=['prior'], network=[], volume=[])
        after = dict(container=['prior', 'unknown'], network=[], volume=['left'])
        self.assertEqual(dict(container=['unknown'], network=[], volume=['left']),
                         resources.remaining(before, after))


if __name__ == '__main__':
    unittest.main()
