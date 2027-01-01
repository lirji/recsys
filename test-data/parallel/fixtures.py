"""生成只供独占沙箱使用的确定性合成电影目录与事件。"""

import csv
import hashlib
import json
from collections import Counter
from datetime import datetime, timedelta

SCOPE = 'synthetic_parallel_v1'
UTC = datetime(2026, 12, 31, 12)
USER, ITEM, OWNER, AD = 72000000, 73000000, 74000000, 75000000
CATEGORIES = ('Action', 'Adventure', 'Animation', 'Children', 'Comedy', 'Crime',
              'Documentary', 'Drama', 'Fantasy', 'Horror', 'Mystery', 'Romance',
              'Sci-Fi', 'Thriller', 'War', 'Western')
BUCKETS = ('recall:base;rank:v1;rerank:mmr', 'recall:base;rank:onnx;rerank:mmr',
           'recall:plus;rank:v1;rerank:mmr', 'recall:plus;rank:onnx;rerank:mmr')

# 拼音和首字母独立列出，保留缩写歧义，不依赖第三方拼音库或本机区域设置。
PREFIX = """
晨曦 晨曦 chenxi cx Dawn
夜幕 夜幕 yemu ym Night
星河 星河 xinghe xh Starry
云端 雲端 yunduan yd Cloud
海底 海底 haidi hd Submarine
故乡 故鄉 guxiang gx Hometown
雪山 雪山 xueshan xs Alpine
山谷 山谷 shangu sg Valley
晚风 晚風 wanfeng wf Evening
月光 月光 yueguang yg Lunar
孤岛 孤島 gudao gd Island
彩虹 彩虹 caihong ch Rainbow
白银 白銀 baiyin by Silver
金色 金色 jinse js Golden
北极 北極 beiji bj Arctic
南方 南方 nanfang nf Southern
极光 極光 jiguang jg Aurora
旧城 舊城 jiucheng jc Ancient
长河 長河 changhe ch River
明日 明日 mingri mr Tomorrow
清晨 清晨 qingchen qc Morning
江南 江南 jiangnan jn Delta
远方 遠方 yuanfang yf Distant
海岸 海岸 haian ha Coastal
松林 松林 songlin sl Woodland
湖畔 湖畔 hupan hp Lakeside
烟雨 煙雨 yanyu yy Misty
蔚蓝 蔚藍 weilan wl Azure
落日 落日 luori lr Sunset
秋日 秋日 qiuri qr Autumn
冬季 冬季 dongji dj Winter
流星 流星 liuxing lx Meteor
""".strip().splitlines()
SUFFIX = """
来信 來信 laixin lx Letter
车站 車站 chezhan cz Station
旅人 旅人 lvren lr Traveler
灯塔 燈塔 dengta dt Lighthouse
航线 航線 hangxian hx Passage
邮局 郵局 youju yj Post
剧场 劇場 juchang jc Theater
花园 花園 huayuan hy Garden
乐队 樂隊 yuedui yd Ensemble
回声 回聲 huisheng hs Echo
巴士 巴士 bashi bs Bus
画册 畫冊 huace hc Album
城堡 城堡 chengbao cb Castle
档案 檔案 dangan da Archive
舞台 舞台 wutai wt Stage
列车 列車 lieche lc Train
密码 密碼 mima mm Cipher
日记 日記 riji rj Journal
客栈 客棧 kezhan kz Lodge
少年 少年 shaonian sn Youth
风筝 風箏 fengzheng fz Kite
信号 信號 xinhao xh Signal
记忆 記憶 jiyi jy Memories
守望 守望 shouwang sw Watch
谜题 謎題 miti mt Puzzle
船长 船長 chuanzhang cz Captain
故事 故事 gushi gs Stories
隧道 隧道 suidao sd Tunnel
港湾 港灣 gangwan gw Harbor
旅行 旅行 lvxing lx Journey
钟楼 鐘樓 zhonglou zl Tower
小镇 小鎮 xiaozhen xz Village
""".strip().splitlines()


def families():
    """同一部物品的多种写法必须整体分组，禁止拆分到训练与验证。"""
    for p, prefix in enumerate(PREFIX):
        for q, suffix in enumerate(SUFFIX):
            a, b = prefix.split(), suffix.split()
            i = 1 + 32 * p + q
            yield (ITEM + i, a[4]+' '+b[4], a[0]+b[0], a[1]+b[1], a[2]+b[2],
                   a[3]+b[3], 1978 + (i * 17) % 48)


def write_csv(path, columns, rows):
    with path.open('x', encoding='utf-8', newline='') as file:
        w = csv.writer(file, lineterminator='\n')
        w.writerow(columns.split(','))
        w.writerows(rows)


FAMILY_COLUMNS = 'item_id,english,simplified,traditional,pinyin,initials,year'


# 列顺序与项目迁移保持一致，item.title_tsv 由 PostgreSQL 生成。
COLUMNS = {
    'item': 'item_id,title,category,tags,description,popularity,created_at',
    'app_user': 'user_id,profile,updated_at',
    'item_embedding': 'item_id,embedding,model',
    'user_embedding': 'user_id,embedding',
    'search_alias': 'scope,generation,item_id,locale,kind,norm,source,revision,deleted',
    'user_behavior': 'id,user_id,item_id,action,value,scene,bucket,position,exposure_id,ts',
    'advertiser': 'advertiser_id,name,daily_budget,status',
    'ad': 'ad_id,advertiser_id,item_id,title,landing_url,quality_score,status,review_status,'
          'review_reason,optimization_type,target_cpa,created_at,audience_id',
    'bidword': 'id,ad_id,keyword,match_type,bid,bid_mode',
    'ad_creative': 'creative_id,ad_id,title,landing_url,status,review_status,review_reason,created_at',
    'ad_audience_seed': 'audience_id,user_id',
    'ad_contract': 'contract_id,ad_id,advertiser_id,guaranteed,price_cpm,start_ts,end_ts,status',
    'ad_embedding': 'ad_id,embedding,model',
    'ad_event': 'id,request_id,query,user_id,ad_id,bidword_id,position,event_type,pctr,pctr_calib,'
                'ecpm,charged_price,relevance,ad_bucket,ts,creative_id',
    'ad_conversion_fact': 'event_id,advertiser_id,user_id,objective,conversion_value,occurred_at,created_at',
}


def vector(i):
    """只验证维度、方向与索引。稀疏合成坐标不具备真实语义。"""
    v = ['0'] * 768
    for j, val in ((i % 16, '1'), (16 + i % 257, '0.5'), (300 + i % 463, '0.25')):
        v[j] = val
    return '[' + ','.join(v) + ']'


def catalog(t):
    for item, english, zh, hant, py, abbr, year in families():
        i = item - ITEM
        genre = CATEGORIES[i % 16]
        tags = None if i == 1024 else ('{}' if i == 1023 else '{'+genre+',fixture}')
        title = f'{english} ({year})'
        t['item'].append((item, title, genre, tags, None if i > 1000 else f'{zh} · {genre}',
                          round(10000 / i, 4) if i <= 1000 else 0, UTC-timedelta(days=1500-i)))
        if i <= 1000:
            t['item_embedding'].append((item, vector(i), SCOPE))
        aliases = [('en', 'title', english.replace(' ', '').lower()), ('zh', 'translation', zh),
                   ('zh', 'alias', hant), ('zh', 'pinyin', py), ('zh', 'initials', abbr)]
        for locale, kind, norm in aliases:
            t['search_alias'].append((SCOPE, 'g1', item, locale, kind, norm, 'fixture', 1, False))
        # 40 对异字同音。另一部影片增加别名和全拼，独立词典的主标题保持不变。
        if i <= 40:
            other = zh.replace('晨曦', '晨熙').replace('夜幕', '夜木')
            for kind, norm in (('alias', other), ('pinyin', py)):
                t['search_alias'].append((SCOPE, 'g1', item+512, 'zh', kind, norm, 'fixture', 1, False))
    # 老代、跨范围、已删除和同名歧义必须能单独观察。
    for scope, generation, key, i, deleted in (
            (SCOPE, 'g0', '旧站', 1, False), ('other_fixture', 'g1', '外部词', 2, False),
            (SCOPE, 'g1', '退役词', 3, True), (SCOPE, 'g1', '别馆', 4, False),
            (SCOPE, 'g1', '别馆', 5, False)):
        t['search_alias'].append((scope, generation, ITEM+i, 'zh', 'alias', key, 'fixture', 2, deleted))


def behavior(t):
    rows = t['user_behavior']

    def add(user, item, action, value, time, scene='parallel-edge', bucket=None, pos=None, ref=None):
        rows.append((len(rows)+1, USER+user, ITEM+item, action, value, scene, bucket, pos, ref, time))

    groups = ('empty', 'interests-only', 'experiment', 'impressions-only', 'heavy', 'stale', 'edge')
    for u in range(1, 1025):
        group = groups[sum(u > cap for cap in (64, 128, 928, 960, 992, 1016))]
        categories = [] if group == 'empty' else [CATEGORIES[u % 16], CATEGORIES[(u+5) % 16]]
        profile = {'fixture': SCOPE, 'cohort': group, 'categories': categories}
        t['app_user'].append((USER+u, json.dumps(profile, separators=(',', ':')), UTC))
        if group in ('experiment', 'heavy') and u % 17:
            t['user_embedding'].append((USER+u, vector(u)))
        if group == 'experiment':
            # 800 个用户均分四桶，前置 4 次曝光，观察窗 20 次曝光。桶与物品独立轮转。
            arm = (u-129) % 4
            for n in range(24):
                i = 1 + (u*31 + n*97) % 1000
                ts = UTC - timedelta(days=13 if n < 4 else 5) + timedelta(hours=n, seconds=u)
                ref = f'px-{u}-{n}'
                meta = ('parallel-feed', BUCKETS[arm])
                add(u, i, 'IMPRESSION', 1, ts, *meta, 1+n % 10, ref)
                if (n < 4 and n == 0 and u % 3) or (n >= 4 and (u+n) % 20 < 2+arm):
                    add(u, i, 'CLICK', 1, ts+timedelta(seconds=1), *meta, None, ref)
                    if (u+n) % 5 == 0:
                        add(u, i, 'LIKE', 1, ts+timedelta(seconds=2))
                if n >= 20:
                    add(u, i, 'RATING', ((u+n) % 10+1)/2, ts+timedelta(seconds=4))
        elif group == 'impressions-only':
            for n in range(10):
                add(u, n+1, 'IMPRESSION', 1, UTC-timedelta(hours=2), 'parallel-search',
                    None, n+1, f'px-{u}-{n}')
        elif group == 'heavy':
            for n in range(256):
                add(u, (u + n) % 48 + 1, 'PLAY' if n % 3 else 'LIKE',
                    n % 181 if n % 3 else 1, UTC-timedelta(minutes=256-n))
        elif group == 'stale':
            add(u, 1, 'RATING', 5, UTC-timedelta(days=365))

    # 对照“按物品号/先筛正例/同物品最后动作”三种语义。
    for i, action, value, hours in ((999, 'RATING', 1, 30), (900, 'PLAY', 90, 29),
                                    (20, 'LIKE', 1, 10), (20, 'RATING', 1, 9), (10, 'CLICK', 1, 1)):
        add(1017, i, action, value, UTC-timedelta(hours=hours))
    for number, val in enumerate((0.5, 3, 3.5, 4, 4.5, 5), start=1):
        add(1018, number, 'RATING', val, UTC)
    for rating in (5, 1):
        add(1019, 16, 'RATING', rating, UTC)
    add(1020, 1, 'CLICK', 1, UTC-timedelta(days=7))
    add(1020, 2, 'CLICK', 1, UTC-timedelta(days=7, milliseconds=-1))
    for seconds in (-1, 0, 1):
        add(1021, 5, 'PLAY', 30, datetime(2026, 12, 30, 16)+timedelta(seconds=seconds))
    for n in (1, 2):
        add(1022, 12, 'IMPRESSION', 1, UTC-timedelta(minutes=3-n),
            'parallel-repeat', None, n, f'px-repeat-{n}')
    add(1022, 12, 'CLICK', 1, UTC, 'parallel-repeat', None, None, 'px-repeat-2')
    for item in range(1, 1025):
        add(1023, item, 'RATING', 2, UTC)
    add(1024, 1024, 'LIKE', 1, UTC)


def advertising(t):
    """全部仅为沙箱历史观察行，既不写资金账本，也不触发渠道回传。"""
    for owner in range(1, 65):
        status = 'paused' if owner % 8 == 0 else 'over_budget' if owner % 8 == 7 else 'active'
        t['advertiser'].append((OWNER+owner, f'测试片商{owner:02}', (5, 50, 500, 5000)[owner % 4], status))
        for user in range(129, 145):
            t['ad_audience_seed'].append((owner, USER+user+owner))
        for slot in range(12):
            n = (owner-1)*12 + slot + 1
            item, title = t['item'][n-1][:2]
            ad = AD+n
            url = f'https://example.invalid/{n}'
            state = 'paused' if slot == 9 else 'active'
            review = ('pending_review', 'rejected')[slot-10] if slot >= 10 else 'approved'
            mode = ('CPC', 'CPM', 'CPA', 'OCPC', 'OCPM')[slot % 5]
            t['ad'].append((ad, OWNER+owner, item, title, url, 0.85, state, review,
                            'fixture' if review == 'rejected' else None, mode,
                            12 if mode in ('OCPC', 'OCPM') else None, UTC-timedelta(days=90),
                            owner if slot == 7 else None))
            t['ad_embedding'].append((ad, vector(n), SCOPE))
            for k, match in enumerate(('EXACT', 'PHRASE', 'BROAD')):
                keyword = (title.split(' (')[0].lower(), title.split()[0].lower(),
                           t['item'][n-1][2].lower())[k]
                t['bidword'].append((n*10+k, ad, keyword, match, 1.5+k, mode))
            for k, verdict in enumerate(('approved', 'pending_review', 'rejected', 'approved')):
                t['ad_creative'].append((n*10+k, ad, f'{title} V{k+1}', url, 'paused' if k == 3
                                         else 'active', verdict, 'fixture' if k == 2 else None,
                                         UTC-timedelta(days=80)))
            if slot == 5:
                expired = owner % 3 == 0
                t['ad_contract'].append((owner, ad, OWNER+owner, 1000, 5, UTC-timedelta(days=60),
                                         UTC+timedelta(days=-1 if expired else 30),
                                         'finished' if expired else 'paused' if owner % 3 == 1 else 'active'))
            if status != 'active' or slot > 4:
                continue
            for j in range(24):
                u = USER + 129 + ((n*71 + j) % 800)
                req = f'px-ad-{n}-{j}'
                ts = UTC - timedelta(hours=j+2, seconds=n)
                types = ['IMPRESSION']
                if j % 4 == 0:
                    types.append('CLICK')
                    if j % 12 == 0:
                        types.append('CONVERSION')
                elif j == 23:
                    types.append('INVALID_CLICK')
                for delta, kind in enumerate(types):
                    events = t['ad_event']
                    at = ts + timedelta(seconds=delta)
                    if kind == 'IMPRESSION':
                        details = (n*10, 1+j % 3, kind, 0.2, 0.19, 0.25, 0.70, 0.8,
                                   'base' if owner % 2 else 'high-reserve', at, n*10)
                        query = title.split(' (')[0].lower()
                    else:
                        details = (None, None, kind, None, None, None, None, None, None, at, None)
                        query = None
                    events.append((len(events)+1, req, query, u, ad, *details))
                    if kind == 'CONVERSION':
                        t['ad_conversion_fact'].append((f'attributed:{req}:{ad}', OWNER+owner,
                                                        u, 'purchase', 0, at, at))


def requests():
    """仅保存输入和预期，使用者须在自己的隔离服务提供身份与真实曝光归因。"""
    body = {'userId': USER+1022, 'itemId': ITEM+12, 'action': 'CLICK', 'value': 1,
            'scene': 'parallel-repeat', 'exposureId': 'px-repeat-1'}
    for name, override, repeat, expected in (
            ('retry', {}, 2, '有效曝光归因，首次写入，重放不得再新增 CLICK'),
            ('existing', {'exposureId': 'px-repeat-2'}, 1, '已有 CLICK，不得重复新增'),
            ('wrong-owner', {'userId': USER+1}, 1, '不得把点击归因到其他用户的曝光'),
            ('wrong-item', {'itemId': ITEM+13}, 1, '不得把点击归因到其他物品的曝光'),
            ('bucket', {'bucket': 'fake'}, 1, '不得使用客户端伪造的桶'),
            ('bad-user', {'userId': 0}, 1, '请求校验不通过'),
            ('bad-item', {'itemId': -1}, 1, '请求校验不通过'),
            ('no-action', {'action': None}, 1, '请求校验不通过'),
            ('id-too-long', {'exposureId': 'x'*129}, 1, '请求校验不通过')):
        yield {'case': name, 'repeat': repeat, 'body': {**body, **override}, 'expected': expected}


def write_json(path, data):
    with path.open('x', encoding='utf-8') as stream:
        json.dump(data, stream, indent=2, sort_keys=True, ensure_ascii=False)
        stream.write('\n')


def generate(out):
    """生成全部表和独立请求。空目录外的文件由调用方保护。"""
    t = {table: [] for table in COLUMNS}
    catalog(t)
    behavior(t)
    advertising(t)
    for table, columns in COLUMNS.items():
        if {len(row) for row in t[table]} != {len(columns.split(','))}:
            raise ValueError(f'列数不符 {table}')
        write_csv(out/(table+'.csv'), columns, t[table])
    write_csv(out/'search_families.csv', FAMILY_COLUMNS, families())
    write_json(out/'requests.json', {'endpoint': 'POST /api/behavior', 'cases': list(requests())})

    window = [row for row in t['user_behavior'] if row[5] == 'parallel-feed'
              and datetime(2026, 12, 25) <= row[-1] < datetime(2027, 1, 1)]
    manifest = {
        'scope': SCOPE, 'anchor_utc': UTC.isoformat()+'Z',
        'rows': {name: len(rows) for name, rows in t.items()},
        'total_pg_rows': sum(map(len, t.values())),
        'users': Counter(json.loads(row[1])['cohort'] for row in t['app_user']),
        'actions': Counter(row[3] for row in t['user_behavior']),
        'advertisers': Counter(row[3] for row in t['advertiser']),
        'ad_events': Counter(row[7] for row in t['ad_event']),
        'ad_reviews': Counter(row[7] for row in t['ad']),
        'parallel-feed [2026-12-25,2027-01-01)': {
            bucket: dict(Counter(row[3] for row in window if row[6] == bucket),
                         users=len({row[1] for row in window if row[6] == bucket}))
            for bucket in BUCKETS},
        'sha256': {path.name: hashlib.sha256(path.read_bytes()).hexdigest()
                   for path in sorted(out.iterdir())}
    }
    write_json(out/'manifest.json', manifest)
    return manifest
