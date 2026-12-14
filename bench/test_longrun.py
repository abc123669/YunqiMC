"""Exercise report attribution with synthetic files. No JARs, worlds or servers."""
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from analyze_pairs import load_suite
import longrun
from paired import schedule

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / 'tools'))
import monitor_longrun as monitor


def write(path, data):
    path.write_text(json.dumps(data), encoding='utf8')


def read(path):
    return json.loads(path.read_text(encoding='utf8'))


def fixture(directory, stage, candidate='c', world='a'):
    args = dict(longrun.STAGES[stage], longrun_id=directory.name, stage=stage)
    plan = schedule(args['pairs'], args['smoke'])
    suite = directory / stage
    suite.mkdir(parents=True)
    write(suite / 'plan.json', dict(plan=plan, args=args))
    write(suite / 'inputs.json', {'world/level.dat': world * 64})
    with (suite / 'results.jsonl').open('w', encoding='utf8') as out:
        for serial, (index, comparison, label) in enumerate(plan, 1):
            run = suite / f'{serial:02d}-{label}'
            run.mkdir()
            row = dict(longrun_id=directory.name, stage=stage, label=label,
                       jar_sha256=('b' if label == 'paper' else candidate) * 64, bots=args['bots'],
                       seconds=args['seconds'], p95_mspt=4, p99_mspt=8, mean_cpu_percent_one_core=15,
                       max_working_set_bytes=256 * 1024**2, game_rtt=dict(p95_ms=3, p99_ms=4, timeouts=0))
            write(run / 'result.json', row)
            print(json.dumps(dict(row, pair_index=index, comparison=comparison)), file=out)
    return suite


class LongrunTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.bench = root / 'bench'
        self.directory = longrun.run_directory(self.bench, '1' * 32)
        self.directory.mkdir(parents=True)
        self.output = root / 'dist' / 'longrun' / self.directory.name
        for module, name, value in ((monitor, 'BENCH', self.bench), (monitor, 'DIST', root / 'dist'),
                                    (longrun, 'BENCH', self.bench)):
            p = patch.object(module, name, value)
            p.start()
            self.addCleanup(p.stop)

    def state(self, stage, pid=42):
        write(self.directory / 'status.json', dict(longrun_id=self.directory.name, supervisor_pid=pid, stage=stage))

    def watch(self):
        return monitor.monitor(42, self.directory / 'paired')

    def test_failed_current_run_cannot_publish_older_load_or_soak(self):
        old = self.directory.parent / ('f' * 32)
        for stage in ('load-10', 'load-25', 'soak'):
            fixture(old, stage)
        write(self.bench / 'longrun-status.json', dict(stage='completed', longrun_id=old.name))
        self.state('paired-failed')
        with self.assertRaisesRegex(ValueError, 'paired-failed'):
            self.watch()
        self.assertEqual(read(self.output / 'status.json')['stage'], 'incomplete')
        self.assertEqual(list(self.output.glob('*-report.json')), [])

    def test_pid_mismatch_or_unscoped_old_suite_refused(self):
        self.state('completed', pid=7)
        with self.assertRaisesRegex(ValueError, 'PID'):
            self.watch()
        with self.assertRaises(ValueError):
            monitor.monitor(42, self.directory.parent / '20261012-120000')
        self.assertFalse(self.output.exists())

    def test_abrupt_exit_cannot_promote_the_current_stage(self):
        fixture(self.directory, 'paired')
        self.state('paired-running')
        with patch.object(monitor, 'running', return_value=False), self.assertRaisesRegex(ValueError, 'exited'):
            self.watch()
        self.assertEqual(read(self.output / 'status.json')['reports'], [])

    def test_same_length_mismatches_and_wrong_schedule_refused(self):
        suite = fixture(self.directory, 'paired')
        results = suite / 'results.jsonl'
        rows = [json.loads(line) for line in results.read_text().splitlines()]
        for change in (dict(pair_index=9), dict(bots=25), dict(longrun_id='2' * 32),
                       dict(seconds=10), dict(jar_sha256='a' * 64), dict(label='other')):
            changed = [dict(rows[0], **change), *rows[1:]]
            results.write_text(''.join(json.dumps(r)+'\n' for r in changed))
            with self.subTest(change=change), self.assertRaises(ValueError):
                load_suite(suite)
        plan = read(suite / 'plan.json')
        plan['plan'] = plan['plan'][:-1]
        write(suite / 'plan.json', plan)
        with self.assertRaisesRegex(ValueError, 'schedule'):
            load_suite(suite)

    def test_older_soak_never_fills_a_missing_stage(self):
        for stage in ('paired', 'load-10', 'load-25'):
            fixture(self.directory, stage)
        fixture(self.directory.parent / ('f' * 32), 'soak')
        self.state('completed')
        with self.assertRaises(FileNotFoundError):
            self.watch()
        self.assertEqual(read(self.output / 'status.json')['stage'], 'incomplete')
        self.assertFalse((self.output / 'soak-report.json').exists())

    def test_swapped_candidate_and_world_refused(self):
        fixture(self.directory, 'paired')
        suite = fixture(self.directory, 'load-10', candidate='d')
        self.state('load-25-running')
        with self.assertRaisesRegex(ValueError, 'fixture or candidate'):
            self.watch()
        result = suite / '01-yunqi_off' / 'result.json'
        write(result, dict(read(result), jar_sha256='c' * 64))
        path = suite / 'results.jsonl'
        write(path, dict(read(path), jar_sha256='c' * 64))
        write(suite / 'inputs.json', {'world/level.dat': 'e' * 64})
        with self.assertRaisesRegex(ValueError, 'fixture or candidate'):
            self.watch()
        self.assertFalse((self.output / 'load-10-report.json').exists())

    def test_successful_supervisor_and_monitor_share_one_identity(self):
        def child(command, cwd):
            stage = command[command.index('--stage') + 1]
            run_id = command[command.index('--longrun-id') + 1]
            directory = longrun.run_directory(self.bench, run_id)
            self.assertEqual(read(directory / 'status.json')['stage'], stage + '-running')
            for key, value in longrun.STAGES[stage].items():
                if key == 'smoke':
                    self.assertEqual('--smoke' in command, value)
                else:
                    self.assertEqual(command[command.index('--' + key) + 1], str(value))
            fixture(directory, stage)
            return subprocess.CompletedProcess(command, 0)

        with patch.object(longrun.subprocess, 'run', side_effect=child), patch.object(longrun, 'print', create=True):
            self.assertEqual(longrun.main(), 0)
        status = read(self.bench / 'longrun-status.json')
        run_id = status['longrun_id']
        directory = longrun.run_directory(self.bench, run_id)
        self.assertEqual(status['stage'], 'completed')
        self.assertEqual(monitor.monitor(status['supervisor_pid'], directory / 'paired'), 0)
        out = self.output.parent / run_id
        self.assertEqual(read(out / 'status.json')['reports'], list(longrun.STAGES))
        for name in ('benchmark', 'load-10', 'load-25', 'soak'):
            report = read(out / f'{name}-report.json')
            self.assertEqual(report['longrun_id'], run_id)
        self.assertEqual(read(out / 'benchmark-report.json')['comparisons'][0]['pairs'], 5)
        self.assertEqual(read(out / 'soak-report.json')['seconds'], 86400)
