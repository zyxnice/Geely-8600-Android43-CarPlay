#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Read complete H53 limit evidence segments from one local directory, without network access."""

import re
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

ZONE = timezone(timedelta(hours=8))
MASK = re.compile(r"(\d{1,3}),(\d{1,3}),(\d{1,2}),([0-9a-f]{96})")


def read(path):
    rows = path.read_text(encoding="utf-8").splitlines()
    if (len(rows) < 4 or rows[0] != "DiPlay navigation diagnostics"
            or not rows[2].startswith("GEELY_LIMIT unverified ")
            or rows[-1] != f"endOfReport lines={len(rows) - 3}"):
        raise ValueError("内容不完整")
    head = dict(item.split("=", 1) for item in (rows[1].split() + rows[2].split()[2:]))
    key = tuple(int(head[name]) for name in ("channelStartEpochMs", "startNs", "channel", "part"))
    return key, head, rows[3:-1]


def render(key, head, rows):
    epoch, start, channel, part = key
    print(f"通道 {channel} 起点 {start} 路线 {head['route']} 分段 {part} "
          f"{head['reason']} 舍弃 {head['droppedLines']} 条")
    print(f"本路线累计 AVC={head.get('avcSeen', '?')} 关键帧={head.get('idrSeen', '?')} "
          f"编码档次={head.get('avcProfile', '?')}")
    decoded = unavailable = signs = 0
    for row in rows:
        if " state=" in row:
            continue
        ns = int(re.search(r"\bns=(-?\d+)", row)[1])
        when = datetime.fromtimestamp((epoch + (ns - start) / 1e6) / 1000, ZONE)
        stamp = when.strftime("%m-%d %H:%M:%S.%f")[:-3]
        if not row.startswith("visual "):
            print(stamp, row)
            continue
        if "unavailable" in row:
            unavailable += 1
            print(stamp, row)
            continue
        decoded += 1
        for x, y, diameter, mask in MASK.findall(row):
            signs += 1
            print(stamp, f"红圈候选，中心 ({x},{y})，直径 {diameter}，类型待核对")
            for i in range(0, 96, 6):
                bits = format(int(mask[i:i+6], 16), "024b")
                print(bits.replace("0", "  ").replace("1", "##"))
    print(f"画面解码 {decoded} 次，失败 {unavailable} 次，红圈候选 {signs} 个")
    if not decoded:
        print("本段缺少可用画面，无法判断是否出现限速牌。")


def main(root):
    print("北京时间估算值。所有候选均待核对，禁止据此设置 HUD 或判断实际限速。")
    segments = {}
    failed = False
    for path in sorted(root.glob("DiPlay-诊断报告-限速-*.txt")):
        try:
            key, head, rows = read(path)
            if key in segments and segments[key] != (head, rows):
                raise ValueError("分段冲突")
            segments[key] = head, rows
        except (ValueError, KeyError, OSError) as exc:
            print(path.name, "跳过", exc)
            failed = True
    if not segments:
        sys.exit("无完整限速分段")
    previous = {}
    last_reason = {}
    for key in sorted(segments):
        session = key[:3]
        if key[3] != previous.get(session, 0) + 1:
            print("注意，前面有分段缺失。")
            failed = True
        previous[session] = key[3]
        last_reason[session] = segments[key][0].get("reason")
        try:
            render(key, *segments[key])
        except (KeyError, TypeError, ValueError, OSError, OverflowError) as exc:
            print("分段数据异常", exc)
            failed = True
    for session, reason in last_reason.items():
        if reason == "limit-checkpoint":
            print("通道起点", session[1], "未见结束分段，最后一段可能缺失。")
            failed = True
    return int(failed)


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("用法 python scripts/read_limit_reports.py 报告目录")
    sys.exit(main(Path(sys.argv[1])))
