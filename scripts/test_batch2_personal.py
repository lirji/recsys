import unittest
import batch2_personal as p


class Personal(unittest.TestCase):
    def test_hidden_flag_requires_real_viewport_evidence(self):
        ui=dict(view=dict(measurable=True,policyVersion='natural-text-v1',minRatioBps=5000,
                          minDurationMs=1000,issuedAt=100,expiresAt=300100),
                evidence=dict(durationMs=1000),hidden=True,premature=0,hiddenStart=0,hiddenEnd=0,shown=5000)
        for change in (dict(hiddenStart=1),dict(hiddenEnd=1),dict(shown=4999),dict(shown=10001)):
            with self.assertRaisesRegex(ValueError,'无前台资格'):
                p.verify_flow(dict(ui=dict(ui,**change)))

    def test_fails_before_launch_on_missing_or_foreign_database(self):
        from unittest.mock import patch
        lab=object.__new__(p.Personal)
        lab.pg=dict(PGHOST='127.0.0.1',PGPORT='60200',PGDATABASE='postgres')
        lab.ports={'db':60200}
        env=dict(PG_HOST='127.0.0.1',PG_PORT='60200',PG_DB='postgres',PG_USER='engine',PG_PASSWORD='isolated',
                 DERIVED_PG_DB='postgres',AD_PG_DB='postgres',USER_PG_DB='postgres',CONTENT_PG_DB='postgres',
                 BEHAVIOR_PG_DB='events',PG_JDBC_URL='jdbc:postgresql://127.0.0.1:60200/rx15_ds0',
                 PG_DS1_JDBC_URL='jdbc:postgresql://127.0.0.1:60200/rx15_ds1')
        with patch.object(p.live.Lab,'launch') as child:
            for name in ('a','user','content','behavior'):
                for changes in ({'PG_JDBC_URL':''},{'PG_DS1_JDBC_URL':'jdbc:postgresql://127.0.0.1:5432/recsys'},
                                {'PG_PORT':'5432'},{'PG_HOST':'localhost'},{'PG_DB':'recsys'},
                                {'SPRING_DATASOURCE_URL':'jdbc:postgresql://127.0.0.1:5432/recsys'},
                                {'PG_JDBC_URL':env['PG_DS1_JDBC_URL']},{'BEHAVIOR_PG_DB':'postgres'}):
                    with self.assertRaises(ValueError):
                        lab.launch(name,['java'],dict(env,**changes))
            child.assert_not_called()
        p.check_databases(env,60200)
        for port in (5432,0,65536):
            with self.assertRaises(ValueError):
                p.private_databases(port)

    def test_shard_install_and_pid_recheck_offline(self):
        from unittest.mock import Mock,patch
        import tempfile
        from pathlib import Path
        with tempfile.TemporaryDirectory() as root, patch.object(p.live.Lab,'launch') as child, \
                patch.object(p.live.Lab,'sql') as admin,patch.object(p.subprocess,'run') as command:
            lab=object.__new__(p.Personal)
            lab.work=Path(root)
            lab.ports={'db':60200}
            lab.pg=dict(PGHOST='127.0.0.1',PGPORT='60200',PGDATABASE='postgres')
            lab.common_db=dict(PG_PASSWORD='private')
            folder=lab.work/'pg'
            folder.mkdir()
            lab.nodes={'db':Mock(pid=4321)}
            lab.nodes['db'].poll.return_value=None
            pid=folder/'postmaster.pid'
            pid.write_text(f'4321\n{folder}\n100\n60200\n')
            command.side_effect=lambda *a,**kw:Mock(stdout=kw['env']['PGDATABASE']+'|60200')
            lab.private_shards()
            self.assertEqual([c.args[0] for c in admin.call_args_list],['CREATE DATABASE rx15_ds0','CREATE DATABASE rx15_ds1'])
            for call in command.call_args_list:
                self.assertNotIn('\\connect',call.kwargs['input'])
                self.assertEqual(call.kwargs['env']['PGPORT'],'60200')
            lab.launch('a',['java'],lab.common_db)
            self.assertEqual(1,child.call_count)
            pid.write_text(f'4231\n{folder}\n100\n60200\n')
            with self.assertRaises(ValueError):
                lab.launch('a',['java'],lab.common_db)
            self.assertEqual(1,child.call_count)

    def test_personal_preferences_rpc_has_engine_service_identity(self):
        from unittest.mock import patch
        lab=object.__new__(p.Personal)
        lab.ports=dict(ugrpc=50001,cgrpc=50002)
        lab.group='isolated'
        lab.out='private'
        with patch.object(p.live.Lab,'app') as app:
            lab.app('a',{})
            self.assertEqual(app.call_args.args[1].get('RECSYS_SECURITY_SERVICENAME'),'recsys-rec-engine')
            lab.app('edge',{},True)
            self.assertNotIn('RECSYS_SECURITY_SERVICENAME',app.call_args.args[1])

    def test_broker_limits_match_seen(self):
        from unittest.mock import Mock, patch
        with patch.object(p.identity, 'run') as run, patch.object(p.identity, 'wait'):
            p.broker(Mock(),'personal-rx123')
        calls=[call.args for call in run.call_args_list if '--create' in call.args]
        self.assertEqual({args[args.index('--topic')+1] for args in calls},{p.TOPIC,p.VISIBLE})
        for args in calls:
            self.assertTrue({'cleanup.policy=delete','max.message.bytes=1048576'} <=
                            {args[i+1] for i,key in enumerate(args) if key=='--config'})

    def test_coordinator_requires_exact_absent_group(self):
        from unittest.mock import patch
        with patch.object(p.identity, 'run') as run:
            for message in ('TimeoutException', "Error: Consumer group 'other' does not exist.",'Stable'):
                run.return_value=message
                self.assertFalse(p.coordinator_ready('container','personal-rx123'))
            run.return_value="Error: Consumer group 'personal-rx123' does not exist."
            self.assertTrue(p.coordinator_ready('container','personal-rx123'))
            self.assertIn('--state',run.call_args.args)

    def test_binding_before_launch(self):
        out=[]
        p.run_case('15/visible-click', None, {}, lambda *args: out.append(args))
        self.assertEqual(out,[('blocked',{'reason':'IDENTITY_INPUTS_MISSING'})])

    def test_sid_missing(self):
        out=[]
        p.run_case('35/device', None, {'images': ['a'], 'trustedSid':False},lambda *args: out.append(args))
        self.assertEqual(out,[('blocked',{'reason':'TRUSTED_SID_REQUIRED'})])

    def test_decay_and_boundaries(self):
        weights = [dict(item='a', category='x', click=True, dwell=0, play=0, at=100)]
        self.assertAlmostEqual(p.rescore(0.8,'x',weights,100),0.84)
        self.assertAlmostEqual(p.rescore(0.8,'x',weights,120100),0.82)
        self.assertAlmostEqual(p.rescore(0.8,'y',weights,100),0.8)
        self.assertEqual(p.rescore(0,'x',weights,100),0)
        with self.assertRaises(ValueError):
            p.rescore(0.8,'x',weights*2,100)

    def test_no_artifact_or_forged_source(self):
        for variant in ({'traffic':'SANDBOX','artifact':'a'},{'traffic':'ISOLATED','artifact':None}):
            with self.assertRaises(ValueError):
                p.lineage([variant], 'run')


    def test_source_export_denies_auth_data(self):
        with self.assertRaises(ValueError):
            p.assert_recovery_rows({'token':'credential'})
        with self.assertRaises(ValueError):
            p.assert_recovery_rows({'data':[{'Authorization':'Bearer ignored'}]})


    def test_no_recovery_cross_role_or_fabricated_versions(self):
        self.assertEqual({}, p.recovery_step('cleanup',{}))
        with self.assertRaises(ValueError):
            p.recovery_step('seed',dict(domain='natural',shards=[],pg={}))
        with self.assertRaises(ValueError):
            p.merge_extension('seed',dict(expected=[],refs={}),dict(expected=[dict(key='35/b')],offsets=[],refs={}))

    def test_extension_evidence_stays_separate(self):
        base=dict(expected=[dict(key='15/x')],commits=[dict(atMs=5)],watermarks={'revocation':'a','deletion':'b'})
        image=dict(expected=[dict(key='41/x')],commits=[dict(atMs=4)],watermarks={'revocation':'c','deletion':'d'})
        result=p.merge_extension('delta',base,image)
        self.assertEqual([4,5],[c['atMs'] for c in result['commits']])
        self.assertEqual(['15/x','41/x'],[r['key'] for r in result['expected']])
        self.assertEqual(64,len(result['watermarks']['revocation']))


if __name__=='__main__':
    unittest.main()
