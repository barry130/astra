const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const origin = 'http://127.0.0.1:3000';
const root = '/api/v1/admin/plugin/checkin';
const directory = path.join(__dirname, 'logs/account-editor');
const evidence = [];
let cookies = '';
let csrf = '';

async function request(method, route, payload, expected = 200, withCsrf = true) {
  const response = await fetch(origin + route, {
    method,
    headers: {
      Origin: origin, 'X-App-Ut': 'web', 'X-App-Version': '1.0.0',
      'X-Device': 'Astral account editor verification', 'X-OS': 'Windows',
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
  return { response, data: body.data };
}

async function main() {
  assert.equal((await (await fetch('http://127.0.0.1:27000/actuator/health/readiness')).json()).status, 'UP');
  assert.equal((await fetch(origin + '/login')).status, 200);
  const key = (await request('GET', '/api/v1/all/auth/public-key')).data.publicKey;
  const password = crypto.publicEncrypt({
    key: crypto.createPublicKey({ key: Buffer.from(key, 'base64'), format: 'der', type: 'spki' }),
    padding: crypto.constants.RSA_PKCS1_OAEP_PADDING, oaepHash: 'sha256',
  }, Buffer.from('admin')).toString('base64');
  const login = await request('POST', '/api/v1/all/auth/login', { username: 'admin', password });
  cookies = login.response.headers.getSetCookie().map(value => value.split(';')[0]).join('; ');
  csrf = login.data.csrfToken;
  try {
    assert.equal((await request('GET', '/api/v1/all/auth/info')).data.username, 'admin');
    assert.equal((await request('GET', '/api/v1/admin/job/settings')).data.engine.dispatcherEnabled, false);
    for (const executorType of ['HTTP', 'BROWSER']) {
      const siteInput = {
        siteCode: 'account-editor-' + executorType.toLowerCase() + '-' + crypto.randomUUID().slice(0, 8),
        name: '账号表单验证 ' + executorType,
        baseUrl: 'https://account-editor.example/',
        templateType: 'LOGIN_REWARD', executorType, businessTimezone: 'Asia/Shanghai', dayResetAt: '00:00',
      };
      let site = (await request('POST', root + '/sites', siteInput)).data;
      let account;
      const fixtureFile = path.join(directory, `http-fixture-${executorType.toLowerCase()}.json`);
      fs.writeFileSync(fixtureFile, JSON.stringify({ siteId: site.id, cleanup: 'pending' }, null, 2));
      try {
        const payload = {
          siteId: site.id, expectedSiteVersion: site.version, label: 'Fixture',
          expectedSubject: 'fixture-user', authType: 'COOKIE_IMPORT',
          siteAdapterType: executorType === 'BROWSER' ? 'BROWSER_COOKIE' : 'HTTP_COOKIE',
          useProxyPool: false, enabled: false,
        };
        await request('POST', root + '/accounts', payload, 403, false);
        account = (await request('POST', root + '/accounts', payload)).data;
        fs.writeFileSync(fixtureFile, JSON.stringify({ siteId: site.id, accountId: account.id, cleanup: 'pending' }, null, 2));
        assert.equal(account.enabled, false);
        assert.equal(account.sessionHealth, 'UNVERIFIED');
        assert.equal(account.siteAdapterType, payload.siteAdapterType);
        const route = root + '/accounts/' + account.id;
        assert.equal((await request('GET', route)).data.siteAdapterType, payload.siteAdapterType);
        const edit = {
          label: 'Renamed fixture', expectedSubject: payload.expectedSubject, authType: payload.authType,
          siteAdapterType: payload.siteAdapterType, useProxyPool: false, enabled: false,
          expectedVersion: account.version,
        };
        account = (await request('PUT', route, edit)).data;
        assert.equal(account.label, 'Renamed fixture');
        await request('PUT', route, { ...edit, label: 'Must not persist', siteAdapterType: 'session=fixture', expectedVersion: account.version }, 320);
        const unchanged = (await request('GET', route)).data;
        assert.equal(unchanged.label, account.label);
        assert.equal(unchanged.version, account.version);
        assert.equal(unchanged.siteAdapterType, payload.siteAdapterType);
        if (executorType === 'HTTP') {
          await request('POST', root + '/accounts', { ...payload, siteAdapterType: 'BROWSER_COOKIE' }, 300);
        }
      } finally {
        if (account) {
          account = (await request('GET', root + '/accounts/' + account.id)).data;
          await request('POST', root + '/accounts/' + account.id + '/archive', {
            expectedVersion: account.version, reason: '本地账号表单验证完成',
          });
        }
        site = (await request('GET', root + '/sites/' + site.id)).data;
        await request('POST', root + '/sites/' + site.id + '/archive', {
          expectedVersion: site.version, reason: '本地账号表单验证完成',
        });
        fs.writeFileSync(fixtureFile, JSON.stringify({ siteId: site.id, accountId: account?.id, cleanup: 'archived' }, null, 2));
      }
    }
  } finally {
    await request('POST', '/api/v1/all/auth/logout');
  }
  await request('GET', '/api/v1/all/auth/info', undefined, 401);
  fs.writeFileSync(path.join(directory, 'http.json'), JSON.stringify({
    status: 'PASS', evidence, dispatcherEnabled: false, externalSiteRequested: false,
    userAccountsChanged: false,
  }, null, 2));
  console.log(JSON.stringify({ status: 'PASS', requests: evidence.length }));
}
main().catch(error => { console.error(error.message); process.exitCode = 1; });
