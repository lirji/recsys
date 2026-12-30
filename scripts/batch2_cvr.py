"""10/11 在双来源生成的样本上逐行重算，再训练合成 DFM 并验证两种装配。"""
import argparse
import csv
import json
import math
import os
from pathlib import Path
import subprocess


def audit(samples):
    with (samples / 'samples.csv').open(newline='') as stream:
        rows = list(csv.DictReader(stream))
    links = (samples / 'lineage.jsonl').read_text().splitlines()
    if len(rows) != 12000 or len(links) != len(rows):
        raise ValueError('预期 12000 条点击与一一对应的血缘')
    for i, (row, line) in enumerate(zip(rows, links), 1):
        split = 'train' if i <= 8000 else 'valid'
        converted = i % 4 == 0
        delay = (i % 3600 + 1) / 86400 if converted else -1
        category = 'only-valid' if split == 'valid' and i % 7 == 0 else 'group' + str(i % 3)
        if (json.loads(line) != [2*i, 2*i+1 if converted else '', 'v1', split]
                or (row['split'], row['category']) != (split, category)
                or int(row['user_id']) != i or int(row['item_id']) != 1+i%251
                or int(row['converted']) != converted or float(row['elapsed_days']) != 1
                or not math.isclose(float(row['delay_days']), delay, abs_tol=1e-12)):
            raise ValueError(f'血缘、归因或特征错误，行号 {i}')


if __name__ == '__main__':
    from check_local_cvr import check, ROOT
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    revision = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    check(args.output.resolve(), revision, True, expanded=True)
