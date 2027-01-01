"""广告独立复算的合成反例。"""
import json
from pathlib import Path
import tempfile
import unittest

from ad4_audit import arithmetic, auction_rounds, estimate, trial_users, unique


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

    def test_isolated_ledger_contract(self):
        units = []
        for i in range(4000):
            t = i % 2
            hit = i % 8 < 2
            units.append(dict(subject=str(i), treatment=bool(t), treatmentBps=5000, validation=i < 2000,
                              pending=0, opportunities=3, operations=[3*i+j+1 for j in range(3)],
                              scorePpm=1, firstMs=10, matureMs=50, watermarkMs=55, nowMs=60,
                              source='independent', result=hit, occurredMs=20 if hit else None,
                              reserved=t, visible=t, charged=t, released=0, costMicros=t*10))
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/'trial-users.json'
            path.write_text(json.dumps(units))
            report = trial_users(path)
            self.assertEqual(12000, report['opportunities'])
            self.assertEqual(2000, report['validation'])
            self.assertEqual(0, report['estimates']['effect']['value'])
            self.assertEqual(10000, report['costMicros'])
            units[1]['operations'] = units[0]['operations']
            path.write_text(json.dumps(units))
            with self.assertRaises(ValueError):
                trial_users(path)

    def test_replay(self):
        row = dict(id=1, user='u')
        self.assertEqual({1: row}, unique([row, row]))
        with self.assertRaises(ValueError):
            unique([row, dict(id=1, user='v')])


if __name__ == '__main__':
    unittest.main()
