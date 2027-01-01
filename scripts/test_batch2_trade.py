import unittest
import batch2_trade as trade


class TradeTests(unittest.TestCase):
    def test_missing(self):
        for spec in trade.SCENARIOS.values():
            self.assertEqual('FAIL',trade.verify_case(spec,[])[0])

    def test_no_authorized_opening(self):
        self.assertEqual('NO_OWNER',trade.classify(None,'CPC',1,None))
        self.assertEqual('UNKNOWN',trade.classify(1,'CPC',1,None))
        self.assertEqual('DUPLICATE',trade.classify(1,'CPC',2,'CHARGED'))
        self.assertEqual('UNSUPPORTED',trade.classify(1,'GD',1,'CHARGED'))
        self.assertEqual('MAPPED',trade.classify(1,'CPA',1,'CHARGED'))

    def test_feed_origin_and_expiration(self):
        import hashlib
        import json
        import os
        from pathlib import Path
        import tempfile
        from unittest.mock import patch
        import uuid
        run=str(uuid.uuid4())
        with tempfile.TemporaryDirectory() as root, patch.dict(os.environ,BATCH2_FEED_RUN='../'+run):
            root=Path(root).resolve()
            with self.assertRaises(ValueError):
                trade.feed_input(root)
            folder=root/'isolated'/run
            folder.mkdir(parents=True)
            os.environ['BATCH2_FEED_RUN']=run
            (folder/'flow-joins.json').write_bytes(b'[]')
            record=dict(runId=run,flowSha256=hashlib.sha256(b'[]').hexdigest(),issuedMs=0,expiresMs=1,
                        contextRef=str(uuid.uuid4()),subject='guest',source='test',deliveryId='d',
                        size=2,orderedItemIds=[1,2])
            (folder/'feed.json').write_text(json.dumps(record))
            with self.assertRaises(ValueError):
                trade.feed_input(root)

    def test_damaged_shadow(self):
        ready=dict(ads=[[i,1,'CPA'] for i in range(768)],facts=[[i,1,'2027-01-01','1'] for i in range(5760)])
        with self.assertRaises(ValueError):
            trade.migration(ready,dict(output='0'*64,counts={'UNKNOWN':5760}))

    def test_feed_source_is_new_grant_not_replacement(self):
        feed=dict(source='c'*64,subject='d'*64)
        policy=dict(scope='rpc-pilot',placement='flow-v1',source='b'*64,approval='test',
                    traffic='ISOLATED',charge='CPM',issuing=True,receiving=True)
        added=dict(policy,source=feed['source'])
        trade.verify_placements(feed,'CPM',[policy],[policy,added])
        # 旧错误会把整行改成新来源。即使新来源可用也必须判失败。
        for rows in ([added],[policy,dict(added,charge='CPA')],[policy,dict(added,issuing=False)]):
            with self.assertRaises(ValueError):
                trade.verify_placements(feed,'CPM',[policy],rows)

    def test_extended_inventory_separates_trial_and_channel(self):
        from unittest.mock import patch
        ctx=dict(domain='billing',phase='extended',shards=[{}])
        fields=dict(trial='v1',treatment=False,validation=True,score=22000,result=False,
                    command='c1',state='POSTED',amount=7000000,channel=True,journal=True)
        base=dict(key='primary',fields=dict(amount=1000))
        for stage,name in [('seed','expected'),('delta','expected'),('read','restored')]:
            record=dict(fields)
            if stage=='seed':
                record.update(state='UNKNOWN',journal=False)
            payload={name:[base,dict(key='trial-finance',fields=record)]}
            with patch.object(trade,'recovery_host',return_value=payload):
                actual=trade.recovery_step(stage,ctx)[name]
                self.assertEqual(['primary','23/v1','45/c1'],[row['key'] for row in actual])
                self.assertEqual(record,actual[1]['fields']|actual[2]['fields'])
        with patch.object(trade,'recovery_host',return_value=dict(restored=[base])):
            with self.assertRaises(ValueError):
                trade.recovery_step('read',ctx)
