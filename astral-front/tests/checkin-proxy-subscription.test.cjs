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
const preview = {
  token: 'snapshot-one', vlessAvailable: true,
  nodes: [
    { name: 'Tokyo', scheme: 'VLESS', host: 'proxy.example', port: 443, supported: true },
    { name: 'Other', scheme: 'VMESS', supported: false, reason: '暂不支持此协议' },
  ],
};
function fixture(respond = () => preview, configured = false) {
  const load = createSourceLoader();
  const client = load('api/client.ts');
  client.setCsrfToken('fixture-csrf');
  const calls = [];
  const saved = [];
  let version = 2;
  client.default.defaults.adapter = async config => {
    const call = { config, body: config.data ? JSON.parse(config.data) : null };
    calls.push(call);
    const result = config.method === 'get' ? { version, configured, updatedAt: null } : await respond(call);
    return { config, status: 200, statusText: 'OK', headers: {}, data:
      result?.failure ? { code: 300, msg: result.failure, data: null } : { code: 200, msg: 'OK', data: result } };
  };
  const Component = load('components/checkin/ProxySubscriptionDialog.tsx').ProxySubscriptionDialog;
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  return {
    calls, saved,
    async render(groupId = '91') {
      await React.act(async () => root.render(React.createElement(React.StrictMode, null,
        React.createElement(Component, { groupId, onSaved: () => saved.push(true), onClose() {} }))));
    },
    async close() { await React.act(async () => root.unmount()); container.remove(); },
    version(next) { version = next; },
  };
}
const control = text => {
  const label = [...document.querySelectorAll('label')].find(element => element.textContent.trim().startsWith(text));
  // These request-flow tests drive the native form bridge; popup interaction has browser coverage.
  return label?.querySelector('input,select,textarea') || label?.control;
};
const button = text => [...document.querySelectorAll('button')].find(element => element.textContent.trim() === text);
async function click(element) {
  assert.ok(element);
  await React.act(async () => element.click());
}
async function fill(element, value) {
  assert.ok(element);
  await React.act(async () => {
    Object.getOwnPropertyDescriptor(Object.getPrototypeOf(element), 'value').set.call(element, value);
    element.dispatchEvent(new dom.window.Event(element.tagName === 'SELECT' ? 'change' : 'input', { bubbles: true }));
  });
}
function deferred() {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
}

test('Hysteria2 import remains available when its core needs setup and confirms only the snapshot', async () => {
  const result = { token: 'hy2-preview', vlessAvailable: true, hysteria2Available: false,
    nodes: [{ name: 'Hy2 fixture', scheme: 'HYSTERIA2', host: 'proxy.example', port: 443, supported: true }] };
  const state = fixture(call => call.config.url.endsWith('/preview') ? result : { added: 1, skipped: 0, unsupported: 0, version: 3 });
  try {
    await state.render();
    await fill(control('导入来源'), 'content');
    await fill(control('订阅内容'), 'hy2://fixture@proxy.example');
    await click(button('获取节点'));
    assert.match(document.body.textContent, /发现 1 个节点 · 可导入 1 个/);
    assert.match(document.body.textContent, /Hysteria2 节点可以导入，使用前需配置/);
    assert.equal(button('确认导入').disabled, false);
    await click(button('确认导入'));
    assert.deepEqual(state.calls.find(call => call.config.url.endsWith('/import')).body, { token: 'hy2-preview' });
    assert.equal(state.saved.length, 1);
  } finally { await state.close(); }
});

test('URL import previews all nodes then confirms the exact snapshot without sending credentials again', async () => {
  const state = fixture(call => call.config.url.endsWith('/preview') ? preview : { added: 1, skipped: 0, unsupported: 1, version: 3 });
  try {
    await state.render();
    assert.equal(control('订阅地址').type, 'password');
    await fill(control('订阅地址'), 'https://sub.example/list?token=private');
    await click(button('获取节点'));
    const request = state.calls.find(call => call.config.url.endsWith('/preview'));
    assert.deepEqual(request.body, { expectedVersion: 2, url: 'https://sub.example/list?token=private' });
    assert.match(document.body.textContent, /发现 2 个节点 · 可导入 1 个/);
    assert.match(document.body.textContent, /暂不支持此协议/);
    await click(button('确认导入'));
    assert.deepEqual(state.calls.find(call => call.config.url.endsWith('/import')).body, { token: preview.token });
    assert.match(document.body.textContent, /新增 1 个节点/);
    assert.equal(state.saved.length, 1);
  } finally { await state.close(); }
});

test('editing the source invalidates preview and hidden source drafts do not enter payload', async () => {
  const state = fixture();
  try {
    await state.render();
    await fill(control('订阅地址'), 'https://sub.example/first');
    await click(button('获取节点'));
    await fill(control('订阅地址'), 'https://sub.example/second');
    assert.equal(button('确认导入').disabled, true);
    assert.doesNotMatch(document.body.textContent, /Tokyo/);
    await fill(control('导入来源'), 'content');
    await fill(control('订阅内容'), 'socks5://proxy.example:1080');
    await click(button('获取节点'));
    const writes = state.calls.filter(call => call.config.url.endsWith('/preview'));
    assert.deepEqual(writes[1].body, { expectedVersion: 2, content: 'socks5://proxy.example:1080' });
  } finally { await state.close(); }
});

test('URL visibility toggles locally and resets to hidden after changing the source', async () => {
  const state = fixture();
  try {
    await state.render();
    const input = control('订阅地址');
    await fill(input, 'https://sub.example/?token=private');
    const requests = state.calls.length;
    const toggle = document.querySelector('button[aria-label="显示订阅地址"]');
    assert.equal(input.type, 'password');
    assert.equal(toggle.getAttribute('aria-controls'), input.id);
    await click(toggle);
    assert.equal(input.type, 'text');
    assert.equal(input.value, 'https://sub.example/?token=private');
    assert.equal(toggle.getAttribute('aria-pressed'), 'true');
    await click(document.querySelector('button[aria-label="隐藏订阅地址"]'));
    assert.equal(input.type, 'password');
    await click(toggle);
    await fill(control('导入来源'), 'content');
    await fill(control('导入来源'), 'url');
    assert.equal(control('订阅地址').type, 'password');
    assert.equal(control('订阅地址').value, 'https://sub.example/?token=private');
    assert.equal(state.calls.length, requests);
  } finally { await state.close(); }
});

test('saved subscription update requires no secret readback and failed fetch preserves retry', async () => {
  let fail = true;
  const state = fixture(() => fail ? { failure: '获取失败' } : preview, true);
  try {
    await state.render();
    assert.equal(control('订阅地址'), undefined);
    await click(button('获取节点'));
    assert.match(document.body.textContent, /获取失败/);
    fail = false;
    await click(button('重试获取'));
    const writes = state.calls.filter(call => call.config.url.endsWith('/preview'));
    assert.deepEqual(writes[1].body, { expectedVersion: 2, useSaved: true });
    assert.equal(button('确认导入').disabled, false);
  } finally { await state.close(); }
});

test('download error preserves the URL and retries the download without refreshing settings', async () => {
  let fail = true;
  const state = fixture(() => fail ? { failure: '订阅域名 DNS 解析失败，请检查服务器 DNS' } : preview);
  try {
    await state.render();
    await fill(control('订阅地址'), 'https://sub.example/?token=private');
    await click(button('获取节点'));
    assert.match(document.querySelector('[role="alert"]').textContent, /DNS 解析失败/);
    assert.equal(control('订阅地址').value, 'https://sub.example/?token=private');
    const reads = state.calls.filter(call => call.config.method === 'get').length;
    fail = false;
    await click(button('重试获取'));
    const previews = state.calls.filter(call => call.config.url.endsWith('/preview'));
    assert.equal(previews.length, 2);
    assert.deepEqual(previews[1].body, previews[0].body);
    assert.equal(state.calls.filter(call => call.config.method === 'get').length, reads);
    assert.equal(document.querySelector('[role="alert"]'), null);
    assert.equal(button('确认导入').disabled, false);
  } finally { await state.close(); }
});

test('failed URL download offers content import and keeps the URL draft when switching back', async () => {
  const state = fixture(call => call.body.url ? { failure: '无法连接订阅服务器' } : preview);
  try {
    await state.render();
    await fill(control('订阅地址'), 'https://sub.example/?token=private');
    await click(button('获取节点'));
    await click(button('改为粘贴内容'));
    assert.equal(control('导入来源').value, 'content');
    assert.equal(document.querySelector('[role="alert"]'), null);
    await fill(control('订阅内容'), 'socks5://proxy.example:1080');
    await click(button('获取节点'));
    const latest = state.calls.filter(call => call.config.url.endsWith('/preview')).at(-1);
    assert.deepEqual(latest.body, { expectedVersion: 2, content: 'socks5://proxy.example:1080' });
    await fill(control('导入来源'), 'url');
    assert.equal(control('订阅地址').value, 'https://sub.example/?token=private');
    assert.equal(button('确认导入').disabled, true);
  } finally { await state.close(); }
});

test('switching groups ignores an old preview and unmount aborts outstanding requests', async () => {
  const pending = deferred();
  const state = fixture(() => pending.promise);
  try {
    await state.render();
    await fill(control('订阅地址'), 'https://sub.example/old');
    await click(button('获取节点'));
    const request = state.calls.find(call => call.config.url.endsWith('/preview'));
    await state.render('92');
    await React.act(async () => pending.resolve(preview));
    assert.equal(request.config.signal.aborted, true);
    assert.doesNotMatch(document.body.textContent, /Tokyo/);
    assert.equal(button('确认导入').disabled, true);
  } finally { await state.close(); }
});

test('unknown import response retries the same token and prevents changing the draft', async () => {
  let fail = true;
  const state = fixture(call => {
    if (call.config.url.endsWith('/preview')) return preview;
    if (fail) throw new Error('connection lost');
    return { added: 1, skipped: 0, unsupported: 1, version: 3 };
  });
  try {
    await state.render();
    await fill(control('订阅地址'), 'https://sub.example/');
    await click(button('获取节点'));
    await click(button('确认导入'));
    assert.equal(document.querySelector('fieldset').disabled, true);
    fail = false;
    await click(button('重试确认导入'));
    const writes = state.calls.filter(call => call.config.url.endsWith('/import'));
    assert.equal(writes.length, 2);
    assert.deepEqual(writes[0].body, writes[1].body);
    assert.equal(state.saved.length, 1);
  } finally { await state.close(); }
});

test('unsupported-only preview cannot import and invalid URL never reaches the server', async () => {
  const state = fixture(() => ({ ...preview, nodes: [preview.nodes[1]] }));
  try {
    await state.render();
    await fill(control('订阅地址'), 'http://sub.example/');
    await click(button('获取节点'));
    assert.equal(state.calls.filter(call => call.config.method === 'post').length, 0);
    assert.match(document.body.textContent, /请输入有效的 HTTPS/);
    await fill(control('订阅地址'), 'https://sub.example/');
    await click(button('获取节点'));
    assert.equal(button('确认导入').disabled, true);
  } finally { await state.close(); }
});
