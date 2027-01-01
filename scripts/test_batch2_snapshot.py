"""只测试拒绝路径和数据格式；不把合成样本认作真实恢复轮。"""

from copy import deepcopy
from pathlib import Path
from unittest import TestCase, main
from unittest.mock import Mock, patch

import batch2_recovery as recovery
import batch2_snapshot as snapshot


class SnapshotTest(TestCase):
    def setUp(self):
        self.seed = {
            'expected': [{'key': 'subject', 'fields': {'version': 1}}],
            'offsets': [{'cluster': 'private', 'topic': 'one', 'group': 'local', 'partition': '0', 'next': 3}],
            'refs': {k: snapshot.checksum(k) for k in snapshot.VERSIONS},
        }
        self.delta = {
            'expected': [{'key': 'subject', 'fields': {'version': 2}}],
            'commits': [{'commitId': '1', 'atMs': 10}],
            'watermarks': {k: snapshot.checksum(k) for k in ('revocation', 'deletion')},
        }

    def test_billing_seed_last_and_replay_first(self):
        self.assertEqual(snapshot.SEED_ORDER[-1], 'billing')
        self.assertEqual(snapshot.REPLAY_ORDER[0], 'billing')
        for order in (snapshot.SEED_ORDER, snapshot.REPLAY_ORDER):
            self.assertCountEqual(order, snapshot.MODULES.keys())

    def test_billing_expiry_blocks_callback(self):
        for seed, at in [({}, 300010), ({'expiresAtMs': 110}, 110), ({'expiresAtMs': 110}, 111)]:
            callback = Mock()
            record = {'billingSeedMs': 10, 'inventory': {'billing': {'seed': seed}}}
            with patch.object(snapshot, 'now', return_value=at), self.assertRaises(snapshot.BillingQualificationExpired):
                snapshot.replay_billing(record, callback, {})
            callback.assert_not_called()

    def test_billing_expiry_during_replay(self):
        record = {'billingSeedMs': 10, 'inventory': {'billing': {'seed': {}}}}
        callback = Mock(return_value='ok')
        with patch.object(snapshot, 'now', side_effect=[300008, 300009]):
            self.assertEqual(snapshot.replay_billing(record, callback, {}), 'ok')
        with patch.object(snapshot, 'now', side_effect=[300009, 300010]), self.assertRaises(snapshot.BillingQualificationExpired):
            snapshot.replay_billing(record, callback, {})
        with self.assertRaises(ValueError):
            snapshot.check_billing_window(10, {'expiresAtMs': 300021}, 20)

    def test_each_domain(self):
        for domain in snapshot.MODULES:
            snapshot.validate_inputs(self.seed, self.delta, domain, False)
        for field, domain in [('flinkCheckpoint', 'features'), ('oldClient', 'natural'), ('migration', 'catalog')]:
            item = deepcopy(self.seed)
            del item['refs'][field]
            with self.assertRaises(ValueError):
                snapshot.validate_inputs(item, self.delta, domain, False)

    def test_post_backup_delta(self):
        for bad in [
            {'commits': []},
            {'watermarks': {}},
            {'expected': []},
            {'commits': self.delta['commits'] * 2},
            {'expected': self.delta['expected'] * 2},
        ]:
            with self.assertRaises(ValueError):
                snapshot.validate_inputs(self.seed, dict(self.delta, **bad), 'billing', False)

    def test_extensions_are_mandatory(self):
        for domain, prefixes in snapshot.EXTRA.items():
            with self.assertRaises(ValueError):
                snapshot.validate_inputs(self.seed, self.delta, domain, True)
            rows = [{'key': prefix + 'one', 'fields': {'delta': 1}} for prefix in prefixes]
            snapshot.validate_inputs(self.seed, dict(self.delta, expected=rows), f'{domain}', True)

    def test_fault_requires_observed_effect(self):
        phases = ('trigger', 'observed', 'disabled', 'recovered')
        event = dict(name='shard_pause', **{k: {'atMs': i + 1, 'rows': i} for i, k in enumerate(phases)})
        snapshot.validate_faults('catalog', [event])
        for bad in [{'observed': {}}, {'recovered': {'atMs': 1, 'code': 200}}, {'name': 'midnight'}]:
            with self.assertRaises(ValueError):
                snapshot.validate_faults('catalog', [dict(event, **bad)])

    @patch.object(recovery, 'hooks', return_value={})
    def test_missing_source_blocks_without_private_cluster(self, _):
        events = []
        with patch.object(snapshot, 'Cluster') as cluster:
            recovery.run_case('13/inventory', Path('/'), {}, lambda k, d: events.append(k))
            cluster.assert_not_called()
        self.assertEqual(['blocked'], events)


if __name__ == '__main__':
    main()
