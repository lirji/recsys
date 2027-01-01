import unittest
import batch2_finance as finance


class FinanceTests(unittest.TestCase):
    def test_unbalanced(self):
        for event in ({'version':2}, {'version':1,'posted':0,'incoming':3,'held':2,'refunding':1}):
            with self.assertRaises(ValueError):
                finance.running([event])

    def test_missing_journal(self):
        for spec in finance.SCENARIOS.values():
            self.assertEqual('FAIL',finance.verify_case(spec,[])[0])

    def test_per_move_balance_and_duplicates(self):
        credit=dict(version=1,posted=5,incoming=0,held=0,refunding=0)
        hold=dict(version=2,posted=0,incoming=0,held=3,refunding=2)
        self.assertEqual(3,finance.running([credit,hold])['held'])
        with self.assertRaises(ValueError):
            finance.running([credit,dict(hold,posted=-1)])
        with self.assertRaises(ValueError):
            finance.unique([credit,credit],'version')
