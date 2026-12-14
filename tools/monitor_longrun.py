#!/usr/bin/env python3
"""Create local reports when a guarded long-running benchmark finishes."""
import ctypes
import json
from pathlib import Path
import tempfile
import sys
import time

ROOT = Path(__file__).resolve().parent.parent
BENCH = ROOT / 'bench'
DIST = ROOT / 'dist'

sys.path.insert(0, str(BENCH))
from analyze_pairs import load_suite, summarize
from longrun import STAGES, run_directory


def running(pid):
    kernel = ctypes.windll.kernel32
    kernel.OpenProcess.restype = ctypes.c_void_p
    handle = kernel.OpenProcess(0x1000, False, pid)
    if not handle:
        return False
    try:
        code = ctypes.c_ulong()
        return bool(kernel.GetExitCodeProcess(ctypes.c_void_p(handle), ctypes.byref(code))) and code.value == 259
    finally:
        kernel.CloseHandle(ctypes.c_void_p(handle))


def publish(path, report):
    text = json.dumps(report, indent=2, allow_nan=False) + '\n'
    with tempfile.NamedTemporaryFile('w', dir=path.parent, delete=False, encoding='utf8') as out:
        out.write(text)
    Path(out.name).replace(path)


def monitor(pid, paired):
    directory = run_directory(BENCH, paired.parent.name)
    if paired.resolve() != (directory / 'paired').resolve():
        raise ValueError('Expected bench/suite-runs/<longrun-id>/paired from this checkout')
    run_id = directory.name
    status_path = directory / 'status.json'
    output = DIST / 'longrun' / run_id
    stages = list(STAGES)
    written = []
    candidate = inputs = None
    while True:
        status = json.loads(status_path.read_text(encoding='utf8'))
        if status['longrun_id'] != run_id or status['supervisor_pid'] != pid:
            raise ValueError('Supervisor PID or run ID does not match; no reports written for this status')
        output.mkdir(parents=True, exist_ok=True)
        state = status['stage']
        try:
            if state == 'completed':
                finished = len(stages)
            elif state == 'failed':
                raise ValueError('Benchmark supervisor failed')
            else:
                current, step = state.rsplit('-', 1)
                if step not in ('running', 'failed') or current not in STAGES:
                    raise ValueError('Invalid benchmark state')
                finished = stages.index(current)
            if finished < len(written):
                raise ValueError('Supervisor stage moved backwards')
            # Only an exited, successful subprocess is eligible. Never search
            # sibling runs, even if the requested stage has no result file.
            for stage in stages[len(written):finished]:
                suite = directory / stage
                args, rows, hashes = load_suite(suite, run_id, stage)
                manifest = json.loads((suite / 'inputs.json').read_text(encoding='utf8'))
                if not manifest or not isinstance(manifest, dict):
                    raise ValueError('Missing fixture manifest')
                if stage == 'paired':
                    inputs, candidate = manifest, hashes['yunqi']
                    report = summarize(args, rows)
                    report.update(longrun_id=run_id, jar_sha256=hashes)
                    name = 'benchmark'
                else:
                    if inputs != manifest or candidate != hashes['yunqi']:
                        raise ValueError(f'{stage}: fixture or candidate changed since the paired run')
                    report, name = rows[0], stage
                publish(output / f'{name}-report.json', report)
                written.append(stage)
            if state.endswith('-failed'):
                raise ValueError(f'Benchmark stopped at {state}')
            if state == 'completed':
                publish(output / 'status.json', dict(status, reports=written))
                return 0
            if not running(pid):
                # A final status may have been committed just after our read.
                if status != json.loads(status_path.read_text(encoding='utf8')):
                    continue
                raise ValueError('Supervisor exited before completing all stages')
        except (OSError, ValueError, TypeError, KeyError) as exc:
            publish(output / 'status.json', dict(status, stage='incomplete', reports=written, error=str(exc)))
            raise
        time.sleep(20)


def main():
    if len(sys.argv) != 3:
        raise SystemExit('Usage: monitor_longrun.py <supervisor-pid> <paired-suite-directory>')
    try:
        return monitor(int(sys.argv[1]), Path(sys.argv[2]))
    except (OSError, ValueError, TypeError, KeyError) as exc:
        raise SystemExit(f'Incomplete benchmark: {exc}') from exc


if __name__ == '__main__':
    raise SystemExit(main())
