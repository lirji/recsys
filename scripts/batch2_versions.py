"""20 实库双进程的分桶、心跳交集、命令与历史报表复算。"""
from collections import defaultdict
import json
import math
import re
import subprocess
from pathlib import Path
import sys
from uuid import UUID

from batch2_recall import PROJECT, digest, launch, maven, remaining_case as remaining_jobs, require

SCENARIOS = {
    '20/bootstrap': dict(requires=[], fault=None),
    '20/overlap': dict(requires=['20/bootstrap'], fault=None),
    '20/publish': dict(requires=['20/overlap'], fault=None),
    '20/rollback': dict(requires=['20/publish'], fault=None),
}
MEMBERS = ['a','b']


def bucket(user, layer):
    value = 0
    for c in f'{user}|{layer}-local48':
        value = (31*value + ord(c)) % 2**32
    return (value if value < 2**31 else value-2**32) % 100


def tags(weight):
    def tag(user, layer, first):
        return layer + (':v1' if bucket(user, layer)*(first+40) < first*100 else ':placebo')
    return [tag(i, 'recall', 40)+';'+tag(i, 'rank', weight) for i in range(1,1001)]


def overlap(anchors, start, end, members, max_gap):
    """每台只覆盖相邻同启动号同版的间隔。先求成员段，再逐交点取全体交集。"""
    require(len(set(members)) == len(members) > 0 and start < end and max_gap > 0, '无效批次')
    groups = defaultdict(list)
    for point in anchors:
        name, at = point['instance'], point['at_ms']
        if start <= at < end:
            if name not in members:
                return []
            groups[name].append((at, point['boot'], point['version']))
    segments = []
    for name in members:
        points = sorted(groups[name])
        for left, right in zip(points, points[1:]):
            if left[1:] == right[1:] and 0 < right[0]-left[0] <= max_gap:
                segments.append((left[0], right[0], name, left[2]))
    cuts = sorted({edge for segment in segments for edge in segment[:2]})
    result = []
    for a, b in zip(cuts, cuts[1:]):
        active = {name:version for lo,hi,name,version in segments if lo <= a and b <= hi}
        if len(active) == len(members) and len(set(active.values())) == 1:
            version = active[members[0]]
            if result and result[-1]['to_ms'] == a and result[-1]['version'] == version:
                result[-1]['to_ms'] = b
            else:
                result.append(dict(version=version,from_ms=a,to_ms=b))
    return result


def remaining_case(resources, rows):
    pending=remaining_jobs(resources, rows)
    # 网关、引擎和本地 PG 的命令行含绝对隔离路径。仅报告，不对可能被复用的 PID 执行清理。
    path='/'+resources['runId']+'/20/overlap/1/gateway'
    commands=subprocess.check_output(['ps','-axo','pid=,command='],text=True,timeout=10)
    return pending+[line.split()[0] for line in commands.splitlines() if path in line]


def run_case(key, root, resources, emit):
    if key not in SCENARIOS:
        raise ValueError('未登记场景')
    if not resources.get('m2'):
        emit('blocked', dict(reason='MAVEN_CACHE_REQUIRED'))
        return
    mode = key.split('/')[1]
    data_root=Path(resources['data'])
    if mode=='overlap' and not all((data_root/p).is_file() for p in ('release/inputs.json','bge/model.onnx')):
        emit('blocked',dict(reason='RANK_RELEASE_REQUIRED'))
        return
    emit('ready', dict(scoreRule='affinity-v2', members=MEMBERS, gap=15000, old=digest(tags(60))))
    output = root/'membership.json'
    extra = {}
    if mode in ('publish', 'rollback'):
        maven(root, resources, 'recsys-offline')
        extra['BATCH2_OFFLINE_JAR'], = (PROJECT/'recsys-offline/target').glob('recsys-offline-*.jar')
    maven(root, resources, 'recsys-rec-engine', 'ExperimentWindowIT',
          BATCH2_MODE=mode, BATCH2_WINDOW=output, **extra)
    data = json.loads(output.read_bytes())
    expected = overlap(data['anchors'], data['start'], data['start']+600000, MEMBERS, 15000)
    with (root/'effective-diff.json').open('x') as stream:
        json.dump(dict(expected=expected, actual=data['effective']), stream)
    if 'report' in data:
        with (root/'report-bindings.json').open('x') as stream:
            json.dump(data['report'],stream)
    if mode=='overlap':
        maven(root,resources,'recsys-rec-engine,recsys-gateway')
        launch(root,resources,'gateway',[sys.executable,'-B',Path(__file__).resolve(),data_root,root/'gateway',resources['runId']])
    if mode!='bootstrap':
        proof=root.parents[1]/'overlap'/'1'/'gateway'/'trace.json'
        data['gateway']=json.loads(proof.read_bytes())
        require(data['gateway']['runId']==resources['runId'], '跨批次网关证据')
    emit('observed',data)


def rule_scores_match(scores):
    """空用户和空类目回退到默认均分。探针只有物品 2 的归一化热度为 1。"""
    affinity = 3.5 / 5.0
    expected = sorted((0.3 * pop + 0.5 * affinity for pop in (0.0, 1.0)), reverse=True)
    return isinstance(scores, list) and len(scores) == len(expected) and all(
        type(score) in (float, int) and math.isclose(score, value, rel_tol=0, abs_tol=1e-12)
        for score, value in zip(scores, expected))


def validate(name, data, score_check=rule_scores_match):
    versions = data['versions']
    require(len(versions) == {'bootstrap':1,'overlap':1,'publish':2,'rollback':3}[name]
            and data['readOnly'] is True, '写入边界异常')
    for idx, row in enumerate(versions):
        require(row['revision'] == idx+1 and row['parent'] == (versions[idx-1]['version'] if idx else None)
                and re.fullmatch('[0-9a-f]{64}',row['digest']), '版本历史不连续')
    require(len({UUID(v['version']) for v in versions}) == len(versions), '版本重复')
    base = versions[0]['version']
    nodes = data['processes']
    require(len(nodes) == len({n['pid'] for n in nodes}) == 2 and all(n['legacy']==409 for n in nodes),
            '双进程或旧写拒绝缺失')
    original = data['original']
    require(original['tags'] == tags(60) and original['version'] == base
            and original['snapshot']['overrides'] == {'rank.v1.weight':60}, '基线不符')
    start = data['start']
    windows = overlap(data['anchors'], start, start+600000, MEMBERS, 15000)
    require(windows and windows == data['effective'], '成员交集漂移')

    def check_hits(hits, version, weight):
        require([h['instance'] for h in hits] == MEMBERS, '成员缺失')
        for hit in hits:
            require(hit['version'] == version and hit['tags'] == tags(weight)
                    and hit['served'] == 'rule' and hit['requested'] == 'v1' and score_check(hit['scores'])
                    and any(w['version']==version and w['from_ms']<=hit['at']<w['to_ms'] for w in windows),
                    '分桶或服务证据不符')
    check_hits(data['initial'],base,60)
    if name!='bootstrap':
        check_gateway(data['gateway'])
    if name in ('bootstrap','overlap'):
        return
    race = data['race']
    require(race == data['replay'] and sorted(r['status'] for r in race) == [200,409]
            and len({UUID(r['receipt']['commandId']) for r in race}) == 2, '竞争或重放不符')
    current = versions[1]['version']
    for r in race:
        receipt = r['receipt']
        require(receipt['version'] == current and receipt['state'] == ('COMPLETED' if r['status']==200 else 'REJECTED')
                and (receipt['commandId'] == versions[1]['command_id']) == (r['status']==200), '回执不符')
    check_hits(data['changed'], current, 10 if race[0]['status']==200 else 20)
    report = data['report']
    start, end = report['from_ms'],report['to_ms']
    expect = [dict(w, from_ms=max(w['from_ms'],start), to_ms=min(w['to_ms'],end)) for w in windows
              if w['to_ms']>start and w['from_ms']<end]
    require(start == data['start'] and start < end and re.fullmatch('[0-9a-f]{64}', report['file_digest'])
            and report['file_name'].endswith('-'+str(UUID(report['run_id']))+'.csv')
            and json.loads(report['rows']) and json.loads(report['segments']) == expect
            and {w['version'] for w in expect} == {base,current}, '报表绑定错误')
    if name == 'rollback':
        back = versions[2]
        require(back['rollback_from'] == base and back['digest'] == versions[0]['digest']
                and data['back']['status'] == 200 and data['back']['receipt']['version'] == back['version']
                and data['oldReplay'] == race and data['reopened'] == report
                and data['old']['version'] == current and data['old']['tags'] == data['changed'][0]['tags'],
                '回滚改写旧记录')
        check_hits(data['restored'],back['version'],60)


def verify_case(spec, rows):
    try:
        # 封存批次沿用当次的分数断言，避免重试时改写失败结论。
        baseline = dict(members=MEMBERS, gap=15000, old=digest(tags(60)))
        legacy = rows[0]['data'] == baseline
        require(legacy or rows[0]['data'] == dict(baseline, scoreRule='affinity-v2'), '基线变动')
        case=rows[0]['binding']['case']
        if case!='bootstrap':
            require(rows[1]['data']['gateway']['runId']==rows[0]['binding']['runId'], '接流批次不符')
        validate(case, rows[1]['data'], (lambda scores: scores == [.3, 0]) if legacy else rule_scores_match)
        return 'PASS','VERSION_WINDOW_VERIFIED'
    except (TypeError, KeyError, IndexError, ValueError, AttributeError, OverflowError):
        return 'FAIL','VERSION_WINDOW_MISMATCH'


# 同一套认证网关、模型、特征代与派生库。与双管理员的隔离并发试验分开，不能跨库拼区间。
RELEASE = 'cd5c37cb0d73c783517b47f9ca5d7cf3b8767a7e8b6e3bb39cbc578f7c12bc6a'


def records(lab, query):
    return [json.loads(line) for line in lab.sql('select row_to_json(t) from ('+query+') t').splitlines()]


def gateway(data, output, run_id):
    from contextlib import ExitStack
    import check_rank_rehearsal as live
    with ExitStack() as stack:
        lab=live.Lab(data/'release', RELEASE, data/'bge', output, stack)
        lab.prepare()
        lab.sql("update experiment_membership set max_gap_ms=15000 where scope='local48'")
        lab.start()
        lab.ids,lab.traces=set(),set()
        deliveries=[]
        def capture(name,version,users):
            if name=='published':
                lab.pages(name,version,users)
            else:
                lab.pages(name,version,users,'rule',requested='v1')
            observations=records(lab,"select exposure_id, floor(extract(epoch from recorded_at)*1000)::bigint as at_ms "
                                     "from rank_delivery_evidence")
            require(len(observations)==len(lab.ids),'网关交付不完整')
            latest=max(row['at_ms'] for row in observations)
            # 每次确认后等待两端真实心跳。仅凭当前版本就立即切换，会给交付留下无证据的空档。
            def confirmed():
                return lab.sql("select count(distinct instance) from experiment_applied where version='"
                               +str(UUID(version))+"' and at_ms>"+str(latest))=='2'
            live.wait(confirmed)
            deliveries[:]=observations

        capture('initial',lab.initial,[('a',7),('b',10)])
        revoked=output/'fault'/'revoked'
        revoked.touch()
        lab.request(live.READY,status=403)
        revoked.unlink()
        current=lab.command(lab.initial)
        capture('published',current,[(None,i) for i in range(21,25)])
        restored=lab.command(current,lab.initial)
        capture('restored',restored,[('a',7),('b',10)])
        lab.sql("update experiment_head set writable=false")
        result=dict(runId=run_id,batch=lab.net,pin=RELEASE,artifact=lab.artifact,deliveries=deliveries,
                    members=records(lab,"select members,from_ms,to_ms,max_gap_ms from experiment_membership"),
                    anchors=records(lab,"select instance,boot,version,at_ms from experiment_applied order by at_ms"),
                    windows=records(lab,"select version,from_ms,to_ms from experiment_effective_v1 order by from_ms"),
                    versions=records(lab,"select version,parent,rollback_from,digest from experiment_version order by revision"))
        live.validate(data/'release',RELEASE,data/'bge')
    events=[json.loads(line) for line in (output/'events.jsonl').read_text().splitlines()]
    result['events']=[r for r in events if r['event'] in
                      ('request','command','missing','refused','process','stopped','probe')]
    with (output/'trace.json').open('x') as out:
        json.dump(result,out,allow_nan=False)


def check_gateway(data):
    require(data['pin']==RELEASE and data['members']==[
        dict(members=MEMBERS,from_ms=1,to_ms=9999999999999,max_gap_ms=15000)], '未冻结接流成员')
    anchors=data['anchors']
    windows=overlap(anchors,1,9999999999999,MEMBERS,15000)
    require(windows and windows==data['windows'], '网关区间不符')
    def events(key):
        return [r for r in data['events'] if r['event']==key]
    active={r['name']:r['pid'] for r in events('process')}
    require(set(active)=={'db','cache','edge','a','b'} and len(set(active.values()))==5
            and active=={r['name']:r['pid'] for r in events('stopped')}, '进程未闭合')
    require({p['name'] for p in events('probe')}==set(MEMBERS)
            and re.fullmatch('[a-f0-9]{64}', data['artifact'])
            and all(max(p['errors'])<=1e-5 and p['result']['artifact']==data['artifact']
                    for p in events('probe')), '模型探针不符')
    require([m['reason'] for m in events('missing')[0]['state']['members']]==['READY','MISSING']
            and [r['status'] for r in events('refused')]==[401,409,403], '未拒绝缺成员或撤权')
    first,second,third=data['versions']
    require(second['parent']==first['version']==third['rollback_from']
            and third['parent']==second['version'] and third['digest']==first['digest']
            and len({v['version'] for v in data['versions']})==3,'历史改写')
    commands=events('command')
    require([c['receipt']['state'] for c in commands]==['REJECTED','COMPLETED','COMPLETED']
            and [c['receipt']['version'] for c in commands]==[v['version'] for v in data['versions']]
            and all(c['receipt']['commandId']==c['body']['commandId'] for c in commands),'命令错位')
    assigned={d['exposure_id']:d['at_ms'] for d in data['deliveries']}
    seen=set()
    requests=events('request')
    require(len(requests)==len({r['page']['traceId'] for r in requests})==8
            and len(assigned)==len(data['deliveries'])==24,'请求分母错误')
    for stage,version,count in [('initial',first,1),('published',second,2),('restored',third,1)]:
        group=[r for r in requests if r['stage']==stage]
        require(sorted(r['member'] for r in group)==sorted(MEMBERS*count),'均衡命中错误')
        for r in group:
            decision=r['decision']
            served,requested,artifact=('onnx','onnx',data['artifact']) if stage=='published' else ('rule','v1','rehearsal')
            require((decision['served'],decision['requested'],decision['artifact'])==(served,requested,artifact)
                    and decision['reason']=='ok' and decision['user']==r['page']['userId']
                    and len(r['page']['items'])==len(r['delivery'])==3,'实际执行缺失')
            for pos,(item,row) in enumerate(zip(r['page']['items'],r['delivery']),1):
                exposure=row['exposure_id']
                at=assigned[exposure]
                require(exposure==item['exposureId'] and exposure not in seen and row['position']==pos
                        and row['experiment_version']==version['version'] and row['user_id']==decision['user']
                        and row['item_id']==item['itemId'] and row['item_id'] in dict(decision['scores'])
                        and all(row[k]==decision[k] for k in ('artifact','served','requested','reason'))
                        and 'rank:'+requested in row['bucket'].split(';'),'交付错位')
                require(any(w['from_ms']<=at<w['to_ms'] and w['version']==version['version'] for w in windows)
                        and any(a['boot']==r['boot'] and a['instance']==r['member'] and a['version']==version['version']
                                and a['at_ms']<=at for a in anchors),'交付缺心跳证据')
                seen.add(exposure)


if __name__=='__main__':
    import sys
    gateway(Path(sys.argv[1]),Path(sys.argv[2]),sys.argv[3])
