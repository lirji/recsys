import unittest
from check_cvr_rollout import verify

DATA = '''recsys_ad_cvr_candidate_total{scope="search",supplier="recsys-ad-serving",collection="false",uplift="false",bundle="v",source="dfm",reason="none"} 3.0
recsys_ad_uplift_candidate_total{mode="disabled"} 3.0
'''


class GateTest(unittest.TestCase):
    def test_isolated_delta(self):
        verify(DATA.replace("3.0","1.0"), DATA, "grpc", "v", "false", "false", 2)

    def test_wrong_mode_mixed_version_reset_and_fallback(self):
        for old, current in [("", ""), (DATA, DATA.replace("3.0", "1.0")),
                             *[("", DATA.replace(a, b)) for a, b in (
                                 ("dfm", "rank"), ("search", "sandbox"), ('"v"', '"mix"'),
                                 ("disabled", "unavailable"), ("recsys-ad-serving", "recsys-rec-engine"),
                                 ("false", "true"), ("none", "missing_score"))]]:
            with self.assertRaises(ValueError):
                verify(old, current, "grpc", "v", "false", "false", 3)

    def test_disabled(self):
        data = DATA.replace('reason="none"', 'reason="disabled"').replace('"v"', '"none"').replace("dfm", "rank")
        verify("", data, "grpc", "none", "false", "false", 3)
