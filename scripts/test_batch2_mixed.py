import json
from pathlib import Path
import tempfile
import unittest

from check_batch2_mixed import analyze, KINDS


class MixedWindowTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.rows = [dict(kind=KINDS[i % 10], seq=i, planUs=i*500000, sentUs=i*500000+1,
                          endUs=i*500000+i+1, status='success') for i in range(660)]
        self.window = dict(rows=self.rows, mode='alone', startMs=0, warmup=60, delayed=0)
        samples = {'t'+str(i): {} for i in range(0,330,10)}
        samples['recovered'] = {'recsys.recall.requests.active|VALUE': 0}
        self.recovery = dict(samples=samples, writes=66, probes=['success']*20)

    def check(self):
        for filename, data in [('windows',self.window), ('recovery',self.recovery)]:
            (self.root/(filename+'.json')).write_text(json.dumps(data))
        return analyze(self.root)

    def test_same_plan_and_nearest_rank(self):
        report = self.check()
        self.assertEqual(dict(feed=360,search=120,ad=60,write=60),
                         {k:v['planned'] for k,v in report['byKind'].items()})
        self.assertEqual(629,report['total']['allSentUs']['95'])
        self.assertTrue(report['passed'])
        self.rows[120]['kind']='ad'
        with self.assertRaises(ValueError):
            self.check()

    def test_failure_and_local_rejection_remain_in_denominator(self):
        self.rows[60].update(status='timeout',endUs=40000001)
        self.rows[61].update(status='notSent',sentUs=-1)
        report=self.check()
        self.assertFalse(report['passed'])
        self.assertEqual(599,report['total']['sent'])
        self.assertEqual(598,report['total']['terminal']['success'])

    def test_background_gap_or_missing_injection(self):
        self.window.update(mode='fault',delayed=1)
        for name in ['builds','features']:
            (self.root/(name+'.log')).write_text(''.join(f'{i*1000} {i}\n' for i in range(330)))
        self.assertTrue(self.check()['passed'])
        self.window['delayed']=0
        with self.assertRaises(ValueError):
            self.check()
        self.window['delayed']=1
        (self.root/'features.log').write_text('1 1\n320000 2\n')
        with self.assertRaises(ValueError):
            self.check()

    def test_partial_channel_records_cannot_hide_missing_feed_stages(self):
        self.rows[60]['path'] = {}
        with self.assertRaises(ValueError):
            self.check()
        for row in self.rows:
            if row['kind'] == 'feed':
                row['path'] = {'HOT.results': 12, 'merged': 12, 'filtered': 12, 'preRanked': 12}
        self.assertEqual(360,self.check()['stages']['channels']['HOT.results'])

    def test_smoke_and_incomplete_recovery_are_ineligible(self):
        self.window['mode']='smoke'
        with self.assertRaises(ValueError):
            self.check()
        self.window['mode']='alone'
        self.recovery['probes'].pop()
        with self.assertRaises(ValueError):
            self.check()
