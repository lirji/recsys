import unittest
from copy import deepcopy
from pathlib import Path
from tempfile import TemporaryDirectory
import batch2_images as images


class ImageTests(unittest.TestCase):
    def test_gates_and_limit_crossings(self):
        edge={mode:[400,0] for mode in ('query','compressed','filename','multipart','type')}
        for n in (196607,196608,196609):
            for suffix in ('true','false'):
                edge[f'{n}-{suffix}']=[200,n] if n<=196608 else [400,0]
        rows=dict(edge=edge,ttl=[[4,'IllegalArgumentException'],[5,0,5000,8],[90,0,90001,8],
                                [120,0,120002,8],[121,'IllegalArgumentException']],
                  subject=[200,429],scope=[429,200],inserted=29,count=32,after=31,interleaved=[200,429],
                  deleted=dict(state='DELETED',retained=0),rate=[200,200,200,429],elapsed=260,reset=200,tamper=400)
        images.verify_limits(rows)
        for change in (dict(elapsed=1000),dict(rate=[200]*4),dict(subject=[200,200]),dict(count=33),
                       dict(edge={**edge,'196609-true':[200,196609]}),
                       dict(ttl=[rows['ttl'][0],[5,0,6000,7],*rows['ttl'][2:]])):
            with self.assertRaises(ValueError):
                images.verify_limits(dict(rows,**change))

    def test_only_same_manifest_and_different_process(self):
        with TemporaryDirectory() as path:
            manifest=images.inputs(Path(path))
        hosts=[dict(pid=i,port=1000+i,pin=images.digest(manifest),start=1,samples=4) for i in (1,2)]
        ready=dict(hosts=hosts,manifest=manifest,postgres='a'*64,redis='b'*64)
        images.verify_hosts(ready,2)
        for change in (dict(pid=1),dict(pin='0'*64),dict(port=1001),dict(samples=3)):
            altered=deepcopy(ready)
            altered['hosts'][1].update(change)
            with self.assertRaises(ValueError):
                images.verify_hosts(altered,2)

    def test_cleanup_after_failed_seed(self):
        self.assertEqual({},images.recovery_step('cleanup',{}))
        with self.assertRaises(ValueError):
            images.recovery_step('seed',dict(phase='base'))


if __name__ == '__main__':
    unittest.main()
