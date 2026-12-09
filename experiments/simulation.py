"""Database-free course experiment. Policies receive candidates and observable history only."""
from collections import Counter
from dataclasses import dataclass
import hashlib
import math

import numpy as np


CHAPTERS = 8
LEVELS = ('EASY', 'MEDIUM', 'HARD')
DIFFICULTY = (-.7, 0.0, .7)
STRATEGIES = ('LinUCB', 'Random', 'Weakest-first', 'SM-2-inspired')
STEPS_PER_DAY = 10
SPECIAL_POSITION = 3
WRONG_POSITION = 8


@dataclass(frozen=True)
class Question:
    chapter: int
    level: int
    code: str


BANK = tuple(
    Question(chapter, level, f'V_DS{chapter + 1:02d}_{label}_{index + 1:02d}')
    for chapter in range(CHAPTERS)
    for level, label in enumerate(LEVELS)
    for index in range(6)
)
BY_CHAPTER = tuple(tuple(q for q in BANK if q.chapter == chapter) for chapter in range(CHAPTERS))


def unit(seed, stream, *key):
    fields = (str(seed), stream, *(str(part) for part in key))
    digest = hashlib.sha256('\0'.join(fields).encode('ascii')).digest()
    return (int.from_bytes(digest[:8], 'big') >> 11) / (1 << 53)


def probability(theta, level):
    return 1 / (1 + math.exp(-2 * (theta - DIFFICULTY[level])))


class Environment:
    def __init__(self, initial):
        self._theta = list(initial)

    def answer(self, question, sample):
        chapter = question.chapter
        p = probability(self._theta[chapter], question.level)
        self._theta[chapter] = min(2.0, self._theta[chapter] + .12 * p * (1 - p))
        return sample < p

    def balanced_expectation(self):
        return sum(probability(theta, level) for theta in self._theta
                   for level in range(len(LEVELS))) / (CHAPTERS * len(LEVELS))

    def mean_ability(self):
        return sum(self._theta) / CHAPTERS


def smoothed(outcomes):
    return (sum(outcomes) + 2) / (len(outcomes) + 4)


def target_level(attempts, rate):
    if attempts < 5:
        return 1
    if rate < .40:
        return 0
    return 2 if rate >= .70 else 1


@dataclass(frozen=True)
class Candidate:
    question: Question
    target: int | None
    context: tuple[float, ...]
    issued_in_chapter: int


class History:
    def __init__(self):
        self.all = []
        self.by_chapter = [[] for _ in range(CHAPTERS)]
        self.last_answer = {}
        self.chapter_issues = Counter()
        self.smart_issues = Counter()
        self.question_issues = Counter()
        self.last_issue = {}
        self.latest_feedback = {}

    def features(self, chapter, day):
        attempts = self.by_chapter[chapter]
        elapsed = day - self.last_answer[chapter] if attempts else None
        return (1., smoothed(self.all), smoothed(self.all[-20:]), smoothed(attempts),
                len(attempts) / (len(attempts) + 10), smoothed(attempts[-5:]),
                .5 if elapsed is None else elapsed / (elapsed + 3))

    def exposure_order(self, question):
        return self.question_issues[question.code], self.last_issue.get(question.code, -1), question.code

    def candidates(self, day, used):
        for chapter, questions in enumerate(BY_CHAPTER):
            available = [q for q in questions if q.code not in used]
            if not available:
                continue
            features = self.features(chapter, day)
            target = target_level(len(self.by_chapter[chapter]), features[3])
            selected = min(available, key=lambda q: (
                abs(q.level - target), q.level, *self.exposure_order(q),
            ))
            yield Candidate(selected, target, features, self.smart_issues[chapter])

    def scheduled_candidate(self, mode, learner, day, used):
        if mode == 'SPECIAL':
            target = 1
            questions = (q for q in BY_CHAPTER[(learner + day) % CHAPTERS] if q.level == target)
        else:
            target = None
            questions = (q for q in BANK if self.latest_feedback.get(q.code) is False)
        question = min((q for q in questions if q.code not in used), key=self.exposure_order, default=None)
        if question is None:
            return None
        return Candidate(question, target, self.features(question.chapter, day), self.smart_issues[question.chapter])

    def record(self, question, day, correct, mode):
        self.last_issue[question.code] = len(self.all)
        self.latest_feedback[question.code] = correct
        self.all.append(correct)
        self.by_chapter[question.chapter].append(correct)
        self.last_answer[question.chapter] = day
        self.chapter_issues[question.chapter] += 1
        self.question_issues[question.code] += 1
        self.smart_issues[question.chapter] += mode == 'SMART'


class LinUCB:
    def __init__(self, alpha=1., ridge=1.):
        self.alpha = alpha
        self.a = np.repeat((ridge * np.eye(7))[None, ...], CHAPTERS, axis=0)
        self.b = np.zeros((CHAPTERS, 7))
        self.versions = [0] * CHAPTERS

    def choose(self, candidates):
        scores = []
        for candidate in candidates:
            chapter = candidate.question.chapter
            x = np.array(candidate.context)
            lower = np.linalg.cholesky(self.a[chapter])
            inputs = np.column_stack((self.b[chapter], x))
            estimates = np.linalg.solve(lower.T, np.linalg.solve(lower, inputs))
            mean, exploration = x @ estimates
            if not math.isfinite(exploration) or exploration < -1e-12:
                raise ValueError('Invalid exploration quadratic form')
            score = mean + self.alpha * math.sqrt(max(0, exploration))
            if not math.isfinite(score):
                raise ValueError('Non-finite LinUCB score')
            scores.append((score, candidate))
        highest = max(score for score, _ in scores)
        tied = (candidate for score, candidate in scores
                if abs(score - highest) <= 1e-9 * max(1, abs(score), abs(highest)))
        return min(tied, key=lambda candidate: (candidate.issued_in_chapter, candidate.question.chapter))

    def update(self, candidate, reward):
        x = np.array(candidate.context)
        chapter = candidate.question.chapter
        self.a[chapter] += np.outer(x, x)
        self.b[chapter] += reward * x
        self.versions[chapter] += 1
        return self.versions[chapter]


class SpacedReview:
    def __init__(self):
        self.due = [0] * CHAPTERS
        self.intervals = [0] * CHAPTERS
        self.streaks = [0] * CHAPTERS

    def choose(self, candidates):
        return min(candidates, key=lambda candidate: (self.due[candidate.question.chapter], candidate.question.chapter))

    def update(self, chapter, day, correct):
        if correct:
            self.streaks[chapter] += 1
            streak = self.streaks[chapter]
            interval = 1 if streak == 1 else 3 if streak == 2 else min(30, math.ceil(self.intervals[chapter] * 1.8))
        else:
            self.streaks[chapter] = 0
            interval = 1
        self.intervals[chapter] = interval
        self.due[chapter] = day + interval


class NoCandidate(ValueError):
    def __init__(self, seed, strategy, learner, step, scheduled_mode, decisions):
        self.event = dict(seed=seed, strategy=strategy, learner=learner, step=step, scheduled_mode=scheduled_mode)
        self.decisions = decisions
        super().__init__(f'No candidate for seed {seed}, {strategy}, learner {learner}, step {step}')


def select_smart(candidates, strategy, model, spaced, seed, learner, step):
    if model:
        return model.choose(candidates)
    if spaced:
        return spaced.choose(candidates)
    if strategy == 'Weakest-first':
        return min(candidates, key=lambda candidate: (candidate.context[3], candidate.question.chapter))
    draw = unit(seed, 'policy', learner, step)
    return candidates[int(draw * len(candidates))]


def run_learner(seed, learner, strategy, sessions, *, alpha=1., beta=.30, ridge=1., mixed=False, curve=None):
    if strategy not in STRATEGIES or sessions < 1 or (mixed and strategy != 'LinUCB'):
        raise ValueError('Unknown strategy or empty budget')
    environment = Environment([2 * unit(seed, 'initial', learner, chapter) - 1 for chapter in range(CHAPTERS)])
    pretest = environment.balanced_expectation()
    if curve is not None:
        curve.append(dict(seed=seed, learner=learner, strategy=strategy, step=0, expected_accuracy=pretest))
    initial_ability = environment.mean_ability()
    history = History()
    model = LinUCB(alpha, ridge) if strategy == 'LinUCB' else None
    spaced = SpacedReview() if strategy == 'SM-2-inspired' else None
    used = set()
    decisions = []
    for step in range(sessions * STEPS_PER_DAY):
        day, position = divmod(step, STEPS_PER_DAY)
        if position == 0:
            used.clear()
        scheduled = {SPECIAL_POSITION: 'SPECIAL', WRONG_POSITION: 'WRONG'}.get(position + 1, 'SMART') if mixed else 'SMART'
        chosen = history.scheduled_candidate(scheduled, learner, day, used) if scheduled != 'SMART' else None
        mode = scheduled if chosen is not None else 'SMART'
        if chosen is None:
            candidates = list(history.candidates(day, used))
            if not candidates:
                raise NoCandidate(seed, strategy, learner, step, scheduled, decisions)
            chosen = select_smart(candidates, strategy, model, spaced, seed, learner, step)
        question = chosen.question
        sample = unit(seed, 'feedback', learner, step, question.code)
        correct = environment.answer(question, sample)
        d = (.25, .50, .75)[question.level]
        challenge = .35 * d + .65 * (1 - abs(d - chosen.context[3]))
        reward = (1 - beta + beta * challenge) if correct else 0.0
        version = model.update(chosen, reward) if model else None
        if spaced:
            spaced.update(question.chapter, day, correct)
        history.record(question, day, correct, mode)
        used.add(question.code)
        decisions.append({
            'seed': seed, 'learner': learner, 'strategy': strategy, 'step': step, 'day': day,
            'chapter': question.chapter, 'target': LEVELS[chosen.target] if chosen.target is not None else None,
            'actual': LEVELS[question.level],
            'question': question.code, 'correct': correct, 'reward': reward,
            'model_version_before': (version - 1) if version is not None else None,
            'model_version_after': version,
            'scheduled_mode': scheduled, 'mode': mode, 'missed_opportunity': mode != scheduled,
            'smart_issue_count_before': chosen.issued_in_chapter,
            'smart_issue_count_after': history.smart_issues[question.chapter],
        })
        if curve is not None and position + 1 == STEPS_PER_DAY:
            curve.append(dict(seed=seed, learner=learner, strategy=strategy, step=step + 1,
                              expected_accuracy=environment.balanced_expectation()))
    posttest = curve[-1]['expected_accuracy'] if curve is not None else environment.balanced_expectation()
    total = len(decisions)
    proportions = [count / total for count in history.chapter_issues.values()]
    return decisions, {
        'seed': seed, 'learner': learner, 'strategy': strategy, 'pretest': pretest, 'posttest': posttest,
        'gain': posttest - pretest, 'ability_gain': environment.mean_ability() - initial_ability,
        'practice_accuracy': sum(history.all) / total,
        'mean_reward': sum(row['reward'] for row in decisions) / total,
        'coverage': len(proportions) / CHAPTERS,
        'chapter_entropy': -sum(value * math.log(value) for value in proportions),
        'fallback_rate': (sum(row['target'] != row['actual'] for row in decisions if row['target'] is not None)
                          / sum(row['target'] is not None for row in decisions)),
        **{level.lower() + '_rate': sum(row['actual'] == level for row in decisions) / total for level in LEVELS},
    }
