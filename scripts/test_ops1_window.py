"""小窗口结构反例，不使用实测日志。"""
import unittest
from unittest.mock import Mock, patch

from check_rank_rehearsal import Lab
from ops1_capture import WindowLab

from ops1_window import export, latency_warning


def fixture():
    events = []
    prefix = 'recsys_recommend_duration_seconds_'
    tags = '{cold="false",outcome="ok",rank="onnx",'
    for i in range(61):
        at = 15000*i
        for name in 'ab':
            # a 的增量全部落在第一桶，b 全部在第二桶。
            values = [i+1 if name=='a' else 0, i+1, i+1]
            rows = [prefix+'bucket'+tags+'le="'+le+'",} '+str(value)
                    for le,value in zip(('0.01','0.1','+Inf'), values)]
            rows.append(prefix+'count'+tags+'} '+str(i+1))
            events.append(dict(event='scrape', at=at/1000, startedMs=at, atMs=at,
                               instance=name, release='v1', boot=name, rows=rows))
        if i == 60:
            break
        for name in 'ab':
            trace = name+str(i)
            items = [dict(itemId=j, exposureId=trace+'-'+str(j)) for j in range(3)]
            rows = [dict(position=j+1, experiment_version='v1', user_id=i, item_id=item['itemId'],
                         exposure_id=item['exposureId'], artifact='model', served='onnx', requested='onnx', reason='ok') for j,item in enumerate(items)]
            events.append(dict(event='request', at=at/1000+1, stage='interval-'+str(i), member=name, boot=name,
                               delivery=rows, page=dict(userId=i, items=items, traceId=trace),
                               generation='generation', decision=dict(artifact='model', served='onnx',
                                requested='onnx', user=i, reason='ok')))
    return events


class Window(unittest.TestCase):
    def test_expired_serving_minute(self):
        # 第一次实测的同一请求跨过淘汰边界，短窗 18→17，进程计数 19→20。
        lab = object.__new__(WindowLab)
        series = 'recsys_rank_total{reason="ok",requested="onnx",served="onnx",} '
        lab.metrics = Mock(side_effect=[[series+value] for value in ('19','19','20','20')])
        with patch.object(Lab,'snapshot',side_effect=[dict.fromkeys('ab',(i,i)) for i in (18,17)]) as original:
            self.assertEqual(lab.snapshot('before','v1'),dict.fromkeys('ab',(19,19)))
            self.assertEqual(lab.snapshot('after','v1'),dict.fromkeys('ab',(20,20)))
            self.assertEqual(original.call_count,2)

    def test_pooled_buckets(self):
        metrics = export(fixture())['observed']
        self.assertEqual(metrics['requests'],120)
        self.assertAlmostEqual(metrics['p95'],91)
        self.assertAlmostEqual(metrics['p99'],98.2)

    def test_active_window_warning(self):
        window = export(fixture())
        self.assertFalse(latency_warning(window)['high'])
        window['boundsMs'] = [100,500]
        self.assertEqual(latency_warning(window)['sustainedSeconds'],600)
        self.assertTrue(latency_warning(window)['high'])

    def test_gap(self):
        with self.assertRaises(ValueError):
            export(fixture()[1:])

    def test_bad_tick(self):
        for diff in (dict(startedMs=15100,at=19),dict(boot='other'),dict(release='v2'),
                     dict(instance='b'),dict(atMs=30000)):
            with self.subTest(change=diff), self.assertRaises(ValueError):
                events = fixture()
                events[4].update(diff)
                export(events)

    def test_counter_corruption(self):
        for index,text in ((0,'0'),(1,'3'),(2,'1'),(3,'1')):
            with self.subTest(index=index),self.assertRaises(ValueError):
                events = fixture()
                rows = events[4]['rows']
                rows[index] = rows[index].rsplit(' ',1)[0]+' '+text
                export(events)

    def test_wrong_label(self):
        for old,new in (('false','true'),('ok','error'),('onnx','rule')):
            with self.subTest(label=new),self.assertRaises(ValueError):
                events = fixture()
                rows = events[4]['rows']
                rows[:] = [line.replace(old,new) for line in rows]
                export(events)

    def test_mixed_artifacts(self):
        events = fixture()
        events[2]['decision']['artifact']='other'
        for row in events[2]['delivery']:
            row['artifact']='other'
        with self.assertRaises(ValueError):
            export(events)

    def test_failed_delivery(self):
        for diff in (dict(position=2),dict(item_id=9),dict(user_id=9),dict(exposure_id='another'),
                     dict(artifact='old'),dict(experiment_version='old'),dict(reason='not_ready')):
            with self.subTest(row=diff),self.assertRaises(ValueError):
                events = fixture()
                events[2]['delivery'][0].update(diff)
                export(events)


if __name__ == '__main__':
    unittest.main()
