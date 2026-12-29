#!/usr/bin/env python3
"""为本地冻结快照构造独立词典与确定性标签，用同词族配对重采样汇总四路实测结果。"""
import argparse
import csv
import hashlib
import io
import json
import math
from pathlib import Path
import random
from statistics import mean

MOVIES_SHA = "5a5f32dd9bb3797b8e728a1b98958789d2b13f294a69fdfbc5727f8a9611aa07"
DATA = "30475b0983e793953d9cc179b3d1898509f5d43bea59a42acb01e19963810bf8"
# 中文均是合成标识，仅用于检索规则验证，不声称为目录中电影的真实译名。
ALIASES = {1: ("海岸灯塔 (1995)", "海岸燈塔", "haiandengta", "hadt"),
           2: ("海岸灯塔 (2002)", "远方海岸", "yuanfanghaian", "yfha"),
           6: ("春日来信", "春日來信", "chunrilaixin", "crlx"),
           10: ("山河故园", "山河故園", "shanheguyuan", "shgy"),
           32: ("第十二站", "第12站", "dishierzhan", "dsez"),
           47: ("月色归航", "月色歸航", "yueseguihang", "ysgh"),
           318: ("稻田里的火车", "稻田裡的火車", "daotianlidehuoche", "dtldhc"),
           364: ("青石长街", "青石長街", "qingshichangjie", "qscj")}
KINDS = ("translation", "alias", "pinyin", "initials")
ARMS = ("english", "lexical", "semantic", "fusion", "rerank")


def require(ok):
    if not ok:
        raise ValueError("隔离搜索验收输入不符")


def dump(directory, obj):
    raw = json.dumps(obj, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode()
    digest = hashlib.sha256(raw).hexdigest()
    with (directory / (digest + ".json")).open("xb") as f:
        f.write(raw)
    return digest


def prepare(file, out):
    require(file.is_file() and not file.is_symlink() and file.stat().st_size <= 2 * 1024 * 1024)
    raw = file.read_bytes()
    require(hashlib.sha256(raw).hexdigest() == MOVIES_SHA)
    out.mkdir(mode=0o700, parents=True, exist_ok=False)
    docs, holdout, excluded = [], [], []
    for row in csv.DictReader(io.StringIO(raw.decode("utf8"))):
        item, title = int(row["movieId"]), row["title"].strip()
        if not 1 <= len(title.encode("utf-16-le")) // 2 <= 128:
            excluded.append(item)
            continue
        words = [dict(kind="title", locale="en", text=title, reference="ml-small", suggest=True)]
        if item in ALIASES:
            for k, text in zip(KINDS, ALIASES[item]):
                words.append(dict(kind=k, locale="zh", text=text, reference="synthetic-lab", suggest=k in KINDS[:2]))
        docs.append(dict(itemId=item, deleted=False, words=words))
        if item in {1, 2, 3, 6, 10, 32, 47, 50, 110, 150, 260, 296, 318, 356, 364, 480, 527, 588, 589,
                    593, 595, 780, 858, 912, 1196, 1265, 1704, 2571, 2959, 4993, 6377, 7153, 79132, 109487}:
            holdout.append(("en-exact", title, [item], str(item)))
    require(len(docs) == 9740 and sorted(excluded) == [95165, 95965])
    for item, words in ALIASES.items():
        for group, query in zip(("zh-title", "zh-variant", "pinyin", "initials"), words):
            holdout.append((group, query, [item], str(item)))
    holdout += [("ambiguous", "海岸灯塔", [1, 2], "1"), ("numeric", "第１２站", [32], "32"),
                ("tail", "稻田里", [318], "318"), ("tail", "青石长", [364], "364"),
                ("en-partial", "Interstellar", [109487], "109487"), ("en-partial", "Forrest Gump", [356], "356"),
                ("en-partial", "Apollo 13", [150], "150"), ("en-partial", "Finding Nemo", [6377], "6377"),
                ("spelling", "春日来兴", [6], "6"), ("spelling", "青石长阶", [364], "364"),
                ("negative", "稀有合成空词九万", [], "neg1"), ("negative", "海岸灯塔 (2018)", [], "neg2"),
                ("negative", "zzqxbtvvl", [], "neg3")]
    previous = "0" * 64
    batches = []
    for start in range(0, len(docs), 125):
        data = dict(key=dict(scope="local48", generation="searchlab1"), dataset=DATA, approval="synthetic-lab",
                    revision=len(batches) + 1, previous=previous, documents=docs[start:start + 125])
        previous = dump(out, data)
        batches.append(previous)
    chain = dump(out, dict(schema=1, batches=batches))
    queries = dump(out, [dict(group=g, query=q, truth=t, family=f) for g, q, t, f in holdout])
    print(json.dumps(dict(chain=chain, final=previous, queries=queries, batches=len(batches), excluded=excluded)))


def metrics(row, arm):
    truth = set(row["truth"])
    actual = row[arm]["ids"][:10]
    require(len(set(actual)) == len(actual))
    gains = [1.0 / math.log2(i + 2) for i, value in enumerate(actual) if value in truth]
    ideal = sum(1.0 / math.log2(i + 2) for i in range(min(10, len(truth))))
    first = next((1.0 / (i + 1) for i, value in enumerate(actual) if value in truth), 0.0)
    return dict(ndcg10=sum(gains) / ideal if ideal else None, mrr10=first if ideal else None,
                recall10=len(gains) / len(truth) if truth else None, zero=float(not actual),
                us=row[arm]["us"])


def summarize(path):
    rows = json.loads(path.read_text())
    require(len(rows) == 79 and all(len(r[a]["ids"]) <= 100 and r[a]["us"] >= 0 for r in rows for a in ARMS))
    families = sorted({r["family"] for r in rows})
    scores = {arm: [metrics(r, arm) for r in rows] for arm in ARMS}
    summary = {}
    for group in ["all", "positive", *sorted({r["group"] for r in rows})]:
        chosen = [i for i, r in enumerate(rows) if group == "all" or group == r["group"]
                  or (group == "positive" and r["truth"])]
        found = {"n": len(chosen)}
        for arm in ARMS:
            data = [scores[arm][i] for i in chosen]
            values = sorted(d["us"] for d in data)
            metric = {k: round(mean(d[k] for d in data if d[k] is not None), 6)
                      for k in ("ndcg10", "mrr10", "recall10", "zero") if any(d[k] is not None for d in data)}
            for p in (50, 95, 99):
                metric["p%dms" % p] = values[math.ceil(len(values) * p / 100) - 1] / 1000
            found[arm] = metric
        summary[group] = found
    rng = random.Random(91)
    values = {f: [i for i, row in enumerate(rows) if row["family"] == f and row["truth"]] for f in families}
    deltas = {}
    for a, b in (("lexical", "semantic"), ("lexical", "fusion"), ("fusion", "rerank")):
        draws = []
        for _ in range(2000):
            sample = [i for f in rng.choices(families, k=len(families)) for i in values[f]]
            draws.append(mean(scores[b][i]["ndcg10"] - scores[a][i]["ndcg10"] for i in sample))
        draws.sort()
        base, end = summary["positive"][a]["ndcg10"], summary["positive"][b]["ndcg10"]
        deltas[b + "-" + a] = dict(delta=round(end - base, 6), relative=round(end / base - 1, 6) if base else None,
                                   ci95=[round(draws[49], 6), round(draws[1949], 6)])
    print(json.dumps(dict(state="DIAGNOSTIC_ONLY", groups=summary, pairedByFamily=deltas), indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="cmd", required=True)
    gen = commands.add_parser("prepare")
    gen.add_argument("movies", type=Path)
    gen.add_argument("out", type=Path)
    commands.add_parser("summary").add_argument("input", type=Path)
    args = parser.parse_args()
    if args.cmd == "prepare":
        prepare(args.movies, args.out)
    else:
        summarize(args.input)
