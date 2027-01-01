// 15 浏览器私有管道。只有本轮 Casdoor 能签发身份，不导出凭据或改写业务响应。
const { chromium } = require('../console/node_modules/playwright');
const { createHash, randomUUID } = require('node:crypto');
const assert = require('node:assert/strict');
const readline = require('node:readline');
let browser, page, app, access, visible, click, entry, view, tab, alternate;
let step = 'begin';
const replies = [];

async function login(input) {
  const { site, issuer, role, password, subject, client, org } = input;
  const ctx = await browser.newContext({ viewport: { width: 1024, height: 720 } });
  await ctx.route('**/*', route => [site, issuer].includes(new URL(route.request().url()).origin)
    ? route.continue() : route.abort());
  const p = await ctx.newPage();
  step = 'discovery';
  await p.goto(site+'/me/feed');
  await p.locator('#oidc-tenant').fill(org);
  await p.getByRole('button', { name: '使用统一身份登录' }).click();
  await p.waitForURL(u => u.origin===issuer, {waitUntil:'commit'});
  const args = new URL(p.url()).searchParams;
  assert.equal(args.get('code_challenge_method'),'S256');
  assert.equal(args.get('redirect_uri'),site+'/callback');
  step='credentials';
  await p.locator('input#username').fill(role);
  assert.equal(new URL(p.url()).origin,issuer);
  await p.locator('input#password').fill(password);
  const wait=p.waitForResponse(r => r.url().startsWith(issuer+'/api/login/oauth/access_token')
    && r.request().method()==='POST');
  const prefs=p.waitForResponse(r=>r.url().startsWith(site+'/api/me/preferences'));
  await p.locator('button[type=submit]').click();
  step='callback';
  const exchange=await wait;
  const form=new URLSearchParams(exchange.request().postData());
  assert(!form.has('client_secret') && form.has('code_verifier'));
  assert.equal(createHash('sha256').update(form.get('code_verifier')).digest('base64url'),args.get('code_challenge'));
  const token=(await exchange.json()).access_token;
  const claims=JSON.parse(Buffer.from(token.split('.')[1],'base64url'));
  assert.equal(claims.iss,issuer);
  assert.equal(claims.owner,org);
  assert.equal(claims.sub,subject);
  assert.equal(claims.tokenType,'access-token');
  assert.deepEqual([claims.aud].flat(),[client]);
  step='preferences';
  const status=(await prefs).status();
  step='preferences-'+status;
  if(role==='bound'){
    assert.equal(status,200);
    access=token;
    page=p;
    app=site;
    page.on('response',r=>{
      if(r.url().startsWith(app+'/api/me/receipts/') && r.request().method()==='PUT')
        replies.push(r);
    });
  } else {
    alternate=token;
    await ctx.close();
  }
  return {status, sid:Boolean(claims.sid), challenge:args.get('code_challenge')};
}

async function request(path,body,other=false,second=false) {
  const p=second?tab:page;
  return p.evaluate(async ({path,body,token})=>{
    try {
      const res=await fetch(path,{method:body?'PUT':'GET',headers:{'Content-Type':'application/json',
        Authorization:'Bearer '+token},body:body?JSON.stringify(body):undefined,redirect:'error'});
      return {status:res.status, value:res.ok?await res.json():null};
    } catch { return {status:0}; }
  },{path,body,token:other?alternate:access});
}

async function delivery() {
  step='delivery';
  const response=page.waitForResponse(r=>r.url().startsWith(app+'/api/me/deliveries/')&&r.request().method()==='PUT');
  await page.getByRole('button',{name:'获取推荐'}).click();
  const r=await response;
  step='delivery-'+r.status();
  view=await r.json();
  entry=view.items[0];
  const card=page.getByRole('article').first();
  await card.waitFor();
  // 无头浏览器切标签仍可保持焦点。缩小实际视口并回到页首，使目标卡完整移出可见区。
  const ratio=()=>card.evaluate(node=>{
    const r=node.getBoundingClientRect();
    const width=Math.max(0,Math.min(innerWidth,r.right)-Math.max(0,r.left));
    const height=Math.max(0,Math.min(innerHeight,r.bottom)-Math.max(0,r.top));
    return Math.floor(width*height*10000/(r.width*r.height));
  });
  await page.setViewportSize({width:1024,height:160});
  await page.evaluate(()=>window.scrollTo({top:0,behavior:'instant'}));
  const hiddenStart=await ratio();
  await page.waitForTimeout(view.minDurationMs+100);
  const hiddenEnd=await ratio();
  const hidden=hiddenStart===0 && hiddenEnd===0;
  const premature=replies.length;
  await card.evaluate(el=>el.scrollIntoView({block:'end',behavior:'instant'}));
  const shown=await ratio();
  step='visible';
  const qualify=kind=>page.waitForResponse(r=>r.url().startsWith(app+'/api/me/receipts/')&&r.request().method()==='PUT'
    &&r.request().postDataJSON().kind===kind&&r.request().postDataJSON().exposureId===entry.exposureId,{timeout:15000});
  visible=replies.find(r=>r.request().postDataJSON().exposureId===entry.exposureId)||await qualify('VISIBLE');
  const accepted=await visible.json();
  step='click';
  const clicked=qualify('CLICK');
  await card.getByRole('button',{name:'查看详情'}).click();
  click=await clicked;
  return {view,hidden,hiddenStart,hiddenEnd,shown,premature,visible:accepted,evidence:visible.request().postDataJSON(),click:await click.json(),
    requests:replies.map(r=>({id:r.url().split('/').pop(),exposure:r.request().postDataJSON().exposureId,
      kind:r.request().postDataJSON().kind,status:r.status()}))};
}

async function action(msg) {
  if(msg.kind==='login')return login(msg);
  if(msg.kind==='delivery')return delivery();
  if(msg.kind==='page')return request('/api/me/deliveries/'+randomUUID(),{scene:'FEED',size:10});
  if(msg.kind==='lookup')return request(click.url(),null,msg.other);
  if(msg.kind==='session')return request('/api/me/sessions/'+randomUUID(),{action:'OPEN'});
  if(msg.kind==='receipt'){
    tab=await page.context().newPage();
    await tab.goto(app+'/login');
    const body=click.request().postDataJSON();
    const url=click.url();
    // 响应阶段才丢包，代理收到响应代表服务已完成提交。绝不替换业务正文。
    const lostUrl=app+'/api/me/receipts/'+randomUUID();
    const cdp=await page.context().newCDPSession(tab);
    await cdp.send('Fetch.enable',{patterns:[{urlPattern:lostUrl,requestStage:'Response'}]});
    let origin;
    cdp.on('Fetch.requestPaused',async e=>{
      origin=e.responseStatusCode;
      await cdp.send('Fetch.failRequest',{requestId:e.requestId,errorReason:'ConnectionClosed'});
    });
    const lost=await request(lostUrl,body,false,true);
    await cdp.detach();
    const lookup=await request(lostUrl);
    const same=await request(url,body,false,true);
    const conflict=await request(url,visible.request().postDataJSON());
    const other=await request(app+'/api/me/receipts/'+randomUUID(),body,false,true);
    await page.bringToFront();
    const response=page.waitForResponse(r=>r.url().startsWith(app+'/api/me/deliveries/')&&r.request().method()==='PUT');
    await page.getByRole('button',{name:'换一批'}).click();
    const fresh={value:await (await response).json()};
    const item=fresh.value.items[0];
    const ref={receiptRef:item.receiptRef,exposureId:item.exposureId,policyVersion:view.policyVersion};
    const pending=app+'/api/me/receipts/'+randomUUID();
    const intent={...ref,kind:'CLICK'};
    await page.context().setOffline(true);
    const offline=await request(pending,intent);
    await page.context().setOffline(false);
    const before=await request(pending,intent);
    const seen=page.waitForResponse(r=>r.url().startsWith(app+'/api/me/receipts/') &&
      r.request().method()==='PUT' && r.request().postDataJSON().kind==='VISIBLE'
      && r.request().postDataJSON().exposureId===item.exposureId);
    await page.getByRole('article').first().evaluate(el=>el.scrollIntoView({block:'end',behavior:'instant'}));
    const qualified=await seen;
    const after=await request(pending);
    return {lost,origin,lookup,same,conflict,other,offline,before,after,visible:await qualified.json(),pending:pending.split('/').pop(),view:fresh.value};
  }
  if(msg.kind==='pending')return request('/api/me/receipts/'+msg.id);
  throw Error('unknown');
}

(async()=>{
  browser=await chromium.launch({headless:true});
  try{
    for await(const line of readline.createInterface({input:process.stdin})){
      try{
        const msg=JSON.parse(line);step=msg.kind;
        console.log(JSON.stringify(await action(msg)));
      }catch(e){console.log(JSON.stringify({error:step+'-'+e.name}));}
    }
  } finally {await browser.close();}
})();
