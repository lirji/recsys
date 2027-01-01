"""专项 CVR，独立复算与留证反例。"""
import tempfile
import unittest
from pathlib import Path

import batch2_cvr as c


class CvrTest(unittest.TestCase):
    def test_plan(self):
        self.assertEqual(len(c.SCENARIOS), 7)
        self.assertIn('10/reject', c.SCENARIOS['11/train']['requires'])

    def test_missing_shards(self):
        with tempfile.TemporaryDirectory() as d, self.assertRaises((ValueError, OSError)):
            c.parity(Path(d))

    def test_broken_probe(self):
        with self.assertRaises(ValueError):
            c.compare([.2], [.201], [.2], 1)
        for value in (float('nan'), -1, 2):
            with self.assertRaises(ValueError):
                c.compare([value], [value], [value], 1)

    def test_wrong_auction(self):
        data = [[.2, .3] for _ in range(100)]
        c.auctions(data, [.2, .3])
        data[22].reverse()
        with self.assertRaises(ValueError):
            c.auctions(data, [.2, .3])

    @staticmethod
    def fixture():
        def at(s):
            return (c.datetime(2026,1,1)+c.timedelta(seconds=s)).isoformat()+'Z'

        def row(index, kind, t, request='first', user=1, ad=1, visible=None, available=None):
            return dict(id=index,kind=kind,requestId=request,userId=user,adId=ad,at=at(t),
                        visibleAt=at(visible or t),feature=dict(effectiveAt=at(t),availableAt=at(available or t)))
        events = [row(1,'CLICK',1), row(2,'CLICK',2), row(3,'CONVERSION',2),
                  row(4,'CONVERSION',3), row(5,'CONVERSION',4,ad=2), row(6,'CONVERSION',4,user=2),
                  row(7,'CONVERSION',4,request='other'), row(8,'CONVERSION',12),
                  row(9,'CLICK',80,'future',available=81), row(10,'CLICK',90,'edge'),
                  row(11,'CLICK',95,'cross'), row(12,'CLICK',100,'cross'),
                  row(13,'CLICK',101,'late'),row(14,'CONVERSION',103,'late',visible=200),
                  row(15,'CLICK',181,'censored')]
        return dict(events=list(reversed(events)),window=dict(split=at(100),cutoff=at(200),
                                                            watermark=at(190),horizonSeconds=10))

    def test_matching(self):
        result, q = c.labels(self.fixture())
        self.assertEqual([(r['id'], v and v['id'], s) for r,v,s in result],
                         [(1,None,'train'),(2,3,'train'),(10,None,'train')])
        self.assertEqual(q['noPriorClick'],3)
        self.assertEqual(q['extraConversion'],1)
        self.assertEqual(q['outsideWindow'],1)
        self.assertEqual(q['crossing'],2)
        for reason in ('unavailableFeature','lateConversion','late','validCensored'):
            self.assertEqual(q[reason],1)

    def test_later_valid_conversion(self):
        data = self.fixture()
        data['events'].append(dict(data['events'][1],id=16,visibleAt=data['events'][1]['at']))
        result, q = c.labels(data)
        self.assertEqual(result[-1][1]['id'],16)
        self.assertEqual(q['validPositive'],1)

    def test_missing_model_input(self):
        with tempfile.TemporaryDirectory() as d:
            blocked = []
            from unittest.mock import patch
            with patch.dict(c.os.environ, {'BATCH2_CVR_PYTHON':''}):
                c.run_case('11/train',Path(d),dict(runId='example'),lambda *args:blocked.append(args))
            self.assertEqual(blocked,[('blocked',dict(reason='CVR_PYTHON_MISSING'))])

    def test_fixed_loss(self):
        self.assertAlmostEqual(c.loss(0,0,1,0)[2],-c.math.log(.5*(c.math.log(2)+.0001)))
        self.assertAlmostEqual(c.loss(0,0,0,-1)[2],-c.math.log(.5+.25*c.math.exp(-.0001)))

    def test_mutation_and_link(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d).resolve()
            target = root/'proof.json'
            target.write_text('original')
            files = c.evidence(root)
            target.write_text('modified')
            self.assertNotEqual(files,c.evidence(root))
            (root/'copy').symlink_to(target)
            with self.assertRaises(ValueError):
                c.evidence(root)

    def test_proof_offsets_are_independent_of_event_clock(self):
        events = [dict(id=7,at='01'),dict(id=6,at='02')]
        proof = [dict(id=6,offset=900),dict(id=7,offset=901)]
        self.assertEqual([(e['id'],p['offset']) for e,p in c.match_events(events,proof)],[(7,901),(6,900)])
        for bad in (proof[::-1], [proof[0],dict(id=7,offset=902)], [proof[0],dict(id=6,offset=901)]):
            with self.assertRaises(ValueError):
                list(c.match_events(events,bad))
        with self.assertRaises(ValueError):
            list(c.match_events(events[::-1],proof))
