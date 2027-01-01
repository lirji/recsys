import unittest
import batch2_feedback as f


class Feedback(unittest.TestCase):
    def test_timeout_stays_in_denominator(self):
        sample=dict(t=[100,150,None,None],deadline=300)
        report=f.latency([sample])
        self.assertEqual((report['total'],report['timeout'],report['lowerNs']),(1,1,[200]))

    def test_visible_at_ack(self):
        report=f.latency([dict(t=[100,150,135,170])])
        self.assertEqual((report['visibleAtAck'],report['projectionNs'],report['totalNs']),(1,[0],[70]))

    def test_bad_clock(self):
        with self.assertRaises(ValueError):
            f.latency([dict(t=[200,100,300,400])])

    def test_missing_source(self):
        with self.assertRaises(ValueError):
            f.validate('delay',{'db':[]})

    def test_recovery_guards(self):
        self.assertEqual({},f.recovery_step('cleanup',{}))
        for pg in ({},dict(PGHOST='other',PGPORT='5499')):
            with self.assertRaises(ValueError):
                f.recovery_step('seed',dict(domain='seen',pg=pg,shards=[pg],state={}))
        with self.assertRaises(ValueError):
            f.recovery_step('delta',dict(domain='seen',state={}))

    def test_non_expired_or_missing_boundary(self):
        with self.assertRaises(ValueError):
            f.boundary('expired',3000,1)
        with self.assertRaises(ValueError):
            f.boundary('middle',3000,3000)
        self.assertTrue(f.boundary('middle',2998,1498))
        self.assertTrue(f.boundary('edge',2998,42))
        self.assertTrue(f.boundary('expired',2998,-2))

    def test_late_fill_missing_after_review(self):
        evidence=dict(A=list(map(str,range(132))),B=list(map(str,range(132,264))),
                      ACalls=2,BCalls=2,next=5,attempts=[
                          dict(record_offset=n,partition_id=0,status='NO_EFFECT' if n==3 else 'APPLIED')
                          for n in range(5)])
        with self.assertRaises(ValueError):
            f.validate('late-fill',evidence)

    def test_unknown_bypass_cannot_write(self):
        row=dict(status=200,unknown=1,writes=0)
        f.bypassed(row)
        for change in (dict(unknown=0),dict(writes=1)):
            with self.assertRaises(ValueError):
                f.bypassed(dict(row,**change))

    def test_sampling_bounds_and_timeout(self):
        sample=dict(t=[100,150,145,190],sample=[132,145,3],commit=[110,132,2],deadline=300)
        self.assertEqual([13],f.latency([sample])['resolutionNs'])
        with self.assertRaises(ValueError):
            f.latency([dict(sample,sample=[146,145,3])])
        with self.assertRaises(ValueError):
            f.latency([dict(sample,t=[100,150,None,None],sample=[143,170,3])])
