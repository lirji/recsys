"""自然反馈 v2。校验只依赖标准库，训练时才加载 pandas。"""
import csv
import hashlib
import io
import json
import os
from pathlib import Path
import re
import stat

POLICY_SHA = "ddf85a6ad2517fc3861eb6a249174d1706f1474be572808888d7d4bcf8bd0f25"
BASIC = ["item_pop_norm", "item_avg_rating", "user_act_norm", "user_avg_rating", "user_cat_affinity"]
EXTENDED = BASIC + ["user_cat_cnt_norm", "user_cat_ratio", "item_rating_std"]
SEQ = ["seq_items", "seq_cats", "seq_len"]
RATING, INTERACTION, VISIBLE = "RATING_PROXY", "INTERACTION_PROXY", "VISIBLE_CLICK"
FILES = {RATING: "samples.csv", INTERACTION: "samples_mt.csv", VISIBLE: "visible.csv"}
MANIFEST = "samples.manifest.json"


def require(condition):
    if not condition:
        raise ValueError("反馈样本契约不匹配")


def feedback(action, value):
    require(action in ("IMPRESSION", "CLICK", "LIKE", "PLAY", "RATING"))
    weight = {"CLICK": 1, "LIKE": 2}.get(action, 0)
    if action == "RATING" and type(value) in (int, float) and 4 <= value <= 5:
        weight = value
    return action != "IMPRESSION", weight


def unique(pairs):
    obj = dict(pairs)
    require(len(obj) == len(pairs))
    return obj


def snapshot(path):
    path = Path(path).absolute()
    require(path.resolve(strict=True) == path and path.is_file())
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as stream:
        require(stat.S_ISREG(os.fstat(stream.fileno()).st_mode))
        return stream.read()


def sha(data):
    return hashlib.sha256(data).hexdigest()


def token(value):
    return isinstance(value, str) and re.fullmatch("[a-f0-9]{64}", value)


def identifier(value):
    require(re.fullmatch("[1-9][0-9]{0,18}", value) and int(value) < 2**63)


def columns(kind, dense):
    if kind == VISIBLE:
        return ["label_click", *BASIC, "split"]
    labels = ["label"] if kind == RATING else ["label_click", "label_like"]
    extra = [*SEQ, "position"] if kind == INTERACTION else []
    return [*labels, "user_id", "item_id", "category", *dense, *extra, "split"]


def load_samples(path, manifest_sha, allowed_kinds, required_columns):
    """计划固定样本路径和独立清单摘要。返回已核验字节，训练时不重新打开文件。"""
    path = Path(path)
    raw = snapshot(path.with_name(MANIFEST))
    require(sha(raw) == manifest_sha)
    m = json.loads(raw, object_pairs_hook=unique)
    require(type(m["schema"]) is int and m["schema"] == 2 and m["policy"] == "v2"
            and m["policySha"] == POLICY_SHA and m["playThreshold"] is None)
    require(token(m["datasetId"]) and re.fullmatch("[a-zA-Z0-9_.-]{1,64}", m["scope"]))
    require(all(type(m[k]) is int and -2**63 <= m[k] < 2**63 for k in ("seed", "splitAtMs", "cutoffMs")))
    require(0 < m["splitAtMs"] < m["cutoffMs"])
    kind, dense = m["kind"], m["denseOrder"]
    require(kind in FILES and kind in allowed_kinds and path.name == FILES[kind])
    if kind == VISIBLE:
        require(token(m["observationsSha"]) and m["source"] in ("SANDBOX", "VERIFIED_VISIBLE") and dense == BASIC)
    else:
        require(m["source"] in ("user_behavior", "behavior_log", "training_v1.published_rating") and "observationsSha" not in m)
    require(dense in (BASIC, EXTENDED) and m["sequenceOrder"] == (SEQ if kind == INTERACTION else []))
    expected = columns(kind, dense)
    require(m["columns"] == expected and set(required_columns) <= set(expected))
    data = snapshot(path)
    require(sha(data) == m["csvSha"] and b"\x00" not in data and b'"' not in data)
    reader = csv.reader(io.StringIO(data.decode("utf-8"), newline=""), strict=True)
    require(next(reader, None) == expected)
    totals = {"train": [0, 0], "valid": [0, 0]}
    for fields in reader:
        require(len(fields) == len(expected))
        row = dict(zip(expected, fields))
        part = row["split"]
        require(part in totals and (part == "valid" or not any(totals["valid"])))
        require(fields[0] in ("0", "1"))
        totals[part][int(fields[0])] += 1
        for key in dense:
            require(re.fullmatch(r"-?[0-9]+(?:\.[0-9]+)?(?:[Ee][+-]?[0-9]+)?", row[key])
                    and abs(float(row[key])) <= 3.402823466e38)
        if kind != VISIBLE:
            identifier(row["user_id"])
            identifier(row["item_id"])
            require(row["category"].strip() and "|" not in row["category"])
        if kind == INTERACTION:
            require(row["label_like"] in ("0", "1") and row["label_like"] <= fields[0] and row["position"] == "0")
            ids = row["seq_items"].split("|") if row["seq_items"] else []
            cats = row["seq_cats"].split("|") if row["seq_cats"] else []
            require(str(len(ids)) == row["seq_len"] and len(ids) == len(cats) and all(c.strip() for c in cats))
            for item in ids:
                identifier(item)
    require(set(m["counts"]) == set(totals) and any(map(sum, totals.values())))
    for part, (neg, pos) in totals.items():
        counts = m["counts"][part]
        require(set(counts) == {"rows", "positive", "negative", "excluded", "duplicates", "shortfall"})
        require(all(type(v) is int and v >= 0 for v in counts.values()))
        require((counts["rows"], counts["positive"], counts["negative"]) == (neg + pos, pos, neg))
    return m, data


def sample_path(default):
    return os.path.join(os.environ.get("RECSYS_SAMPLE_DIR", os.path.dirname(default)), os.path.basename(default))


def read_frame(path, kind, extended=None, **legacy):
    import pandas as pd
    root = os.getenv("RECSYS_SAMPLE_DIR")
    pin = os.getenv("RECSYS_SAMPLE_MANIFEST_SHA256")
    if root is None and pin is None and not any(
            os.path.lexists(Path(path).with_name(marker)) for marker in (MANIFEST, ".manifest.tmp")):
        return pd.read_csv(path, **legacy)
    require(root and pin and Path(root).is_absolute() and Path(path) == Path(root) / FILES[kind])
    manifest, data = load_samples(path, pin, {kind}, columns(kind, BASIC))
    if extended is not None:
        require(manifest["denseOrder"] == (EXTENDED if extended else BASIC))
    require(all(c["rows"] for c in manifest["counts"].values()))
    types = {"user_id": "int64", "item_id": "int64", "category": str}
    if kind == INTERACTION:
        types.update(seq_items=str, seq_cats=str)
    df = pd.read_csv(io.BytesIO(data), dtype=types, keep_default_na=False)
    df.attrs["feedback"] = {k: manifest[k] for k in ("policy", "policySha", "kind", "datasetId", "csvSha")}
    df.attrs["feedback"]["manifestSha"] = pin
    return df


def training_rows(df):
    return df[df["split"] == "train"] if "feedback" in df.attrs else df


def record_input(df, directory, trainer):
    if "feedback" in df.attrs:
        target = Path(directory) / (trainer + ".feedback.json")
        target.write_text(json.dumps(df.attrs["feedback"], sort_keys=True), encoding="utf-8")
