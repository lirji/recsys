"""测试报告与镜像准入拒绝路径，不启动服务、不上传模型。"""
import importlib.util
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

spec = importlib.util.spec_from_file_location('verify', Path(__file__).with_name('verify-serving-bundle.py'))
verify = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify)


class ReleaseTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.start = self.root / 'start'
        self.start.touch()
        os.utime(self.start, (1, 1))
        self.reports = self.root / 'target/surefire-reports'
        self.reports.mkdir(parents=True)
        rank = patch.object(verify, 'RANK', self.root)
        rank.start()
        self.addCleanup(rank.stop)
        for name, cases in verify.REQUIRED.items():
            suite = ET.Element('testsuite', name=name, errors='0', failures='0', skipped='0', tests=str(len(cases)))
            for case in cases:
                ET.SubElement(suite, 'testcase', name=case, classname=name)
            self.last = self.reports / f'TEST-{name}.xml'
            ET.ElementTree(suite).write(self.last)

    def test_fresh_reports_only(self):
        verify.check_report(self.start)
        os.utime(self.last, (1, 1))
        with self.assertRaises(SystemExit):
            verify.check_report(self.start)
        self.last.unlink()
        with self.assertRaises(SystemExit):
            verify.check_report(self.start)

    def test_zero_skip_header_does_not_hide_skipped_case_or_wrong_suite(self):
        tree = ET.parse(self.last)
        case = tree.getroot().find('testcase')
        node = ET.SubElement(case, 'skipped')
        tree.write(self.last)
        with self.assertRaises(SystemExit):
            verify.check_report(self.start)
        case.remove(node)
        case.set('classname', 'wrong')
        tree.write(self.last)
        with self.assertRaises(SystemExit):
            verify.check_report(self.start)

    def test_rejects_image_tag_and_privileged_user_before_execution(self):
        image = 'sha256:' + '1' * 64
        meta = json.dumps([{'Id': image, 'Config': {'User': '0'}}])
        with patch.object(verify.subprocess, 'check_output', return_value=meta), patch.object(verify.subprocess, 'run') as call:
            for identity in ('latest', image):
                with self.assertRaises(SystemExit):
                    verify.probe(None, self.root, 'a' * 64, identity)
            call.assert_not_called()


if __name__ == '__main__':
    unittest.main()
