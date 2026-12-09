from contextlib import contextmanager
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from run import smoke
from simulation import BANK, STRATEGIES, Environment, Question, run_learner, unit


class SimulationTest(unittest.TestCase):
    def test_virtual_bank_has_six_questions_per_chapter_and_difficulty(self):
        self.assertEqual(144, len(BANK))
        self.assertEqual(144, len({question.code for question in BANK}))
        self.assertEqual({(chapter, level): 6 for chapter in range(8) for level in range(3)}, {
            (chapter, level): sum(q.chapter == chapter and q.level == level for q in BANK)
            for chapter in range(8) for level in range(3)
        })

    def test_right_and_wrong_answers_apply_the_same_probability_driven_gain(self):
        question = Question(3, 1, 'fixture')
        right = Environment([0.0] * 8)
        wrong = Environment([0.0] * 8)
        self.assertTrue(right.answer(question, 0.1))
        self.assertFalse(wrong.answer(question, 0.9))
        self.assertAlmostEqual(right.mean_ability(), .03 / 8)
        self.assertEqual(right.balanced_expectation(), wrong.balanced_expectation())
        self.assertGreater(wrong.balanced_expectation(), .5)

    def test_feedback_noise_is_independent_of_strategy_draws(self):
        original = unit(2026112301, 'feedback', 0, 5, 'V_DS01_MEDIUM_01')
        self.assertNotEqual(original, unit(2026112301, 'policy', 0, 5, 'V_DS01_MEDIUM_01'))
        self.assertNotEqual(original, unit(2026112301, 'feedback', 0, 5, 'V_DS01_MEDIUM_02'))
        self.assertEqual(original, unit(2026112301, 'feedback', 0, 5, 'V_DS01_MEDIUM_01'))

    def test_all_four_strategies_run_with_shared_initial_test_and_no_session_duplicates(self):
        summaries = []
        for strategy in STRATEGIES:
            decisions, summary = run_learner(2026112301, 0, strategy, 2)
            self.assertEqual((decisions, summary), run_learner(2026112301, 0, strategy, 2))
            self.assertEqual(20, len(decisions))
            for day in (0, 1):
                self.assertEqual(10, len({row['question'] for row in decisions if row['day'] == day}))
            self.assertTrue(all(row['reward'] == 0 for row in decisions if not row['correct']))
            self.assertGreater(summary['gain'], 0)
            summaries.append(summary)
        self.assertEqual(1, len({summary['pretest'] for summary in summaries}))
        self.assertEqual(4, len(summaries))

    def test_cold_start_scope_and_wrong_feedback(self):
        rows, _ = run_learner(2026112301, 0, 'LinUCB', 1)
        self.assertEqual((0, 'MEDIUM', 'V_DS01_MEDIUM_01'),
                         (rows[0]['chapter'], rows[0]['actual'], rows[0]['question']))
        self.assertEqual(1, rows[0]['model_version_after'])
        for row in rows:
            self.assertEqual(row['model_version_before'] + 1, row['model_version_after'])

    def test_failed_csv_close_leaves_failed_manifest(self):
        original_open = Path.open

        @contextmanager
        def fail_on_decision_close(path, *args, **kwargs):
            with original_open(path, *args, **kwargs) as stream:
                yield stream
            if path.name == 'decisions.csv':
                raise OSError('simulated late flush failure')

        with TemporaryDirectory() as folder:
            out = Path(folder) / 'run'
            config = Path(__file__).parent / 'config/smoke.json'
            with patch.object(Path, 'open', fail_on_decision_close):
                with self.assertRaisesRegex(OSError, 'late flush failure'):
                    smoke(config, out)
            metadata = json.loads((out / 'run.json').read_text(encoding='utf-8'))
            self.assertEqual('failed', metadata['status'])


if __name__ == '__main__':
    unittest.main()
