"""Offline C1-D fixture. Run with --commons-math-jar for the Java compatibility check."""
import argparse
import json
import math
from pathlib import Path
import subprocess

import numpy as np


ABS_TOL = 1e-10
REL_TOL = 1e-9
PIVOT_FLOOR = 1e-12


def reference(matrix, b, context):
    if not np.isfinite(matrix).all() or not np.array_equal(matrix, matrix.T):
        return None
    try:
        lower = np.linalg.cholesky(matrix)
    except np.linalg.LinAlgError:
        return None
    if (np.diag(lower) <= math.sqrt(PIVOT_FLOOR)).any():
        return None
    theta = np.linalg.solve(lower.T, np.linalg.solve(lower, b))
    solution = np.linalg.solve(lower.T, np.linalg.solve(lower, context))
    mean = float(context @ theta)
    bonus = math.sqrt(context @ solution)
    return np.concatenate((theta, solution, [mean, bonus, mean + bonus]))


def compare(actual, expected):
    assert np.isfinite(actual).all() and np.isfinite(expected).all()
    bound = ABS_TOL + REL_TOL * np.maximum(np.abs(actual), np.abs(expected))
    np.testing.assert_array_less(np.abs(actual - expected), np.nextafter(bound, np.inf))


def cases():
    identity = np.eye(7)
    zeros = np.zeros(7)
    basis = identity[0]
    cold = np.array([1, .5, .5, .5, 0, .5, .5])
    after = identity + np.outer(basis, basis)
    after_wrong = after + np.outer(basis, basis)
    b = .8 * basis
    np.testing.assert_array_equal(np.diag(after), [2, 1, 1, 1, 1, 1, 1])
    np.testing.assert_array_equal(np.diag(after_wrong), [3, 1, 1, 1, 1, 1, 1])
    np.testing.assert_array_equal(b + 0 * basis, [.8, 0, 0, 0, 0, 0, 0])
    d = q = .5
    challenge = .35 * d + .65 * (1 - abs(d - q))
    compare(np.array([challenge, 1 * (.7 + .3 * challenge), 0 * (.7 + .3 * challenge)]),
            np.array([.825, .9475, 0]))
    asymmetric = identity.copy()
    asymmetric[1, 0] = 1e-15
    nonfinite = identity.copy()
    nonfinite[0, 0] = np.nan
    yield 'unit-cold', identity, zeros, basis, 1.0
    yield 'real-cold', identity, zeros, cold, 1.5
    yield 'after-reward', after, b, basis, .4 + math.sqrt(.5)
    yield 'after-wrong', after_wrong, b, basis, .8 / 3 + math.sqrt(1 / 3)
    yield 'rank-one-correlated', identity + np.outer(cold, cold), .9475 * cold, cold, (
        .9475 * 2.25 / 3.25 + math.sqrt(2.25 / 3.25)
    )
    yield 'pivot-above-floor', np.diag([2e-12, 1, 1, 1, 1, 1, 1]), zeros, basis, math.sqrt(1 / 2e-12)
    for value in (1e-12, 5e-13, 0, -1):
        yield 'pivot-' + str(value), np.diag([value, 1, 1, 1, 1, 1, 1]), zeros, basis, None
    yield 'asymmetric', asymmetric, zeros, basis, None
    yield 'nonfinite', nonfinite, zeros, basis, None


def check(jar):
    fixtures = list(cases())
    report = []
    if jar:
        probe = Path(__file__).with_name('C1DProbe.java')
        inputs = (np.concatenate((matrix.ravel(), b, x)) for _, matrix, b, x, _ in fixtures)
        lines = [','.join('NaN' if np.isnan(value) else repr(float(value)) for value in row)
                 for row in inputs]
        observed = subprocess.run(
            ['java', '-cp', str(jar.resolve(strict=True)), str(probe.resolve())],
            input='\n'.join(lines) + '\n', text=True, check=True, stdout=subprocess.PIPE,
        ).stdout.splitlines()
        assert len(observed) == len(fixtures)
    for index, (name, matrix, b, x, expected) in enumerate(fixtures):
        result = reference(matrix, b, x)
        if expected is None:
            assert result is None, name
            if jar:
                assert observed[index] == 'rejected', name
            report.append({'case': name, 'result': 'rejected'})
            continue
        assert result is not None, name
        compare(result[-1:], np.array([expected]))
        if jar:
            assert observed[index] != 'rejected', name
            compare(np.array([float(value) for value in observed[index].split(',')]), result)
        report.append({'case': name, 'score': result[-1]})
    return report


def m1_golden():
    """One quiz with two chapters, a wrong answer, then a correct answer."""
    initial = np.eye(7)
    zero = np.zeros(7)
    x_first = np.array([1, .5, .5, .5, 0, .5, .5])
    x_first_after = np.array([1, .4, .4, .4, 1 / 11, .4, 0])
    x_second = np.array([1, .4, .4, .5, 0, .5, .5])
    after_wrong = initial + np.outer(x_first, x_first)
    score_first = float(reference(initial, zero, x_first)[-1])
    score_first_after = float(reference(after_wrong, zero, x_first_after)[-1])
    score_second = float(reference(initial, zero, x_second)[-1])
    assert score_second > score_first_after
    challenge = .35 * .50 + .65 * (1 - abs(.50 - x_second[3]))
    reward = .7 + .30 * challenge
    return {
        'first': {'chapter': 'DS01', 'code': 'GOLDEN01', 'target': 'MEDIUM', 'actual': 'MEDIUM',
                  'features': x_first.tolist(),
                  'score': score_first, 'a': after_wrong.tolist(), 'b': zero.tolist(),
                  'challenge': challenge, 'reward': 0.0},
        'second': {'chapter': 'DS02', 'code': 'GOLDEN03', 'target': 'MEDIUM', 'actual': 'MEDIUM',
                   'features': x_second.tolist(),
                   'score': score_second, 'otherScore': score_first_after,
                   'a': (initial + np.outer(x_second, x_second)).tolist(), 'b': (reward * x_second).tolist(),
                   'challenge': challenge, 'reward': reward},
    }


def g4_golden():
    """Accepted C1-D inputs with independent means, exploration terms and scores."""
    fixtures = []
    for name, matrix, b, context, expected in cases():
        if expected is None:
            continue
        mean, bonus, score = reference(matrix, b, context)[-3:]
        compare(np.array([score]), np.array([expected]))
        fixtures.append({
            'case': name, 'a': matrix.tolist(), 'b': b.tolist(), 'x': context.tolist(),
            'mean': float(mean), 'bonus': float(bonus), 'score': float(score),
        })
    return {'source': 'C1-D accepted fixtures', 'fixtures': fixtures}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--commons-math-jar', type=Path)
    parser.add_argument('--m1-out', type=Path, help='write an independent Python M1 reference fixture')
    parser.add_argument('--g4-out', type=Path, help='write the independent G4 scoring reference fixture')
    options = parser.parse_args()
    if options.m1_out:
        options.m1_out.write_text(json.dumps(m1_golden(), indent=2) + '\n', encoding='utf-8')
    if options.g4_out:
        options.g4_out.write_text(json.dumps(g4_golden(), indent=2) + '\n', encoding='utf-8')
    print(json.dumps({
        'scope': 'C1-D candidate fixture',
        'numpy': np.__version__,
        'javaProbe': options.commons_math_jar is not None,
        'absoluteTolerance': ABS_TOL,
        'relativeTolerance': REL_TOL,
        'candidatePivotFloor': PIVOT_FLOOR,
        'cases': check(options.commons_math_jar),
    }, indent=2))
