const assert = require('node:assert/strict');
const { test } = require('node:test');
const { createSourceLoader } = require('./helpers/load-typescript.cjs');
const { JSDOM } = require(process.env.FRONT_TEST_JSDOM_PATH || 'jsdom');
const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'https://fixture.example' });
for (const key of ['window', 'document', 'HTMLElement', 'Element', 'Node', 'NodeFilter', 'Event', 'CustomEvent', 'MutationObserver', 'HTMLInputElement', 'HTMLTextAreaElement']) global[key] = dom.window[key];
Object.defineProperty(global, 'navigator', { configurable: true, value: dom.window.navigator });
global.getComputedStyle = dom.window.getComputedStyle.bind(dom.window);
global.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
global.requestAnimationFrame = callback => setTimeout(callback, 0);
global.cancelAnimationFrame = clearTimeout;
dom.window.matchMedia = query => ({ matches: false, media: query, addEventListener() {}, removeEventListener() {} });
global.IS_REACT_ACT_ENVIRONMENT = true;
const React = require('react');
const { createRoot } = require('react-dom/client');
const page = records => ({ records, total: records.length, pageNum: 1, pageSize: 100 });
const site = { id: '42', version: 3, executorType: 'HTTP', baseUrl: 'https://fixture.example' };
const existing = {
  id: '21', siteId: '42', version: 4, label: 'Fixture', expectedSubject: 'fixture-user',
  authType: 'COOKIE_IMPORT', siteAdapterType: 'HTTP_COOKIE', useProxyPool: false, enabled: false,
};

function fixture({ executor = 'HTTP', account = null, readSite } = {}) {
  const load = createSourceLoader();
  const api = load('api/client.ts');
  api.setCsrfToken('fixture-csrf');
  const { AccountEditorDialog } = load('components/checkin/CheckinEditors.tsx');
  const writes = [];
  const saved = [];
  const closed = [];
  api.default.defaults.adapter = async config => {
    let response;
    if (config.method !== 'get') {
      response = await new Promise(resolve => writes.push({ config, body: JSON.parse(config.data), resolve }));
    } else if (config.url.includes('/dict/')) {
      response = { code: 200, data: [
        { dictValue: 'COOKIE_IMPORT', dictLabel: '导入 Cookie' },
        { dictValue: 'DEVICE_CODE', dictLabel: '设备码授权' },
      ] };
    } else if (config.url.includes('/sites/')) {
      response = readSite ? await readSite(config) : { code: 200, data: { ...site, executorType: executor } };
    } else {
      response = { code: 200, data: page(config.url.includes('/providers') ? [{ id: '9', name: 'Fixture provider', enabled: true }] : []) };
    }
    return { config, status: 200, statusText: 'OK', headers: {}, data: { msg: 'OK', ...response } };
  };
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  return {
    writes, saved, closed,
    async render(siteId = '42') {
      await React.act(async () => root.render(React.createElement(AccountEditorDialog, {
        siteId, account, onSaved: () => saved.push(true), onClose: () => closed.push(true),
      })));
    },
    async resolve(index, response = { code: 200, data: { ...existing, version: 5 } }) {
      await React.act(async () => writes[index].resolve(response));
    },
    async close() { await React.act(async () => root.unmount()); container.remove(); },
  };
}
const control = text => [...document.querySelectorAll('label')].find(label => label.textContent.includes(text))?.querySelector('input,textarea,select');
const button = text => [...document.querySelectorAll('button')].find(item => item.textContent.trim() === text);
async function fill(text, value) {
  const element = control(text);
  assert.ok(element, text);
  await React.act(async () => {
    Object.getOwnPropertyDescriptor(Object.getPrototypeOf(element), 'value').set.call(element, value);
    element.dispatchEvent(new dom.window.Event(element.tagName === 'SELECT' ? 'change' : 'input', { bubbles: true }));
  });
}
async function click(text) {
  const element = button(text);
  assert.ok(element, text);
  await React.act(async () => element.dispatchEvent(new dom.window.MouseEvent('click', { bubbles: true })));
}
async function fillIdentity() {
  await fill('账号标签', 'Fixture');
  await fill('预期身份', 'fixture-user');
}

for (const [executor, adapter] of [['HTTP', 'HTTP_COOKIE'], ['BROWSER', 'BROWSER_COOKIE']]) {
  test(`${executor} creation selects its cookie adapter without exposing an editable adapter or provider`, async () => {
    const editor = fixture({ executor });
    try {
      await editor.render();
      await fillIdentity();
      assert.ok(!control('站点适配器'), 'adapter must not be a free-text field');
      assert.ok(!control('OAuth Provider'), 'cookie accounts must not show a provider');
      assert.match(document.body.textContent, /创建后.*Cookie 导入/);
      await click('创建账号');
      assert.equal(editor.writes.length, 1, document.body.textContent);
      assert.equal(editor.writes[0].body.siteAdapterType, adapter);
      assert.equal(editor.writes[0].body.expectedSiteVersion, 3);
      assert.equal(Object.hasOwn(editor.writes[0].body, 'providerId'), false);
      assert.equal(Object.hasOwn(editor.writes[0].body, 'header'), false);
      await editor.resolve(0);
      assert.equal(editor.saved.length, 1);
      assert.equal(editor.closed.length, 1);
    } finally { await editor.close(); }
  });
}

test('device authorization derives the bearer adapter and requires a provider', async () => {
  const editor = fixture();
  try {
    await editor.render();
    await fillIdentity();
    await fill('授权方式', 'DEVICE_CODE');
    await click('创建账号');
    assert.equal(editor.writes.length, 0);
    await fill('授权服务', '9');
    await click('创建账号');
    assert.equal(editor.writes[0].body.siteAdapterType, 'HTTP_BEARER');
    assert.equal(editor.writes[0].body.providerId, '9');
    await editor.resolve(0);
  } finally { await editor.close(); }
});

test('switching from device authorization to cookies excludes the hidden provider and permits retry', async () => {
  const editor = fixture();
  try {
    await editor.render();
    await fillIdentity();
    await fill('授权方式', 'DEVICE_CODE');
    await fill('授权服务', '9');
    await fill('授权方式', 'COOKIE_IMPORT');
    assert.ok(!control('授权服务'), 'cookie accounts must not show a provider');
    await click('创建账号');
    assert.equal(editor.writes[0].body.siteAdapterType, 'HTTP_COOKIE');
    assert.equal(Object.hasOwn(editor.writes[0].body, 'providerId'), false);
    await editor.resolve(0, { code: 320, msg: '账号标签已存在' });
    assert.equal(control('账号标签').value, 'Fixture');
    assert.equal(editor.closed.length, 0);
    await fill('账号标签', 'Retry');
    await click('创建账号');
    assert.equal(editor.writes[1].body.label, 'Retry');
    assert.equal(editor.writes[1].body.siteAdapterType, 'HTTP_COOKIE');
    await editor.resolve(1);
    assert.equal(editor.saved.length, 1);
  } finally { await editor.close(); }
});

test('an edit preserves a previously registered custom adapter instead of silently replacing it', async () => {
  const editor = fixture({ account: { ...existing, siteAdapterType: 'CUSTOM_COOKIE' } });
  try {
    await editor.render();
    await fill('账号标签', 'Renamed');
    assert.ok(!control('站点适配器'), 'adapter must not be a free-text field');
    await click('保存账号');
    assert.equal(editor.writes[0].body.siteAdapterType, 'CUSTOM_COOKIE');
    assert.equal(editor.writes[0].body.expectedVersion, 4);
    await editor.resolve(0);
  } finally { await editor.close(); }
});

test('site read failures block writes and retry preserves the account draft', async () => {
  let reads = 0;
  const editor = fixture({ readSite: async () => ++reads === 1
    ? { code: 320, msg: '站点暂不可读' }
    : { code: 200, data: { ...site, executorType: 'BROWSER' } },
  });
  try {
    await editor.render();
    await fillIdentity();
    assert.ok(button('创建账号').disabled);
    assert.match(document.body.textContent, /站点暂不可读/);
    await click('重试读取');
    assert.equal(control('账号标签').value, 'Fixture');
    await click('创建账号');
    assert.equal(editor.writes[0].body.siteAdapterType, 'BROWSER_COOKIE');
    await editor.resolve(0);
  } finally { await editor.close(); }
});

test('late site responses cannot choose the previous site adapter or version', async () => {
  const pending = [];
  const editor = fixture({ readSite: config => new Promise(resolve => pending.push({ config, resolve })) });
  try {
    await editor.render();
    await fillIdentity();
    assert.ok(button('创建账号').disabled);
    await editor.render('43');
    await React.act(async () => pending[1].resolve({ code: 200, data: { ...site, id: '43', version: 7, executorType: 'BROWSER' } }));
    await React.act(async () => pending[0].resolve({ code: 200, data: site }));
    await click('创建账号');
    assert.equal(editor.writes[0].body.siteId, '43');
    assert.equal(editor.writes[0].body.expectedSiteVersion, 7);
    assert.equal(editor.writes[0].body.siteAdapterType, 'BROWSER_COOKIE');
    await editor.resolve(0);
  } finally { await editor.close(); }
});
