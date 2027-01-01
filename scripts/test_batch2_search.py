import unittest
from random import Random

from batch2_search import ARMS, audit_splits, blind_pool, evaluate, score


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

    def test_family_leak(self):
        known = dict(familyId='original', query='晨曦来信', aliases=['晨熙來信', 'chenxilaixin'],
                     itemIds=['1', '513'])
        for change in (dict(familyId='original'), dict(query='晨熙來信'),
                       dict(query='Ｃhen Xi Lai Xin'), dict(query='晨曦来信 (2018)'),
                       dict(grades={'513': 3})):
            with self.subTest(change=change), self.assertRaisesRegex(ValueError, '跨分区'):
                audit_splits(train=[known], holdout=[dict(dict(familyId='new', query='新词'), **change)])
        with self.assertRaisesRegex(ValueError, '跨分区'):
            audit_splits(regression=[dict(family='32', query='第１２站', truth=[32])],
                         tune=[dict(familyId='x', query='第12站')])
        for changes in (dict(query='晨曦 来信'), dict(familyId='other', query='晨曦')):
            with self.assertRaises(ValueError):
                audit_splits(holdout=[known, dict(known, **changes)])

    def test_ambiguous_and_empty(self):
        qs = [dict(self.queries[0], query='别馆', grades={'a': 3, 'b': 3}),
              dict(self.queries[4], query='退役词')]
        rows = self.rows[:5] + self.rows[-5:]
        rows[0] = dict(rows[0], items=[])
        rows[-1] = dict(rows[-1], status='timeout', items=[])
        arms = evaluate(qs, rows)['arms']
        self.assertEqual(1, arms['english']['positiveEmpty'])
        self.assertEqual(.5, arms['fusion']['all']['recall10'])
        self.assertEqual(1, arms['fusion']['falseHit'])
        self.assertEqual((0, 0), (arms['rerank']['falseHit'], arms['rerank']['empty']))
        for change in (dict(grades={}), dict(grades={'a': True}), dict(grades={'a': 4}),
                       dict(positive=False), dict(grades={'a': 1})):
            with self.assertRaises(ValueError):
                evaluate([dict(qs[0], **change), qs[1]], rows)
        with self.assertRaises(ValueError):
            evaluate(qs, [r for r in rows if r['arm'] != 'semantic'])

    def test_blind_pool_uses_top20_and_all_known_targets(self):
        items = list(map(str, range(22)))
        q = dict(queryId='0', snapshot='s', familyId='a', query='海岸', itemIds=['21'])
        rows = [dict(r, items=items) for r in self.rows[:5]]
        pool = blind_pool([q], rows, Random(327))
        self.assertEqual(21, len(pool))
        self.assertTrue(all(set(r) == {'queryId', 'itemId'} for r in pool))
        self.assertEqual(set(items) - {'20'}, {r['itemId'] for r in pool})
        with self.assertRaises(ValueError):
            blind_pool([q], rows[:-1], Random(327))

    def test_drift(self):
        for rows in [self.rows[1:], self.rows+self.rows[:1]] + [
                [dict(self.rows[0], **change)]+self.rows[1:] for change in
                (dict(items=['x']), dict(items=['a','a']), dict(snapshot='old'), dict(status='error'))]:
            with self.assertRaises(ValueError):
                evaluate(self.queries, rows)


if __name__ == '__main__':
    unittest.main()
