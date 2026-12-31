'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { verifyDiscovery, verifyRequest, verifyKeys } = require('./check_local_oidc.cjs');

const issuer = 'http://localhost:8000';
const origin = 'http://localhost:9095';
const gateway = { issuer, org: 'recsys', audiences: 'shared' };
const metadata = {
  issuer,
  authorization_endpoint: issuer + '/login/oauth/authorize',
  token_endpoint: issuer + '/api/login/oauth/access_token',
  jwks_uri: issuer + '/.well-known/jwks',
  response_types_supported: ['code'],
  code_challenge_methods_supported: ['S256'],
  id_token_signing_alg_values_supported: ['RS256'],
};

function request(overrides = {}) {
  const params = new URLSearchParams({
    client_id: 'shared-org-recsys', redirect_uri: origin + '/callback',
    response_type: 'code', code_challenge_method: 'S256', code_challenge: 'A'.repeat(43),
    scope: 'openid profile offline_access', state: 'state', ...overrides,
  });
  return metadata.authorization_endpoint + '?' + params;
}

test('发现文档与网关发行方、端点和算法须一致', () => {
  verifyDiscovery(issuer, metadata);
  for (const field of ['issuer', 'authorization_endpoint', 'token_endpoint', 'jwks_uri',
    'response_types_supported', 'code_challenge_methods_supported', 'id_token_signing_alg_values_supported']) {
    assert.throws(() => verifyDiscovery(issuer, { ...metadata, [field]: 'other' }), /发现文档|端点/);
  }
});

test('允许精确受众或同租户派生客户端', () => {
  for (const audiences of ['shared', 'another, shared-org-recsys']) {
    verifyRequest(request(), origin, { ...gateway, audiences }, 'recsys');
  }
});

test('拒绝租户错配、受众漂移、重复客户端及回调到其他站点', () => {
  assert.throws(() => verifyRequest(request(), origin, gateway, 'other'), /租户/);
  for (const client_id of ['other-org-recsys', 'shared-org-other', 'shared']) {
    assert.throws(() => verifyRequest(request({ client_id }), origin, gateway, 'recsys'), /受众/);
  }
  assert.throws(() => verifyRequest(request() + '&client_id=x', origin, gateway, 'recsys'), /重复/);
  assert.throws(() => verifyRequest(request({ redirect_uri: issuer + '/callback' }), origin, gateway, 'recsys'), /回调/);
});

test('拒绝错误 PKCE、缺失续期范围和敏感授权参数', () => {
  for (const replacement of [{ code_challenge_method: 'plain' }, { code_challenge: 'short' },
    { response_type: 'token' }, { scope: 'openid' }, { client_secret: 'x' }, { code_verifier: 'x' }]) {
    assert.throws(() => verifyRequest(request(replacement), origin, gateway, 'recsys'), /PKCE|范围|公开/);
  }
});

test('比较签名公钥内容，允许轮换顺序不同，拒绝同名异钥或空集合', () => {
  const a = { kty: 'RSA', use: 'sig', kid: 'a', e: 'AQAB', n: 'A' };
  const b = { ...a, kid: 'b', n: 'B' };
  verifyKeys({ keys: [a, b] }, { keys: [b, a] });
  assert.throws(() => verifyKeys({ keys: [a] }, { keys: [{ ...a, n: 'B' }] }), /不一致/);
  for (const keys of [[], [a, a], [{ ...a, use: 'enc' }]]) {
    assert.throws(() => verifyKeys({ keys }, { keys }), /签名公钥/);
  }
});
