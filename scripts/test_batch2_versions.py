import unittest

import batch2_versions as v


class VersionTests(unittest.TestCase):
    def test_default_affinity_and_ranked_scores(self):
        self.assertTrue(v.rule_scores_match([.65, .35]))
        self.assertTrue(v.rule_scores_match([.65 - 1e-16, .35]))
        for scores in ([.3, 0], [.35, .65], [.65 + 1e-9, .35], [.65, .35 - 1e-9],
                       [.65], [.65, .35, 0], [float('nan'), .35], [.65, float('inf')]):
            with self.subTest(scores=scores):
                self.assertFalse(v.rule_scores_match(scores))

    def test_report_launch_is_local_and_uses_only_test_database(self):
        # 轻量契约检查不启动数据库。provider=none 会使完整离线上下文缺少 EmbeddingClient。
        fixture = (v.PROJECT / 'recsys-rec-engine/src/test/java/com/recsys/recengine/experiment'
                   / 'ExperimentWindowIT.java').read_text()
        launch = fixture.split('private static Object report(', 1)[1].split('var child=pb.start()', 1)[0]
        self.assertIn('pb.environment().clear()', launch)
        self.assertIn('"EMBEDDING_PROVIDER","local"', launch)
        self.assertIn('"-Duser.home="+work', launch)
        for name in ('PG_JDBC_URL','PG_DS1_JDBC_URL'):
            self.assertIn('"'+name+'",pg.getJdbcUrl()', launch)
        self.assertNotIn('GEMINI_API_KEY', launch)

    def test_bucket_boundaries(self):
        for layer in ('rank','recall'):
            self.assertEqual({v.bucket(u,layer) for u in range(1,1001)},set(range(100)))
        self.assertNotEqual(v.tags(60),v.tags(20))

    def test_gap_restart_unknown_and_last_anchor(self):
        def points(name, times, version='v1'):
            return [dict(instance=name,boot='first',version=version,at_ms=t) for t in times]
        def calculate(records):
            return v.overlap(records,0,55,['a','b'],15)
        a = points('a',[0,10,20]) + points('a',[25,40,50],'v2')
        b = points('b',[5,15]) + points('b',[35,50],'v2')
        expected = [dict(version='v1',from_ms=5,to_ms=15),dict(version='v2',from_ms=35,to_ms=50)]
        self.assertEqual(calculate(a+b),expected)
        self.assertEqual(calculate(a),[])
        self.assertEqual(calculate(a+b+points('c',[4])),[])
        self.assertEqual(calculate(a+points('b',[2,19])),[])
        b[1]['boot']='next'
        self.assertEqual(calculate(a+b),expected[1:])
        with self.assertRaises(ValueError):
            v.overlap(a,0,55,['a','a'],15)

    def test_unknown_case_and_missing_cache_never_launch(self):
        out=[]
        with self.assertRaises(ValueError):
            v.run_case('20/unknown', None, {}, None)
        v.run_case('20/bootstrap', None, {}, lambda kind,payload:out.append((kind,payload)))
        self.assertEqual(out,[('blocked',dict(reason='MAVEN_CACHE_REQUIRED'))])

    def test_incomplete_batch(self):
        for spec in v.SCENARIOS.values():
            self.assertEqual(v.verify_case(spec, [dict(data={})])[0], 'FAIL')


if __name__ == '__main__':
    unittest.main()
