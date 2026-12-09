"""Summarize smoke metrics per seed/strategy after checking learner coverage."""
import argparse
import csv
import hashlib
import json
from pathlib import Path
import statistics

import numpy as np

from simulation import STRATEGIES, unit


def bootstrap_indices(count, bootstrap_seed, resamples):
    return np.fromiter(
        (int(unit(bootstrap_seed, 'bootstrap', replicate, draw) * count)
         for replicate in range(resamples) for draw in range(count)),
        dtype=np.intp, count=resamples * count,
    ).reshape(resamples, count)


def paired_gain(rows, seeds, bootstrap_seed, resamples):
    """Compare LinUCB gain with each baseline by resampling complete seed pairs."""
    if len(seeds) < 2 or len(set(seeds)) != len(seeds):
        raise ValueError('Paired analysis requires at least two distinct seeds')
    if type(bootstrap_seed) is not int or type(resamples) is not int or resamples < 2:
        raise ValueError('Provide an integer bootstrap seed and at least two resamples')
    values = {(row['seed'], row['strategy']): float(row['gain']) for row in rows}
    required = {(seed, strategy) for seed in seeds for strategy in STRATEGIES}
    if values.keys() != required or len(values) != len(rows):
        raise ValueError('Missing or duplicate seed/strategy pairs')
    baselines = [strategy for strategy in STRATEGIES if strategy != 'LinUCB']
    differences = np.array([
        [values[seed, 'LinUCB'] - values[seed, baseline] for baseline in baselines]
        for seed in seeds
    ])
    if not np.isfinite(differences).all():
        raise ValueError('Seed/strategy gains must be finite')
    count = len(seeds)
    indices = bootstrap_indices(count, bootstrap_seed, resamples)
    sample_means = differences[indices].mean(axis=1)
    low, high = np.quantile(sample_means, [.025, .975], axis=0, method='linear')
    raw_rows = [
        {'seed': seed, 'baseline': baseline, 'gain_difference': float(differences[i, j])}
        for i, seed in enumerate(seeds) for j, baseline in enumerate(baselines)
    ]
    summaries = [
        {'scope': 'smoke', 'baseline': baseline, 'seed_count': count,
         'mean_difference': float(differences[:, j].mean()), 'sample_sd': float(differences[:, j].std(ddof=1)),
         'ci_low': float(low[j]), 'ci_high': float(high[j]), 'interval': '95% percentile (linear)',
         'bootstrap_seed': bootstrap_seed, 'bootstrap_resamples': resamples}
        for j, baseline in enumerate(baselines)
    ]
    return raw_rows, summaries


def write_csv(path, rows):
    with path.open('x', encoding='utf-8', newline='') as stream:
        writer = csv.DictWriter(stream, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)


def sha256_file(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def summarize(input_dir, out, *, bootstrap_seed=None, resamples=None):
    if (bootstrap_seed is None) != (resamples is None):
        raise ValueError('Provide both bootstrap options to request paired smoke analysis')
    raw_config = (input_dir / 'config.json').read_bytes()
    config = json.loads(raw_config)
    raw_metadata = (input_dir / 'run.json').read_bytes()
    metadata = json.loads(raw_metadata)
    if metadata['kind'] != 'smoke' or metadata['status'] != 'complete':
        raise ValueError('Expected complete smoke output')
    if hashlib.sha256(raw_config).hexdigest() != metadata['configSha256']:
        raise ValueError('Configuration differs from run metadata')
    for name in ('decisions.csv', 'learners.csv'):
        if sha256_file(input_dir / name) != metadata['outputSha256'][name]:
            raise ValueError(f'{name} differs from run metadata')
    with (input_dir / 'learners.csv').open(encoding='utf-8', newline='') as stream:
        records = list(csv.DictReader(stream))
    keys = {(str(seed), str(learner), strategy) for seed in config['seeds']
            for learner in range(config['learnersPerSeed']) for strategy in STRATEGIES}
    observed = {(row['seed'], row['learner'], row['strategy']) for row in records}
    if keys != observed or len(observed) != len(records):
        raise ValueError('Learner coverage has duplicate or missing records')
    dimensions = ('seed', 'learner', 'strategy')
    metrics = [name for name in records[0] if name not in dimensions]
    results = []
    for seed in config['seeds']:
        for strategy in STRATEGIES:
            group = [row for row in records if row['seed'] == str(seed) and row['strategy'] == strategy]
            results.append({
                'seed': seed, 'strategy': strategy, 'learners': len(group),
                **{name: statistics.fmean(float(row[name]) for row in group) for name in metrics},
            })
    paired = paired_gain(results, config['seeds'], bootstrap_seed, resamples) if bootstrap_seed is not None else None
    out.mkdir(parents=True, exist_ok=False)
    outputs = {'seed-summary.csv': results}
    if paired:
        differences, estimates = paired
        outputs['paired-differences.csv'] = differences
        outputs['paired-summary.csv'] = estimates
    for name, rows in outputs.items():
        write_csv(out / name, rows)
    manifest = {
        'scope': 'smoke',
        'status': 'complete',
        'inputRunSha256': hashlib.sha256(raw_metadata).hexdigest(),
        'inputConfigSha256': metadata['configSha256'],
        'inputOutputSha256': metadata['outputSha256'],
        'analysisCodeSha256': sha256_file(Path(__file__)),
        'bootstrap': {'seed': bootstrap_seed, 'resamples': resamples} if paired else None,
        'outputSha256': {name: sha256_file(out / name) for name in outputs},
    }
    with (out / 'analysis.json').open('x', encoding='utf-8') as stream:
        stream.write(json.dumps(manifest, indent=2) + '\n')
    if paired:
        print(f'Paired smoke: {len(differences)} seed-level differences, {len(estimates)} baselines')
    print(f'Smoke summary: {len(results)} seed/strategy groups')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--bootstrap-seed', type=int)
    parser.add_argument('--bootstrap-resamples', type=int)
    options = parser.parse_args()
    summarize(options.input, options.out, bootstrap_seed=options.bootstrap_seed, resamples=options.bootstrap_resamples)
