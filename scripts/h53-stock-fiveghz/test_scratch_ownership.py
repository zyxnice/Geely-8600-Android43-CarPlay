#!/usr/bin/env python3
"""Regression: running the host suite must preserve pre-existing OUT/_scratch and its input.

Only creates and cleans its own TemporaryDirectory. Never runs the suite on the supplied original.
"""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--original', required=True, help='Read-only exact H53 netd baseline')
    parser.add_argument('--harness', default=str(Path(__file__).with_name('test_netd5ghz.py')))
    args = parser.parse_args()
    original = Path(args.original).read_bytes()
    digest = hashlib.sha256(original).hexdigest()
    if digest != '0159a6954584f35596ef1657cdef48680d18c8f90d6728bce6ff9c0894ac6454':
        raise SystemExit('REFUSE: expected exact H53 baseline')
    with tempfile.TemporaryDirectory(prefix='netd5ghz-scratch-regression-') as directory:
        output = Path(directory) / 'output'
        existing = output / '_scratch'
        existing.mkdir(parents=True)
        copied_input = existing / 'input-netd'
        copied_input.write_bytes(original)
        sentinel = existing / 'foreign-sentinel.txt'
        sentinel.write_bytes(b'pre-existing caller file: preserve me\n')
        process = subprocess.run(
            [sys.executable, '-B', str(Path(args.harness).resolve()), str(copied_input), str(output)],
            capture_output=True, text=True, timeout=90,
        )
        checks = {
            'harness_completed': process.returncode == 0,
            'input_preserved': copied_input.is_file() and copied_input.read_bytes() == original,
            'foreign_file_preserved': sentinel.is_file() and sentinel.read_bytes() == b'pre-existing caller file: preserve me\n',
        }
        result = {'pass': all(checks.values()), 'checks': checks, 'harness_exit': process.returncode,
                  'harness_stdout_tail': process.stdout[-350:], 'harness_stderr_tail': process.stderr[-500:]}
        print(json.dumps(result, indent=2))
        return 0 if result['pass'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
