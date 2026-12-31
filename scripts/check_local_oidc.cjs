#!/usr/bin/env node
// 本机只读验收。使用 console 已安装的 Playwright，运行 node scripts/check_local_oidc.cjs。
// 只检查实际前端产生的授权请求，不发送授权请求，不读取用户浏览器或访问令牌端点。
'use strict';
const { execFileSync } = require('node:child_process');
const { join, resolve } = require('node:path');

class Rejected extends Error {}
function check(ok, reason) {
  if (!ok) throw new Rejected(reason);
}

function verifyDiscovery(issuer, metadata) {
  check(metadata.issuer === issuer, 'Casdoor 发现文档与网关 issuer 不一致');
  check(metadata.authorization_endpoint === issuer + '/login/oauth/authorize'
    && metadata.token_endpoint === issuer + '/api/login/oauth/access_token'
    && metadata.jwks_uri === issuer + '/.well-known/jwks', 'Casdoor 端点与本机部署不一致');
  const supports = (values, expected) => Array.isArray(values) && values.includes(expected);
  check(supports(metadata.response_types_supported, 'code')
    && supports(metadata.code_challenge_methods_supported, 'S256')
    && supports(metadata.id_token_signing_alg_values_supported, 'RS256'),
    '发现文档未声明 code、S256 或 RS256');
}

function verifyRequest(request, origin, gateway, tenant) {
  const url = new URL(request);
  check(url.origin + url.pathname === gateway.issuer + '/login/oauth/authorize'
    && !url.username && !url.password && !url.hash, '前端授权地址与网关 issuer 不一致');
  const get = name => {
    const values = url.searchParams.getAll(name);
    check(values.length === 1 && values[0], '授权请求参数缺失或重复 ' + name);
    return values[0];
  };
  check(tenant && tenant === gateway.org, '前端租户与网关组织不一致');
  const client = get('client_id');
  const audiences = gateway.audiences.split(',').map(v => v.trim()).filter(Boolean);
  const suffix = '-org-' + tenant;
  check(client.endsWith(suffix) && audiences.some(base => base === client || base + suffix === client),
    '客户端与网关组织或受众白名单不一致');
  check(get('redirect_uri') === origin + '/callback', '登录回调地址不一致');
  check(get('response_type') === 'code' && get('code_challenge_method') === 'S256'
    && /^[A-Za-z0-9_-]{43}$/.test(get('code_challenge')) && get('state'), '授权码或 PKCE 参数无效');
  check(!url.searchParams.has('client_secret') && !url.searchParams.has('code_verifier'),
    '授权地址包含不应公开的参数');
  const scopes = get('scope').split(/\s+/);
  check(scopes.includes('openid') && scopes.includes('offline_access'), '登录或续期范围缺失');
}

function signingKeys(doc) {
  check(Array.isArray(doc.keys), 'JWKS 缺少公钥列表');
  const keys = doc.keys.filter(k => k.kty === 'RSA' && (!k.use || k.use === 'sig')
    && (!k.alg || k.alg === 'RS256') && k.kid && k.n && k.e);
  check(keys.length && new Set(keys.map(k => k.kid)).size === keys.length, '未找到唯一可识别的 RSA 签名公钥');
  return keys.map(k => JSON.stringify([k.kid, k.n, k.e])).sort();
}

function run(program, ...args) {
  return execFileSync(program, args, {
    stdio: ['ignore', 'pipe', 'pipe'], encoding: 'utf8', timeout: 10000, maxBuffer: 1048576,
  }).trim();
}

function gatewayConfig() {
  // 只读网关所需的公开配置，避免在输出中暴露其他环境变量。
  const fields = ['RECSYS_EDGE_CASDOOR', 'RECSYS_SECURITY_ENABLED', 'CASDOOR_ISSUER',
    'CASDOOR_ORG', 'CASDOOR_AUDIENCES', 'CASDOOR_JWKS'];
  const [edge, secure, issuer, org, audiences, jwks] = run('docker', 'exec', 'recsys-gateway',
    'printenv', ...fields).split('\n');
  check(edge === 'true' && secure === 'true', '网关未开启统一认证或安全校验');
  check(/^http:\/\/(localhost|127\.0\.0\.1):[1-9]\d{0,4}$/.test(issuer), '只允许读取本机 Casdoor');
  check(jwks === issuer.replace(/localhost|127\.0\.0\.1/, 'host.docker.internal') + '/.well-known/jwks',
    '网关容器的 JWKS 地址与本机 issuer 不对应');
  return { issuer, org, audiences, jwks };
}

function verifyKeys(publicKeys, internalKeys) {
  check(JSON.stringify(signingKeys(publicKeys)) === JSON.stringify(signingKeys(internalKeys)),
    '网关与本机 Casdoor 的签名公钥不一致');
}

let stage = '容器配置';
async function main() {
  const gateway = gatewayConfig();
  const port = run('docker', 'port', 'recsys-console-web', '80/tcp').match(/^127\.0\.0\.1:(\d+)$/);
  check(port, '控制台必须仅绑定本机回环地址');
  const origin = 'http://localhost:' + port[1];
  const common = run('git', '-C', __dirname, 'rev-parse', '--path-format=absolute', '--git-common-dir');
  stage = 'console Playwright 或 Chromium 启动';
  const { chromium } = require(join(resolve(common, '..'), 'console/node_modules/playwright'));
  const browser = await chromium.launch({ args: ['--disable-background-networking', '--no-proxy-server',
    '--host-resolver-rules=MAP localhost 127.0.0.1, MAP * ~NOTFOUND, EXCLUDE 127.0.0.1'] });
  try {
    const context = await browser.newContext({ serviceWorkers: 'block' });
    const page = await context.newPage();
    page.setDefaultTimeout(10000);
    const discovery = gateway.issuer + '/.well-known/openid-configuration';
    // 不转发登录请求，也不让前端访问其他站点。仅放行静态页面和公开发现文档。
    let metadata;
    await context.route('**/*', async route => {
      const req = route.request();
      const url = new URL(req.url());
      const local = url.origin === origin && (url.pathname === '/login' || url.pathname.startsWith('/assets/'));
      if (req.method() === 'GET' && (local || req.url() === discovery)) {
        try {
          const response = await route.fetch({ maxRedirects: 0, timeout: 5000 });
          if (response.status() !== 200) return route.abort();
          if (req.url() === discovery) metadata = await response.body();
          return await route.fulfill({ response });
        } catch {
          return route.abort();
        }
      }
      return route.abort();
    });
    stage = '实际登录页或统一认证开关';
    await page.goto(origin + '/login');
    const input = page.locator('#oidc-tenant');
    const login = page.getByRole('button', { name: '使用统一身份登录' });
    const tenant = await input.inputValue();
    check(tenant === gateway.org, '实际登录页与网关租户不一致');
    stage = '跨租户输入拦截';
    await input.fill(tenant + '-invalid');
    await login.click({ noWaitAfter: true });
    await page.locator('#oidc-tenant[aria-invalid="true"]').waitFor();
    check(!metadata && page.url() === origin + '/login', '错误租户触发了统一登录流程');
    await input.fill(tenant);
    stage = 'OIDC 发现与授权跳转，请核对前端发行方、租户和客户端';
    const [redirect] = await Promise.all([
      page.waitForRequest(r => r.isNavigationRequest() && r.url() !== origin + '/login'),
      login.click({ noWaitAfter: true }),
    ]);
    check(metadata, '前端未使用网关指定的发现文档');
    verifyDiscovery(gateway.issuer, JSON.parse(metadata));
    verifyRequest(redirect.url(), origin, gateway, tenant);
    stage = '签名公钥读取';
    const keys = await context.request.get(gateway.issuer + '/.well-known/jwks', { maxRedirects: 0 });
    check(keys.status() === 200, '本机 JWKS 不可用');
    const internal = run('docker', 'exec', 'recsys-gateway', 'curl', '--disable', '--noproxy', '*',
      '--fail', '--silent', '--max-time', '5', gateway.jwks);
    verifyKeys(await keys.json(), JSON.parse(internal));
    stage = '匿名访问控制';
    const guest = await context.request.get(origin + '/api/console/job-access', { maxRedirects: 0 });
    check(guest.status() === 401 && (await guest.json()).code === 'UNAUTHORIZED', '匿名控制台请求未按预期返回 401');
    console.log('已通过实际登录页、Casdoor 发现、组织及受众、授权码与 S256、回调地址、网关公钥和匿名 401。未提交授权请求。');
  } finally {
    await browser.close();
  }
}

module.exports = { verifyDiscovery, verifyRequest, verifyKeys };
if (require.main === module) main().catch(error => {
  // Playwright 的原始错误可能包含完整授权 URL，不能记录 state 和 challenge。
  console.error('统一登录检查失败', error instanceof Rejected ? error.message : stage);
  process.exitCode = 1;
});
