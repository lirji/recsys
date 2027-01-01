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
