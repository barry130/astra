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
const existing = {
  id: '42', siteCode: 'fixture', name: 'Fixture', baseUrl: 'https://fixture.example/path/',
  allowedOrigins: ['https://fixture.example', 'https://api.example'],
  templateType: 'LOGIN_REWARD', executorType: 'HTTP', businessTimezone: 'Asia/Shanghai',
  dayResetAt: '04:00:30', enabled: false, version: 3,
};

function fixture(site = null) {
  const load = createSourceLoader();
  const api = load('api/client.ts');
  api.setCsrfToken('fixture-csrf');
  const { SiteEditorDialog } = load('components/checkin/CheckinEditors.tsx');
  const writes = [];
  const saved = [];
  const closed = [];
  api.default.defaults.adapter = async config => {
    let response;
    if (config.method === 'get' && config.url.includes('/dict/')) {
      const template = config.params.code === 'checkin_template_type';
      response = { code: 200, data: [{ dictValue: template ? 'LOGIN_REWARD' : 'HTTP', dictLabel: template ? '登录奖励' : 'HTTP请求' }] };
    } else {
      response = await new Promise(resolve => writes.push({ config, body: JSON.parse(config.data), resolve }));
    }
    return { config, status: 200, statusText: 'OK', headers: {}, data: { msg: 'OK', ...response } };
  };
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  return {
    writes, saved, closed,
    async render() { await React.act(async () => root.render(React.createElement(SiteEditorDialog, { site, onSaved: () => saved.push(true), onClose: () => closed.push(true) }))); },
    async resolve(index, response = { code: 200, data: { ...existing, version: 4 } }) { await React.act(async () => writes[index].resolve(response)); },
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
async function fillNew() {
  await fill('站点标识', 'fixture');
  await fill('站点名称', 'Fixture');
  await fill('站点地址', 'https://fixture.example/path/');
  await fill('站点任务用途', 'LOGIN_REWARD');
  await fill('如何操作网站', 'HTTP');
  assert.equal(control('站点任务用途').value, 'LOGIN_REWARD', document.body.textContent);
  assert.equal(control('如何操作网站').value, 'HTTP', document.body.textContent);
}

test('default site creation sends an explicit empty extra list and a canonical reset time', async () => {
  const editor = fixture();
  try {
    await editor.render();
    await fillNew();
    assert.equal(document.querySelector('details').open, false);
    await click('创建站点');
    assert.equal(editor.writes.length, 1, document.querySelector('[role="alert"]')?.textContent);
    assert.equal(editor.writes[0].config.method, 'post');
    assert.deepEqual(editor.writes[0].body.allowedOrigins, []);
    assert.equal(editor.writes[0].body.dayResetAt, '04:00:00');
    assert.ok(button('保存中…').disabled);
    await editor.resolve(0);
    assert.equal(editor.saved.length, 1);
    assert.equal(editor.closed.length, 1);
  } finally { await editor.close(); }
});

test('editing shows only extra origins and clearing them persists an explicit empty list', async () => {
  const editor = fixture(existing);
  try {
    await editor.render();
    assert.equal(control('额外允许访问').value, 'https://api.example');
    await fill('额外允许访问', '');
    await click('保存站点');
    assert.equal(editor.writes.length, 1);
    assert.equal(editor.writes[0].config.method, 'put');
    assert.ok(editor.writes[0].config.url.endsWith('/sites/42'));
    assert.deepEqual(editor.writes[0].body.allowedOrigins, []);
    assert.equal(editor.writes[0].body.dayResetAt, '04:00:30');
    assert.equal(editor.writes[0].body.expectedVersion, 3);
    await editor.resolve(0);
  } finally { await editor.close(); }
});

test('changing the base URL retains entered extras without retaining the old primary origin', async () => {
  const editor = fixture(existing);
  try {
    await editor.render();
    await fill('站点地址', 'https://next.example/');
    await fill('新的一天从几点开始', '05:30');
    await click('保存站点');
    assert.deepEqual(editor.writes[0].body.allowedOrigins, ['https://api.example']);
    assert.equal(editor.writes[0].body.baseUrl, 'https://next.example/');
    assert.equal(editor.writes[0].body.dayResetAt, '05:30:00');
    await editor.resolve(0);
  } finally { await editor.close(); }
});

test('rejected creation retains the draft and can retry successfully without reopening', async () => {
  const editor = fixture();
  try {
    await editor.render();
    await fillNew();
    await fill('额外允许访问', ' https://api.example \n\nhttps://cdn.example ');
    await click('创建站点');
    await editor.resolve(0, { code: 320, msg: '站点标识已存在' });
    assert.match(document.querySelector('[role="alert"]').textContent, /站点标识已存在/);
    assert.equal(control('站点地址').value, 'https://fixture.example/path/');
    assert.equal(editor.closed.length, 0);
    await fill('站点标识', 'fixture-retry');
    await click('创建站点');
    assert.equal(editor.writes.length, 2);
    assert.equal(editor.writes[1].body.siteCode, 'fixture-retry');
    assert.deepEqual(editor.writes[1].body.allowedOrigins, ['https://api.example', 'https://cdn.example']);
    await editor.resolve(1);
    assert.equal(editor.saved.length, 1);
  } finally { await editor.close(); }
});
