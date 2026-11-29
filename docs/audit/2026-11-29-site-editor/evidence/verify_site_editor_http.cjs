const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const origin = 'http://127.0.0.1:3000';
const root = '/api/v1/admin/plugin/checkin';
const directory = path.join(__dirname, 'logs/site-editor');
const evidence = [];
let cookies = '';
let csrf = '';

async function request(method, route, payload, expected = 200, withCsrf = true) {
  const response = await fetch(origin + route, {
    method,
    headers: {
      Origin: origin, 'X-App-Ut': 'web', 'X-App-Version': '1.0.0',
      'X-Device': 'Astral site editor verification', 'X-OS': 'Windows',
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
  const mode = process.argv[2] || 'verify';
  assert.ok(['verify', 'cleanup-browser'].includes(mode));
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
    if (mode === 'verify') {
      const body = {
        siteCode: 'site-editor-http-' + crypto.randomUUID().slice(0, 8),
        name: '站点表单回归（临时）',
        baseUrl: 'https://site-editor.example/path/',
        templateType: 'LOGIN_REWARD', executorType: 'HTTP',
        businessTimezone: 'Asia/Shanghai', dayResetAt: '04:00',
      };
      await request('POST', root + '/sites', body, 403, false);
      let site = (await request('POST', root + '/sites', body)).data;
      fs.writeFileSync(path.join(directory, 'http-fixture.json'), JSON.stringify({
        id: site.id, siteCode: body.siteCode, cleanup: 'pending',
      }, null, 2));
      try {
        assert.deepEqual(site.allowedOrigins, ['https://site-editor.example']);
        assert.equal(site.dayResetAt, '04:00:00');
        assert.equal(site.enabled, false);
        const route = root + '/sites/' + site.id;
        let read = (await request('GET', route)).data;
        assert.deepEqual(read.allowedOrigins, site.allowedOrigins);
        assert.equal(read.dayResetAt, '04:00:00');
        const { siteCode, ...editable } = body;
        site = (await request('PUT', route, {
          ...editable, expectedVersion: site.version, allowedOrigins: ['https://extra.example'], dayResetAt: '05:15:30',
        })).data;
        assert.deepEqual(site.allowedOrigins, ['https://site-editor.example', 'https://extra.example']);
        assert.equal(site.dayResetAt, '05:15:30');
        site = (await request('PUT', route, { ...editable, name: '站点表单回归（已编辑）', expectedVersion: site.version })).data;
        assert.deepEqual(site.allowedOrigins, ['https://site-editor.example', 'https://extra.example']);
        site = (await request('PUT', route, { ...editable, expectedVersion: site.version, allowedOrigins: [] })).data;
        assert.deepEqual(site.allowedOrigins, ['https://site-editor.example']);
        for (const invalid of [
          { allowedOrigins: ['http://extra.example'] },
          { allowedOrigins: ['https://extra.example/path'] },
          { dayResetAt: '24:00' },
        ]) {
          await request('PUT', route, { ...editable, expectedVersion: site.version, ...invalid }, 320);
          read = (await request('GET', route)).data;
          assert.equal(read.version, site.version);
          assert.equal(read.name, site.name);
          assert.deepEqual(read.allowedOrigins, site.allowedOrigins);
        }
        await request('PUT', route, { ...editable, expectedVersion: 1, allowedOrigins: [] }, 300);
        site = (await request('PATCH', route, { expectedVersion: site.version, enabled: false })).data;
        assert.deepEqual(site.allowedOrigins, ['https://site-editor.example']);
      } finally {
        site = (await request('GET', root + '/sites/' + site.id)).data;
        await request('POST', root + '/sites/' + site.id + '/archive', {
          expectedVersion: site.version, reason: '本地站点表单回归完成',
        });
        fs.writeFileSync(path.join(directory, 'http-fixture.json'), JSON.stringify({
          id: site.id, siteCode: body.siteCode, cleanup: 'archived',
        }, null, 2));
      }
    } else {
      const fixtureCode = 'site-editor-browser-20261129';
      const listed = (await request('GET', root + '/sites?pageSize=100')).data.records;
      const sites = listed.filter(site => site.siteCode === fixtureCode);
      assert.equal(sites.length, 1);
      const site = (await request('GET', root + '/sites/' + sites[0].id)).data;
      assert.equal(site.siteCode, fixtureCode);
      assert.equal(site.enabled, false);
      assert.deepEqual(site.allowedOrigins, ['https://site-editor-browser.example']);
      assert.equal(site.dayResetAt, '04:00:00');
      assert.equal(site.version, 2);
      await request('POST', root + '/sites/' + site.id + '/archive', {
        expectedVersion: site.version, reason: '浏览器站点表单回归完成',
      });
    }
  } finally {
    await request('POST', '/api/v1/all/auth/logout');
  }
  await request('GET', '/api/v1/all/auth/info', undefined, 401);
  fs.writeFileSync(path.join(directory, `http-${mode}.json`), JSON.stringify({
    status: 'PASS', evidence, dispatcherEnabled: false, externalSiteRequested: false,
    userSitesChanged: false,
  }, null, 2));
  console.log(JSON.stringify({ status: 'PASS', mode }));
}
main().catch(error => { console.error(error.message); process.exitCode = 1; });
