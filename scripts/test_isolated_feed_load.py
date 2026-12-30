import unittest
from check_isolated_feed_load import summarize


class WindowTest(unittest.TestCase):
    def setUp(self):
        self.rows = [dict(seq=i, status='success', planUs=i*500000, sentUs=i*500000+3,
                          endUs=i*500000+i+4, items=3, distinct=3, newExposures=3) for i in range(600)]

    def test_fixed_window_and_nearest_rank(self):
        result = summarize(self.rows)
        self.assertTrue(result['full'])
        self.assertEqual(2, result['successRps'])
        self.assertEqual({'50': 300, '95': 570, '99': 594}, result['successUs'])

    def test_failure_keeps_denominator(self):
        self.rows[0].update(status='notSent', sentUs=-1)
        self.rows[1].update(status='timeout', endUs=10_500_003)
        self.rows[2]['status'] = 'refused'
        result = summarize(self.rows)
        self.assertFalse(result['full'])
        self.assertEqual(599, result['sent'])
        self.assertEqual(597, result['terminal']['success'])
        self.assertEqual(600, sum(result['terminal'].values()))

    def test_response_classification(self):
        for row in self.rows:
            row.update(httpCode=200)
        self.rows[0].update(status='empty', items=0, distinct=0, newExposures=0)
        self.rows[1].update(status='refused', httpCode=503, items=0, distinct=0, newExposures=0)
        result = summarize(self.rows)
        self.assertEqual({200: 599, 503: 1}, result['http'])
        self.assertEqual(1, result['terminal']['empty'])
        self.rows[2].update(httpCode=500)
        with self.assertRaises(ValueError):
            summarize(self.rows)

    def test_correlate_empty_page(self):
        for row in self.rows:
            row.update(httpCode=200, path={'HOT.results': 12, 'merged': 12, 'filtered': 12, 'preRanked': 12})
        self.rows[244].update(status='empty', items=0, distinct=0, newExposures=0,
                              path={'HOT.failed': -1, 'COLD.timeout': -1, 'merged': 0})
        stages = summarize(self.rows)['stages']
        self.assertEqual({'recall': 1}, stages['failures'])
        self.assertEqual(1, stages['channels']['COLD.timeout'])
        self.rows[245]['path'] = {}
        with self.assertRaises(ValueError):
            summarize(self.rows)

    def test_no_duplicate_or_false_success(self):
        for mutation in (dict(seq=3), dict(newExposures=2), dict(distinct=1), dict(items=2),
                         dict(sentUs=-1), dict(planUs=77), dict(status='unknown')):
            with self.assertRaises(ValueError):
                summarize([dict(self.rows[0], **mutation)] + self.rows[1:])
        with self.assertRaises(ValueError):
            summarize(self.rows[1:])


if __name__ == '__main__':
    unittest.main()
