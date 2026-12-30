import unittest
from batch2_observation import compare


class BucketTest(unittest.TestCase):
    def setUp(self):
        self.window = dict(instances=['a', 'b'], boundsMs=[10, 100], fromMs=1000, toMs=901000, release='v1',
                           samples=[dict(instance=h, atMs=1000+i*15000, release='v1',
                                         buckets=[90*i]*3 if h=='a' else [0, 10*i, 10*i],
                                         errors=i if h=='b' else 0) for h in 'ab' for i in range(61)],
                           observed=dict(requests=6000, qps=6000/900, errorRate=.01, p95=55, p99=91))

    def test_aggregate_before_percentiles(self):
        self.assertEqual(91, compare(self.window)['p99'])
        self.window['observed']['p99'] = (9.9+99.1)/2
        with self.assertRaises(ValueError):
            compare(self.window)

    def test_empty_and_no_data(self):
        for row in self.window['samples']:
            row.update(buckets=[0, 0, 0], errors=0)
        self.window['observed'].update(requests=0, qps=0, errorRate=None, p95=None, p99=None)
        self.assertIsNone(compare(self.window)['p99'])
        self.window['samples'].pop()
        with self.assertRaises(ValueError):
            compare(self.window)

    def test_incomplete_window(self):
        for change in (dict(buckets=[1, 1, 1]), dict(errors=101), dict(release='v2'), dict(atMs=1000)):
            with self.subTest(change=change), self.assertRaises(ValueError):
                rows = list(self.window['samples'])
                rows[4] = dict(rows[4], **change)
                compare(dict(self.window, samples=rows))


if __name__ == '__main__':
    unittest.main()
