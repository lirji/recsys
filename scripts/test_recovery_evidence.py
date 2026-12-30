"""纯合成、非准入的 V23/V24 快照与破坏性输入测试。"""
import json
import unittest
from copy import deepcopy
from recovery_evidence import verify, unique


def fixture():
    account = dict(account="isolated-a", currency="CNY", day="2026-01-01")
    rows = [dict(account="isolated-a", currency="CNY", issuedMs=1767283199000,
                 family=family, micros=100, qualification="q"+str(i), before=state,
                 after="CAPTURED", receipt="r"+str(i))
            for i, (family, state) in enumerate(zip(["CPM","CPC","CPA"],["HELD","WAITING","CAPTURED"]))]
    ledger = [{**row, **account, "event":"e"+str(i), "origin":"authority"} for i,row in enumerate(rows)]
    ids = ["e0","e1","e2"]
    run = dict(faults=["before_send","after_ack","before_offset","shard_pause","redis_loss",
                       "flink_restart","stale_lease","lost_response","old_client","midnight","rollback"],
               writers=[["old"],[],["new"],[],["old"]], obligations=rows, ledger=ledger,
               outboxPublished=ids.copy(), inbox=ids.copy(), projection=ids.copy(),
               accounts=[dict(**account,openingCharged=100,openingHeld=200,limit=300,charged=300,held=0)])
    refs = {k:"fixture-"+k for k in ("oldImage","newImage","oldClient","newClient","eventVersion","configVersion",
                                     "keyVersion","backup","flinkCheckpoint","migration","revocation","deletion")}
    partition = dict(cluster="isolated",topic="test",group="test",partition="0")
    domains = ["billing","natural","catalog","seen","features"]
    return dict(isolated=True,externalSending=False,realCharging=False,
                runs={"in-process":run,"grpc":deepcopy(run)},refs=refs,restoredRefs=refs.copy(),
                offsets=[dict(**partition,next=10)],
                resumed=[dict(**partition,start=10,earliest=5,end=12,appliedNext=12)],
                faultMs=1767283200000,readyMs=1767283200005,checkedMs=1767283200010,drainedMs=1767283200012,
                approvedTargets=dict(approvalRef="synthetic",rtoMs=10,
                                     sources={k:dict(rpoMs=0,lostRows=0) for k in domains}),
                sources={k:dict(expectedDigest="abc",restoredDigest="abc",committedMs=1767283199999,
                                continuousMs=1767283199999,committedRows=3,continuousRows=3) for k in domains})


class RecoveryTest(unittest.TestCase):
    def test_gates(self):
        for break_it in [
            lambda d: d.update(realCharging=True),
            lambda d: d["runs"].pop("grpc"),
            lambda d: d["runs"]["grpc"]["writers"][1].extend(["old","new"]),
            lambda d: d["runs"]["grpc"]["ledger"].append(d["runs"]["grpc"]["ledger"][0]),
            lambda d: d["runs"]["grpc"]["ledger"][0].update(day="2026-01-02"),
            lambda d: d["runs"]["grpc"]["ledger"][1].update(origin="legacy"),
            lambda d: d["runs"]["grpc"]["accounts"][0].update(limit=299),
            lambda d: d["runs"]["grpc"]["obligations"][0].update(after="HELD"),
            lambda d: d["runs"]["grpc"]["inbox"].pop(),
            lambda d: d["restoredRefs"].update(deletion="stale"),
            lambda d: d["resumed"][0].update(earliest=11),
            lambda d: d["resumed"][0].update(start=12),
            lambda d: d["sources"]["catalog"].update(restoredDigest="stale"),
            lambda d: d["approvedTargets"].update(approvalRef="")
        ]:
            with self.subTest(case=break_it.__code__.co_firstlineno):
                doc=fixture()
                break_it(doc)
                with self.assertRaises(ValueError):
                    verify(doc)
        with self.assertRaises(ValueError):
            json.loads('{"x":1,"x":0}',object_pairs_hook=unique)

    def test_measurement_is_not_an_approval(self):
        doc = fixture()
        with self.assertRaises(ValueError):
            verify(doc, measure_only=True)
        del doc["approvedTargets"]
        with self.assertRaises(KeyError):
            verify(doc)
        result = verify(doc, measure_only=True)
        self.assertIsNone(result["withinTargets"])
        self.assertFalse(result["switchAuthorized"])
        self.assertEqual(result["rtoMs"], 10)
        self.assertEqual(result["sources"]["catalog"], {"rpoMs": 0, "lostRows": 0})
        doc["restoredRefs"]["revocation"] = "stale"
        with self.assertRaises(ValueError):
            verify(doc, measure_only=True)

    def test_times_and_missing_rows(self):
        doc=fixture()
        result=verify(doc)
        self.assertTrue(result["withinTargets"])
        self.assertFalse(result["switchAuthorized"])
        self.assertEqual((10,12),(result["rtoMs"],result["drainMs"]))
        doc["sources"]["features"].update(continuousMs=1767283199998,continuousRows=2)
        result=verify(doc)
        self.assertFalse(result["withinTargets"])
        self.assertEqual(dict(rpoMs=1,lostRows=1),result["sources"]["features"])


if __name__ == "__main__":
    unittest.main()
