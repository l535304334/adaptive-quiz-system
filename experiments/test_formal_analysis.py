"""Independent statistics and evidence checks for C1-G."""
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

import numpy as np

from formal_analyze import read_seed, resample_stats
from formal_run import Setting, write_seed


class FormalAnalysisTest(unittest.TestCase):
    def test_common_seed_indices_preserve_negative_pairs_and_use_linear_quantiles(self):
        indices = np.array([[0, 0, 0], [1, 1, 1], [2, 2, 2]])
        gains = np.array([[.25, 0], [0, .25], [.5, 0]])
        difference = gains[:, 0] - gains[:, 1]
        summary = resample_stats(difference, indices)
        self.assertAlmostEqual(1 / 6, summary['mean'])
        self.assertAlmostEqual(.3818813079129867, summary['sample_sd'])
        self.assertAlmostEqual(-.225, summary['ci_low'])
        self.assertAlmostEqual(.4875, summary['ci_high'])
        self.assertAlmostEqual(summary['ci_high'], resample_stats(-difference, indices)['ci_low'] * -1)

    def test_read_seed_checks_source_decisions_and_curve_coverage(self):
        setting = Setting('mixed-linucb', 'mixed', 'LinUCB', 1, .30, 1)
        seed = 2026112301
        with TemporaryDirectory() as folder:
            unit_dir = Path(folder) / 'seed'
            write_seed(unit_dir, setting, seed, 2, 2)
            attempt = unit_dir / 'attempt-01'
            data = read_seed(attempt, setting, seed, 2, [0, 10, 20])
            self.assertEqual(2, data['learners'])
            self.assertEqual(40, sum(row['issued'] for row in data['modes'].values()))
            self.assertEqual(40, sum(row['valid_updates'] for row in data['modes'].values()))
            self.assertEqual(4, data['modes']['SPECIAL']['scheduled'])
            self.assertEqual(4, data['modes']['WRONG']['scheduled'])
            self.assertEqual(data['metrics']['pretest'], data['curve'][0])
            self.assertEqual(data['metrics']['posttest'], data['curve'][20])

            curve_file = attempt / 'curves.csv'
            lines = curve_file.read_text(encoding='utf-8').splitlines()
            curve_file.write_text('\n'.join(lines[:-1] + [lines[-2]]) + '\n', encoding='utf-8')
            with self.assertRaisesRegex(ValueError, 'duplicate|missing'):
                read_seed(attempt, setting, seed, 2, [0, 10, 20])
