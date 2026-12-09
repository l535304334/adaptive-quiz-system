import csv
import hashlib
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from analyze import paired_gain, summarize
from run import smoke


class PairedAnalysisTest(unittest.TestCase):
    def setUp(self):
        self.seeds = [101, 202, 303]
        scores = (
            (101, .25, 0., .50, .25),
            (202, 0., .25, .25, 0.),
            (303, .50, 0., .75, .50),
        )
        names = ('LinUCB', 'Random', 'Weakest-first', 'SM-2-inspired')
        self.rows = [
            {'seed': seed, 'strategy': strategy, 'gain': gain}
            for seed, *gains in scores for strategy, gain in zip(names, gains, strict=True)
        ]

    def test_pairs_by_seed_and_retains_negative_differences(self):
        differences, estimates = paired_gain(list(reversed(self.rows)), self.seeds, 9010, 200)
        self.assertEqual(9, len(differences))
        random = [row['gain_difference'] for row in differences if row['baseline'] == 'Random']
        self.assertEqual([.25, -.25, .50], random)
        estimates = {row['baseline']: row for row in estimates}
        self.assertAlmostEqual(1 / 6, estimates['Random']['mean_difference'])
        weakest = estimates['Weakest-first']
        for field in ('mean_difference', 'ci_low', 'ci_high'):
            self.assertEqual(-.25, weakest[field])
        self.assertEqual(0., weakest['sample_sd'])
        self.assertEqual(3, weakest['seed_count'])

    def test_rejects_missing_duplicate_and_nonfinite_pairs(self):
        for rows in (
            self.rows[1:],
            self.rows + [self.rows[0]],
            [{**self.rows[0], 'gain': float('nan')}, *self.rows[1:]],
        ):
            with self.assertRaises(ValueError):
                paired_gain(rows, self.seeds, 9010, 200)

    def test_nonconstant_interval_changes_with_resampled_seed_indices(self):
        draws = [.1] * 3 + [.5] * 3 + [.9] * 3
        with patch('analyze.unit', side_effect=draws) as sampler:
            _, estimates = paired_gain(self.rows, self.seeds, 9010, 3)
        random = next(row for row in estimates if row['baseline'] == 'Random')
        self.assertEqual(9, sampler.call_count)
        self.assertAlmostEqual(-.225, random['ci_low'])
        self.assertAlmostEqual(.4875, random['ci_high'])

    def test_two_seed_smoke_creates_one_paired_result_per_baseline(self):
        with TemporaryDirectory() as folder:
            root = Path(folder)
            config = root / 'config.json'
            config.write_text(json.dumps({
                'schemaVersion': 1, 'kind': 'smoke', 'seeds': [101, 202],
                'learnersPerSeed': 2, 'sessionsPerLearner': 2,
            }), encoding='utf-8')
            smoke(config, root / 'run')
            summarize(root / 'run', root / 'analysis', bootstrap_seed=9010, resamples=200)
            with (root / 'analysis' / 'paired-summary.csv').open(encoding='utf-8', newline='') as stream:
                estimates = list(csv.DictReader(stream))
            self.assertEqual({'Random', 'Weakest-first', 'SM-2-inspired'}, {row['baseline'] for row in estimates})
            self.assertEqual({'2'}, {row['seed_count'] for row in estimates})
            self.assertEqual({'smoke'}, {row['scope'] for row in estimates})
            analysis = root / 'analysis'
            manifest = json.loads((analysis / 'analysis.json').read_bytes())
            self.assertEqual('complete', manifest['status'])
            self.assertEqual({'seed': 9010, 'resamples': 200}, manifest['bootstrap'])
            for name in ('seed-summary.csv', 'paired-differences.csv', 'paired-summary.csv'):
                self.assertEqual(hashlib.sha256((analysis / name).read_bytes()).hexdigest(),
                                 manifest['outputSha256'][name])


if __name__ == '__main__':
    unittest.main()
