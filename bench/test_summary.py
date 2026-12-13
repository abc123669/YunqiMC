"""Offline regression tests: no server, world fixture or npm packages required."""
import json
import math
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest

from paired import analyze, analyze_bots, analyze_resources


class SummaryTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / 'ticks.csv'

    def ticks(self, rows, footer='# dropped=0'):
        with self.path.open('w', encoding='utf8', newline='\r\n') as source:
            source.write('tick,monotonic_ns,duration_ms\n')
            for i, (ns, duration) in enumerate(rows):
                source.write(f'{i},{2**53 + 1 + ns},{duration}\n')
            if footer:
                source.write(footer + '\n')

    def cli(self, *args, valid=True):
        result = subprocess.run(
            ['node', str(Path(__file__).with_name('summarize.mjs')), str(self.path), *map(str, args)],
            capture_output=True, text=True, timeout=10,
        )
        if valid:
            self.assertEqual(result.returncode, 0, result.stderr)
            return json.loads(result.stdout)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(result.stdout)

    def test_grow_buffer_and_preserve_nearest_ranks(self):
        # The two tools deliberately have different end-point conventions.
        values = [(i * 137) % 113 + 0.25 for i in range(10_041)]
        self.ticks((i * 50_000_000, value) for i, value in enumerate(values))
        cli = self.cli(2, 500)
        paired = analyze(self.path, 500)
        for result, selected in ((cli, values[40:-1]), (paired, values[40:])):
            self.assertEqual(result['samples'], len(selected))
            self.assertEqual(result.get('over50ms', result.get('ticks_over_50ms')),
                             sum(v > 50 for v in selected))
            ranked = sorted(selected)
            for p in (50, 95, 99):
                expected = ranked[math.ceil(p * len(ranked) / 100) - 1]
                actual = result['mspt'][f'p{p}'] if result is cli else result[f'p{p}_mspt']
                self.assertEqual(actual, expected)
        self.assertEqual(cli['dropped'], 0)
        self.assertEqual(cli['measuredSeconds'], 499.95)
        self.assertEqual(paired['seconds'], 500)
        self.assertEqual(paired['observed_tps'], 20)

    def test_nanosecond_edges_and_strict_thresholds(self):
        self.ticks([(0, 1), (999_999_999, 900), (1_000_000_000, 50),
                    (1_200_000_000, 51), (1_700_000_000, 100),
                    (1_999_999_999, 101), (2_000_000_000, 200)])
        result = self.cli(1, 1)
        self.assertEqual(result['samples'], 4)
        self.assertEqual(result['over50ms'], 3)
        self.assertEqual(result['over100ms'], 1)
        self.assertEqual(result['mspt']['max'], 101)
        self.assertEqual(result['measuredSeconds'], 0.999999999)
        self.assertEqual(analyze(self.path, 1)['max_mspt'], 200)

    def test_incomplete_footer_is_diagnostic_only(self):
        for footer, dropped in (('', None), ('# dropped=2', 2)):
            with self.subTest(footer=footer):
                self.ticks([(0, 5), (1_000_000_000, 7)], footer)
                self.assertEqual(self.cli()['dropped'], dropped)
                with self.assertRaises(ValueError):
                    analyze(self.path, 1)

    def test_malformed_or_nonfinal_footer_is_not_a_success(self):
        for footer in ('# dropped=bogus', '# dropped=0\n# dropped=0', '# dropped=0\n3,9999,1'):
            with self.subTest(footer=footer):
                self.ticks([(0, 1), (1, 2)], footer)
                self.cli(valid=False)
                with self.assertRaises(ValueError):
                    analyze(self.path, 1)

    def test_invalid_samples_are_rejected(self):
        for rows in ([], [(0, 1)], [(1, 1), (1, 2)], [(2, 1), (1, 2)],
                     [(0, 'NaN'), (1, 1)], [(0, -1), (1, 1)], [(0, 1), (1, '')]):
            with self.subTest(rows=rows):
                self.ticks(rows)
                self.cli(valid=False)
                with self.assertRaises(ValueError):
                    analyze(self.path, 1)

    def test_too_short_for_paired_run(self):
        self.ticks([(0, 1), (2_999_999_999, 2)])
        with self.assertRaises(ValueError):
            analyze(self.path, 5)

    def events(self, rows):
        self.path.write_text(''.join(json.dumps(row) + '\n' for row in rows), encoding='utf8')
        return self.path

    @staticmethod
    def bot(event, time, username='A', **details):
        return dict(event=event, elapsedMs=time, username=username, **details)

    def test_timely_replies_only_and_respawn(self):
        event = self.bot
        rows = [event('spawn', 50), event('spawn', 60, 'B'), event('game_rtt', 4999, rttMs=999),
                event('game_rtt', 5000, rttMs=8), event('spawn', 5300), event('probe_timeout', 5400),
                event('game_rtt_late', 5600, rttMs=8000), event('game_rtt', 10000, 'B', rttMs=2),
                event('stop', 10000, reason='duration')]
        self.assertEqual(analyze_bots(self.events(rows), 5, 2),
                         dict(samples=2, timeouts=1, p50_ms=2, p95_ms=8, p99_ms=8))

    def test_incomplete_bot_runs_rejected(self):
        event = self.bot
        spawn = event('spawn', 100)
        reply = event('game_rtt', 6000, rttMs=10)
        stop = event('stop', 10000, reason='duration')
        for rows in ([spawn, reply], [spawn, stop], [spawn, reply, stop, stop],
                     [spawn, reply, event('stop', 10000, reason='signal')],
                     [event('spawn', 5001), reply, stop], [reply, stop],
                     [spawn, event('game_rtt', 6000, rttMs=-1), stop],
                     [spawn, reply, event('stop', math.nan, reason='duration')],
                     [spawn, reply, event('disconnect', 6500), stop]):
            with self.subTest(rows=rows), self.assertRaises(RuntimeError):
                analyze_bots(self.events(rows), 5, 1)
        with self.assertRaises(RuntimeError):
            analyze_bots(self.events([spawn, reply, stop]), 5, 2)

    @staticmethod
    def resource(timestamp, cpu, working=10, committed=11):
        return dict(monotonic=timestamp, server_cpu_seconds=cpu,
                    server_working_set_bytes=working, server_commit_bytes=committed)

    def test_resource_window_and_interval_average(self):
        entry = self.resource
        rows = [entry(0, 0, 1000, 2000), entry(2, 100), entry(4, 101, 20), entry(6, 104, 12, 90)]
        self.assertEqual(analyze_resources(self.events(rows), 4),
                         dict(mean_cpu_percent_one_core=100, max_working_set_bytes=20, max_commit_bytes=90))

    def test_resource_gaps_and_invalid_counters(self):
        entry = self.resource
        for rows in ([], [entry(1, 1)], [entry(1, 3), entry(1, 4)], [entry(1, 3), entry(17, 4)],
                     [entry(1, 4), entry(2, 3)], [entry(0, 1), entry(1, 2, -10)],
                     [entry(1, 2), entry(math.nan, 3)]):
            with self.subTest(rows=rows), self.assertRaises(RuntimeError):
                analyze_resources(self.events(rows), 30)


if __name__ == '__main__':
    unittest.main()
