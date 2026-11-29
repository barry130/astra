const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const origin = 'http://127.0.0.1:3000';
const root = '/api/v1/admin/plugin/checkin';
const evidence = [];
let cookies = '';
let csrf = '';

async function request(method, route, payload, expected = 200, withCsrf = true) {
  const response = await fetch(origin + route, {
    method,
    headers: {
      Origin: origin, 'X-App-Ut': 'web', 'X-App-Version': '1.0.0',
      'X-Device': 'Astral local subscription verification', 'X-OS': 'Windows',
      ...(cookies ? { Cookie: cookies } : {}),
      ...(cookies && withCsrf ? { 'X-CSRF-Token': csrf } : {}),
      ...(payload === undefined ? {} : { 'Content-Type': 'application/json' }),
    },
    body: payload === undefined ? undefined : JSON.stringify(payload),
    signal: AbortSignal.timeout(30000),
  });
  const body = await response.json();
  evidence.push({ method, route, http: response.status, code: body.code });
  assert.equal(response.status, 200);
  if (expected === 'rejected') assert.notEqual(body.code, 200);
  else assert.equal(body.code, expected, body.msg);
  return { response, data: body.data };
}

async function cleanup(groupId, expectedName) {
  let group = (await request('GET', root + '/proxy-groups/' + groupId + '/settings')).data;
  assert.equal(group.name, expectedName);
  assert.equal(group.enabled, false);
  const nodes = (await request('GET', root + '/proxy-nodes?groupId=' + groupId)).data.records;
  for (const row of nodes) {
    if (row.archivedAt) continue;
    let node = (await request('GET', root + '/proxy-nodes/' + row.id + '/settings')).data;
    assert.equal(node.lastCheckedAt, null);
    if (node.enabled) node = (await request('PUT', root + '/proxy-nodes/' + row.id, {
      expectedVersion: node.version, enabled: false,
    })).data;
    await request('POST', root + '/proxy-nodes/' + row.id + '/archive', { expectedVersion: node.version });
  }
  group = (await request('GET', root + '/proxy-groups/' + groupId + '/settings')).data;
  if (!group.archived) await request('POST', root + '/proxy-groups/' + groupId + '/archive', { expectedVersion: group.version });
}

async function main() {
  const health = await fetch('http://127.0.0.1:27000/actuator/health/readiness');
  assert.equal((await health.json()).status, 'UP');
  const key = (await request('GET', '/api/v1/all/auth/public-key')).data.publicKey;
  const encrypted = crypto.publicEncrypt({
    key: crypto.createPublicKey({ key: Buffer.from(key, 'base64'), format: 'der', type: 'spki' }),
    padding: crypto.constants.RSA_PKCS1_OAEP_PADDING, oaepHash: 'sha256',
  }, Buffer.from('admin')).toString('base64');
  const login = await request('POST', '/api/v1/all/auth/login', { username: 'admin', password: encrypted });
  assert.ok(login.response.headers.getSetCookie().some(value => value.includes('HttpOnly')));
  cookies = login.response.headers.getSetCookie().map(value => value.split(';')[0]).join('; ');
  csrf = login.data.csrfToken;
  const groupName = 'fixture-subscription-' + crypto.randomUUID();
  let group;
  try {
    assert.equal((await request('GET', '/api/v1/all/auth/info')).data.username, 'admin');
    assert.equal((await request('GET', '/api/v1/admin/job/settings')).data.engine.dispatcherEnabled, false);
    if (process.argv[2] === 'cleanup-ui') {
      const groups = (await request('GET', root + '/proxy-groups?pageSize=100')).data.records;
      const fixture = groups.find(item => item.name === '订阅演示-20261129');
      assert.ok(fixture, 'UI fixture must exist');
      await cleanup(fixture.id, fixture.name);
      fs.writeFileSync(path.join(__dirname, 'logs/subscriptions/ui-cleanup.json'), JSON.stringify({ status: 'PASS', groupId: fixture.id, archived: true, evidence }, null, 2));
      return;
    }
    group = (await request('POST', root + '/proxy-groups', {
      name: groupName, strategy: 'ROUND_ROBIN', stickyScope: 'SESSION', enabled: false,
    })).data;
    const subscription = root + '/proxy-groups/' + group.id + '/subscription';
    assert.equal((await request('GET', subscription)).data.configured, false);
    await request('POST', subscription + '/preview', { expectedVersion: 1, content: 'http://proxy.example:80' }, 403, false);
    await request('POST', subscription + '/preview', { expectedVersion: 1, url: 'http://127.0.0.1/private-token' }, 'rejected');
    const fixtureSecret = '{{PASSWORD_uhi3ezhe}}';
    const fixtureSocks = 'socks5://fixture-user:' + encodeURIComponent(fixtureSecret) + '@127.0.0.1:9';
    const source = fixtureSocks + '#Local\nvless://11111111-1111-4111-8111-111111111111@127.0.0.1:9?security=tls&sni=fixture.example#VLESS\n' + fixtureSocks + '#Duplicate\ntrojan://secret@127.0.0.1:9#Unsupported';
    const preview = (await request('POST', subscription + '/preview', { expectedVersion: 1, content: Buffer.from(source).toString('base64') })).data;
    assert.equal(preview.nodes.length, 4);
    assert.doesNotMatch(JSON.stringify(preview), /11111111|fixture-secret|fixture-user/);
    const result = (await request('POST', subscription + '/import', { token: preview.token })).data;
    assert.deepEqual(result, { added: 2, skipped: 1, unsupported: 1, version: 2 });
    assert.deepEqual((await request('POST', subscription + '/import', { token: preview.token })).data, result);
    assert.equal((await request('GET', subscription)).data.version, 2);
    const listing = (await request('GET', root + '/proxy-nodes?groupId=' + group.id)).data;
    assert.equal(listing.records.length, 2);
    assert.doesNotMatch(JSON.stringify(listing), /fixture-secret|11111111|Cipher/);
    const update = (await request('POST', subscription + '/preview', {
      expectedVersion: 2, content: 'proxies:\n  - {name: Clash, type: http, server: 127.0.0.1, port: 9}',
    })).data;
    await request('POST', subscription + '/import', { token: preview.token }, 'rejected');
    assert.equal((await request('POST', subscription + '/import', { token: update.token })).data.added, 1);
    await request('POST', subscription + '/clear', { expectedVersion: 3 });
    assert.equal((await request('GET', root + '/proxy-nodes?groupId=' + group.id)).data.records.length, 3);
  } finally {
    if (group) await cleanup(group.id, groupName);
    await request('POST', '/api/v1/all/auth/logout');
  }
  await request('GET', '/api/v1/all/auth/info', undefined, 'rejected');
  fs.writeFileSync(path.join(__dirname, 'logs/subscriptions/http.json'), JSON.stringify({
    status: 'PASS', groupId: group.id, fixturesArchived: true, externalProbeRun: false, evidence,
  }, null, 2));
  console.log(JSON.stringify({ status: 'PASS', fixturesArchived: true, externalProbeRun: false }));
}
main().catch(error => { console.error(error.message); process.exitCode = 1; });
