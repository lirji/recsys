import unittest
from copy import deepcopy
import batch2_search as search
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


class DictionaryTest(unittest.TestCase):
    def test_transaction_and_stale_read(self):
        pins = search.dictionary_inputs()
        full = dict(revision=2, digest=pins['last'], documents=501, words=533, deleted=0, cleared=0)
        after = dict(revision=3, digest=pins['delta'], documents=501, words=531, deleted=1, cleared=3)
        ranks = [[1], [1], [], [2], []]
        evidence = [
            dict(target='a'*64, inputs=pins, inactive='IllegalStateException', batchSizes=[500, 1],
                 maxWords=32, reject=dict.fromkeys(['overflow','tooManyWords','gap','wrong','conflict'],
                                                 'PublicErrorException'),
                 full=full, retry=dict(full), ranks=ranks),
            dict(trigger=1, sqlState='57P01'), dict(after=dict(full), ranks=ranks),
            dict(trigger=0), dict(changed=after, retry=dict(after), ranks=[[], [], [], [], [1]],
                                oldBatch='PublicErrorException', revoked='IllegalStateException',
                                oldDigest=pins['old'])]
        rows = [dict(binding=dict(case='dictionary'), data=d) for d in evidence]
        self.assertEqual('PASS', search.verify_case({}, rows)[0])
        for index, field, replacement in [(0,'inputs',{}), (0,'maxWords',31), (1,'sqlState','08006'),
                                          (2,'after',after), (2,'ranks',[]), (3,'trigger',1),
                                          (4,'retry',full), (4,'ranks',ranks), (4,'oldBatch','ACCEPTED')]:
            broken = deepcopy(rows)
            broken[index]['data'][field] = replacement
            self.assertEqual('FAIL', search.verify_case({}, broken)[0])


class HoldoutTest(unittest.TestCase):
    def test_independent_coverage_and_pin(self):
        docs, labels = search.independent()
        train = search.training_terms()
        audit = audit_splits(train=train[:500],tune=train[500:],holdout=labels)
        self.assertEqual(dict(families=320,uniqueQueries=360),audit['holdout'])
        self.assertEqual([40]*9, list(search.Counter(q['group'] for q in labels).values()))
        self.assertEqual(search.POOL_PINS['independent'],
                         (search.digest(docs),search.digest(search.public_truth(labels))))
        labels[0]['aliases'].append(train[0]['aliases'][-1])
        with self.assertRaises(ValueError):
            audit_splits(train=train,holdout=labels)

    def test_status_and_missing_arm(self):
        labels = [dict(queryId='h1',itemIds=['1'],group='en',exact=True),
                  dict(queryId='h2',itemIds=[],group='none',exact=False)]
        rows = [dict(queryId=q['queryId'],arm=a,items=[],status='timeout',us=700000)
                for q in labels for a in ARMS[:2]]
        result = search.summarize_pool(labels,rows,ARMS[:2])[0]
        self.assertEqual((2,0,1,0,0.),tuple(result[k] for k in
                         ('timeout','empty','exactMiss','successPositive','allndcg10')))
        for bad in (rows[:-1],rows+rows[:1],[dict(rows[0],items=['1']),*rows[1:]]):
            with self.assertRaises(ValueError):
                search.summarize_pool(labels,bad,ARMS[:2])


class SuggestionTest(unittest.TestCase):
    @staticmethod
    def verify(case,*data):
        return search.verify_case({},[dict(binding=dict(case=case),data=row) for row in data])[0]

    def test_component_requires_explicit_submit(self):
        ready = dict(transport='fixture',browser='chromium')
        actual = dict(composing=[0,0,0],debounce=[0,0,0],selected=[True,1,0,0],undo=True,
                      latest=True,blur=0,beforeSubmit=[4,0,0],submitted=[['SEARCH',True,10]],
                      editable=[True,True,0],switched=[0,5,1,1])
        self.assertEqual('PASS',self.verify('ime',ready,actual))
        for change in (dict(latest=False),dict(composing=[1,0,0]),dict(selected=[True,1,1,0]),
                       dict(beforeSubmit=[4,1,0]),dict(switched=[1,5,1,1])):
            self.assertEqual('FAIL',self.verify('ime',ready,dict(actual,**change)))

    def test_rate_crossing_and_authority(self):
        def window(n):
            return [dict(elapsed=420,counter=str(n+1),statuses=[200]*n+[429])]
        docs, cases = search.suggestion_inputs()
        self.assertEqual(8,len(cases))
        ready = dict(target='a'*64,postgres='b'*64,transport='MockMvc',snapshot=search.digest(docs),
                     initial=200,reset=200,revoked=403,switched=503,withdrawn=503,preference=503,inFlight=503,
                     afterRace=dict(deliveries=0,snapshots=0,attempts=0),slots=2,stillBusy=2,timeoutMs=450,
                     timeout=[503,503],exhausted=503,suggestionWindow=window(8),deliveryWindow=window(4))
        other = [dict(clientRunning=False),dict(status=503),dict(clientRunning=True),dict(status=200)]
        self.assertEqual('PASS',self.verify('race',ready,*other))
        for change in (dict(revoked=200),dict(switched=200),dict(stillBusy=0),dict(inFlight=200),
                       dict(deliveryWindow=[dict(window(4)[0],elapsed=1020)]),dict(suggestionWindow=window(7))):
            self.assertEqual('FAIL',self.verify('race',dict(ready,**change),*other))


class AblationTest(unittest.TestCase):
    def test_rotations_and_fallback(self):
        labels = [dict(queryId=str(i),familyId=str(i),group='test',itemIds=['9'],exact=True)
                  for i in range(5)]
        records = []
        for i,q in enumerate(labels):
            for arm in ARMS[i:]+ARMS[:i]:
                r = dict(queryId=q['queryId'],arm=arm,items=['9'],cold=i==0,status='ok',us=300)
                if arm in ('english','semantic'):
                    r.update(routes=[arm])
                else:
                    semantic = arm!='lexical'
                    pair = arm=='rerank'
                    path = 'search-v1+lex'+('+sem' if semantic else '')+('+pair' if pair else '')
                    r.update(routes=['OK','OK' if semantic else 'OFF','OK' if pair else 'OFF'],
                             wanted=path,served=path,model=pair,ranks=[[1,int(semantic)]])
                records.append(r)
        self.assertEqual(5,search.compare_report(labels,records,'normal')['coverage']['rerank']['model'])
        for change in (dict(model=False),dict(ranks=[[1,102]]),dict(status='fallback'),dict(cold=False)):
            bad = deepcopy(records)
            bad[4].update(change)
            with self.assertRaises(ValueError):
                search.compare_report(labels,bad,'normal')
        with self.assertRaises(ValueError):
            search.compare_report(labels,records[1:]+records[:1],'normal')


if __name__ == '__main__':
    unittest.main()
