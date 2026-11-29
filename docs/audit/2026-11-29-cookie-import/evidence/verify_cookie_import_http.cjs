const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const origin = 'http://127.0.0.1:3000';
const root = '/api/v1/admin/plugin/checkin';
const phase = process.argv[2] || 'green';
const directory = path.join(__dirname, 'logs/cookie-import');
fs.mkdirSync(directory, { recursive: true });
const evidence = [];
let cookies = '';
let csrf = '';

async function request(method, route, payload, expected = 200, withCsrf = true) {
  const response = await fetch(origin + route, {
    method,
    headers: {
      Origin: origin, 'X-App-Ut': 'web', 'X-App-Version': '1.0.0',
      'X-Device': 'Astral cookie import verification', 'X-OS': 'Windows',
      ...(cookies ? { Cookie: cookies } : {}),
      ...(cookies && withCsrf ? { 'X-CSRF-Token': csrf } : {}),
      ...(payload === undefined ? {} : { 'Content-Type': 'application/json' }),
    },
    body: payload === undefined ? undefined : JSON.stringify(payload),
    signal: AbortSignal.timeout(30000),
  });
  const body = await response.json();
  evidence.push({ method, route, http: response.status, code: body.code, errorCode: body.errorCode });
  assert.equal(response.status, 200, `${route}: HTTP ${response.status}`);
  assert.equal(body.code, expected, `${route}: ${body.msg}`);
  return { response, data: body.data, msg: body.msg };
}

async function main() {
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
    await request('POST', root + '/accounts/9223372036854775807/cookie-imports', {
      targetOrigin: 'https://cookie-import.example', header: 'session=fixture',
    }, 300);
    for (const executorType of ['HTTP', 'BROWSER']) {
      let site = (await request('POST', root + '/sites', {
        siteCode: 'cookie-import-' + crypto.randomUUID().slice(0, 8),
        name: 'Cookie 导入验证 ' + executorType,
        baseUrl: 'https://cookie-import.example/',
        templateType: 'LOGIN_REWARD', executorType, businessTimezone: 'Asia/Shanghai', dayResetAt: '00:00',
      })).data;
      let account;
      try {
        account = (await request('POST', root + '/accounts', {
          siteId: site.id, expectedSiteVersion: site.version, label: 'Cookie import fixture',
          expectedSubject: 'fixture-user', authType: 'COOKIE_IMPORT',
          siteAdapterType: executorType === 'BROWSER' ? 'BROWSER_COOKIE' : 'HTTP_COOKIE',
          useProxyPool: false, enabled: false,
        })).data;
        const route = root + '/accounts/' + account.id;
        const payload = { targetOrigin: 'https://cookie-import.example', header: 'session=fixture' };
        await request('POST', route + '/cookie-imports', payload, 403, false);
        const rejected = await request('POST', route + '/cookie-imports', payload, 300);
        assert.match(rejected.msg, /先.*发布.*操作流程/);
        const unchanged = (await request('GET', route)).data;
        assert.equal(unchanged.hasCookie, false);
        assert.equal(unchanged.sessionHealth, 'UNVERIFIED');
        assert.equal(unchanged.credentialVersion, account.credentialVersion);
        assert.equal(unchanged.version, account.version);
      } finally {
        if (account) {
          account = (await request('GET', root + '/accounts/' + account.id)).data;
          await request('POST', root + '/accounts/' + account.id + '/archive', {
            expectedVersion: account.version, reason: 'Cookie 导入验证完成',
          });
        }
        site = (await request('GET', root + '/sites/' + site.id)).data;
        await request('POST', root + '/sites/' + site.id + '/archive', {
          expectedVersion: site.version, reason: 'Cookie 导入验证完成',
        });
      }
    }
  } finally {
    await request('POST', '/api/v1/all/auth/logout');
  }
  await request('GET', '/api/v1/all/auth/info', undefined, 401);
}

main().then(() => {
  fs.writeFileSync(path.join(directory, phase + '-http.json'), JSON.stringify({
    status: 'PASS', evidence, externalSiteRequested: false, dispatcherEnabled: false,
  }, null, 2));
  console.log(JSON.stringify({ status: 'PASS', requests: evidence.length }));
}).catch(error => {
  fs.writeFileSync(path.join(directory, phase + '-http.json'), JSON.stringify({
    status: 'FAIL', evidence, error: error.message,
  }, null, 2));
  console.error(error.message);
  process.exitCode = 1;
});
