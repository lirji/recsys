#!/usr/bin/env python3
"""仅创建独立图搜的合成图案与测试物品号映射，不读取文件夹、真实图片或外部 URL。"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import time


def build(scope, dataset, items, total, lifetime, now):
    if not re.fullmatch(r"[a-zA-Z0-9_-]{1,48}", scope) or not re.fullmatch(r"[0-9a-f]{64}", dataset):
        raise ValueError("范围或语料标识不符")
    if not 2 <= len(items) <= min(total, 4) or len(set(items)) != len(items) or total > 2147483647:
        raise ValueError("需提供两至四件不同的已批准测试物品")
    if any(item < 1 or item > 2 ** 63 - 1 for item in items) or not 1 <= lifetime <= 1440:
        raise ValueError("编号越界或超出单日演练时限")
    return dict(schema=1, scope=scope, dataset=dataset, source="SYNTHETIC_ONLY", space="lab-rgb-16x16-l2-v1",
                intended=len(items), catalogSize=total, expiresAt=now + 60000 * lifetime,
                slots=[dict(itemId=i, pattern=p) for i, p in zip(items, ("SEA", "SUN", "HILL", "DUSK"))])


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--scope", required=True)
    parser.add_argument("--dataset", required=True)
    parser.add_argument("--items", type=int, nargs="+", required=True)
    parser.add_argument("--catalog-size", type=int, required=True)
    parser.add_argument("--minutes", type=int, default=60)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    manifest = build(args.scope, args.dataset, args.items, args.catalog_size, args.minutes, int(time.time() * 1000))
    data = json.dumps(manifest, separators=(",", ":"), sort_keys=True).encode()
    with args.output.open("xb") as f:
        f.write(data)
    print(hashlib.sha256(data).hexdigest())
