"""冻结演练不应接受同量替换、错列、缺片、错维度或跨代输入。"""
import csv
import json
import tempfile
import unittest
import uuid
from pathlib import Path

from freeze_inputs import ORDER, aggregate, business, generations, sample_check


class FreezeTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)

    def test_duplicates_are_events_and_hot_uses_high_ratings(self):
        result = aggregate([(1, 2, 4.), (1, 2, 4.), (2, 3, 2.)], {2: 'A', 3: 'B'}, 1, [2, 3])
        self.assertEqual(3, result['rows'])
        self.assertEqual([(2, 8.)], result['leaderboard'])
        self.assertEqual([1., .8, 1., .8, .8], result['candidates'][0]['values'])
        self.assertEqual(.8, result['candidates'][1]['values'][-1])

    def test_expiry_generation_replacement_and_deletion(self):
        cat = {2: 'A', 3: 'B'}
        initial = [(1, 2, 4.), (2, 3, 1.)]
        result = aggregate(initial, cat, 1, [2])
        members = [dict(release='local48:' + str(uuid.uuid4()), expires=84800,
                        manifest='v2|data|123|2|2|2|1|' + result['sha256']) for _ in range(2)]
        generations(members, result, 'data', 123, 1000)
        for bad in [[members[0]]*2, [members[0], dict(members[1], expires=84700)]]:
            with self.assertRaises(ValueError):
                generations(bad, result, 'data', 123, 1000)
        for changed in [initial[:1], [(1, 2, 1.), (2, 3, 4.)]]:
            with self.assertRaises(ValueError):
                generations(members, aggregate(changed, cat, 1, [2]), 'data', 123, 1000)

    def test_missing_part_wrong_order_and_missing_row(self):
        events = [(1, 1, 1, 4.), (2, 2, 1, 2.)]
        path = self.root / 'samples-0.csv'
        for order in [None, list(reversed(ORDER)), ORDER]:
            if order:
                path.write_text('label,user_id,item_id,category,' + ','.join(order) + ',split\n')
            with self.assertRaises(ValueError):
                sample_check(self.root, events, {1: 'A'})
        with path.open('a') as f:
            csv.writer(f).writerow([1, 1, 1, 'A', 0, .7, 0, .7, .7, 'train'])
        self.assertEqual({'train': 1}, sample_check(self.root, events, {1: 'A'})['counts'])

    def test_wrong_vector_dimensions(self):
        (self.root / 'manifest.json').write_text(json.dumps({'anchor_utc': '2026-01-01T00:00:00Z'}))
        (self.root / 'item.csv').write_text('item_id,category\n2,A\n')
        (self.root / 'app_user.csv').write_text('user_id\n1\n')
        (self.root / 'user_behavior.csv').write_text(
            'id,user_id,item_id,action,value,scene,bucket,position,exposure_id,ts\n'
            '1,1,2,RATING,4,,,,,2026-01-01 00:00:00\n')
        (self.root / 'item_embedding.csv').write_text('item_id,embedding\n2,[1]\n')
        with self.assertRaisesRegex(ValueError, '向量'):
            business(self.root, 'c7fae6b44e6b7be27d6d2ae2d7c5a4c01d864b0a6f1def1ff32d350b20bdcd4b')


if __name__ == '__main__':
    unittest.main()
