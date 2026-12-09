"""Audit C1-G raw evidence and report the preregistered seed-cluster analyses."""
import argparse
from collections import Counter, defaultdict
import csv
from dataclasses import asdict
import json
import math
from pathlib import Path
import shutil
from statistics import fmean
import traceback

import matplotlib
matplotlib.use('Agg')
from matplotlib import pyplot as plt
from matplotlib.ticker import PercentFormatter
import numpy as np

from analyze import bootstrap_indices, write_csv
from formal_run import (
    HERE, SOURCE_FILES, check_environment, completed_seed, file_sha256, load_config,
    seed_dir, settings_from, write_json,
)
from simulation import BANK, CHAPTERS, LEVELS, SPECIAL_POSITION, STEPS_PER_DAY, WRONG_POSITION


MODES = ('SMART', 'SPECIAL', 'WRONG')
QUESTIONS = {question.code: question for question in BANK}
METRICS = ('gain', 'pretest', 'posttest', 'ability_gain', 'practice_accuracy', 'mean_reward',
           'coverage', 'chapter_entropy', 'fallback_rate', 'easy_rate', 'medium_rate', 'hard_rate')
MODE_COUNTS = ('scheduled', 'issued', 'missed', 'correct', 'reward_sum', 'valid_updates', 'smart_exposures')


def resample_stats(values, indices):
    values = np.asarray(values, dtype=float)
    if values.shape != (indices.shape[1],) or not np.isfinite(values).all():
        raise ValueError('One finite observation is required for each seed')
    means = values[indices].mean(axis=1)
    low, high = np.quantile(means, [.025, .975], method='linear')
    return dict(seed_count=len(values), mean=float(values.mean()), sample_sd=float(values.std(ddof=1)),
                ci_low=float(low), ci_high=float(high))


def read_csv(path):
    with path.open(encoding='utf-8', newline='') as stream:
        yield from csv.DictReader(stream)


def close(left, right):
    return math.isclose(left, right, rel_tol=0, abs_tol=1e-12)


def read_seed(attempt, setting, seed, learner_count, steps):
    def identify(row):
        if int(row['seed']) != seed or row['strategy'] != setting.strategy:
            raise ValueError(f'Incorrect seed/strategy identity in {attempt}')
        return int(row['learner'])

    learners = {}
    for row in read_csv(attempt / 'learners.csv'):
        learner = identify(row)
        if learner in learners:
            raise ValueError(f'duplicate learner in {attempt}')
        learners[learner] = {field: float(row[field]) for field in METRICS}
    if set(learners) != set(range(learner_count)) or not all(
            math.isfinite(value) for record in learners.values() for value in record.values()):
        raise ValueError(f'missing learner or non-finite metrics in {attempt}')

    curves = {}
    for row in read_csv(attempt / 'curves.csv'):
        key = (identify(row), int(row['step']))
        value = float(row['expected_accuracy'])
        if key in curves or not 0 <= value <= 1:
            raise ValueError(f'duplicate or invalid curve point in {attempt}')
        curves[key] = value
    if set(curves) != {(learner, step) for learner in learners for step in steps}:
        raise ValueError(f'missing or extra curve point in {attempt}')
    for learner, record in learners.items():
        before, after = curves[learner, steps[0]], curves[learner, steps[-1]]
        if (before != record['pretest'] or after != record['posttest'] or
                not close(after - before, record['gain'])):
            raise ValueError(f'Inconsistent curve endpoints or gain in {attempt}')

    modes = {mode: Counter({field: 0 for field in MODE_COUNTS}) for mode in MODES}
    chapter_totals = Counter()
    count = 0
    total_steps = steps[-1]
    for row in read_csv(attempt / 'decisions.csv'):
        learner, step = divmod(count, total_steps)
        if learner not in learners or (identify(row), int(row['step'])) != (learner, step):
            raise ValueError(f'Out-of-order, missing or duplicate decision in {attempt}')
        day, position = divmod(step, STEPS_PER_DAY)
        if int(row['day']) != day:
            raise ValueError(f'Unexpected day in {attempt}')
        if step == 0:
            versions, smart, chapters, levels = Counter(), Counter(), Counter(), Counter()
            correct_count = reward_sum = targeted = fallback = 0
        if position == 0:
            used = set()
        code, mode, scheduled = row['question'], row['mode'], row['scheduled_mode']
        question = QUESTIONS.get(code)
        expected_mode = 'SMART'
        if setting.scope == 'mixed':
            if position + 1 == SPECIAL_POSITION:
                expected_mode = 'SPECIAL'
            elif position + 1 == WRONG_POSITION:
                expected_mode = 'WRONG'
        target = row['target']
        if (question is None or code in used or int(row['chapter']) != question.chapter or
                row['actual'] != LEVELS[question.level] or scheduled != expected_mode or mode not in ('SMART', scheduled) or
                row['missed_opportunity'] != str(mode != scheduled) or
                (mode == 'SPECIAL' and (question.chapter != (learner + day) % CHAPTERS or question.level != 1)) or
                target not in (('',) if mode == 'WRONG' else LEVELS)):
            raise ValueError(f'Invalid decision eligibility or mode in {attempt}, learner {learner}, step {step}')
        used.add(code)
        chapter = question.chapter
        correct = row['correct'] == 'True'
        reward = float(row['reward'])
        if row['correct'] not in ('True', 'False') or not 0 <= reward <= 1 or (not correct and reward != 0):
            raise ValueError(f'Invalid answer feedback in {attempt}, learner {learner}, step {step}')
        if setting.strategy == 'LinUCB':
            if (int(row['model_version_before']), int(row['model_version_after'])) != (
                    versions[chapter], versions[chapter] + 1):
                raise ValueError(f'Invalid arm update in {attempt}, learner {learner}, step {step}')
            versions[chapter] += 1
            modes[mode]['valid_updates'] += 1
        elif row['model_version_before'] or row['model_version_after']:
            raise ValueError(f'An untrained baseline reports a model update in {attempt}')
        if int(row['smart_issue_count_before']) != smart[chapter]:
            raise ValueError(f'Incorrect SMART exposure before issue in {attempt}')
        smart[chapter] += mode == 'SMART'
        if int(row['smart_issue_count_after']) != smart[chapter]:
            raise ValueError(f'Incorrect SMART exposure after issue in {attempt}')
        modes[scheduled]['scheduled'] += 1
        modes[scheduled]['missed'] += mode != scheduled
        modes[mode]['issued'] += 1
        modes[mode]['correct'] += correct
        modes[mode]['reward_sum'] += reward
        modes[mode]['smart_exposures'] += mode == 'SMART'
        count += 1
        chapter_totals[chapter] += 1
        chapters[chapter] += 1
        levels[question.level] += 1
        correct_count += correct
        reward_sum += reward
        targeted += bool(target)
        fallback += bool(target) and target != row['actual']
        if step == total_steps - 1:
            proportions = [amount / total_steps for amount in chapters.values()]
            computed = dict(
                practice_accuracy=correct_count / total_steps, mean_reward=reward_sum / total_steps,
                coverage=len(chapters) / CHAPTERS, chapter_entropy=-sum(p * math.log(p) for p in proportions),
                fallback_rate=fallback / targeted,
                **{label.lower() + '_rate': levels[level] / total_steps for level, label in enumerate(LEVELS)},
            )
            if not all(close(value, learners[learner][metric]) for metric, value in computed.items()):
                raise ValueError(f'Raw decisions disagree with learner metrics in {attempt}, learner {learner}')
    if count != learner_count * total_steps:
        raise ValueError(f'Incomplete decision coverage in {attempt}')
    return dict(
        learners=learner_count, decisions=count, modes=modes,
        metrics={field: fmean(row[field] for row in learners.values()) for field in METRICS},
        curve={step: fmean(curves[learner, step] for learner in learners) for step in steps},
        chapters={chapter: chapter_totals[chapter] / count for chapter in range(CHAPTERS)},
    )


def collect(input_dir, config, settings):
    seeds = config['seeds']
    learners, sessions = config['learnersPerSeed'], config['sessionsPerLearner']
    measures = config['independentTest']['curveAt']
    all_data, seed_files, failures = {}, [], []
    for setting in settings:
        all_data[setting.name] = {}
        for seed in seeds:
            directory = seed_dir(input_dir, setting, seed)
            verified = completed_seed(directory, setting, seed, learners, sessions)
            if not verified:
                raise ValueError(f'Incomplete registered setting/seed: {directory}')
            attempt, manifest = verified
            all_data[setting.name][seed] = read_seed(attempt, setting, seed, learners, measures)
            seed_files.append(dict(setting=setting.name, seed=seed, attempt=attempt.name,
                                   seed_manifest_sha256=file_sha256(attempt / 'seed.json'),
                                   decisions=manifest['decisions'], seconds=manifest['seconds']))
            for folder in sorted(directory.glob('attempt-*')):
                if folder == attempt:
                    continue
                path = folder / 'seed.json'
                record = json.loads(path.read_bytes()) if path.exists() else {}
                failures.append(dict(setting=setting.name, seed=seed, attempt=folder.name,
                                     status=record.get('status', 'unsealed'),
                                     no_candidate=record.get('noCandidate')))
        print(f'Audited {setting.name}: {len(seeds)} seeds', flush=True)
    return all_data, seed_files, failures


def data_rows(data, settings):
    return [
        dict(seed=seed, **asdict(setting), learners=record['learners'], decisions=record['decisions'],
             **record['metrics'])
        for setting in settings for seed, record in data[setting.name].items()
    ]


def metric_values(data, setting, field):
    return np.array([record['metrics'][field] for record in data[setting].values()])


def gain_comparisons(data, seeds, indices, comparisons):
    contrasts, summaries = [], []
    for label, treatment, comparator in comparisons:
        treated = metric_values(data, treatment, 'gain')
        compared = metric_values(data, comparator, 'gain')
        difference = treated - compared
        contrasts.extend(
            dict(comparison=label, seed=seed, treatment=treatment, comparator=comparator,
                 treatment_gain=left, comparator_gain=right, gain_difference=change)
            for seed, left, right, change in zip(seeds, treated, compared, difference, strict=True)
        )
        summaries.append(dict(comparison=label, treatment=treatment, comparator=comparator,
                              **resample_stats(difference, indices)))
    return contrasts, summaries


def main_tables(data, settings, seeds, measures, indices):
    main = [setting for setting in settings if setting.scope == 'main']
    groups = [dict(strategy=setting.strategy, metric=metric,
                   **resample_stats(metric_values(data, setting.name, metric), indices))
              for setting in main for metric in METRICS]
    seed_curves = [dict(strategy=setting.strategy, seed=seed, step=step, expected_accuracy=value)
                   for setting in main for seed, record in data[setting.name].items()
                   for step, value in record['curve'].items()]
    curves = [dict(strategy=setting.strategy, step=step, **resample_stats(
        [row['curve'][step] for row in data[setting.name].values()], indices))
        for setting in main for step in measures]
    chapters = [dict(strategy=setting.strategy, chapter=f'DS{chapter + 1:02d}', **resample_stats(
        [row['chapters'][chapter] for row in data[setting.name].values()], indices))
        for setting in main for chapter in range(CHAPTERS)]
    comparisons = [(f'LinUCB - {setting.strategy}', 'main-linucb', setting.name) for setting in main[1:]]
    contrasts, pairs = gain_comparisons(data, seeds, indices, comparisons)
    return {
        'seed-summary.csv': data_rows(data, main), 'group-summary.csv': groups,
        'seed-learning-curve.csv': seed_curves, 'learning-curve.csv': curves,
        'chapter-distribution.csv': chapters, 'paired-differences.csv': contrasts, 'paired-summary.csv': pairs,
    }


def sensitivity_tables(data, settings, config, indices):
    candidates = [setting for setting in settings if setting.scope == 'sensitivity']
    primary = settings[0]
    group_rows, comparisons = [], []
    for parameter, values in config['sensitivity'].items():
        for value in values:
            reference = value == config['mainParameters'][parameter]
            setting = primary if reference else next(
                setting for setting in candidates if setting.parameter == parameter and setting.value == value)
            gains = metric_values(data, setting.name, 'gain')
            group_rows.append(dict(parameter=parameter, value=value, setting=setting.name, reused_main=reference,
                                   **resample_stats(gains, indices)))
            if not reference:
                comparisons.append((f'{parameter}={value:g} - main', setting.name, primary.name))
    contrasts, pairs = gain_comparisons(data, config['seeds'], indices, comparisons)
    return {
        'seed-summary.csv': data_rows(data, [primary, *candidates]), 'group-summary.csv': group_rows,
        'paired-differences.csv': contrasts, 'paired-summary.csv': pairs,
    }


def mixed_tables(data, settings, seeds, indices):
    mixed = [settings[0], settings[-1]]
    contrasts, pairs = gain_comparisons(data, seeds, indices, [
        ('mixed LinUCB - pure SMART LinUCB', mixed[1].name, mixed[0].name),
    ])
    mode_rows, groups = [], []
    for setting in mixed:
        records = data[setting.name]
        total = sum(record['decisions'] for record in records.values())
        for mode in MODES:
            sums = {field: sum(record['modes'][mode][field] for record in records.values()) for field in MODE_COUNTS}
            mode_rows.append(dict(setting=setting.name, mode=mode, **sums,
                                  realized_fraction=sums['issued'] / total,
                                  correct_rate=sums['correct'] / sums['issued'] if sums['issued'] else None,
                                  mean_reward=sums['reward_sum'] / sums['issued'] if sums['issued'] else None))
        groups.extend(dict(setting=setting.name, metric=metric,
                           **resample_stats(metric_values(data, setting.name, metric), indices))
                      for metric in METRICS)
    return {
        'seed-summary.csv': data_rows(data, mixed), 'group-summary.csv': groups,
        'paired-differences.csv': contrasts, 'paired-summary.csv': pairs, 'mode-mix.csv': mode_rows,
    }


def pp(value):
    return f'{100 * value:.3f}'


def report_lines(main, sensitivity, mixed, failures):
    yield '# C1-G 离线仿真实验'
    yield ''
    yield '每个设置使用同一组 30 个根种子。每种子 60 名虚拟学习者，每人 10 个会话、共 100 次答题。主实验四组共 720,000 次决策，另有八个单因素设置和一个混合反馈设置。'
    yield ''
    yield '主指标为第 100 步更新后的均衡独立测验期望正确率减训练前期望正确率。测试按 8 章 × 3 难度等权，以解析概率计算。下表以百分点显示，组间标准差及 95% 百分位区间基于种子均值，对照及配对差值使用同一批 10,000 次种子重采样。'
    yield ''
    yield '| 主实验策略 | 平均提升（百分点） | 样本 SD | 95% 区间 |'
    yield '|---|---:|---:|---:|'
    for row in main['group-summary.csv']:
        if row['metric'] == 'gain':
            yield f'| {row["strategy"]} | {pp(row["mean"])} | {pp(row["sample_sd"])} | [{pp(row["ci_low"])}, {pp(row["ci_high"])}] |'
    yield ''
    yield '| 同种子差值 | 平均差（百分点） | 样本 SD | 95% 区间 |'
    yield '|---|---:|---:|---:|'
    for row in main['paired-summary.csv']:
        yield f'| {row["comparison"]} | {pp(row["mean"])} | {pp(row["sample_sd"])} | [{pp(row["ci_low"])}, {pp(row["ci_high"])}] |'
    yield ''
    yield '以上区间为描述性区间。学习曲线、各章选择分布、练习正确率、代理奖励、难度及回退比例详见 [主实验数据](main/)。'
    yield ''
    yield '## 单因素敏感性'
    yield ''
    yield '| 参数 | 取值 | 平均提升（百分点） | 95% 区间 |'
    yield '|---|---:|---:|---:|'
    for row in sensitivity['group-summary.csv']:
        reference = '（主值，复用）' if row['reused_main'] else ''
        yield f'| {row["parameter"]} | {row["value"]:g}{reference} | {pp(row["mean"])} | [{pp(row["ci_low"])}, {pp(row["ci_high"])}] |'
    yield ''
    yield '单因素设置沿用预注册取值。负差和所有种子见 [配对差值](sensitivity/paired-differences.csv)。'
    yield ''
    yield '## 混合反馈补充实验'
    yield ''
    row = mixed['paired-summary.csv'][0]
    yield f'混合组减纯 SMART 组平均差为 {pp(row["mean"])} 个百分点，95% 区间为 [{pp(row["ci_low"])}, {pp(row["ci_high"])}]。'
    yield ''
    yield '| 混合组模式 | 计划 | 实发 | 落空转 SMART | 有效模型更新 | 智能曝光 | 练习正确率 |'
    yield '|---|---:|---:|---:|---:|---:|---:|'
    for row in mixed['mode-mix.csv']:
        if row['setting'] == 'mixed-linucb':
            yield (f'| {row["mode"]} | {row["scheduled"]:,} | {row["issued"]:,} | {row["missed"]:,} | '
                   f'{row["valid_updates"]:,} | {row["smart_exposures"]:,} | {pp(row["correct_rate"])}% |')
    yield ''
    yield f'正式种子与设置网格内，保留失败或未封存尝试 {len(failures)} 个。无候选事件详见 [运行审计](run-audit.json)。'
    yield ''
    yield '结果仅适用于预注册虚拟学习者机制。该机制用答题前正确概率驱动能力增长，未建模遗忘，代理奖励与均衡测验终点是不同指标。'


def plots(out, main, sensitivity):
    figure, axis = plt.subplots(figsize=(8.8, 4.9), layout='constrained')
    for strategy in dict.fromkeys(row['strategy'] for row in main['learning-curve.csv']):
        rows = [row for row in main['learning-curve.csv'] if row['strategy'] == strategy]
        steps = [row['step'] for row in rows]
        line, = axis.plot(steps, [row['mean'] for row in rows], label=strategy, linewidth=2)
        axis.fill_between(steps, [row['ci_low'] for row in rows], [row['ci_high'] for row in rows],
                          color=line.get_color(), alpha=.12)
    axis.set(xlabel='Completed practice decisions', ylabel='Expected balanced test accuracy',
             title='Main experiment learning curves')
    axis.yaxis.set_major_formatter(PercentFormatter(xmax=1))
    axis.legend(frameon=False)
    axis.grid(axis='y', alpha=.2)
    figure.savefig(out / 'main/learning-curve.png', dpi=180)
    plt.close(figure)

    figure, (chapter_axis, level_axis) = plt.subplots(ncols=2, figsize=(10.5, 4.5), layout='constrained')
    groups = main['group-summary.csv']
    strategies = list(dict.fromkeys(row['strategy'] for row in groups))
    for strategy in strategies:
        rows = [row for row in main['chapter-distribution.csv'] if row['strategy'] == strategy]
        chapter_axis.plot([row['chapter'] for row in rows], [row['mean'] for row in rows],
                          label=strategy, marker='o', linewidth=1.5, markersize=3)
    chapter_axis.set(title='Chapter selection share', ylabel='Share of decisions')
    chapter_axis.yaxis.set_major_formatter(PercentFormatter(xmax=1))
    chapter_axis.legend(frameon=False, fontsize=8)
    chapter_axis.grid(axis='y', alpha=.2)
    lower = np.zeros(len(strategies))
    for metric, color in zip(('easy_rate', 'medium_rate', 'hard_rate'), ('#579798', '#555b98', '#b7654b'), strict=True):
        shares = [row['mean'] for row in groups if row['metric'] == metric]
        level_axis.bar(strategies, shares, bottom=lower, label=metric.split('_')[0].title(), color=color)
        lower += shares
    level_axis.set(title='Actual practice difficulty')
    level_axis.yaxis.set_major_formatter(PercentFormatter(xmax=1))
    level_axis.tick_params(axis='x', labelrotation=18)
    level_axis.legend(frameon=False, fontsize=8)
    figure.savefig(out / 'main/coverage-and-difficulty.png', dpi=180)
    plt.close(figure)

    figure, axes = plt.subplots(ncols=3, figsize=(11.5, 4.2), sharey=True, layout='constrained')
    for axis, parameter in zip(axes, ('alpha', 'beta', 'lambda'), strict=True):
        rows = [row for row in sensitivity['group-summary.csv'] if row['parameter'] == parameter]
        values = [row['value'] for row in rows]
        for x, row in enumerate(rows):
            color = '#b7654b' if row['reused_main'] else '#555b98'
            axis.plot([x, x], [row['ci_low'], row['ci_high']], color=color, linewidth=1.5)
            axis.scatter(x, row['mean'], color=color, s=36, zorder=3)
        axis.set(xticks=range(len(rows)), xticklabels=[f'{value:g}' for value in values], xlabel=parameter)
        axis.grid(axis='y', alpha=.2)
    axes[0].set(ylabel='Expected balanced test gain')
    axes[0].yaxis.set_major_formatter(PercentFormatter(xmax=1))
    figure.suptitle('One-factor sensitivity · Orange denotes the main setting')
    figure.savefig(out / 'sensitivity/sensitivity.png', dpi=180)
    plt.close(figure)


def analyze(input_dir, out):
    raw_config, config = load_config(input_dir / 'config.json')
    runtime = check_environment(config)
    settings = list(settings_from(config))
    execution = sorted((input_dir / 'executions').glob('attempt-*'))[-1]
    manifest_path = execution / 'run.json'
    manifest = json.loads(manifest_path.read_bytes())
    start = json.loads((execution / 'started.json').read_bytes())
    config_hash = file_sha256(input_dir / 'config.json')
    expected = len(settings) * len(config['seeds']) * config['learnersPerSeed'] * config['independentTest']['after']
    if (manifest['status'] != 'complete' or manifest['completeDecisions'] != expected or
            manifest['expectedDecisions'] != expected or
            manifest['configSha256'] != config_hash or start['configSha256'] != config_hash or
            manifest['sourceSha256'] != start['sourceSha256'] or
            set(manifest['sourceSha256']) != set(SOURCE_FILES) or any(
                file_sha256(input_dir / 'source' / name) != digest for name, digest in manifest['sourceSha256'].items()) or
            start['settings'] != [asdict(setting) for setting in settings] or start['seeds'] != config['seeds']):
        raise ValueError('Run manifest is incomplete or inconsistent with the frozen setting grid')

    out.mkdir(parents=True, exist_ok=False)
    (out / 'config.json').write_bytes(raw_config)
    complete = False
    bootstrap = config['bootstrap']
    try:
        data, seed_files, failures = collect(input_dir, config, settings)
        seeds = config['seeds']
        indices = bootstrap_indices(len(seeds), bootstrap['seed'], bootstrap['resamples'])
        write_csv(out / 'bootstrap-indices.csv', [
            dict(replicate=replicate, **{f'draw_{draw}': index for draw, index in enumerate(row)})
            for replicate, row in enumerate(indices)
        ])
        main = main_tables(data, settings, seeds, config['independentTest']['curveAt'], indices)
        sensitivity = sensitivity_tables(data, settings, config, indices)
        mixed = mixed_tables(data, settings, seeds, indices)
        for scope, tables in (('main', main), ('sensitivity', sensitivity), ('mixed', mixed)):
            (out / scope).mkdir()
            for name, rows in tables.items():
                write_csv(out / scope / name, rows)
        write_json(out / 'run-audit.json', {
            'seedAttemptsVerified': len(seed_files), 'decisionsVerified': sum(row['decisions'] for row in seed_files),
            'seedEvidence': seed_files, 'priorFailedOrUnsealedAttempts': failures,
        })
        (out / 'report.md').write_text('\n'.join(report_lines(main, sensitivity, mixed, failures)) + '\n', encoding='utf-8')
        plots(out, main, sensitivity)
        (out / 'source').mkdir()
        for name in ('formal_analyze.py', 'formal_run.py', 'analyze.py', 'simulation.py', 'run.py', 'requirements-windows.txt'):
            shutil.copyfile(HERE / name, out / 'source' / name)
        complete = True
    except Exception:
        (out / 'error.log').write_text(traceback.format_exc(), encoding='utf-8')
        raise
    finally:
        write_json(out / 'analysis.json', {
            'status': 'complete' if complete else 'incomplete', 'configSha256': config_hash,
            'inputRunSha256': file_sha256(manifest_path), 'inputRun': str(manifest_path),
            'bootstrap': bootstrap, 'runtime': runtime,
            'outputSha256': {path.relative_to(out).as_posix(): file_sha256(path)
                             for path in sorted(out.rglob('*')) if path.is_file()},
        })
    print(f'C1-G analysis complete: {len(seed_files)} verified setting/seed units; {expected} decisions', flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    options = parser.parse_args()
    analyze(options.input, options.out)
