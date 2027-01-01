"""仅使用微型合成输入，不读取独立留出。"""
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
import tempfile
import unittest

import numpy as np
import torch

from train_objectives import (ORDER, SPLITS, calibration_audit, check_calibration,
                              fit, metrics, read, write)


class ObjectiveAuditTest(unittest.TestCase):
    def setUp(self):
        rows = []
        for split in SPLITS:
            for i in range(40):
                click, play = int(i % 4 != 0), int(i % 4 >= 2)
                complete = i % 2
                rows.append(dict(split=split, dense=[i/40]*5, length='MID', click=click,
                                 play=play if click else None, favorite=complete if click else None,
                                 watched=(1 if complete else .5) if play else None,
                                 completed=complete if play else None))
        self.data = dict(schema=1, source='SANDBOX', order=ORDER, rows=rows, observations='a'*64,
                         targets='b'*64, dataset='c'*64, scope='test', features='f1',
                         retained=0, retentionUsers=0, uniqueUsers=1)

    def load(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/'samples.json'
            return read(path, write(path, self.data))[1]

    def test_masks_and_missing_labels(self):
        y = self.load()['train'][1]
        self.assertEqual([40, 30, 20, 20, 30], (~torch.isnan(y)).sum(0).tolist())
        for i, change in [(0, dict(play=0)), (0, dict(click=True)), (1, dict(completed=0)),
                          (2, dict(watched=None, completed=None)), (2, dict(watched=float('inf'))),
                          (2, dict(length='UNKNOWN')), (3, dict(completed=0))]:
            row = self.data['rows'][i]
            self.data['rows'][i] = dict(row, **change)
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.load()
            self.data['rows'][i] = row

    def test_test_labels_never_reach_model(self):
        first = self.load()
        for row in self.data['rows']:
            if row['split'] == 'test' and row['favorite'] is not None:
                row['favorite'] = 1 - row['favorite']
        second = self.load()
        self.assertFalse(torch.allclose(first['test'][1], second['test'][1], equal_nan=True))
        a, b = fit(first), fit(second)
        for name, weight in a.state_dict().items():
            self.assertTrue(torch.equal(weight, b.state_dict()[name]), name)
        x = first['test'][0][:3]
        self.assertTrue(torch.equal(a(x), b(x)))
        self.assertTrue(torch.equal(a(x), fit({s: first[s] for s in ('train', 'calibrate')})(x)))

    def test_degradation_and_missing_evidence(self):
        labels = np.tile([[0., 1., .25, 0., 1.], [1., 0., 1., 1., 0.]], (15, 1))
        self.assertEqual([], calibration_audit(labels, labels, labels)['degraded'])
        scores = labels.copy()
        scores[:, 3] = 1 - scores[:, 3]
        scores[:, 2] = .5
        self.assertEqual(['watched.mse', 'completed.ece', 'completed.brier', 'completed.auc'],
                         calibration_audit(labels, scores, labels)['degraded'])
        labels[:, 3] = np.nan
        self.assertEqual(['completed'], calibration_audit(scores, scores, labels)['insufficient'])
        with self.assertRaises(ValueError):
            calibration_audit(scores, labels, labels)
        arrays = self.load()
        with redirect_stdout(StringIO()), self.assertRaisesRegex(ValueError, '证据不足'):
            check_calibration(fit(arrays), arrays['test'])

    def test_bins_and_denominators(self):
        result = metrics(np.array([.09, .1, 1., .5]), np.array([0., 1., 1., np.nan]))
        self.assertAlmostEqual(.33, result['ece'])
        self.assertEqual(.75, result['coverage'])
        self.assertIsNone(metrics(np.array([.5]), np.array([1.]))['auc'])


if __name__ == '__main__':
    unittest.main()
