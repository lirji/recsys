import json
from pathlib import Path
import tempfile
import unittest

import batch2_recall as recall


class RecallProofTest(unittest.TestCase):
    def test_missing_inputs_and_wrong_keys(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = []
            args = Path(tmp), dict(data=tmp), lambda s, d: out.append((s, d))
            recall.run_case('04/cohort', *args)
            self.assertEqual(out, [('blocked', {'reason':'RECALL_INPUTS_MISSING'})])
            with self.assertRaises(KeyError):
                recall.run_case('04/untrusted', *args)
            (Path(tmp)/'manifest.json').write_text(json.dumps(dict(files={})))
            with self.assertRaises(ValueError):
                recall.freeze(Path(tmp), Path(tmp))

    def test_exact_order_and_finite_similarity(self):
        row = dict.fromkeys(recall.CHANNELS, [[1, .8], [2, .8]]) | dict(user=12)
        self.assertEqual(len(recall.diff([row], [row])), 4)
        for changed in ([], [[2,.8],[1,.8]], [[1,.81],[2,.8]], [[1,.8],[2,float('nan')]]):
            with self.assertRaises(ValueError):
                recall.diff([row], [dict(row, tower=changed)])

    def test_timeouts_are_not_candidates(self):
        self.assertFalse(recall.budget_matches({'TIGER.timeout':268}))
        self.assertFalse(recall.budget_matches({key+'.results':67 for key in
                         ('TIGER','GRAPH','MULTI_INTEREST','TWO_TOWER')}))

    def test_incomplete_fault_and_wrong_model_fail(self):
        for key, spec in recall.SCENARIOS.items():
            rows = [dict(stage='ready', binding=dict(case=key.split('/')[1]), data=dict(target='other')),
                    dict(stage='observed', data=dict(target='other'))]
            self.assertEqual(recall.verify_case(spec, rows)[0], 'FAIL')


if __name__ == '__main__':
    unittest.main()
