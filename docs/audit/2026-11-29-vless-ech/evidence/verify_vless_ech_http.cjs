const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const origin = 'http://127.0.0.1:3000';
const root = '/api/v1/admin/plugin/checkin';
const directory = path.join(__dirname, 'logs/vless-ech');
const evidence = [];
let cookies = '';
let csrf = '';

async function request(method, route, payload, expected = 200, withCsrf = true) {
  const response = await fetch(origin + route, {
    method,
    headers: {
      Origin: origin, 'X-App-Ut': 'web', 'X-App-Version': '1.0.0',
      'X-Device': 'Astral ECH verification', 'X-OS': 'Windows',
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
  let receipt;
  try {
    assert.equal((await request('GET', '/api/v1/all/auth/info')).data.username, 'admin');
    assert.equal((await request('GET', '/api/v1/admin/job/settings')).data.engine.dispatcherEnabled, false);
    assert.equal((await request('GET', root + '/proxy-capabilities')).data.vlessAvailable, true);
    if (process.argv[2] === 'cleanup') {
      const saved = JSON.parse(fs.readFileSync(path.join(directory, 'http.json')));
      const settings = (await request('GET', root + '/proxy-groups/' + saved.groupId + '/settings')).data;
      assert.equal(settings.name, saved.groupName);
      assert.equal(settings.enabled, false);
      if (!settings.archived) await request('POST', root + '/proxy-groups/' + settings.id + '/archive',
        { expectedVersion: settings.version });
      receipt = { status: 'PASS', groupId: settings.id, temporaryDataArchived: true };
    } else {
    const group = (await request('POST', root + '/proxy-groups', {
      name: 'ECH 验证-' + crypto.randomUUID().slice(0, 8), strategy: 'ROUND_ROBIN',
      stickyScope: 'SESSION', enabled: false,
    })).data;
    const subscription = root + '/proxy-groups/' + group.id + '/subscription';
    const canonical = 'vless://11111111-1111-4111-8111-111111111111@proxy.example:443'
      + '?encryption=none&security=tls&type=ws&fp=chrome&sni=tls.example&host=cdn.example&path=%2Fsocket&alpn='
      + '&ech=ech.example+https://dns.example/dns-query';
    const encoded = canonical.replace('ech.example+https://dns.example/dns-query',
      encodeURIComponent('ech.example+https://dns.example/dns-query'));
    const invalid = encoded.replace('security=tls', 'security=none');
    let node = (await request('POST', root + '/proxy-nodes', {
      groupId: group.id, scheme: 'VLESS', proxyUri: canonical, enabled: false, weight: 1, remark: 'ECH fixture',
    })).data;
    await request('POST', subscription + '/preview', { expectedVersion: group.version, content: encoded }, 403, false);
    const preview = (await request('POST', subscription + '/preview', {
      expectedVersion: group.version,
      content: Buffer.from(canonical + '#Canonical\n' + encoded + '#Encoded\n' + invalid + '#Rejected').toString('base64'),
    })).data;
    assert.equal(preview.nodes.length, 3);
    assert.ok(preview.nodes.slice(0, 2).every(item => item.supported));
    assert.equal(preview.nodes[2].supported, false);
    assert.match(preview.nodes[2].reason, /ECH.*TLS/);
    assert.ok(!JSON.stringify(preview).includes('ech.example'));
    assert.ok(!JSON.stringify(preview).includes('11111111'));
    const result = (await request('POST', subscription + '/import', { token: preview.token })).data;
    assert.equal(result.added, 0);
    assert.equal(result.skipped, 2);
    assert.equal(result.unsupported, 1);
    assert.deepEqual((await request('POST', subscription + '/import', { token: preview.token })).data, result);
    node = (await request('PUT', root + '/proxy-nodes/' + node.id, {
      expectedVersion: node.version, proxyUri: encoded.replace('ech.example', 'updated.example'),
    })).data;
    assert.equal(node.hasCredentials, true);
    const rejected = await request('PUT', root + '/proxy-nodes/' + node.id, {
      expectedVersion: node.version, proxyUri: invalid,
    }, 300);
    assert.match(rejected.message, /ECH/);
    assert.equal((await request('GET', root + '/proxy-nodes/' + node.id + '/settings')).data.version, node.version);
    await request('POST', root + '/proxy-nodes/' + node.id + '/archive', { expectedVersion: node.version });
    receipt = {
      status: 'PASS', groupId: group.id, groupName: group.name, nodeId: node.id, temporaryNodeArchived: true,
      dispatcherEnabled: false, realSubscriptionRequested: false, healthProbeRequested: false,
    };
    }
  } finally {
    await request('POST', '/api/v1/all/auth/logout');
  }
  await request('GET', '/api/v1/all/auth/info', undefined, 401);
  fs.writeFileSync(path.join(directory, process.argv[2] === 'cleanup' ? 'cleanup.json' : 'http.json'),
    JSON.stringify({ ...receipt, evidence }, null, 2));
  console.log(JSON.stringify(receipt));
}
main().catch(error => { console.error(error.message); process.exitCode = 1; });
