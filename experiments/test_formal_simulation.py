"""Executable contracts for the approved C1-G simulation."""
from dataclasses import replace
import unittest
from unittest.mock import patch

import numpy as np

from simulation import History, LinUCB, SpacedReview, run_learner, unit


class FormalSimulationTest(unittest.TestCase):
    def test_sha256_first_53_bits_use_nul_ascii_and_canonical_indices(self):
        keys = (
            ((2026112301, 'initial', 0, 0), 8302896242214808),
            ((2026112301, 'feedback', 0, 5, 'V_DS01_MEDIUM_01'), 992589632605480),
            ((2026112301, 'policy', 0, 0), 8598088219450898),
            ((2026112399, 'bootstrap', 0, 0), 7751007644644333),
        )
        for args, bits in keys:
            with self.subTest(key=args):
                self.assertEqual(bits / (1 << 53), unit(*args))

    def test_spaced_wrong_at_day_six_resets_due_interval_and_streak(self):
        review = SpacedReview()
        for day in (0, 1, 4):
            review.update(3, day, True)
        self.assertEqual((10, 6, 3), (review.due[3], review.intervals[3], review.streaks[3]))
        review.update(3, 6, False)
        self.assertEqual((7, 1, 0), (review.due[3], review.intervals[3], review.streaks[3]))
        review.update(3, 7, True)
        self.assertEqual((8, 1, 1), (review.due[3], review.intervals[3], review.streaks[3]))

    def test_curves_measure_after_completed_sessions_and_match_endpoints(self):
        curve = []
        rows, summary = run_learner(2026112301, 0, 'LinUCB', 10, curve=curve)
        self.assertEqual(100, len(rows))
        self.assertEqual(list(range(0, 101, 10)), [point['step'] for point in curve])
        self.assertEqual(summary['pretest'], curve[0]['expected_accuracy'])
        self.assertEqual(summary['posttest'], curve[-1]['expected_accuracy'])

    def test_reward_zero_beta_and_ridge_initialization(self):
        rows, _ = run_learner(2026112301, 0, 'LinUCB', 2, beta=0)
        self.assertEqual({0., 1.}, {row['reward'] for row in rows})
        model = LinUCB(alpha=0, ridge=.1)
        np.testing.assert_array_equal(model.a[0], .1 * np.eye(7))
        left, right = list(History().candidates(0, set()))[:2]
        right = replace(right, issued_in_chapter=1)
        self.assertEqual(left, model.choose([left, right]))
        model.update(right, 1)
        self.assertEqual(right, model.choose([left, right]))

    def test_mixed_schedule_uses_latest_status_and_exposure_order_and_trains_every_answer(self):
        for learner in (0, 1):
            with self.subTest(learner=learner):
                rows, _ = run_learner(2026112301, learner, 'LinUCB', 10, mixed=True)
                self.assertEqual(100, len(rows))
                self.assertEqual(100, sum(row['model_version_after'] - row['model_version_before'] for row in rows))
                latest, last_issue, count, smart = {}, {}, {}, [0] * 8
                for row in rows:
                    step, chapter, code = row['step'], row['chapter'], row['question']
                    position = step % 10
                    if position == 0:
                        used = set()
                    self.assertNotIn(code, used)
                    self.assertEqual(smart[chapter], row['smart_issue_count_before'])
                    if position == 2:
                        self.assertEqual(('SPECIAL', (learner + row['day']) % 8, 'MEDIUM'),
                                         (row['mode'], chapter, row['actual']))
                    elif position == 7:
                        eligible = [q for q in latest if not latest[q] and q not in used]
                        if eligible:
                            best = min(eligible, key=lambda q: (count[q], last_issue[q], q))
                            self.assertEqual(('WRONG', best, None), (row['mode'], code, row['target']))
                        else:
                            self.assertEqual(('SMART', True), (row['mode'], row['missed_opportunity']))
                    else:
                        self.assertEqual('SMART', row['mode'])
                    used.add(code)
                    latest[code], last_issue[code] = row['correct'], step
                    count[code] = count.get(code, 0) + 1
                    smart[chapter] += row['mode'] == 'SMART'
                    self.assertEqual(smart[chapter], row['smart_issue_count_after'])

    def test_no_candidate_reports_exact_position_and_keeps_completed_rows(self):
        original = History.candidates

        def interrupted(history, day, used):
            if len(history.all) != 10:
                yield from original(history, day, used)

        curve = []
        with patch.object(History, 'candidates', interrupted):
            with self.assertRaisesRegex(ValueError, '2026112301.*LinUCB.*learner 1.*step 10') as raised:
                run_learner(2026112301, 1, 'LinUCB', 2, curve=curve)
        self.assertEqual(10, len(raised.exception.decisions))
        self.assertEqual([0, 10], [point['step'] for point in curve])
