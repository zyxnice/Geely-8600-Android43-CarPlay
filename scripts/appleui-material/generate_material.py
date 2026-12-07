#!/usr/bin/env python3
"""Regenerate the DiPlay B (approved mac-b-refined) material assets from the approved glass.js.

Standard library only. Uses the locally installed Google Chrome in headless mode with the same
flags as the approved design's checks (headless=new, disable-gpu, device scale 1). The approved
glass.js is copied here byte-for-byte; its SHA-256 is verified before running.

Outputs (lossless PNG written by this script from the raw canvas bytes):
  common/src/main/res/drawable-nodpi/diplay_env_1920x590.png   environment (content layer), opaque RGB
  common/src/main/res/drawable-nodpi/diplay_env_1920x720.png
  common/src/test/resources/appleui/glass-*.png                 renderGlass goldens (RGBA) for the
                                                                Kotlin port's pixel test
  scripts/appleui-material/MANIFEST.json                        SHA-256 of every input and output

Usage:  python3 -I scripts/appleui-material/generate_material.py [--chrome PATH]
Only the glass surfaces are computed at runtime on the device; the environment is shipped.
"""
import argparse
import base64
import hashlib
import json
import os
import re
import struct
import subprocess
import sys
import tempfile
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, '..', '..'))
GLASS_JS_SHA256 = '34396f0b1e6916f184f57d3b43a618b8da7c3c39de1b50624be0329475474092'
DEFAULT_CHROME = '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'
RES = os.path.join(ROOT, 'common', 'src', 'main', 'res', 'drawable-nodpi')
GOLDEN = os.path.join(ROOT, 'common', 'src', 'test', 'resources', 'appleui')

# (variant, canvas height, x, y, w, h, radius) in design px of the 1920-wide app canvas.
# Rects follow the approved layout at 1920x590 (body top 104, left column 400, gap 24, tabs at 768,18).
GOLDENS = [
    ('tile', 590, 32, 104, 400, 223, 32),
    ('tileOn', 590, 32, 343, 400, 223, 32),
    ('control', 590, 768, 18, 384, 64, 32),
    ('sidebar', 590, 32, 104, 400, 462, 32),
    ('panel', 590, 1100, 150, 300, 200, 32),
    ('sheet', 720, 900, 200, 320, 220, 34),
]


def sha256(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for block in iter(lambda: f.read(1 << 20), b''):
            h.update(block)
    return h.hexdigest()


def write_png(path, w, h, channels, raw):
    color_type = {3: 2, 4: 6}[channels]
    stride = w * channels
    rows = b''.join(b'\x00' + raw[y * stride:(y + 1) * stride] for y in range(h))

    def chunk(tag, body):
        return struct.pack('>I', len(body)) + tag + body + struct.pack('>I', zlib.crc32(tag + body) & 0xffffffff)

    data = b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', w, h, 8, color_type, 0, 0, 0)) \
        + chunk(b'IDAT', zlib.compress(rows, 9)) + chunk(b'IEND', b'')
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, 'wb') as f:
        f.write(data)


def run(chrome, query):
    page = 'file://' + os.path.join(HERE, 'material.html') + '?' + query
    with tempfile.TemporaryDirectory(prefix='appleui-material-') as profile:
        out = subprocess.run([chrome, '--headless=new', '--disable-gpu', '--hide-scrollbars', '--no-first-run',
                              '--no-default-browser-check', '--force-device-scale-factor=1',
                              '--allow-file-access-from-files', f'--user-data-dir={profile}',
                              '--virtual-time-budget=120000', '--dump-dom', page],
                             capture_output=True, text=True, timeout=600)
    m = re.search(r'<pre id="out">(.*?)</pre>', out.stdout, re.S)
    if not m or not m.group(1).strip():
        sys.exit(f'no output for {query}: {out.stderr[-800:]}')
    obj = json.loads(m.group(1).replace('&quot;', '"').replace('&amp;', '&'))
    raw = base64.b64decode(obj['data'])
    assert len(raw) == obj['w'] * obj['h'] * obj['channels'], 'size mismatch'
    return obj['w'], obj['h'], obj['channels'], raw


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--chrome', default=DEFAULT_CHROME)
    a = ap.parse_args()
    glass = os.path.join(HERE, 'glass.js')
    if sha256(glass) != GLASS_JS_SHA256:
        sys.exit('glass.js differs from the approved mac-b-refined glass.js')
    manifest = {'inputs': {'scripts/appleui-material/glass.js': GLASS_JS_SHA256,
                           'scripts/appleui-material/material.html': sha256(os.path.join(HERE, 'material.html'))},
                'chrome': subprocess.run([a.chrome, '--version'], capture_output=True, text=True).stdout.strip(),
                'outputs': {}}
    for h in (590, 720):
        w, hh, c, raw = run(a.chrome, f'mode=env&W=1920&H={h}')
        path = os.path.join(RES, f'diplay_env_1920x{h}.png')
        write_png(path, w, hh, c, raw)
        manifest['outputs'][os.path.relpath(path, ROOT)] = sha256(path)
    for variant, h, x, y, w, gh, r in GOLDENS:
        gw, ghh, c, raw = run(a.chrome, f'mode=glass&W=1920&H={h}&variant={variant}&x={x}&y={y}&w={w}&h={gh}&r={r}')
        path = os.path.join(GOLDEN, f'glass-{variant}-{h}-{x}_{y}_{w}_{gh}_{r}.png')
        write_png(path, gw, ghh, c, raw)
        manifest['outputs'][os.path.relpath(path, ROOT)] = sha256(path)
    with open(os.path.join(HERE, 'MANIFEST.json'), 'w') as f:
        json.dump(manifest, f, indent=2, sort_keys=True)
        f.write('\n')
    print(json.dumps(manifest, indent=2, sort_keys=True))


if __name__ == '__main__':
    main()
