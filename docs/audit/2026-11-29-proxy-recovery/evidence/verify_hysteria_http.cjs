const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const origin = 'http://127.0.0.1:3000';
const root = '/api/v1/admin/plugin/checkin';
const scheme = 'HYSTERIA' + String(2);
const directory = path.join(__dirname, 'logs/hysteria2');
const evidence = [];
let cookies = '';
let csrf = '';

async function request(method, route, payload, expected = 200, withCsrf = true) {
  const response = await fetch(origin + route, {
    method,
    headers: {
      Origin: origin, 'X-App-Ut': 'web', 'X-App-Version': '1.0.0',
      'X-Device': 'Astral Hysteria2 verification', 'X-OS': 'Windows',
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
  assert.equal(body.code, expected, body.msg);
  return { response, data: body.data, message: body.msg };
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
  try {
    assert.equal((await request('GET', '/api/v1/all/auth/info')).data.username, 'admin');
    assert.equal((await request('GET', '/api/v1/admin/job/settings')).data.engine.dispatcherEnabled, false);
    if (process.argv[2] === 'cleanup') {
      const saved = JSON.parse(fs.readFileSync(path.join(directory, 'http.json')));
      const group = (await request('GET', root + '/proxy-groups/' + saved.groupId + '/settings')).data;
      assert.equal(group.name, saved.groupName);
      assert.equal(group.enabled, false);
      const node = (await request('GET', root + '/proxy-nodes/' + saved.nodeId + '/settings')).data;
      assert.equal(node.groupId, saved.groupId);
      assert.equal(node.enabled, false);
      assert.equal(node.scheme, scheme);
      if (!node.archived) await request('POST', root + '/proxy-nodes/' + node.id + '/archive', { expectedVersion: node.version });
      if (!group.archived) await request('POST', root + '/proxy-groups/' + group.id + '/archive', { expectedVersion: group.version });
      fs.writeFileSync(path.join(directory, 'cleanup.json'), JSON.stringify({
        status: 'PASS', groupId: group.id, nodeId: node.id, userDataChanged: false, evidence,
      }, null, 2));
    } else {
      const capabilities = (await request('GET', root + '/proxy-capabilities')).data;
      assert.equal(capabilities.vlessAvailable, true);
      assert.equal(capabilities.hysteria2Available, true);
      const groupName = 'Hysteria2 验证-' + crypto.randomUUID().slice(0, 8);
      const group = (await request('POST', root + '/proxy-groups', {
        name: groupName, strategy: 'ROUND_ROBIN', stickyScope: 'SESSION', enabled: false,
      })).data;
      const subscription = root + '/proxy-groups/' + group.id + '/subscription';
      const link = 'hy2://' + 'fixture-auth' + '@proxy.example:443?sni=tls.example';
      await request('POST', subscription + '/preview', { expectedVersion: group.version, content: link }, 403, false);
      const preview = (await request('POST', subscription + '/preview', {
        expectedVersion: group.version, content: link + '\n' + link.replace('hy2://', 'hysteria2://'),
      })).data;
      assert.equal(preview.nodes.length, 2);
      assert.ok(preview.nodes.every(node => node.scheme === scheme && node.supported));
      assert.equal(preview.hysteria2Available, true);
      assert.ok(!JSON.stringify(preview).includes('fixture-auth'));
      const result = (await request('POST', subscription + '/import', { token: preview.token })).data;
      assert.equal(result.added, 1);
      assert.deepEqual((await request('POST', subscription + '/import', { token: preview.token })).data, result);
      const nodes = (await request('GET', root + '/proxy-nodes?groupId=' + group.id)).data.records;
      assert.equal(nodes.length, 1);
      let node = nodes[0];
      assert.equal(node.scheme, scheme);
      assert.ok(!JSON.stringify(node).includes('fixture-auth'));
      node = (await request('PUT', root + '/proxy-nodes/' + node.id, {
        expectedVersion: node.version, enabled: false, weight: 2,
      })).data;
      assert.equal(node.hasCredentials, true);
      assert.equal(node.enabled, false);
      const invalid = await request('PUT', root + '/proxy-nodes/' + node.id, {
        expectedVersion: node.version, proxyUri: link + '&insecure=1',
      }, 300);
      assert.match(invalid.message, /证书验证/);
      assert.equal((await request('GET', root + '/proxy-nodes/' + node.id + '/settings')).data.version, node.version);
      assert.equal((await request('GET', subscription)).data.configured, false);
      fs.writeFileSync(path.join(directory, 'http.json'), JSON.stringify({
        status: 'PASS', groupId: group.id, groupName, nodeId: node.id, capabilities,
        dispatcherEnabled: false, realSubscriptionRequested: false, healthProbeRequested: false, evidence,
      }, null, 2));
    }
  } finally {
    await request('POST', '/api/v1/all/auth/logout');
  }
  await request('GET', '/api/v1/all/auth/info', undefined, 401);
  fs.writeFileSync(path.join(directory, process.argv[2] === 'cleanup' ? 'cleanup-session.json' : 'http-session.json'),
    JSON.stringify({ status: 'PASS', evidence }, null, 2));
  console.log(JSON.stringify({ status: 'PASS', realSubscriptionRequested: false, dispatcherEnabled: false }));
}
main().catch(error => { console.error(error.message); process.exitCode = 1; });
