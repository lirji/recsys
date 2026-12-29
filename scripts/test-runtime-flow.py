#!/usr/bin/env python3
"""仅用于本机演示栈。保留随机合成用户的曝光、点击，禁止连接真实流量。"""

import argparse
import base64
import json
import re
import secrets
import subprocess
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
BROWSER = r"""
const {chromium}=require('./console/node_modules/playwright');
const assert=require('node:assert/strict');
(async()=>{
 const browser=await chromium.launch();
 try {
  const page=await browser.newPage();
  const user=Number(process.argv[1]);
  const base='http://127.0.0.1:'+process.argv[2];
  let batches=0;
  page.on('request',r=>{if(r.url().includes('/experience/batches')) batches++});
  await page.goto(base+'/login');
  await page.getByText('admin',{exact:true}).click();
  await page.waitForURL(url=>url.pathname!='/login');
  const next=()=>page.waitForResponse(r=>r.url().startsWith(base+'/api/recommend?')
     && new URL(r.url()).searchParams.get('userId')===String(user));
  const first=next();
  await page.goto(base+'/recommend?userId='+user+'&size=3&scene=feed');
  const a=await (await first).json();
  assert.equal(a.userId,user);
  console.error('first',a.items.length); assert.equal(a.items.length,3);
  await page.getByText('推荐结果 (3)',{exact:true}).waitFor();
  const second=next();
  await page.getByRole('button',{name:'获取推荐'}).first().click();
  const b=await (await second).json();
  assert.equal(b.userId,user);
  console.error('second',b.items.length); assert.equal(b.items.length,3);
  assert.equal(new Set([...a.items,...b.items].map(x=>x.exposureId)).size,6);
  const click=page.waitForResponse(r=>r.url()===base+'/api/behavior'&&r.request().method()==='POST');
  await page.getByRole('button',{name:'回传点击'}).first().click();
  const res=await click;
  assert.equal((await res.json()).ok,true);
  const req=res.request(), body=req.postDataJSON();
  assert.equal(body.userId,user);
  assert.equal(body.action,'CLICK');
  assert.equal(body.itemId,b.items[0].itemId);
  assert.equal(body.exposureId,b.items[0].exposureId);
  const replay=await page.request.fetch(req,{maxRedirects:0});
  assert.equal((await replay.json()).ok,true);
  await page.goto(base+'/user360?userId='+user,{waitUntil:'networkidle'});
  assert.equal(batches,0);
  console.log(JSON.stringify([...a.items,...b.items].map(x=>[x.itemId,x.exposureId])));
 } finally {await browser.close()}
})().catch(e=>{console.error(e.name, e.stack.split('\n').filter(x=>x.includes('[eval]')).join(' '));process.exitCode=1});
"""


def sql(query):
    return subprocess.check_output(
        [
            "docker",
            "exec",
            "dev-infra-recsys-postgres-1",
            "psql",
            "-XAt",
            "-U",
            "recsys",
            "-d",
            "recsys",
            "-c",
            query,
        ],
        text=True,
    ).strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--local-demo", action="store_true", required=True)
    parser.add_argument("--port", type=int, default=9095)
    args = parser.parse_args()
    subprocess.run(
        ["bash", "scripts/dev-local.sh", "check", "live"], cwd=ROOT, check=True
    )
    uid = 1_000_000_000 + secrets.randbelow(900_000_000)
    if sql(f"SELECT count(*) FROM user_behavior WHERE user_id={uid}") != "0":
        raise RuntimeError("合成用户已有历史")
    pairs = json.loads(
        subprocess.check_output(
            ["node", "-e", BROWSER, str(uid), str(args.port)], cwd=ROOT
        )
    )
    for item, exp in pairs:
        if type(item) is not int or not re.fullmatch("[a-zA-Z0-9_-]{1,128}", exp):
            raise ValueError("曝光标识异常")
        encoded = subprocess.check_output(
            [
                "docker",
                "exec",
                "dev-infra-recsys-redis-1",
                "redis-cli",
                "--raw",
                "GET",
                "expo:id:" + exp,
            ],
            text=True,
        ).strip()
        prefix = f"v1:{uid}:{item}:"
        if not encoded.startswith(prefix):
            raise RuntimeError("Redis 曝光归属异常")
        bucket = base64.urlsafe_b64decode(encoded[len(prefix) :] + "===").decode()
        wanted = ["CLICK", "IMPRESSION"] if exp == pairs[3][1] else ["IMPRESSION"]
        for attempt in range(30):
            rows = json.loads(
                sql(f"""SELECT coalesce(json_agg(json_build_array(action,coalesce(bucket,''))
                 ORDER BY action),'[]') FROM user_behavior WHERE user_id={uid} AND item_id={item}
                 AND scene='feed' AND exposure_id='{exp}'""")
            )
            if rows == [[action, bucket] for action in wanted]:
                break
            time.sleep(0.2)
        else:
            raise RuntimeError("行为计数或分桶不符")
    print(
        "旧行为链通过，合成用户",
        uid,
        "两次推荐、6 个曝光、两次同号点击、1 个点击事实、0 次体验发送",
    )


if __name__ == "__main__":
    main()
