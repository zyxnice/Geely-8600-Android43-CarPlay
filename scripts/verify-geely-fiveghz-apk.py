"""5GHz candidate gate against a same-path 45 APK: old assets/native bytes must stay identical."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import zipfile


def verify(apk, baseline):
    spec = importlib.util.spec_from_file_location('forensics_gate', Path(__file__).with_name('verify-geely-forensics-apk.py'))
    gate = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(gate)
    errors = []
    protected = []
    profiles = []
    helper_path = 'assets/geely-fiveghz/helper.dex'
    with zipfile.ZipFile(apk) as candidate, zipfile.ZipFile(baseline) as previous:
        new_names = set(candidate.namelist())
        old_names = set(previous.namelist())
        if len(new_names) != len(candidate.namelist()):
            errors.append('duplicate ZIP entries')
        for name in sorted(old_names):
            if name.startswith('META-INF/') or name.endswith('/'):
                continue
            if name not in new_names:
                errors.append('missing:' + name)
                continue
            if name.startswith(('lib/', 'assets/')):
                before, after = previous.read(name), candidate.read(name)
                if name in gate.DERIVED_PROFILES:
                    if not before or not after or before[:8] != after[:8]:
                        errors.append('profile header:' + name)
                    profiles.append(name)
                else:
                    if before != after:
                        errors.append('changed protected:' + name)
                    protected.append(name)
        added = sorted(name for name in new_names - old_names if not name.startswith('META-INF/') and not name.endswith('/'))
        if added != [helper_path]:
            errors.append('unexpected additions:' + repr(added))
        if [name for name in new_names if name.endswith('.dex') and not name.startswith('assets/')] != ['classes.dex']:
            errors.append('main dex must remain single')
        for name in ['classes.dex', helper_path]:
            if name not in new_names or candidate.read(name)[:8] != b'dex\n035\0':
                errors.append('not DEX035:' + name)
        if helper_path in new_names:
            classes = gate.dex_classes(candidate.read(helper_path))
            allowed = ('Lcom/shilapi/xcertplay/compat/GeelyFiveGhzHelper', 'Lcom/shilapi/xcertplay/compat/GeelyFiveGhzPolicy')
            for prefix in allowed:
                if prefix + ';' not in classes:
                    errors.append('missing helper entry class:' + prefix)
            if not classes or any(not any(name == prefix + ';' or name.startswith(prefix + '$') for prefix in allowed) for name in classes):
                errors.append('helper class scope:' + repr(classes))
            else:
                classes = sorted(classes)
        else:
            classes = []
    return {'pass': not errors, 'errors': errors, 'protected_count': len(protected), 'protected': protected,
            'profiles': profiles, 'added': added, 'helper_classes': classes,
            'sha256': hashlib.sha256(Path(apk).read_bytes()).hexdigest(), 'bytes': Path(apk).stat().st_size,
            'baseline_sha256': hashlib.sha256(Path(baseline).read_bytes()).hexdigest()}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', required=True)
    parser.add_argument('--baseline-apk', required=True)
    parser.add_argument('--report', required=True)
    args = parser.parse_args()
    report = verify(args.apk, args.baseline_apk)
    Path(args.report).write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(report, indent=2))
    raise SystemExit(0 if report['pass'] else 1)
