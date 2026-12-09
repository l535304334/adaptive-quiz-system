"""Run the approved C1-G configuration with immutable per-setting, per-seed attempts."""
import argparse
from concurrent.futures import ProcessPoolExecutor
from dataclasses import asdict, dataclass, replace
from datetime import datetime, timezone
import hashlib
from importlib.metadata import version
import json
from pathlib import Path
import platform
import shutil
import time
import traceback

from run import write_rows
from simulation import BANK, CHAPTERS, LEVELS, NoCandidate, SPECIAL_POSITION, STEPS_PER_DAY, STRATEGIES, WRONG_POSITION, run_learner


HERE = Path(__file__).resolve().parent
FROZEN_CONFIG = HERE / 'config/main.frozen.json'
FROZEN_SHA256 = '807c1ff95df37b4ccdde1c04629d4eedf04006bfac38dedca9749d10ccafb057'
SEED_OUTPUTS = ('decisions.csv', 'learners.csv', 'curves.csv')
SOURCE_FILES = ('formal_run.py', 'run.py', 'simulation.py', 'requirements-windows.txt')


@dataclass(frozen=True)
class Setting:
    name: str
    scope: str
    strategy: str
    alpha: float
    beta: float
    ridge: float
    parameter: str | None = None
    value: float | None = None


def file_sha256(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def load_config(config_path):
    raw = config_path.read_bytes()
    if hashlib.sha256(raw).hexdigest() != FROZEN_SHA256:
        raise ValueError('Configuration does not match the approved C1-G freeze')
    config = json.loads(raw)
    bank = config['bank']
    mixed = config['mixedFeedback']
    if (bank['totalQuestions'], bank['chapters'], bank['difficulties'],
            config['decisionsPerSession'], tuple(config['strategies']),
            mixed['oneBasedSpecialPosition'], mixed['oneBasedWrongPosition']) != (
                len(BANK), CHAPTERS, len(LEVELS), STEPS_PER_DAY, STRATEGIES, SPECIAL_POSITION, WRONG_POSITION):
        raise ValueError('The simulator constants differ from the approved C1-G configuration')
    return raw, config


def settings_from(config):
    primary = config['mainParameters']
    for strategy in config['strategies']:
        label = strategy.lower().replace('-inspired', '')
        yield Setting(f'main-{label}', 'main', strategy, primary['alpha'], primary['beta'], primary['lambda'])
    linucb = Setting('main-linucb', 'main', 'LinUCB', primary['alpha'], primary['beta'], primary['lambda'])
    for parameter, values in config['sensitivity'].items():
        attribute = 'ridge' if parameter == 'lambda' else parameter
        for value in values:
            if value != primary[parameter]:
                yield replace(linucb, name=f'sensitivity-{parameter}-{value:g}', scope='sensitivity',
                              parameter=parameter, value=value, **{attribute: value})
    yield replace(linucb, name='mixed-linucb', scope='mixed')


def check_environment(config):
    lock = HERE / 'requirements-windows.txt'
    frozen = config['environment']
    packages = dict(line.split('==') for line in lock.read_text(encoding='utf-8').splitlines() if line)
    installed = {package: version(package) for package in packages}
    actual = dict(
        platform=platform.system(), architecture=platform.machine(), python=platform.python_version(),
        implementation=platform.python_implementation(), packages=installed,
    )
    if (file_sha256(lock) != frozen['environmentLockSha256'] or
            (actual['platform'], actual['architecture'], actual['implementation'], actual['python'])
            != ('Windows', 'AMD64', 'CPython', frozen['python']) or installed != packages):
        raise ValueError('Runtime does not match the approved Windows x64 environment lock')
    return actual


def timestamp():
    return datetime.now(timezone.utc).isoformat()


def write_json(path, data):
    with path.open('x', encoding='utf-8') as stream:
        stream.write(json.dumps(data, indent=2) + '\n')


def new_attempt(unit_dir):
    unit_dir.mkdir(parents=True, exist_ok=True)
    attempt = unit_dir / f'attempt-{len(list(unit_dir.glob("attempt-*"))) + 1:02d}'
    attempt.mkdir(exist_ok=False)
    return attempt


def write_seed(unit_dir, setting, seed, learners, sessions):
    attempt = new_attempt(unit_dir)
    started = timestamp()
    clock = time.perf_counter()
    expected = learners * sessions * STEPS_PER_DAY
    count = completed = 0
    error = event = None
    try:
        with (attempt / 'decisions.csv').open('x', encoding='utf-8', newline='') as decision_file, \
                (attempt / 'learners.csv').open('x', encoding='utf-8', newline='') as learner_file, \
                (attempt / 'curves.csv').open('x', encoding='utf-8', newline='') as curve_file:
            decision_writer = learner_writer = curve_writer = None
            for learner in range(learners):
                curve = []
                try:
                    rows, summary = run_learner(seed, learner, setting.strategy, sessions, alpha=setting.alpha,
                                                beta=setting.beta, ridge=setting.ridge,
                                                mixed=setting.scope == 'mixed', curve=curve)
                except NoCandidate as exc:
                    event = exc.event
                    if exc.decisions:
                        write_rows(decision_writer, decision_file, exc.decisions)
                        count += len(exc.decisions)
                    write_rows(curve_writer, curve_file, curve)
                    raise
                decision_writer = write_rows(decision_writer, decision_file, rows)
                learner_writer = write_rows(learner_writer, learner_file, [summary])
                curve_writer = write_rows(curve_writer, curve_file, curve)
                count += len(rows)
                completed += 1
        if count != expected:
            raise ValueError(f'Seed produced {count} decisions; expected {expected}')
    except Exception:
        error = traceback.format_exc()
        (attempt / 'error.log').write_text(error, encoding='utf-8')
    manifest = {
        'setting': asdict(setting), 'seed': seed, 'attempt': attempt.name,
        'status': 'failed' if error else 'complete', 'startedUtc': started, 'finishedUtc': timestamp(),
        'seconds': time.perf_counter() - clock,
        'learners': completed, 'expectedLearners': learners, 'decisions': count, 'expectedDecisions': expected,
        'noCandidate': event,
        'outputSha256': {name: file_sha256(attempt / name)
                         for name in (*SEED_OUTPUTS, 'error.log') if (attempt / name).exists()},
    }
    write_json(attempt / 'seed.json', manifest)
    return manifest


def seed_dir(out, setting, seed):
    return out / 'runs' / setting.name / str(seed)


def completed_seed(unit_dir, setting, seed, learners, sessions):
    complete = []
    for attempt in sorted(unit_dir.glob('attempt-*')):
        path = attempt / 'seed.json'
        if not path.is_file():
            continue
        record = json.loads(path.read_bytes())
        if record['status'] != 'complete':
            continue
        if (record['setting'] != asdict(setting) or record['seed'] != seed or record['attempt'] != attempt.name or
                record['learners'] != learners or record['expectedLearners'] != learners or
                record['decisions'] != learners * sessions * STEPS_PER_DAY or
                record['expectedDecisions'] != record['decisions'] or record['noCandidate'] is not None or
                set(record['outputSha256']) != set(SEED_OUTPUTS) or any(
                    file_sha256(attempt / name) != digest for name, digest in record['outputSha256'].items())):
            raise ValueError(f'Invalid complete seed evidence: {path}')
        complete.append((attempt, record))
    if len(complete) > 1:
        raise ValueError(f'Duplicate complete seed attempts: {unit_dir}')
    return complete[0] if complete else None


def formal_run(config_path, out, workers, resume):
    raw, config = load_config(config_path)
    runtime = check_environment(config)
    source_hashes = {name: file_sha256(HERE / name) for name in SOURCE_FILES}
    settings = list(settings_from(config))
    seeds, learners, sessions = config['seeds'], config['learnersPerSeed'], config['sessionsPerLearner']
    if resume:
        if file_sha256(out / 'config.json') != FROZEN_SHA256 or any(
                file_sha256(out / 'source' / name) != digest for name, digest in source_hashes.items()):
            raise ValueError('Resume requires matching frozen configuration and source hashes')
        previous = sorted((out / 'executions').glob('attempt-*'))[-1]
        if json.loads((previous / 'run.json').read_bytes())['status'] != 'incomplete':
            raise ValueError('Only an incomplete run can be resumed')
    else:
        out.mkdir(parents=True, exist_ok=False)
        (out / 'config.json').write_bytes(raw)
        (out / 'source').mkdir()
        for name in SOURCE_FILES:
            shutil.copyfile(HERE / name, out / 'source' / name)
    execution = new_attempt(out / 'executions')
    write_json(execution / 'started.json', {
        'startedUtc': timestamp(), 'workers': workers, 'runtime': runtime, 'configSha256': FROZEN_SHA256,
        'sourceSha256': source_hashes, 'settings': [asdict(setting) for setting in settings],
        'seeds': seeds, 'learnersPerSeed': learners, 'sessionsPerLearner': sessions,
    })
    print(f'C1-G {execution.name}: {len(settings)} settings × {len(seeds)} seeds; workers={workers}', flush=True)
    start = time.perf_counter()
    outputs = {}
    failure = None
    try:
        with ProcessPoolExecutor(max_workers=workers) as pool:
            for setting in settings:
                done, pending = {}, {}
                for seed in seeds:
                    check = completed_seed(seed_dir(out, setting, seed), setting, seed, learners, sessions) if resume else None
                    if check:
                        done[seed] = check[1]
                    else:
                        pending[seed] = pool.submit(write_seed, seed_dir(out, setting, seed), setting, seed, learners, sessions)
                for seed, future in pending.items():
                    done[seed] = future.result()
                succeeded = [seed for seed in seeds if done[seed]['status'] == 'complete']
                failed = [seed for seed in seeds if done[seed]['status'] != 'complete']
                print(f'{setting.name}: {len(succeeded)}/{len(seeds)} complete, failed={failed}', flush=True)
                outputs[setting.name] = {
                    'scope': setting.scope, 'completeSeeds': succeeded, 'failedSeeds': failed,
                    'completeDecisions': sum(done[seed]['decisions'] for seed in succeeded),
                    'noCandidateEvents': [done[seed]['noCandidate'] for seed in failed if done[seed]['noCandidate']],
                }
    except BaseException:
        failure = traceback.format_exc()
        (execution / 'error.log').write_text(failure, encoding='utf-8')
        raise
    finally:
        completed = len(outputs) == len(settings) and all(not result['failedSeeds'] for result in outputs.values())
        write_json(execution / 'run.json', {
            'status': 'complete' if completed and failure is None else 'incomplete',
            'finishedUtc': timestamp(), 'seconds': time.perf_counter() - start,
            'configSha256': FROZEN_SHA256, 'sourceSha256': source_hashes,
            'completeDecisions': sum(result['completeDecisions'] for result in outputs.values()),
            'expectedDecisions': len(settings) * len(seeds) * learners * sessions * STEPS_PER_DAY,
            'settings': outputs,
        })
    return completed


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config', type=Path, default=FROZEN_CONFIG)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--workers', type=int, default=2)
    parser.add_argument('--resume', action='store_true')
    options = parser.parse_args()
    if options.workers < 1:
        parser.error('--workers must be positive')
    raise SystemExit(0 if formal_run(options.config, options.out, options.workers, options.resume) else 1)
