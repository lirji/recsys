"""10/11 在双来源生成的样本上逐行重算，再训练合成 DFM 并验证两种装配。"""
import argparse
import csv
import json
import math
import os
from pathlib import Path
import subprocess
import hashlib
import re
import signal
import sys
import time
from collections import Counter
from datetime import datetime, timedelta

from check_cvr_rollout import require, verify

PROJECT = Path(__file__).resolve().parents[1]
TRAIN = PROJECT/'recsys-offline/train'
DENSE = ['item_pop_norm', 'item_avg_rating', 'user_act_norm', 'user_avg_rating', 'user_cat_affinity']
SCENARIOS = {
    '10/freeze': dict(requires=[], fault=None),
    '10/lineage': dict(requires=['10/freeze'], fault=None),
    '10/reject': dict(requires=['10/lineage'], fault='CVR_SOURCE'),
    '11/train': dict(requires=['10/reject'], fault=None),
    '11/bundle': dict(requires=['11/train'], fault=None),
    '11/hosts': dict(requires=['11/bundle'], fault=None),
    '11/reject-online': dict(requires=['11/hosts'], fault='UNAPPROVED_MODEL'),
}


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


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def raw(path):
    require(path.resolve() == path and path.is_file() and 0 < path.stat().st_size <= 70*1024*1024,
            '证据路径或大小不符')
    return path.read_bytes()


def pin(path):
    return sha(raw(path))


def read(path):
    return json.loads(raw(path))


def write(path, data):
    with path.open('x') as output:
        json.dump(data, output, sort_keys=True, allow_nan=False)


def instant(value):
    return datetime.fromisoformat(value.replace('Z', '+00:00'))


def labels(snapshot):
    """先按业务键归并所有事件，再按窗口裁决每个点击，保留未入样原因。"""
    w = snapshot['window']
    horizon = timedelta(seconds=w['horizonSeconds'])
    split, cutoff, watermark = [instant(w[k]) for k in ['split', 'cutoff', 'watermark']]
    counts = Counter({part + metric: 0 for part in ('train', 'valid')
                      for metric in ('Rows', 'Positive', 'Negative', 'Censored', 'Clicks', 'Covered')})
    groups = {}
    for r in snapshot['events']:
        if not r['requestId'] or r['userId'] <= 0 or r['adId'] <= 0:
            counts['invalidIdentity'] += 1
            continue
        groups.setdefault((r['userId'], r['requestId'], r['adId']), []).append(r)
    samples = []
    for events in groups.values():
        clicks, matches, late = [], {}, set()
        crossing = False
        for e in sorted(events, key=lambda x: (x['at'], x['id'])):
            at = instant(e['at'])
            if e['kind'] == 'CLICK':
                if clicks and clicks[-1][0] < split <= at < clicks[-1][0] + horizon:
                    crossing = True
                clicks.append((at, e))
                continue
            require(e['kind'] == 'CONVERSION', '未知事件')
            if not clicks:
                counts['noPriorClick'] += 1
                continue
            t, click = clicks[-1]
            if at >= t + horizon:
                counts['outsideWindow'] += 1
            elif instant(e['visibleAt']) >= (split if t < split else cutoff):
                counts['lateConversion'] += 1
                late.add(click['id'])
            elif click['id'] in matches:
                counts['extraConversion'] += 1
            else:
                matches[click['id']] = e
        for at, click in clicks:
            part, end = ('train', split) if at < split else ('valid', cutoff)
            feature, event = click['feature'], matches.get(click['id'])
            usable = feature and max(instant(feature[k]) for k in ('availableAt', 'effectiveAt')) <= at
            counts[part+'Clicks'] += 1
            counts[part+'Covered'] += int(bool(usable))
            if crossing:
                counts['crossing'] += 1
            elif at + horizon > min(end, watermark):
                counts[part+'Censored'] += 1
            elif instant(click['visibleAt']) >= end or (not event and click['id'] in late):
                counts['late'] += 1
            elif not usable:
                counts['unavailableFeature'] += 1
            else:
                counts[part+'Rows'] += 1
                counts[part+('Positive' if event else 'Negative')] += 1
                samples.append((click, event, part))
    return sorted(samples, key=lambda x: (x[0]['at'], x[0]['id'])), dict(counts)


def check_samples(folder, snapshot, samples, counts, snapshot_pin):
    rows = list(csv.reader(raw(folder/'samples.csv').decode().splitlines()))
    links = raw(folder/'lineage.jsonl').splitlines()
    require(rows.pop(0) == ['converted','delay_days','elapsed_days','user_id','item_id','category',*DENSE,'split']
            and len(rows) == len(links) == len(samples), '样本列或行数不符')
    for row, line, (click, event, part) in zip(rows, links, samples):
        feature = click['feature']
        delay = (instant(event['at'])-instant(click['at'])).total_seconds()/86400 if event else -1
        require(json.loads(line) == [click['id'], event['id'] if event else '', feature['version'], part]
                and row[0] == str(int(bool(event))) and float(row[1]) == delay
                and float(row[2]) == snapshot['window']['horizonSeconds']/86400
                and row[3:6] == [str(click['userId']), str(feature['itemId']), feature['category']]
                and list(map(float, row[6:-1])) == feature['dense'] and row[-1] == part, '逐行血缘或归因不符')
    expected = dict(schemaVersion=1, mode='SYNTHETIC', approvalRef='lab', featureOrder=DENSE,
                    quality=counts, window=snapshot['window'], snapshotSha256=snapshot_pin,
                    sourceRows=len(snapshot['events']), samplesSha256=pin(folder/'samples.csv'),
                    lineageSha256=pin(folder/'lineage.jsonl'))
    require(read(folder/'manifest.json') == expected, '样本清单不符')
    return expected


def match_events(events, proofs):
    """分区位点按采集顺序连续，快照按事件时间和 ID 排序。二者用业务号一一关联。"""
    ordered = sorted(events, key=lambda row: (row['at'], row['id']))
    by_id = {row['id']: row for row in proofs}
    require(events == ordered and len(by_id) == len(proofs) == len(events)
            and set(by_id) == {row['id'] for row in events}
            and [row['offset'] for row in proofs] == list(range(900, 900+len(events))),
            '业务号、快照排序或分区位点不符')
    return ((event, by_id[event['id']]) for event in events)


def check_origin(root, name, source, source_id, pages):
    folder = root/name
    frozen = folder/'frozen'
    proof, snapshot = read(folder/'proof.json'), read(frozen/'snapshot.json')
    w = snapshot['window']
    checks = {key: pin(root/key) for key in ['ds_0','ds_1']}
    for key, db in zip(checks, [proof['database'], 'recsys_ds1']):
        report = raw(root/key).decode()
        require(db in report and 'public' in report and 'matches bootstrap contract' in report
                and 'ad_creative' in report and report.count('approved') >= 2, '分片审核未通过')
    clean = name != 'restored'
    n = 15000 if clean else 18
    times = [0,864000,1728000,1728000] if clean else [0,100,200,190]
    require(w == dict(source=source, sourceId=source_id, snapshotId='v1', zone='+08:00', gaps=[],
                      horizonSeconds=86400 if clean else 10,
                      **{k:(datetime(2026,1,1)+timedelta(seconds=t)).isoformat()+'Z'
                         for k,t in zip(('start','split','cutoff','watermark'),times)})
            and proof['window'] == w and proof['database'] != 'recsys_ds1' and proof['schema'] == 'public'
            and proof['mode'] == snapshot['mode'] == 'SYNTHETIC'
            and proof['featureOrder'] == snapshot['featureOrder'] == DENSE
            and proof['shardChecks'] == checks and proof['slices'] == [dict(partition=2,first=900,next=900+n)]
            and len(proof['events']) == len(snapshot['events']) == n
            and len({r['id'] for r in snapshot['events']}) == n, '来源、位点或窗口异常')
    snapshot_pin = pin(frozen/'snapshot.json')
    require(read(frozen/'receipt.json') == dict(events=n, slices=proof['slices'], shardChecks=checks,
            proofSha256=pin(folder/'proof.json'), snapshotSha256=snapshot_pin), '回执不符')
    for event, evidence in match_events(snapshot['events'], proof['events']):
        values = [event[k] for k in ('id','kind','requestId','userId','adId','at')]
        require(evidence == dict(id=event['id'], rowSha256=sha(json.dumps(values,separators=(',',':')).encode()),
                visibleAt=event['visibleAt'], feature=event['feature'], partition=2, offset=evidence['offset']), '逐行指纹或分区不连续')
        if clean:
            i = event['id']//2
            expected = instant(w['start' if i<=8000 else 'split']) + timedelta(seconds=(i if i<=8000 else i-8000)*60)
            if event['id'] % 2:
                require(i % 4 == 0 and event['kind']=='CONVERSION' and event['feature'] is None,'转化号错误')
                expected += timedelta(seconds=1+i%3600)
            else:
                require(event['kind']=='CLICK' and event['feature']['dense'] ==
                        [i%101/100,i%13/12,i%19/18,i%23/22,i%17/16], '点击或特征错误')
            require(event['requestId'] == 'op'+str(i) and event['userId'] == i and event['adId'] == 9
                    and instant(event['at']) == expected == instant(event['visibleAt']), '业务号或时钟错误')
    samples, counts = labels(snapshot)
    results = [check_samples(folder/f'page{page}',snapshot,samples,counts,snapshot_pin) for page in pages]
    require(results[0] == results[1], '分页结果不一致')
    if clean:
        audit(folder/'page1000')
    return results[0]


def parity(root):
    before, after = [read(root/f'{phase}.json') for phase in ('before','after')]
    first, last = before['checkpoint'], after['checkpoint']
    require(before['counts']==dict(total=14999, low=0) and after['counts']==dict(total=15000,low=1)
            and first['state']==last['state']=='COMPLETE' and first['upperId']==last['upperId']==24001
            and first['sourceFingerprint']==last['sourceFingerprint'] and first['sourceId']==last['sourceId']
            and first['epoch'] < last['epoch'], '同步补洞失败')
    results = [check_origin(root,name,name,last['sourceId'],[1000,5000]) for name in ('ad_event','ad_event_log')]
    for key in ('quality','samplesSha256','lineageSha256'):
        require(results[0][key] == results[1][key], '双源差异 '+key)
    return results


def rejections(root):
    result = check_origin(root,'restored','ad_event','fixture',[1,1000])
    require('mismatch' in raw(root/'audit-error').decode() and raw(root/'audit-restored')==raw(root/'ds_0')
            and raw(root/'restored/page-error') == b'PublicErrorException'
            and not (root/'restored/page5001').exists(), '审核列或分页上限失效')
    quality = result['quality']
    require(all(quality[k] == 1 for k in ('unavailableFeature','extraConversion','noPriorClick','outsideWindow',
                'lateConversion','late','trainCensored','validCensored','invalidIdentity'))
            and quality['crossing'] == 2, '边界删除或删失计数错误')
    reasons = {}
    for fault in ('missing','gap','jump','expired','duplicate','mutation','undated','fingerprint','limit','oversize'):
        folder = root/fault
        record = read(folder/'rejection.json')
        proof = folder/'proof.json'
        require(not (folder/'frozen').exists() and record['pin']==pin(proof)
                and record['error']=='PublicErrorException', '未拒绝 '+fault)
        if fault == 'oversize':
            require(proof.stat().st_size > 64*1024*1024, '未超限')
        else:
            p = read(proof)
            require(dict(missing='ds_1' not in p['shardChecks'], gap=p['window']['gaps']==['pending'],
                         jump=p['events'][1]['offset']==1000, expired=p['validUntil']=='2026-01-01T00:03:40Z',
                         duplicate=p['events'][1]['id']==2, mutation=record['db']['request_id']=='changed',
                         undated=record['db']['time'] is None, fingerprint=record['source']!='fixture',
                         limit=len(p['events'])>100000)[fault], '未注入 '+fault)
        reasons[fault] = record
    return dict(rejections=reasons, recovery=result)


def worker(step, root, revision):
    """训练依赖只在专属进程加载。记录训练器实际选择的轮次，保留验证行供独立复算。"""
    sys.path.insert(0, str(TRAIN))
    import train_dfm as dfm
    import onnx
    import onnxruntime as ort
    import torch
    import shutil
    base = root.parents[2]
    samples = base/'10/freeze/1/ad_event/page1000'
    model = base/'11/train/1/bundle'
    if step == 'bundle':
        data = read(model.parent/'torch.json')
        write(root/'inputs.json', {key:data[key] for key in ['dense','sparse']})
        for fault in ('signature','damaged','vocab','external'):
            bad = root/fault
            shutil.copytree(model,bad)
            path = bad/dfm.MODEL
            manifest = read(bad/'manifest.json')
            if fault == 'damaged':
                path.write_bytes(b'truncated')
            elif fault == 'vocab':
                (bad/dfm.VOCAB).write_text('{}')
            else:
                graph = onnx.load(path, load_external_data=False)
                if fault == 'signature':
                    graph.graph.output[0].type.tensor_type.shape.dim[1].dim_value = 2
                    # 使用错误名称的输出，避免推理框架推断尺寸后仍接受。
                    graph.graph.node.append(onnx.helper.make_node('Identity',['pcvr'],['wrong']))
                    graph.graph.output[0].name = 'wrong'
                else:
                    tensor = max(graph.graph.initializer, key=lambda x:len(x.raw_data))
                    onnx.external_data_helper.set_external_data(tensor, location='missing.bin')
                    tensor.ClearField('raw_data')
                path.write_bytes(graph.SerializeToString())
                manifest['files'][dfm.MODEL] = pin(path)
                (bad/'manifest.json').write_bytes(dfm.canonical(manifest))
            (bad/'pin').write_text(pin(bad/'manifest.json'))
        return
    losses = []
    original_fit = dfm.fit
    original_export = dfm.export_onnx

    def observe(data, train, policy, cardinalities):
        nll = dfm.dfm_nll

        def monitor(*args):
            value = nll(*args)
            if not torch.is_grad_enabled():
                losses.append([len(args[2]),value.item()])
            return value

        dfm.dfm_nll = monitor
        try:
            net, metrics = original_fit(data, train, policy, cardinalities)
        finally:
            dfm.dfm_nll = nll
        with torch.no_grad():
            logits, rates = net(data[0][8000:],data[1][8000:])
            fixed = nll(torch.tensor([[.4],[-.6]]),torch.tensor([[-.2],[.8]]),torch.tensor([1.,0.]),
                        torch.tensor([.3,0.]),torch.tensor([1.,1.]))
            write(root/'loss.json',dict(epochs=losses, fixed=fixed.item(), logits=logits.flatten().tolist(),
                        rates=rates.flatten().tolist(), categories=data[1][8000:,2].tolist()))
        return net, metrics

    def export(stage, net, vocab, cardinalities, data):
        probe = original_export(stage, net, vocab, cardinalities, data)
        options = ort.SessionOptions()
        options.intra_op_num_threads = 1
        runtime = ort.InferenceSession(raw(stage/dfm.MODEL),options,providers=['CPUExecutionProvider'])
        dense = dfm.torch.tensor([[0.,.7,0.,.7,.7]]*2 + data[0][:30].tolist())
        sparse = dfm.torch.tensor([[42,1,0],[42,2,0]] + data[1][:30].tolist(),dtype=torch.int64)
        scores = dict(dense=dense.tolist(),sparse=sparse.tolist())
        head = dfm.CvrHead(net).eval()
        for n in (1,3,32):
            inputs = dict(dense=dense[:n].numpy(), sparse=sparse[:n].numpy())
            result = runtime.run(['pcvr'],inputs)[0]
            scores[str(n)] = [head(dense[:n],sparse[:n]).detach().flatten().tolist(),result.flatten().tolist()]
        write(root/'torch.json', scores)
        return probe

    dfm.fit, dfm.export_onnx = observe, export
    dfm.main(['--samples-dir',str(samples),'--output',str(model),'--code-revision',revision,
              '--min-per-class','100','--max-valid-nll','10','--epochs','8'])


def loss(logit, rate, converted, delay):
    prob = 1/(1+math.exp(-logit))
    lam = math.log1p(math.exp(rate)) + 1e-4
    observed = prob * -math.expm1(-lam)
    return prob, observed, (-math.log(prob*lam)+lam*delay if converted else -math.log1p(-observed))


def training(root, revision):
    model = root/'bundle'
    samples = root.parents[2]/'10/freeze/1/ad_event/page1000'
    manifest = read(model/'manifest.json')
    policy = manifest['training']
    require(manifest['dataset']==read(samples/'manifest.json') and manifest['mode']=='SYNTHETIC'
            and policy['samplesManifestSha256']==pin(samples/'manifest.json')
            and policy['codeRevision']==revision and policy['seed']==42 and policy['epochs']==8
            and policy['minPerClass']==100 and policy['maxValidNll']==10 and manifest['tolerance']==1e-5
            and set(manifest['dependencies'])=={'torch','numpy','pandas','onnx','onnxruntime'}
            and set(manifest['files'])=={'model_dfm_cvr.onnx','dfm_cvr_schema.json','dfm_cvr_category_vocab.json'}
            and all(pin(model/name)==value for name,value in manifest['files'].items()), '训练清单或摘要漂移')
    schema = read(model/'dfm_cvr_schema.json')
    require(schema == dict(model='dfm_cvr',dense_order=DENSE,sparse_order=['user_id','item_id','category'],
            user_buckets=5000,item_buckets=20000,embed_dim=16,sparse_cardinalities=[5000,20000,4],semantic_id=False),
            '模型张量契约漂移')
    rows = list(csv.DictReader(raw(samples/'samples.csv').decode().splitlines()))
    vocab = read(model/'dfm_cvr_category_vocab.json')
    require(vocab=={v:i for i,v in enumerate(sorted({r['category'] for r in rows[:8000]}),1)}
            and 'only-valid' not in vocab,'验证集泄漏')
    data = read(root/'loss.json')
    require(data['categories']==[vocab.get(r['category'],0) for r in rows[8000:]] and 0 in data['categories']
            and len(data['logits'])==len(data['rates'])==4000,'未验证 OOV')
    expected = (loss(.4,-.2,1,.3)[2]+loss(-.6,.8,0,0)[2])/2
    require(abs(data['fixed']-expected)<1e-6,'删失损失错误')
    epochs = data['epochs']
    require(0<len(epochs)<=32 and len(epochs)%4==0, '训练轮数错误')
    best, best_epoch = math.inf, 0
    curve = []
    for i in range(0,len(epochs),4):
        group = epochs[i:i+4]
        require([x[0] for x in group]==[1024,1024,1024,928], '验证分母不符')
        value = sum(n*v for n,v in group)/4000
        require(math.isfinite(value),'非有限损失')
        curve.append(value)
        if value < best-1e-5:
            best, best_epoch = value, len(curve)
    require(manifest['metrics']==dict(bestEpoch=best_epoch,validNll=best) and best<=10
            and (len(curve)==8 or len(curve)-best_epoch==4),'最佳参数或早停不符')
    categories = {}
    total = 0
    for row,logit,rate in zip(rows[8000:],data['logits'],data['rates']):
        label = int(row['converted'])
        prob, observed, value = loss(logit,rate,label,float(row['delay_days']))
        total += value
        metrics = categories.setdefault(row['category'],Counter())
        metrics.update(dict(n=1,nll=value,pcvr=prob,withinDay=observed,actual=label))
    require(abs(total/4000-best)<1e-5,'未恢复最佳权重')
    for metrics in categories.values():
        for key in ('nll','pcvr','withinDay','actual'):
            metrics[key] /= metrics['n']
        metrics['gap'] = metrics['withinDay']-metrics['actual']
    return dict(bundle=pin(model/'manifest.json'),curve=curve,categories=categories,scope='SYNTHETIC_ONLY')


def compare(torch, python, java, n):
    require(len(torch)==len(python)==len(java)==n and all(0<=x<=1 for x in torch+python+java),'探针形状或概率异常')
    delta = max(max(row)-min(row) for row in zip(torch,python,java))
    require(delta<=1e-5,'跨运行时误差越界')
    return delta


def auctions(actual, expected):
    require(len(actual)==100 and all(pair==expected for pair in actual),'竞价入参不一致')


def scoring(root, step):
    train = root.parents[2]/'11/train/1'
    model = train/'bundle'
    bundle = pin(model/'manifest.json')
    probes = read(train/'torch.json')
    if step == 'bundle':
        require(read(root/'verified.json')==bundle and read(root/'inputs.json')==
                {k:probes[k] for k in ('dense','sparse')} and len(set(map(tuple,probes['sparse'])))==32,
                '探针重复或版本不符')
        for fault in ('signature','vocab','external','damaged'):
            bad = root/fault
            require(read(root/(fault+'-error.json')).endswith('Exception')
                    and pin(bad/'manifest.json')==raw(bad/'pin').decode() and
                    (pin(bad/'dfm_cvr_category_vocab.json')!=pin(model/'dfm_cvr_category_vocab.json')
                     if fault=='vocab' else pin(bad/'model_dfm_cvr.onnx')!=pin(model/'model_dfm_cvr.onnx')),
                    '错误包未覆盖 '+fault)
        return {str(n):compare(*probes[str(n)],read(root/f'java-{n}.json'),n) for n in (1,3,32)}
    if step=='reject-online':
        require(read(root/'formal.json')==dict(pin=bundle,enabled=True,ready=False,version='none'),'正式加载未拒绝')
    result = {}
    for mode in (('in-process','grpc') if step=='hosts' else ('in-process',)):
        values = read(root/f'{mode}-auction.json')
        identity = read(root/f'{mode}.json')
        scores = identity['scores']
        require(len(values)==300 and identity['pid']>0 and identity['pin']==bundle and scores[0]!=scores[1],
                '宿主版本或候选数异常')
        compare(*[v[:2] for v in probes['32']],scores,2)
        previous = ''
        for idx, version in enumerate(('none',bundle,'none')):
            current = raw(root/f'{mode}-{idx}.prom').decode()
            verify(previous,current,mode,version,'false','false',200)
            auctions(values[idx*100:idx*100+100],scores if idx==1 else [.2,.3])
            previous = current
        result[mode] = identity
    if step=='hosts':
        local, remote = result['in-process'],result['grpc']
        require(local['pid']!=remote['pid'] and 0<remote['port']<=65535 and local['port']==0
                and read(root/'engine.json')==dict(pid=local['pid'],server=remote['pid'],port=remote['port'])
                and local['scores']==remote['scores'],'评分宿主或进程身份异常')
    return result


def owner(run_id, key):
    return sha((run_id+'/'+key).encode())[:24]


def remaining_case(resources, rows):
    """包含启动后日志中断的情况。仅报告本轮标签和进程，绝不按名称删除。"""
    from batch2 import ENV
    binding = rows[0]['binding']
    token = owner(binding['runId'],binding['item']+'/'+binding['case'])
    for attempt in range(11):
        commands = subprocess.check_output(['ps','-axww','-o','pid=,command='],text=True,timeout=10)
        pids = [line.split()[0] for line in commands.splitlines() if '-Dcvr.owner='+token in line]
        ids = subprocess.check_output(['docker','ps','-aq','--no-trunc','--filter','label=batch2.cvr='+token],
                                      text=True,timeout=10,env=ENV).splitlines()
        if not ids and not pids:
            return []
        if attempt<10:
            time.sleep(1)
    return ids+pids


def launch(root, name, command):
    from batch2 import ENV
    env = dict(ENV,OMP_NUM_THREADS='1',OPENBLAS_NUM_THREADS='1',MKL_NUM_THREADS='1')
    with (root/(name+'.log')).open('xb') as stream:
        proc = subprocess.Popen(command,cwd=PROJECT,env=env,stdout=stream,stderr=stream,start_new_session=True)
        try:
            if proc.wait(timeout=900):
                raise RuntimeError(name+' 失败')
        except BaseException:
            if proc.poll() is None:
                os.killpg(proc.pid,signal.SIGTERM)
                try:
                    proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    os.killpg(proc.pid,signal.SIGKILL)
                    proc.wait()
            raise


def java(root, resources, step, token):
    import xml.etree.ElementTree as xml
    if step in ('freeze','reject'):
        module, test = 'recsys-offline','CvrSnapshotParityIT'
        args = ['-Dcvr.reject='+str(step=='reject').lower()]
    else:
        module, test = 'recsys-ad-serving','CvrScoringProcessIT'
        model = root.parents[2]/'11/train/1/bundle'
        args = ['-Ddfm.test.bundle='+str(model),'-Dcvr.pin='+pin(model/'manifest.json')]
    launch(root,'maven',['mvn','-B','-o','-Dmaven.repo.local='+resources['m2'],'-DuseFilter=true',
            '-pl',module,'-am','test','-Dsurefire.failIfNoSpecifiedTests=false','-Dtest='+test,
            '-Dcvr.output='+str(root),'-Dcvr.step='+step,'-Dcvr.owner='+token,*args])
    report, = (PROJECT/module/'target/surefire-reports').glob('TEST-*.'+test+'.xml')
    suite = xml.parse(report).getroot()
    require(suite.get('tests')=='1' and all(suite.get(k)=='0' for k in ('skipped','errors','failures'))
            and suite.find(f"./properties/property[@name='cvr.owner'][@value='{token}']") is not None,
            '缺少本轮通过的测试报告')
    write(root/'suite.json',dict(test=test,owner=token,sha256=pin(report)))


def results(root, step, revision):
    if step=='freeze':
        return parity(root)
    if step=='lineage':
        return parity(root.parents[2]/'10/freeze/1')
    if step=='reject':
        return rejections(root)
    if step=='train':
        return training(root,revision)
    return scoring(root,step)


def summary(step):
    return {'freeze':'source-diff','lineage':'lineage','reject':'rejected','train':'train-summary',
            'bundle':'probe-diff','hosts':'bids','reject-online':'rollback'}[step]+'.json'


def evidence(root):
    return {str(p.relative_to(root)):pin(p) for p in sorted(root.rglob('*'))
            if p.is_file() and p not in (root/'events.jsonl',root/'result.json') and p.suffix!='.log'
            and not p.name.startswith(('ready','done'))}


def run_case(key, root, resources, emit):
    spec = SCENARIOS[key]
    step = key.split('/')[1]
    token = owner(resources['runId'],key)
    python = Path(os.getenv('BATCH2_CVR_PYTHON',''))
    if step in ('train','bundle') and not (python.is_absolute() and python.is_file() and os.access(python,os.X_OK)):
        emit('blocked',dict(reason='CVR_PYTHON_MISSING'))
        return
    emit('ready',dict(target=token))
    if step in ('train','bundle'):
        launch(root,'worker',[str(python),'-B',str(Path(__file__).resolve()),'--worker',step,str(root),
                               resources['revision'],'-Dcvr.owner='+token])
    if step not in ('train','lineage'):
        java(root,resources,step,token)
    data = results(root,step,resources['revision'])
    write(root/summary(step),data)
    if spec['fault']:
        attack = 'mutation/rejection.json' if step=='reject' else 'formal.json'
        emit('fault',dict(target=token,fault=spec['fault'],effective=True,proof=pin(root/attack)))
    emit('observed',dict(target=token,files=evidence(root)))
    if spec['fault']:
        restored = 'restored/frozen/receipt.json' if step=='reject' else 'in-process-2.prom'
        emit('disabled',dict(target=token,effective=False,proof=pin(root/restored)))
        emit('recovered',dict(target=token,healthy=True,summary=pin(root/summary(step))))


def verify_case(spec, rows, directory):
    binding = rows[0]['binding']
    step = binding['case']
    key = binding['item']+'/'+step
    token = owner(binding['runId'],key)
    expected = SCENARIOS[key]
    require(all(row['binding']==binding and row['data']['target']==token for row in rows)
            and spec['fault']==expected['fault'], '场景归属或故障不符')
    record, = (r['data'] for r in rows if r['stage']=='observed')
    require(record['files']==evidence(directory),'原始证据缺失或漂移')
    if step not in ('train','lineage'):
        suite = read(directory/'suite.json')
        require(suite['owner']==token and re.fullmatch('[a-f0-9]{64}',suite['sha256']),'宿主未验')
    if step in ('freeze','reject'):
        require(re.fullmatch(b'[a-f0-9]{64}',raw(directory/'container')),'缺少数据库身份')
    if expected['fault']:
        attack = 'mutation/rejection.json' if step=='reject' else 'formal.json'
        restored = 'restored/frozen/receipt.json' if step=='reject' else 'in-process-2.prom'
        require(rows[1]['data']['proof']==pin(directory/attack)
                and rows[-2]['data']['proof']==pin(directory/restored)
                and rows[-1]['data']['summary']==pin(directory/summary(step)), '缺故障或恢复证据')
    require(read(directory/summary(step))==results(directory,step,binding['revision']), '复算不符')
    return 'PASS','CVR_SYNTHETIC_ONLY'



if __name__ == '__main__' and sys.argv[1:2] == ['--worker']:
    worker(sys.argv[2], Path(sys.argv[3]), sys.argv[4])
elif __name__ == '__main__':
    from check_local_cvr import check, ROOT
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    revision = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    check(args.output.resolve(), revision, True, expanded=True)
