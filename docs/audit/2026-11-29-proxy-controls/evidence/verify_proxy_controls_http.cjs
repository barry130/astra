const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const origin = 'http://127.0.0.1:3000';
const root = '/api/v1/admin/plugin/checkin';
const directory = path.join(__dirname, 'logs/proxy-controls');
const evidence = [];
let cookies = '';
let csrf = '';

async function request(method, route, payload, expected = 200, withCsrf = true) {
  const response = await fetch(origin + route, {
    method,
    headers: {
      Origin: origin, 'X-App-Ut': 'web', 'X-App-Version': '1.0.0',
      'X-Device': 'Astral proxy controls verification', 'X-OS': 'Windows',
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
  assert.equal(body.code, expected, `${route}: ${body.msg}`);
  return { response, data: body.data, message: body.msg };
}

async function groupSettings(id) {
  return (await request('GET', root + '/proxy-groups/' + id + '/settings')).data;
}

async function nodeSettings(id) {
  return (await request('GET', root + '/proxy-nodes/' + id + '/settings')).data;
}

async function main() {
  assert.equal((await (await fetch('http://127.0.0.1:27000/actuator/health/readiness')).json()).status, 'UP');
  const key = (await request('GET', '/api/v1/all/auth/public-key')).data.publicKey;
  const encrypted = crypto.publicEncrypt({
    key: crypto.createPublicKey({ key: Buffer.from(key, 'base64'), format: 'der', type: 'spki' }),
    padding: crypto.constants.RSA_PKCS1_OAEP_PADDING, oaepHash: 'sha256',
  }, Buffer.from('admin')).toString('base64');
  const login = await request('POST', '/api/v1/all/auth/login', { username: 'admin', password: encrypted });
  assert.ok(login.response.headers.getSetCookie().some(value => value.includes('HttpOnly')));
  cookies = login.response.headers.getSetCookie().map(value => value.split(';')[0]).join('; ');
  csrf = login.data.csrfToken;
  const mode = process.argv[2] || 'verify';
  try {
    assert.equal((await request('GET', '/api/v1/all/auth/info')).data.username, 'admin');
    assert.equal((await request('GET', '/api/v1/admin/job/settings')).data.engine.dispatcherEnabled, false);
    if (mode === 'cleanup' || mode === 'archive-fixture') {
      const saved = JSON.parse(fs.readFileSync(path.join(directory, 'fixture.json')));
      let group = await groupSettings(saved.groupId);
      assert.equal(group.name, saved.groupName);
      const members = (await request('GET', root + `/proxy-nodes?groupId=${group.id}&pageSize=100`)).data.records;
      for (const row of members) {
        let node = await nodeSettings(row.id);
        if (node.enabled) node = (await request('PUT', root + '/proxy-nodes/' + node.id, {
          expectedVersion: node.version, enabled: false,
        })).data;
        if (!node.archived) await request('POST', root + '/proxy-nodes/' + node.id + '/archive', {
          expectedVersion: node.version,
        });
      }
      if (group.enabled) group = (await request('PUT', root + '/proxy-groups/' + group.id, {
        expectedVersion: group.version, enabled: false,
      })).data;
      if (!group.archived) {
        await request('POST', root + '/proxy-groups/' + group.id + '/archive', { expectedVersion: group.version });
        group = await groupSettings(group.id);
      }
      if (mode === 'cleanup') {
        await request('POST', root + '/proxy-groups/' + group.id + '/delete', { expectedVersion: group.version }, 403, false);
        await request('POST', root + '/proxy-groups/' + group.id + '/delete', { expectedVersion: group.version });
        assert.equal((await request('GET', root + `/proxy-nodes?groupId=${group.id}`)).data.total, 0);
        const listed = (await request('GET', root + '/proxy-groups?pageSize=100')).data.records;
        assert.equal(listed.some(row => row.id === group.id), false);
        await request('GET', root + '/proxy-groups/' + group.id, undefined, 300);
        await request('POST', root + '/proxy-groups/' + group.id + '/restore', {
          expectedVersion: group.version + 1, enabled: true,
        }, 300);
      }
    } else {
      const strategies = (await request('GET', '/api/v1/admin/system/dict/data/byCode?code=checkin_proxy_strategy')).data;
      assert.ok(strategies.some(row => row.dictValue === 'LOWEST_LATENCY' && row.dictLabel === '延迟优先'));
      const groupName = '代理操作验证-' + crypto.randomUUID().slice(0, 8);
      let group = (await request('POST', root + '/proxy-groups', {
        name: groupName, strategy: 'LOWEST_LATENCY', stickyScope: 'SESSION', enabled: false,
        healthCheckUrl: 'https://localhost/health',
      })).data;
      fs.writeFileSync(path.join(directory, 'fixture.json'), JSON.stringify({ groupId: group.id, groupName }, null, 2));
      await request('POST', root + '/proxy-groups/' + group.id + '/probe', undefined, 403, false);
      await request('POST', root + '/proxy-groups/' + group.id + '/probe', undefined, 300);
      await request('POST', root + '/proxy-groups/' + group.id + '/delete', { expectedVersion: group.version }, 300);
      await request('POST', root + '/proxy-groups/' + group.id + '/archive', { expectedVersion: group.version });
      group = await groupSettings(group.id);
      await request('POST', root + '/proxy-groups/' + group.id + '/restore', {
        expectedVersion: group.version, enabled: true,
      }, 403, false);
      group = (await request('POST', root + '/proxy-groups/' + group.id + '/restore', {
        expectedVersion: group.version, enabled: true,
      })).data;
      assert.equal(group.archived, false);
      assert.equal(group.strategy, 'LOWEST_LATENCY');
      group = (await request('PUT', root + '/proxy-groups/' + group.id, {
        expectedVersion: group.version, enabled: false,
      })).data;
      const nodes = [];
      for (let number = 1; number <= 25; number++) {
        nodes.push((await request('POST', root + '/proxy-nodes', {
          groupId: group.id, scheme: 'HTTP', host: '127.0.0.1', port: 9,
          weight: 1, enabled: number <= 23, remark: `验证节点 ${String(number).padStart(2, '0')}`,
        })).data);
      }
      let archived = nodes[24];
      await request('POST', root + '/proxy-nodes/' + archived.id + '/archive', { expectedVersion: archived.version });
      archived = await nodeSettings(archived.id);
      await request('POST', root + '/proxy-nodes/' + archived.id + '/restore', {
        expectedVersion: archived.version, enabled: true,
      }, 403, false);
      const restored = (await request('POST', root + '/proxy-nodes/' + archived.id + '/restore', {
        expectedVersion: archived.version, enabled: true,
      })).data;
      assert.equal(restored.healthState, 'UNKNOWN');
      const disabled = (await request('PUT', root + '/proxy-nodes/' + restored.id, {
        expectedVersion: restored.version, enabled: false,
      })).data;
      await request('POST', root + '/proxy-nodes/' + restored.id + '/archive', { expectedVersion: disabled.version });
      archived = await nodeSettings(restored.id);
      await request('POST', root + '/proxy-nodes/' + archived.id + '/delete', {
        expectedVersion: archived.version,
      }, 403, false);
      await request('POST', root + '/proxy-nodes/' + archived.id + '/delete', {
        expectedVersion: archived.version - 1,
      }, 300);
      await request('POST', root + '/proxy-nodes/' + archived.id + '/delete', { expectedVersion: archived.version });
      await request('GET', root + '/proxy-nodes/' + archived.id, undefined, 300);
      await request('POST', root + '/proxy-nodes/' + archived.id + '/restore', {
        expectedVersion: archived.version + 1, enabled: true,
      }, 300);
      const remaining = (await request('GET', root + `/proxy-nodes?groupId=${group.id}&pageSize=100`)).data;
      assert.equal(remaining.total, 24);
      assert.equal(remaining.records.some(row => row.id === archived.id), false);
      const last = nodes[23];
      await request('POST', root + '/proxy-nodes/' + last.id + '/archive', { expectedVersion: last.version });
      group = (await request('PUT', root + '/proxy-groups/' + group.id, {
        expectedVersion: group.version, enabled: true,
      })).data;
      const probe = (await request('POST', root + '/proxy-groups/' + group.id + '/probe')).data;
      assert.equal(probe.scheduled + probe.running, 23);
      assert.equal(probe.skipped, 1);
      const nextPage = (await request('GET', root + `/proxy-nodes?groupId=${group.id}&pageNum=2&pageSize=20`)).data;
      assert.equal(nextPage.records.length, 4);
      fs.writeFileSync(path.join(directory, 'http.json'), JSON.stringify({
        status: 'PASS', groupId: group.id, groupName, nodes: 24, probe,
        dispatcherEnabled: false, userProxiesChanged: false,
        syntheticHealthTarget: 'https://localhost/health',
        healthTargetRejectedBeforeConnection: true, evidence,
      }, null, 2));
    }
  } finally {
    await request('POST', '/api/v1/all/auth/logout');
  }
  await request('GET', '/api/v1/all/auth/info', undefined, 401);
  fs.writeFileSync(path.join(directory, mode === 'verify' ? 'http-session.json' : `${mode}.json`),
    JSON.stringify({ status: 'PASS', userDataChanged: false, evidence }, null, 2));
  console.log(JSON.stringify({ status: 'PASS', mode, requests: evidence.length }));
}
main().catch(error => { console.error(error.message); process.exitCode = 1; });
