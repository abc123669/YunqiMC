#!/usr/bin/env python3
"""Summarize paired runs without hiding missing or failed observations."""
import json
import math
import random
import re
import statistics
import sys
from pathlib import Path

from longrun import STAGES
from paired import schedule


def load_suite(suite, run_id=None, stage=None):
    """Bind observations to the actual schedule, not just its line count."""
    if (suite / 'failures.jsonl').exists():
        raise ValueError('Suite contains failures; inspect raw records before comparison')
    plan = json.loads((suite / 'plan.json').read_text(encoding='utf8'))
    args = plan['args']
    if run_id is None and args.get('longrun_id') is not None:
        run_id, stage = suite.parent.name, suite.name
    if run_id is not None:
        if stage not in STAGES or args != dict(STAGES[stage], longrun_id=run_id, stage=stage):
            raise ValueError('Plan does not belong to this longrun stage')
    if type(args['pairs']) is not int or not 1 <= args['pairs'] <= 20 or type(args['smoke']) is not bool:
        raise ValueError('Invalid pair count or smoke setting')
    expected = schedule(args['pairs'], args['smoke'])
    if plan['plan'] != expected:
        raise ValueError('Suite plan does not match the benchmark schedule')
    results = [json.loads(line) for line in (suite / 'results.jsonl').read_text(encoding='utf8').splitlines()]
    if len(results) != len(expected):
        raise ValueError('Suite is incomplete')
    hashes = {}
    for serial, (row, entry) in enumerate(zip(results, expected), 1):
        if ([row['pair_index'], row['comparison'], row['label']] != entry or row['bots'] != args['bots']
                or row.get('longrun_id') != run_id or row.get('stage') != stage
                or not args['seconds'] - 2 <= row['seconds'] <= args['seconds']):
            raise ValueError(f'Observation {serial} does not match its scheduled run')
        arm = 'paper' if row['label'] == 'paper' else 'yunqi'
        digest = row['jar_sha256']
        if not re.fullmatch('[0-9a-f]{64}', digest) or hashes.setdefault(arm, digest) != digest:
            raise ValueError(f'Inconsistent {arm} JAR at observation {serial}')
        if run_id is not None:
            # A copied plan or same-sized results file is not enough. Bind the
            # row to the run-local result written before the suite appended it.
            run = suite / f"{serial:02d}-{row['label']}"
            saved = json.loads((run / 'result.json').read_text(encoding='utf8'))
            if row != dict(saved, pair_index=entry[0], comparison=entry[1]):
                raise ValueError(f'Observation {serial} disagrees with the run-local result')
    return args, results, hashes


def summarize(args, results):
    if args['smoke']:
        raise ValueError('A smoke run is not a paired comparison')
    groups = {}
    for row in results:
        key = (row['pair_index'], tuple(row['comparison']))
        if row['label'] in groups.setdefault(key, {}):
            raise ValueError(f'Duplicate observation: {key}')
        groups[key][row['label']] = row
    rng = random.Random(20261105)
    output = {'sample_seconds': args['seconds'], 'warmup_seconds': args['warmup'],
              'bots': args['bots'], 'comparisons': [],
              'limitation': 'Windows local development workload; wider protocol latency and broader compatibility are not yet validated; no promotion decision.'}
    for a, b in [('paper', 'yunqi_off'), ('yunqi_off', 'yunqi_on')]:
        pairs = [value for (index, comparison), value in sorted(groups.items()) if comparison == (a, b)]
        if not pairs or any(set(pair) != {a, b} for pair in pairs):
            raise ValueError(f'Missing data for {a} / {b}')
        metrics = {}
        selectors = {'p95_mspt': lambda r: r['p95_mspt'], 'p99_mspt': lambda r: r['p99_mspt'],
                     'server_cpu': lambda r: r['mean_cpu_percent_one_core'],
                     'server_working_set': lambda r: r['max_working_set_bytes'],
                     'game_rtt_p95': lambda r: r['game_rtt']['p95_ms'],
                     'game_rtt_p99': lambda r: r['game_rtt']['p99_ms']}
        for metric, select in selectors.items():
            try:
                changes = [100 * (select(pair[a]) - select(pair[b])) / select(pair[a]) for pair in pairs]
            except ZeroDivisionError:
                continue
            if not all(math.isfinite(value) for value in changes):
                raise ValueError(f'Invalid {metric} comparison')
            interval = None
            if len(changes) >= 5:
                means = sorted(statistics.mean(rng.choices(changes, k=len(changes))) for _ in range(10000))
                interval = [means[249], means[9749]]
            metrics[metric] = {'per_pair_improvement_percent': changes, 'mean_improvement_percent': statistics.mean(changes),
                               'bootstrap_95_percent_interval': interval}
        timeout_counts = [{'baseline': pair[a].get('game_rtt', {}).get('timeouts'),
                           'candidate': pair[b].get('game_rtt', {}).get('timeouts')} for pair in pairs]
        output['comparisons'].append({'baseline': a, 'candidate': b, 'pairs': len(pairs),
                                      'metrics': metrics, 'game_rtt_timeouts_by_pair': timeout_counts})
    return output


def main():
    if len(sys.argv) != 2:
        raise SystemExit('Usage: python analyze_pairs.py <suite-directory>')
    try:
        args, results, hashes = load_suite(Path(sys.argv[1]))
        report = summarize(args, results)
        report.update(jar_sha256=hashes, longrun_id=args.get('longrun_id'))
        print(json.dumps(report, indent=2, allow_nan=False))
    except (OSError, ValueError, TypeError, KeyError) as exc:
        raise SystemExit(f'Invalid suite: {exc}') from exc

if __name__ == '__main__':
    main()
