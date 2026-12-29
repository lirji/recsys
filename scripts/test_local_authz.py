"""锁定独占验收输入，避免版本漂移后误跑或跳过断言。"""
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

import check_local_authz as authz


class LocalAuthzTest(unittest.TestCase):
    @patch.object(authz.subprocess, 'check_output', return_value='/work/recsys/.git\n')
    def test_worktree_uses_main_checkout_sibling(self, _):
        self.assertEqual(authz.source_path(), Path('/work/auth-platform'))

    @patch.object(authz, 'run')
    @patch.object(authz.subprocess, 'check_output', return_value='sha256:other')
    def test_image_drift_stops_before_build(self, _, run):
        with patch.object(sys, 'argv', ['check_local_authz.py', '--source', '.']):
            with self.assertRaisesRegex(SystemExit, 'SpiceDB'):
                authz.main()
        run.assert_not_called()

    @patch.object(authz, 'run')
    @patch.object(authz.subprocess, 'check_output', return_value=authz.IMAGE)
    def test_absent_artifact_has_no_fallback(self, _, run):
        with patch.object(sys, 'argv', ['check_local_authz.py', '--source', '.']):
            with self.assertRaisesRegex(SystemExit, '锁定源码'):
                authz.main()
        self.assertEqual(run.call_count, 3)
        self.assertEqual(run.call_args_list[0].args[-1], authz.COMMIT)
        self.assertIn('-o', run.call_args.args)


if __name__ == '__main__':
    unittest.main()
