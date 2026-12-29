#!/usr/bin/env python3
"""核对同一隔离进程搜索评分前后的 Prometheus 文本。无写入、无网络请求。"""
import argparse
import hashlib
import json
import math
from pathlib import Path
import re

PREFIX = "recsys_ad_"
CVR = PREFIX + "cvr_candidate_total"
UPLIFT = PREFIX + "uplift_candidate_total"


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def counters(text):
    result = {}
    for line in text.splitlines():
        if not line.startswith((CVR + "{", UPLIFT + "{")):
            continue
        name, rest = line.split("{", 1)
        tags, value = rest.split("}", 1)
        labels = re.findall(r'([a-zA-Z_][a-zA-Z0-9_]*)="([^"]*)"', tags)
        count = float(value.split()[0])
        key = (name, tuple(sorted(labels)))
        require(len(dict(labels)) == len(labels) and key not in result
                and math.isfinite(count) and count >= 0 and count.is_integer(), "指标重复或计数异常")
        result[key] = int(count)
    return result


def verify(before, after, mode, bundle, collection, uplift, expected):
    old = counters(before)
    new = counters(after)
    require(expected > 0 and old.keys() <= new.keys(), "缺指标或进程发生切换")
    supplier = {"grpc": "recsys-ad-serving", "in-process": "recsys-rec-engine"}[mode]
    counts = {CVR: 0, UPLIFT: 0}
    for key, current in new.items():
        delta = current - old.get(key, 0)
        require(delta >= 0, "计数器重置")
        if not delta:
            continue
        name, pairs = key
        labels = dict(pairs)
        if name == CVR:
            if labels["scope"] == "sandbox":
                continue
            require(labels["scope"] == "search" and labels["supplier"] == supplier
                    and labels["collection"] == collection and labels["uplift"] == uplift
                    and labels["bundle"] == bundle, "评分进程、模型版本或开关不符")
            if bundle == "none":
                require(labels["reason"] == "disabled" and labels["source"] in ("rank", "default"), "关闭态不符")
            else:
                require(labels["reason"] == "none" and labels["source"] == "dfm", "出现 DFM 回退")
        else:
            require(labels["mode"] == ("used" if uplift == "true" else "disabled"), "uplift 状态不符")
        counts[name] += delta
    require(counts[CVR] == counts[UPLIFT] == expected, "实际评分候选数不符")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("before", type=Path)
    parser.add_argument("after", type=Path)
    parser.add_argument("--mode", choices=("grpc", "in-process"), required=True)
    parser.add_argument("--bundle", required=True, help="获批清单 SHA-256，关闭时填 none")
    parser.add_argument("--manifest", type=Path)
    parser.add_argument("--collection", choices=("true", "false"), required=True)
    parser.add_argument("--uplift", choices=("true", "false"), required=True)
    parser.add_argument("--candidates", type=int, required=True)
    args = parser.parse_args()
    if args.bundle != "none":
        require(args.manifest is not None, "启用 DFM 必须提供获批清单")
        raw = args.manifest.read_bytes()
        require(hashlib.sha256(raw).hexdigest() == args.bundle and json.loads(raw)["mode"] == "APPROVED",
                "清单摘要或审批状态不符")
    verify(args.before.read_text(), args.after.read_text(), args.mode, args.bundle,
           args.collection, args.uplift, args.candidates)
    print("隔离搜索评分对照通过" if args.bundle != "none" else "关闭态核对通过，未验收 DFM")


if __name__ == "__main__":
    main()
