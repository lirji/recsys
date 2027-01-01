"""产生真实行为契约可读的独立输入，不连接 Kafka、Redis 或在线上报入口。"""
from collections import Counter, defaultdict
import csv
from datetime import datetime, timezone
import json

SOURCE = '6481a03d-37c1-4fc4-969c-e72e3fe1079b'
END = int(datetime(2026, 12, 31, 12, tzinfo=timezone.utc).timestamp() * 1000)


def records():
    """用用户键固定两个演练分区。重放使用原身份与原文字节，只有物理位置变化。"""
    offsets = [0, 0]
    for n in range(2000):
        user = str(72000129 + n % 100)
        item = str(73000001 + (n // 100 + n % 100) % 20) if n % 101 else '73009999'
        ts = END - 600000 + n * 300
        at = datetime.fromtimestamp(ts / 1000, timezone.utc).strftime('%Y-%m-%dT%H:%M:%S.%fZ')
        payload = dict(eventType='LegacyBehaviorAcceptedV1', schemaVersion=1,
                       sourceId=SOURCE, behaviorId=str(n + 1), eventId=f'{SOURCE}:user_behavior:{n+1}',
                       origin='BEHAVIOR_POST', priorPublication='NOT_ATTEMPTED', capturedAt=at,
                       behavior=dict(userId=user, itemId=item, action='CLICK', value=1.0, scene='parallel-rt',
                                     bucket=None, exposureId=None, ts=ts), sourceTsLocal=None)
        partition = n % 2
        for _ in range(2 if (n + 1) % 37 == 0 else 1):
            yield dict(partition=partition, offset=offsets[partition], key=user,
                       payload=json.dumps(payload, separators=(',', ':')))
            offsets[partition] += 1


def expected(messages, catalog):
    """独立算出全窗和退出窗。目录外物品只影响热度，不增加用户类目。"""
    unique, hot, users = {}, Counter(), defaultdict(Counter)
    for msg in messages:
        event = json.loads(msg['payload'])
        body = event['behavior']
        if unique.setdefault(event['eventId'], msg['payload']) != msg['payload']:
            raise ValueError('同号异文')
        if msg['key'] != body['userId'] or event['sourceId'] != SOURCE:
            raise ValueError('分区键或来源不匹配')
    for raw in unique.values():
        row = json.loads(raw)['behavior']
        if END - 600000 <= row['ts'] < END:
            hot[row['itemId']] += 1
            if row['itemId'] in catalog:
                users[row['userId']][catalog[row['itemId']]] += 1
    if (len(messages), len(unique), len(users), len(hot), sum(hot.values()),
            sum(sum(c.values()) for c in users.values())) != (2054, 2000, 100, 21, 2000, 1980):
        raise ValueError('窗口统计不符')
    return dict(sourceId=SOURCE, scope='synthetic-only', policy='v2', windowMs=600000, slideMs=20000,
                nextOffsets=[1027, 1027], full=dict(end=END, hot=hot, users=users),
                empty=dict(end=END + 600000, hot={}, users={}))


def check(root, assemble):
    folder = root / 'labs/events'
    with (root / 'business/item.csv').open(encoding='utf-8', newline='') as stream:
        catalog = {r['item_id']: r['category'] for r in csv.DictReader(stream)}
    messages = list(records())
    files = {'stream.jsonl': ''.join(json.dumps(m, separators=(',', ':')) + '\n' for m in messages),
             'windows.json': json.dumps(expected(messages, catalog), sort_keys=True, indent=2) + '\n'}
    # HTTP 批量体只使用当前 BehaviorEvent 字段，不给旧接口增加拟议的客户端事件号。
    ratings = [dict(userId=72001018, itemId=73000001 + i, action='RATING',
                    value=0.5 * (1 + i % 10), scene='parallel-batch', ts=END + i) for i in range(1001)]
    for n in (0, 1, 2, 1000, 1001):
        files[f'batch-{n}.json'] = json.dumps(ratings[:n], separators=(',', ':')) + '\n'
    files['batch-null-entry.json'] = json.dumps([ratings[0], None, ratings[1]]) + '\n'
    if assemble:
        folder.mkdir()
    for name, content in files.items():
        path = folder / name
        if assemble:
            with path.open('x', encoding='utf-8') as stream:
                stream.write(content)
        if path.read_bytes() != content.encode('utf-8'):
            raise ValueError('行为样本偏离固定输入 ' + name)
