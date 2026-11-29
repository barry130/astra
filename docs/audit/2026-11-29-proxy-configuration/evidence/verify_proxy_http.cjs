const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const origin = 'http://127.0.0.1:3000';
const root = '/api/v1/admin/plugin/checkin';
let cookies = '';
let csrf = '';
const evidence = [];

async function request(method, route, payload) {
  const response = await fetch(origin + route, {
    method,
    headers: {
      Origin: origin,
      'X-App-Ut': 'web',
      'X-App-Version': '1.0.0',
      'X-Device': 'Astral local proxy verification',
      'X-OS': 'Windows',
      ...(cookies ? { Cookie: cookies, 'X-CSRF-Token': csrf } : {}),
      ...(payload === undefined ? {} : { 'Content-Type': 'application/json' }),
    },
    body: payload === undefined ? undefined : JSON.stringify(payload),
    signal: AbortSignal.timeout(15000),
  });
  const body = await response.json();
  evidence.push({ method, route, http: response.status, code: body.code });
  assert.equal(response.status, 200);
  assert.equal(body.code, 200, body.msg);
  return { response, data: body.data };
}

async function main() {
  const { data: key } = await request('GET', '/api/v1/all/auth/public-key');
  const encrypted = crypto.publicEncrypt({
    key: crypto.createPublicKey({ key: Buffer.from(key.publicKey, 'base64'), format: 'der', type: 'spki' }),
    padding: crypto.constants.RSA_PKCS1_OAEP_PADDING,
    oaepHash: 'sha256',
  }, Buffer.from('admin')).toString('base64');
  const login = await request('POST', '/api/v1/all/auth/login', { username: 'admin', password: encrypted });
  cookies = login.response.headers.getSetCookie().map(value => value.split(';')[0]).join('; ');
  csrf = login.data.csrfToken;
  let groupId;
  let nodeId;
  try {
    const groups = (await request('GET', root + '/proxy-groups?pageNum=1&pageSize=100')).data.records;
    const matches = groups.filter(item => item.name === 'fixture-proxy-20261129');
    assert.equal(matches.length, 1);
    groupId = matches[0].id;
    const group = (await request('GET', `${root}/proxy-groups/${groupId}/settings`)).data;
    assert.equal(group.healthCheckUrl, group.archived ? null : 'https://proxy-fixture.invalid/health');
    assert.equal(group.strategy, 'ROUND_ROBIN');
    assert.equal(group.stickyScope, 'SESSION');
    const nodes = (await request('GET', `${root}/proxy-nodes?groupId=${groupId}&pageNum=1&pageSize=100`)).data.records;
    assert.equal(nodes.length, 1);
    const node = nodes[0];
    nodeId = node.id;
    assert.equal(node.host, '127.0.0.1');
    assert.equal(node.port, 9);
    assert.equal(node.scheme, 'HTTP');
    assert.equal(node.enabled, false);
    assert.equal(node.healthState, 'DISABLED');
    assert.equal(node.hasUsername, false);
    assert.equal(node.hasPassword, false);
    if (!node.archivedAt) {
      const nodeArchive = await request('POST', `${root}/proxy-nodes/${node.id}/archive`, { expectedVersion: node.version });
      assert.equal(nodeArchive.data, null);
    }
    if (!group.archived) {
      const saved = (await request('PUT', `${root}/proxy-groups/${groupId}`, {
        expectedVersion: group.version, enabled: false, clearHealthCheckUrl: true,
      })).data;
      const groupArchive = await request('POST', `${root}/proxy-groups/${groupId}/archive`, { expectedVersion: saved.version });
      assert.equal(groupArchive.data, null);
    }
    const cleared = (await request('GET', `${root}/proxy-groups/${groupId}/settings`)).data;
    assert.equal(cleared.healthCheckUrl, null);
    assert.equal(cleared.enabled, false);
    assert.deepEqual(cleared.healthPolicy, group.healthPolicy);
    assert.equal(cleared.archived, true);
    const remainingGroups = (await request('GET', root + '/proxy-groups?pageNum=1&pageSize=100')).data.records;
    const remainingNodes = (await request('GET', `${root}/proxy-nodes?groupId=${groupId}&pageNum=1&pageSize=100`)).data.records;
    assert.ok(remainingGroups.find(item => item.id === groupId)?.archivedAt);
    assert.ok(remainingNodes.find(item => item.id === nodeId)?.archivedAt);
    if (group.archived) {
      const replay = (await request('POST', `${root}/proxy-groups`, {
        name: 'fixture-proxy-http-' + crypto.randomUUID(),
        strategy: 'ROUND_ROBIN', stickyScope: 'SESSION', enabled: false,
        healthCheckUrl: 'https://proxy-fixture.invalid/health',
      })).data;
      const replayNode = (await request('POST', `${root}/proxy-nodes`, {
        groupId: replay.id, scheme: 'HTTP', host: '127.0.0.1', port: 9, weight: 1, enabled: false,
      })).data;
      assert.equal((await request('POST', `${root}/proxy-nodes/${replayNode.id}/archive`, {
        expectedVersion: replayNode.version,
      })).data, null);
      const clearReplay = (await request('PUT', `${root}/proxy-groups/${replay.id}`, {
        expectedVersion: replay.version, clearHealthCheckUrl: true,
      })).data;
      assert.equal(clearReplay.healthCheckUrl, null);
      assert.deepEqual(clearReplay.healthPolicy, replay.healthPolicy);
      assert.equal((await request('POST', `${root}/proxy-groups/${replay.id}/archive`, {
        expectedVersion: clearReplay.version,
      })).data, null);
      assert.equal((await request('GET', `${root}/proxy-groups/${replay.id}/settings`)).data.archived, true);
      assert.equal((await request('GET', `${root}/proxy-nodes/${replayNode.id}/settings`)).data.archived, true);
    }
  } finally {
    await request('POST', '/api/v1/all/auth/logout');
  }
  const report = { status: 'PASS', groupId, nodeId, fixtureArchived: true, externalProbeRun: false, evidence };
  fs.writeFileSync(path.join(__dirname, 'logs/proxy/http.json'), JSON.stringify(report, null, 2));
  console.log(JSON.stringify({ status: report.status, groupId, nodeId, fixtureArchived: true }));
}

main().catch(error => { console.error(error); process.exitCode = 1; });
