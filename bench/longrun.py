#!/usr/bin/env python3
"""Run the formal paired suite, followed by a guarded 24-hour soak."""
import datetime as dt
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import uuid

BENCH = Path(__file__).resolve().parent
STAGES = {
    'paired': dict(smoke=False, pairs=5, warmup=300, seconds=600, bots=5),
    'load-10': dict(smoke=True, pairs=1, warmup=60, seconds=180, bots=10),
    'load-25': dict(smoke=True, pairs=1, warmup=60, seconds=180, bots=25),
    'soak': dict(smoke=True, pairs=1, warmup=300, seconds=86400, bots=5),
}


def run_directory(bench, run_id):
    if not re.fullmatch('[0-9a-f]{32}', run_id):
        raise ValueError('Invalid longrun ID')
    return bench / 'suite-runs' / run_id


def status(directory, stage, **extra):
    data = dict(longrun_id=directory.name, supervisor_pid=os.getpid(), stage=stage,
                updated_utc=dt.datetime.now(dt.timezone.utc).isoformat(), **extra)
    text = json.dumps(data, indent=2)
    # The global file is for discovery. Monitors only read their own run's status.
    for path in (directory / 'status.json', BENCH / 'longrun-status.json'):
        temporary = directory / 'status.tmp'
        temporary.write_text(text, encoding='utf8')
        temporary.replace(path)
    print(stage, directory, extra, flush=True)


def main():
    directory = run_directory(BENCH, uuid.uuid4().hex)
    directory.mkdir(parents=True, exist_ok=False)
    try:
        for stage, args in STAGES.items():
            status(directory, stage + '-running')
            command = [sys.executable, '-u', str(BENCH / 'paired.py'),
                       '--longrun-id', directory.name, '--stage', stage]
            for name, value in args.items():
                if name == 'smoke':
                    if value:
                        command.append('--smoke')
                else:
                    command.extend(['--' + name, str(value)])
            result = subprocess.run(command, cwd=BENCH.parent)
            if result.returncode:
                status(directory, stage + '-failed', returncode=result.returncode)
                return result.returncode
    except Exception as exc:
        status(directory, 'failed', error=str(exc))
        raise
    status(directory, 'completed')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
