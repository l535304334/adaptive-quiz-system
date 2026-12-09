"""Run the database-free experiment smoke configuration into a new output directory."""
import argparse
import csv
import hashlib
import json
from pathlib import Path
import platform
import time

import numpy as np

from simulation import STEPS_PER_DAY, STRATEGIES, run_learner


def write_rows(writer, stream, rows):
    if writer is None:
        writer = csv.DictWriter(stream, fieldnames=list(rows[0]))
        writer.writeheader()
    writer.writerows(rows)
    return writer


def smoke(config_path, out):
    raw_config = config_path.read_bytes()
    config = json.loads(raw_config)
    if config.get('schemaVersion') != 1 or config.get('kind') != 'smoke':
        raise ValueError('Expected a version 1 smoke configuration')
    seeds = config['seeds']
    learners = config['learnersPerSeed']
    sessions = config['sessionsPerLearner']
    if not (isinstance(seeds, list) and seeds and all(type(seed) is int for seed in seeds)
            and len(set(seeds)) == len(seeds) and type(learners) is int and learners > 0
            and type(sessions) is int and 2 <= sessions <= 10):
        raise ValueError('Smoke requires distinct integer seeds, positive learner count and 2–10 sessions')
    out.mkdir(parents=True, exist_ok=False)
    (out / 'config.json').write_bytes(raw_config)
    start = time.perf_counter()
    count = 0
    output_hashes = {}
    expected = len(seeds) * learners * len(STRATEGIES) * sessions * STEPS_PER_DAY
    complete = False
    try:
        with (out / 'decisions.csv').open('x', encoding='utf-8', newline='') as decision_file, \
                (out / 'learners.csv').open('x', encoding='utf-8', newline='') as learner_file:
            decision_writer = learner_writer = None
            for seed in seeds:
                for strategy in STRATEGIES:
                    for learner in range(learners):
                        decisions, summary = run_learner(seed, learner, strategy, sessions)
                        decision_writer = write_rows(decision_writer, decision_file, decisions)
                        learner_writer = write_rows(learner_writer, learner_file, [summary])
                        count += len(decisions)
        if count != expected:
            raise ValueError(f'Smoke produced {count} decisions; expected {expected}')
        for name in ('decisions.csv', 'learners.csv'):
            with (out / name).open('rb') as stream:
                output_hashes[name] = hashlib.file_digest(stream, 'sha256').hexdigest()
        complete = True
    finally:
        metadata = {
            'kind': 'smoke', 'status': 'complete' if complete else 'failed',
            'python': platform.python_version(), 'numpy': np.__version__,
            'platform': platform.platform(), 'decisions': count, 'expectedDecisions': expected,
            'seconds': time.perf_counter() - start,
            'configSha256': hashlib.sha256(raw_config).hexdigest(),
            'outputSha256': output_hashes,
            'codeSha256': {
                name: hashlib.sha256(Path(__file__).with_name(name).read_bytes()).hexdigest()
                for name in ('run.py', 'simulation.py')
            },
        }
        (out / 'run.json').write_text(json.dumps(metadata, indent=2) + '\n', encoding='utf-8')
    print(f'Smoke: {count}/{expected} decisions, {metadata["seconds"]:.3f} seconds')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    options = parser.parse_args()
    smoke(options.config, options.out)
