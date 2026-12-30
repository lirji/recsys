import unittest
from batch2_search import ARMS, evaluate, score


class CompareTest(unittest.TestCase):
    def setUp(self):
        self.queries = [dict(queryId=str(i), familyId=str(i//2), group='a', positive=i<4,
                             grades={'a': 3 if i<4 else 0, 'b': 0}, snapshot='s') for i in range(5)]
        self.rows = [dict(queryId=str(i), arm=arm, status='ok', us=123,
                          items=['b', 'a'] if arm == 'lexical' else ['a'], snapshot='s')
                     for i in range(5) for arm in ARMS]

    def test_paired(self):
        out = evaluate(self.queries, self.rows)
        self.assertEqual(1, out['arms']['fusion']['falseHit'])
        delta = out['comparisons']['fusion-lexical-all']['mrr10']
        self.assertEqual((2, 4, [.5, .5]), (delta['families'], delta['n'], delta['interval']))
        self.assertAlmostEqual(.63092975357, score({'a': 3, 'b': 0}, ['b', 'a'])[0])

    def test_timeout_and_fallback(self):
        self.rows[4].update(status='timeout', items=[])
        self.rows[9].update(status='fallback')
        arm = evaluate(self.queries, self.rows)['arms']['rerank']
        self.assertEqual((.75, 2, 0), (arm['all']['recall10'], arm['ok']['n'], arm['empty']))

    def test_drift(self):
        for rows in [self.rows[1:], self.rows+self.rows[:1]] + [
                [dict(self.rows[0], **change)]+self.rows[1:] for change in
                (dict(items=['x']), dict(items=['a','a']), dict(snapshot='old'), dict(status='error'))]:
            with self.assertRaises(ValueError):
                evaluate(self.queries, rows)


if __name__ == '__main__':
    unittest.main()
