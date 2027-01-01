"""广告独立复算的合成反例。"""
import unittest

from ad4_audit import arithmetic, auction_rounds, estimate, unique


class AuditTest(unittest.TestCase):
    def check_rows(self, rows):
        return estimate(rows, 1200, 1600, 'independent')

    def test_cost_and_ties(self):
        result = self.check_rows(arithmetic())
        self.assertEqual(80000, result['costMicros'])
        metrics = result['estimates']
        self.assertEqual([.125, .125, .0625], [metrics[k]['value'] for k in ('effect', 'auuc', 'qini')])
        self.assertEqual([.375, -.125, 800], [metrics[k] for k in
                                              ('positiveScore', 'otherScore', 'incrementalCostMicros')])
        self.assertGreater(metrics['effect']['ci95'][0], 0)
        zero = self.check_rows(arithmetic(False))['estimates']
        self.assertIsNone(zero['incrementalCostMicros'])
        self.assertEqual(0, zero['qini']['value'])
        self.assertLess(zero['effect']['ci95'][0], 0)
        self.assertGreater(zero['effect']['ci95'][1], 0)

    def test_missing_and_unknown(self):
        for key, value, count in [('result', None, 'missing'), ('arm', None, 'unknown'),
                                  ('arm', 'UNKNOWN', 'unknown'), ('score', None, 'unknown')]:
            rows = arithmetic()
            rows[0][key] = value
            result = self.check_rows(rows)
            self.assertEqual(1, result[count])
            self.assertEqual(1600, result['users'])
            self.assertIsNone(result['estimates'])

    def test_reject_activity_or_invalid_outcome(self):
        for patch in (dict(source='exposure'), dict(occurred=1100), dict(watermark=1099),
                      dict(user=1), dict(reserved=1), dict(visible=1), dict(cost=1),
                      dict(reserved=1, released=1), dict(arm=None, reserved=1, released=1),
                      dict(arm='UNKNOWN', reserved=1, released=1)):
            rows = arithmetic()
            rows[0].update(patch)
            with self.assertRaises(ValueError):
                self.check_rows(rows)
        with self.assertRaises(ValueError):
            self.check_rows(arithmetic()[1:])

    def test_auction_rollback(self):
        predicted = [.4, .6]
        rounds = [[.2, .3]]*100 + [predicted]*100 + [[.2, .3]]*100
        self.assertEqual([.2, .3], auction_rounds(rounds, predicted))
        for idx in (0, 199, 299):
            invalid = rounds.copy()
            invalid[idx] = [.1, .2]
            with self.assertRaises(ValueError):
                auction_rounds(invalid, predicted)

    def test_replay(self):
        row = dict(id=1, user='u')
        self.assertEqual({1: row}, unique([row, row]))
        with self.assertRaises(ValueError):
            unique([row, dict(id=1, user='v')])


if __name__ == '__main__':
    unittest.main()
