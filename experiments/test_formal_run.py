import csv
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import formal_run
from simulation import History


class FormalRunnerTest(unittest.TestCase):
    def test_frozen_config_expands_to_exact_approved_budget_without_duplicate_main(self):
        raw, config = formal_run.load_config(formal_run.FROZEN_CONFIG)
        settings = list(formal_run.settings_from(config))
        self.assertEqual(list(range(2026112301, 2026112331)), config['seeds'])
        self.assertEqual(4, sum(setting.scope == 'main' for setting in settings))
        self.assertEqual(8, sum(setting.scope == 'sensitivity' for setting in settings))
        self.assertEqual(1, sum(setting.scope == 'mixed' for setting in settings))
        self.assertEqual(2_340_000, len(settings) * len(config['seeds']) * config['learnersPerSeed'] * 100)
        self.assertEqual(13, len({setting.name for setting in settings}))
        main = next(setting for setting in settings if setting.strategy == 'LinUCB')
        for setting in settings:
            if setting.scope == 'sensitivity':
                self.assertEqual(1, sum(getattr(main, parameter) != getattr(setting, parameter)
                                        for parameter in ('alpha', 'beta', 'ridge')))
        with TemporaryDirectory() as folder:
            changed = Path(folder) / 'changed.json'
            changed.write_bytes(raw.replace(b'10000', b'10001'))
            with self.assertRaisesRegex(ValueError, 'approved'):
                formal_run.load_config(changed)

    def test_seed_attempt_keeps_partial_outputs_on_no_candidate_and_retries_without_overwrite(self):
        def none_at_ten(history, day, used):
            if len(history.all) != 10:
                yield from original(history, day, used)

        original = History.candidates
        setting = formal_run.Setting('main-linucb', 'main', 'LinUCB', 1, .30, 1)
        with TemporaryDirectory() as folder:
            unit_dir = Path(folder) / 'seed'
            with patch.object(History, 'candidates', none_at_ten):
                failed = formal_run.write_seed(unit_dir, setting, 2026112301, 1, 2)
            self.assertEqual(('failed', 10, 0), (failed['status'], failed['decisions'], failed['learners']))
            self.assertEqual({
                'seed': 2026112301, 'strategy': 'LinUCB', 'learner': 0, 'step': 10, 'scheduled_mode': 'SMART',
            }, failed['noCandidate'])
            first = unit_dir / 'attempt-01'
            with (first / 'decisions.csv').open(encoding='utf-8', newline='') as stream:
                self.assertEqual(list(range(10)), [int(row['step']) for row in csv.DictReader(stream)])
            completed = formal_run.write_seed(unit_dir, setting, 2026112301, 1, 2)
            self.assertEqual(('complete', 20, 1), (completed['status'], completed['decisions'], completed['learners']))
            self.assertEqual('attempt-02', completed['attempt'])
            self.assertEqual('failed', json.loads((first / 'seed.json').read_bytes())['status'])
