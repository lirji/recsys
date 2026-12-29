"""A7 只使用构造样本，不训练、发布或打开实际评分。"""
import unittest
import numpy as np
import pandas as pd
from train_uplift import uplift_metrics, validate_split


class UpliftAuditTest(unittest.TestCase):
    def test_user_split_and_arm_support(self):
        sample = pd.DataFrame(dict(user_id=[1, 2, 3, 4], split=["train", "train", "valid", "valid"],
                                   outcome=[1]*4, treatment=[0, 1, 0, 1], propensity=[.5]*4))
        validate_split(sample)
        for field, bad in [("user_id", 1), ("outcome", 0), ("treatment", 2),
                           ("propensity", np.nan), ("propensity", 1), ("split", "test")]:
            invalid = sample.copy()
            invalid.loc[3, field] = bad
            with self.assertRaises(ValueError):
                validate_split(invalid)

    def test_known_ipw_and_ties(self):
        y = np.array([1., 1., 1., 1.])
        t = np.array([1., 1., 0., 0.])
        e = np.array([.5]*4)
        result = uplift_metrics(np.array([4., 3., 2., 1.]), y, t, e)
        self.assertEqual(2., result["auuc"])
        self.assertEqual(2., result["qini"])
        self.assertEqual(2., result["top_decile_ipw_value"])
        self.assertEqual(-2., result["segment_4_ipw_value"])
        ties = uplift_metrics(np.ones(4), y, t, e)
        self.assertEqual(0., ties["qini"])
        self.assertEqual(ties, uplift_metrics(np.ones(4), y, t[::-1], e))


if __name__ == "__main__":
    unittest.main()
