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

    def test_edge_overshoot_never_qualifies_as_a_sample(self):
        page=dict(pid=11,generation=2,cache='cache:recommend:v2:probe',calls=1,hits=0)
        miss=dict(first=page,second=dict(page,hits=1),ttl=2925,remaining=-2,expired=-2)
        row=dict(first=dict(page,calls=2,hits=1),second=dict(page,calls=2,hits=2),
                 ttl=2990,remaining=81,missed=[miss])
        self.assertEqual(len(f.probes(row,'edge')),1)
        for changed in (dict(remaining=81),dict(remaining=-1),dict(expired=1),dict(ttl=0),
                        dict(second=dict(page,hits=0)),dict(first=dict(page,generation=3))):
            with self.assertRaises(ValueError):
                f.probes(dict(row,missed=[dict(miss,**changed)]),'edge')
        for change in (dict(remaining=-2),dict(remaining=91),dict(missed=[miss]*3),dict(first=page)):
            with self.assertRaises(ValueError):
                f.probes(dict(row,**change),'edge')
        self.assertEqual(len(f.probes(dict(row,remaining=1494,missed=[dict(miss,remaining=1342)]),'middle')),1)
        with self.assertRaises(ValueError):
            f.probes(dict(row,remaining=1494,missed=[dict(miss,remaining=1343)]),'middle')

    def test_late_fill_missing_after_review(self):
        evidence=dict(A=list(map(str,range(132))),B=list(map(str,range(132,264))),
                      ACalls=2,BCalls=2,next=5,attempts=[
                          dict(record_offset=n,partition_id=0,status='NO_EFFECT' if n==3 else 'APPLIED')
                          for n in range(5)])
        with self.assertRaises(ValueError):
            f.validate('late-fill',evidence)

        evidence['after']=dict(A=list(map(str,range(264,348))),B=list(map(str,range(348,432))),
                               ACalls=1,BCalls=1,turns=40)
        rows=[dict(generation=g,refs=m,facts=m,outbox=int(n>0)) for n,(g,m) in enumerate(
              ((0,0),(1,1),(1,2),(1,1),(2,0)))]
        for change in ({},dict(rejected=0),dict(rejected=2),dict(rejected=1,outbox=1),
                       dict(rejected=1,facts=1),dict(rejected=1,refs=1),dict(rejected=1,generation=1)):
            with self.assertRaises(ValueError):
                f.validate('late-fill',dict(evidence,revisions=[dict(rows[0],**change),*rows[1:]]))
        rows[0]['rejected']=1
        self.assertEqual(f.validate('late-fill',dict(evidence,revisions=rows))['applied'],4)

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
