import unittest
import batch2_uplift as u


class UpliftTests(unittest.TestCase):
    def test_exact_and_zero(self):
        self.assertEqual((.125,.125,.0625,800), u.arithmetic(True))
        self.assertEqual((0.,0.,0.,None), u.arithmetic(False))

    def test_unsettled_or_control(self):
        row=dict(reserved=1,charged=1,visible=1,released=0,costMicros=100,pending=0,opportunities=3,treatment=True)
        u.funds(row)
        for override in [dict(treatment=False),dict(released=1),dict(visible=0),dict(pending=1)]:
            with self.assertRaises(ValueError):
                u.funds({**row,**override})

    def test_missing(self):
        for spec in u.SCENARIOS.values():
            self.assertEqual('FAIL',u.verify_case(spec,[])[0])

    def test_potential_before_assignment(self):
        people=u.cohort()
        self.assertEqual(4000,len({r['subject'] for r in people}))
        self.assertEqual(u.encode(people),u.encode(u.cohort()))
        self.assertTrue(all(set(r)=={'subject','noAd','ad'} for r in people))

    def test_java_bootstrap_and_ties(self):
        units=[dict(scorePpm=score,treatment=arm,result=i<(limit if arm else 150),validation=True,
                    costMicros=100*arm,charged=int(arm))
               for score,limit in ((500000,300),(-100000,100)) for arm in (False,True) for i in range(400)]
        def interval(value,lower,upper):
            return dict(value=value,lower=lower,upper=upper)
        report=dict(validation=1600,costMicros=80000,charged=800,blockers=[],estimates=dict(
            effect=interval(.125,.06,.18625),auuc=interval(.125,.080598046875,.1617984375),
            qini=interval(.0625,.04549609375,.07780078125),incrementalCostMicros=800,expectedCostMicros=100))
        u.estimates(report,units)
        report['costMicros']+=1
        with self.assertRaises(ValueError):
            u.estimates(report,units)

    def test_swapped_heads(self):
        with self.assertRaises(ValueError):
            u.scoring(dict(heads=dict(mu0=.1,mu1=.2,delta=.1),probe=[[[.2]]*3,[[.1]]*3],
                           reference=dict(mu0=[[.1]]*3,mu1=[[.2]]*3)), 'a'*64)
