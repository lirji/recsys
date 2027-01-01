import unittest
import batch2_catalog as catalog


class CatalogTests(unittest.TestCase):
    def test_tampering(self):
        for key, spec in catalog.SCENARIOS.items():
            with self.subTest(key=key):
                self.assertEqual('FAIL', catalog.verify_case(spec, [dict(data={})])[0])

    def test_repeated_owner(self):
        rows = [dict(owner=1, ad=i, shard=1, review='approved') for i in range(48)]
        with self.assertRaises(ValueError):
            catalog.inventory(rows)

    def test_wrong_database(self):
        rows = [dict(owner=o, ad=o*100+i, shard=o%2, review=['pending','approved'][i%2])
                for o in (1,2,3,4) for i in range(12)]
        catalog.inventory(rows)
        rows[0]['shard']=0
        with self.assertRaises(ValueError):
            catalog.inventory(rows)

    def test_projection_matches_authority(self):
        row=dict(shard_id=1,ad_id=102,aggregate_version=1,event_id='sample:ad:102:1',
                 payload_sha256='e'*64,state='PUBLISHED',attempts=1,fence=1,broker_offset=0,
                 digest='e'*64,version=1,deleted=False,redis='01:01',serving=[1],authority=[1])
        data=dict(diff=[row],source='sample',quarantine=0)
        catalog.events(data,{102:1})
        for field,value in [('serving',[]),('authority',[3]),('version',2),('redis','02:02'),
                            ('state','SENDING'),('digest','a'*64),('event_id','wrong:ad:102:1')]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                catalog.events(dict(data,diff=[dict(row,**{field:value})]),{102:1})

    def test_two_physical_databases(self):
        row=dict(shard_id=0,source_id='s',system='1',mode='ACTIVE',initialization_ready=True,
                 topology_version='advertiser-mod2-child-ad-mod2-v1',topic_name='ad-catalog-v1',
                 writers='{"init-test":7,"http-a":8,"http-b":9}',cluster_id='k',topic_id='t')
        row['resources']=row['checksums']=[x*64 for x in 'abc']
        second=dict(row,shard_id=1,system='2')
        catalog.shards(dict(source='s',shards=[row,second]))
        for field,value in [('system','1'),('source_id','other'),('topic_id','other'),
                            ('mode','LEGACY'),('shard_id',0),('initialization_ready',False)]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                catalog.shards(dict(source='s',shards=[row,dict(second,**{field:value})]))

    def test_recovery_requires_separate_instances(self):
        db=dict(PGPORT='15432')
        with self.assertRaises(ValueError):
            catalog.recovery_step('seed',dict(domain='catalog',shards=[db,db]))
