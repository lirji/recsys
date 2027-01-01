"""纯标准库验收。真实 PG 和 Mapper 验收另由 run.py 触发。"""

import csv
import os
import tempfile
import unittest
from collections import Counter, defaultdict
from pathlib import Path
from unittest.mock import patch

from fixtures import BUCKETS, COLUMNS, ITEM, SCOPE, USER, families, generate, requests
from run import HERE, export, sandbox


class ParallelFixturesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.tmp.cleanup)
        cls.data = Path(cls.tmp.name)
        cls.manifest = generate(cls.data)

    def rows(self, table):
        with (self.data/(table+'.csv')).open(encoding='utf-8', newline='') as stream:
            yield from csv.DictReader(stream)

    def test_reproducible(self):
        self.assertEqual(self.manifest['total_pg_rows'], 61722)
        self.assertEqual(set(COLUMNS), set(self.manifest['rows']))
        for name in ('manifest.json', 'requests.json'):
            self.assertEqual((HERE/name).read_bytes(), (self.data/name).read_bytes())
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(self.manifest, generate(Path(tmp)))

    def test_export_never_overwrites(self):
        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp)/'export'
            export(self.data, dest)
            export(self.data, dest)
            external = Path(tmp)/'owned-by-other'
            external.write_text('other', encoding='utf-8')
            path = dest/'item.csv'
            path.write_text('edited', encoding='utf-8')
            with self.assertRaises(ValueError):
                export(self.data, dest)
            self.assertEqual(path.read_text(encoding='utf-8'), 'edited')
            path.unlink()
            with self.assertRaises(ValueError):
                export(self.data, dest)
            path.symlink_to(external)
            with self.assertRaises(ValueError):
                export(self.data, dest)
            self.assertEqual(external.read_text(encoding='utf-8'), 'other')

    def test_reject_remote_docker(self):
        with patch.dict(os.environ, DOCKER_HOST='tcp://example.invalid:2375'), patch('run.docker') as docker:
            with self.assertRaises(RuntimeError), sandbox():
                self.fail('不应启动容器')
            docker.assert_not_called()

    def test_alias_scope_and_homophones(self):
        index = defaultdict(set)
        for row in self.rows('search_alias'):
            if (row['scope'], row['generation'], row['deleted']) == (SCOPE, 'g1', 'False'):
                index[row['norm']].add(int(row['item_id']))
        self.assertEqual(index['别馆'], {ITEM+4, ITEM+5})
        for key in ('旧站', '退役词', '外部词'):
            self.assertNotIn(key, index)
        for item, en, zh, hant, py, abbr, _ in families():
            self.assertEqual(index[zh], {item})
            self.assertEqual(index[hant], {item})
            self.assertEqual(index[en.lower().replace(' ', '')], {item})
            self.assertIn(item, index[abbr])
            expected = {item}
            if item <= ITEM+40:
                expected.add(item+512)
                other = zh.replace('晨曦', '晨熙').replace('夜幕', '夜木')
                self.assertEqual(index[other], {item+512})
            self.assertEqual(index[py], expected)

    def test_window_and_exposure_replay(self):
        arms, actions = defaultdict(set), defaultdict(Counter)
        exposures = Counter()
        for row in self.rows('user_behavior'):
            u = int(row['user_id'])
            self.assertGreater(u, USER+128)
            if u == USER+1022:
                exposures[row['exposure_id'], row['action']] += 1
            if row['scene'] == 'parallel-feed' and '2026-12-25' <= row['ts'] < '2027-01-01':
                arms[u].add(row['bucket'])
                actions[row['bucket']][row['action']] += 1
        self.assertEqual(len(arms), 800)
        self.assertTrue(all(len(assigned) == 1 for assigned in arms.values()))
        for arm, expected in zip(BUCKETS, [400, 600, 800, 1000]):
            self.assertEqual(actions[arm], {'IMPRESSION': 4000, 'CLICK': expected})
        for case in requests():
            if case['case'] in ('retry', 'existing'):
                ref = case['body']['exposureId']
                self.assertEqual(exposures[ref, 'IMPRESSION'], 1)
                self.assertEqual(exposures[ref, 'CLICK'], int(case['case'] == 'existing'))

    def test_ad_states_and_events(self):
        self.assertEqual({r['optimization_type'] for r in self.rows('ad')},
                         {'CPC', 'CPM', 'CPA', 'OCPC', 'OCPM'})
        self.assertEqual({r['status'] for r in self.rows('ad_contract')}, {'active', 'paused', 'finished'})
        self.assertEqual({r['match_type'] for r in self.rows('bidword')}, {'EXACT', 'PHRASE', 'BROAD'})
        paths = defaultdict(list)
        for row in self.rows('ad_event'):
            paths[row['request_id'], row['ad_id'], row['user_id']].append(row['event_type'])
        self.assertEqual(Counter(tuple(events) for events in paths.values()), {
            ('IMPRESSION',): 4080, ('IMPRESSION', 'INVALID_CLICK'): 240,
            ('IMPRESSION', 'CLICK'): 960, ('IMPRESSION', 'CLICK', 'CONVERSION'): 480})


if __name__ == '__main__':
    unittest.main()
