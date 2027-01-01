import copy
import json
import unittest
import batch2_windows as win


class Windows(unittest.TestCase):
    def test_joint_mapper_classpath(self):
        import tempfile
        from pathlib import Path
        from unittest.mock import patch
        engine, behavior = 'recsys-rec-engine', 'recsys-behavior'
        with tempfile.TemporaryDirectory() as tmp, patch.object(win, 'execute') as run, \
                patch.object(win, 'PROJECT', Path(tmp)):
            base = Path(tmp)
            jar = base/engine/'target/test-support/recsys-rec-engine-1.0-test-support.jar'
            other = base/'other'/jar.name
            for name in (engine, behavior):
                target = base/name/'target'
                target.mkdir(parents=True)
                deps = [str(other)] + ([str(jar)] if name == behavior else [])
                (target/'probe.txt').write_text(win.os.pathsep.join(deps))
            for modules in ([behavior], [engine, behavior], [behavior, engine]):
                _, java = win.compile_host(base, dict(m2=tmp), modules, 'Batch2FeedbackHost', 'probe')
                paths = java[-1].split(win.os.pathsep)
                self.assertEqual(paths.count(str(jar)), int(engine not in modules))
                self.assertEqual(paths.count(str(base/engine/'target/classes')), int(engine in modules))
                self.assertEqual(paths.count(str(other)), 1)
                javac = run.call_args.args[0]
                self.assertEqual(javac[javac.index('-cp')+1], java[-1])

    def setUp(self):
        self.events = []
        for n, (ts, item, action) in enumerate([(1, 2, 'CLICK'), (2, 3, 'CLICK'), (4, 2, 'IMPRESSION'),
                                                (5, 2, 'CLICK'), (6, 5, 'LIKE')]):
            self.events.append(dict(partition=n % 2, offset=n // 2, key='1', payload=json.dumps(dict(
                eventId='s:user_behavior:'+str(n+1), behaviorId=str(n+1), sourceId='s', origin='BEHAVIOR_POST',
                behavior=dict(itemId=str(item), userId='1', action=action, ts=ts, value=1)))))
        self.events.append(dict(self.events[0], partition=1, offset=2))

    def test_right_open_and_missing_category(self):
        rows, offsets = win.unique(self.events, 's')
        self.assertEqual(offsets, [3, 3])
        self.assertEqual(win.window(rows, {'2': 'x', '3': 'x'}, 5, 4),
                         dict(end=5, hot={'2': 1., '3': 1.}, users={'1': {'x': 2}}))
        self.assertEqual(win.window(rows, {}, 7, 4), dict(end=7, hot={'2': 1., '5': 2.}, users={}))
        self.assertEqual(win.window(rows, {}, 11, 4), dict(end=11, hot={}, users={}))

    def test_identity_and_holes(self):
        for change in ({'payload': self.events[0]['payload']+' '}, {'offset': 4}, {'key': '2'}, {'partition': -1}):
            changed = copy.deepcopy(self.events)
            changed[-1].update(change)
            with self.assertRaises(ValueError):
                win.unique(changed, 's')
        with self.assertRaises(ValueError):
            win.unique(self.events, 'other')

    def test_watermark(self):
        self.assertEqual(len(win.unique(self.events, 's', watermark=4)[0]), 2)

    def test_lost_member_and_expiry(self):
        snapshot = dict(end=1000, hot={'1': 1.}, users={'1': {'A': 1}})
        read = dict(snapshot, members=['1'], expires={'1': 121000, 'hot': 121000, 'users': 121000},
                    control=dict(identity='abc', end='1000', digest=win.digest(snapshot), expires='121000'))
        win.compare(read, snapshot, 'abc')
        for field, value in [('members', []), ('expires', dict(read['expires'], hot=121001)),
                             ('users', {'2': {'A': 1}}), ('control', dict(read['control'], digest='0'))]:
            with self.assertRaises(ValueError):
                win.compare(dict(read, **{field: value}), snapshot, 'abc')


    def test_one_reader_keeps_previous_projection(self):
        rows = [dict(pid=1+i%2, namespace='next' if i==2 else '', hot=1 if i==2 else 9, tag=12 if i==2 else 11)
                for i in range(6)]
        report=dict(windows=rows,switch=dict(topic='behavior-accepted-v1.test-abc',namespace='next'))
        self.assertEqual(win.analyse('switch',{},report),rows)
        for index in (1,3,4):
            changed=copy.deepcopy(report)
            changed['windows'][index]['hot']=1
            with self.assertRaises(ValueError):
                win.analyse('switch',{},changed)


if __name__ == '__main__':
    unittest.main()


class JointRecovery(unittest.TestCase):
    def test_empty_cleanup(self):
        self.assertEqual({},win.recovery_step('cleanup',{}))

    def test_one_partition_behind(self):
        row=dict(partition='0',earliest=0,start=2,end=4,appliedNext=4)
        with self.assertRaises(ValueError):
            win.stream_result('read',dict(domain='features'),dict(offsets=[row,dict(row,partition='1',appliedNext=3)]),{})

    def test_joint_pg_port_and_source_before_compile(self):
        import tempfile
        from pathlib import Path
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as tmp,patch.object(win,'JointHost') as host:
            base=Path(tmp)
            datadir=base/'old-0/tmp/db'
            datadir.mkdir(parents=True)
            (datadir/'postmaster.pid').write_text(f'3241\n{datadir}\n100\n58001\n')
            pg=dict(PGUSER='writer_features',PGPASSWORD='test',PGDATABASE='features',PGHOST='127.0.0.1',PGPORT='58001')
            ctx=dict(domain='features',site='old',root=base/'features',state={})
            for port in ('5432','0','58002','65536','058001'):
                bad=dict(pg,PGPORT=port)
                ctx['state']={}
                with self.assertRaises(ValueError):
                    win.recovery_step('seed',dict(ctx,pg=bad,shards=[bad]))
            host.assert_not_called()
            win.check_joint_pg(dict(ctx,pg=pg,shards=[pg]),'features')
