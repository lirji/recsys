// 使用真实组件、解析器和 Chromium，接口边界是隔离的延迟应答。控制器、交付和权限另在服务端实测。
const { build } = require('../console/node_modules/esbuild');
const { chromium } = require('../console/node_modules/playwright');
const path = require('node:path');

async function bundle() {
  const result = await build({
    stdin: {
      loader: 'jsx',
      resolveDir: path.join(__dirname, '../console'),
      contents: `
        import React from 'react';
        import { createRoot } from 'react-dom/client';
        import SearchSuggest from './src/pages/me/SearchSuggest';
        const app = createRoot(document.getElementById('root'));
        const pilot = { binding: 'a' };
        window.submits = [];
        window.calls = [];
        window.revocations = 0;
        const props = {
          pilot, busy:false, disabled:false, onEdit:()=>{},
          onSubmit:input=>window.submits.push(input),
          revoke:()=>window.revocations++,
        };
        window.mount = (key, noResults=false) =>
          app.render(<SearchSuggest key={key} noResults={noResults} {...props}/>);
        window.mount('a');
      `,
    },
    jsx: 'automatic',
    bundle: true,
    write: false,
    define: {
      'process.env.NODE_ENV': '"production"',
      'import.meta.env': JSON.stringify({
        VITE_AUTH_MODE:'oidc',
        VITE_CONSOLE_FEATURES:'personal,personal-search,personal-suggestions',
      }),
    },
    plugins: [{
      name:'isolated-personal-transport',
      setup(api) {
        api.onResolve({ filter:/^\.\/personal$/ }, args =>
          args.importer.endsWith('personalSearch.ts') ? {path:'fixture', namespace:'mock'} : undefined);
        api.onLoad({filter:/.*/, namespace:'mock'},()=>({contents:`
          export const uuid = String;
          export const personalRequest = async (_, url, signal, data, config, method) => {
            if (url!='/api/me/suggestions' || method!=='post' || data.limit!==6 || data.locale!=='zh')
              throw Error('unexpected request');
            const term = data.prefix;
            window.calls.push(term);
            if (term==='旧') await new Promise(resolve=>window.release=resolve);
            if (term==='拒绝') throw { isAxiosError:true, response:{status:401,data:{}} };
            return {dictionaryVersion:'g1/1', suggestions: term==='无匹配'?[]:
              [{text: term==='旧'?'旧标题':'海上灯塔', kind:'correction'}]};
          };
        `}));
      },
    }],
  });
  return result.outputFiles[0].text;
}

async function probe(browser) {
  const page = await browser.newPage();
  page.setDefaultTimeout(5000);
  await page.route('**/*', route => route.abort());
  await page.setContent('<div id="root"></div>');
  await page.addScriptTag({ content:await bundle() });
  const input = page.getByRole('combobox');
  const options = page.getByRole('option');
  const counts = () => page.evaluate(()=>[calls.length,submits.length,revocations]);
  const observations = {};
  await input.focus();
  await input.dispatchEvent('compositionstart');
  await input.fill('hai');
  await input.press('Enter');
  await page.waitForTimeout(320);
  observations.composing = await counts();
  // 同一事件循环内模拟组合结束和输入法追加的确认键，避免宿主调度跨过 70ms。
  await input.evaluate(el=>{
    el.dispatchEvent(new CompositionEvent('compositionend',{bubbles:true}));
    el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter', bubbles:true}));
  });
  await page.waitForTimeout(110);
  observations.debounce = await counts();
  await options.first().waitFor();
  await input.press('ArrowDown');
  await input.press('Enter');
  observations.selected = [await input.inputValue()==='海上灯塔', ...(await counts())];
  await page.getByRole('button',{name:'恢复原词'}).click();
  observations.undo = await input.inputValue()==='hai';
  await input.fill('旧');
  await page.waitForFunction(()=>typeof window.release==='function');
  await input.fill('海上');
  await options.first().waitFor();
  await page.evaluate(()=>window.release());
  await page.waitForTimeout(100);
  observations.latest = (await options.first().innerText()).includes('海上灯塔');
  await input.blur();
  observations.blur = await options.count();
  await input.focus();
  await input.press('Escape');
  await input.fill('无匹配');
  await page.waitForFunction(()=>calls.includes('无匹配'));
  await page.waitForTimeout(100);
  observations.beforeSubmit = await counts();
  await input.press('Enter');
  observations.submitted = await page.evaluate(()=>submits.map(x=>[x.scene,x.query==='无匹配',x.size]));
  await page.evaluate(()=>mount('a',true));
  observations.editable = [await input.inputValue()==='无匹配',await input.isEditable(),await options.count()];
  await input.fill('拒绝');
  await page.waitForFunction(()=>revocations>0);
  await page.evaluate(()=>mount('b'));
  await page.waitForFunction(()=>document.querySelector('[role=combobox]').value==='');
  observations.switched = [await options.count(), ...(await counts())];
  return observations;
}

(async () => {
  const browser = await chromium.launch({headless:true,args:['--'+process.argv[2]]});
  try { process.stdout.write(JSON.stringify(await probe(browser))); }
  finally { await browser.close(); }
})().catch(error=>{console.error(error); process.exitCode=1;});
