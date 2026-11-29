const assert = require('node:assert/strict');
const { test } = require('node:test');
const { createSourceLoader } = require('./helpers/load-typescript.cjs');
const { JSDOM } = require(process.env.FRONT_TEST_JSDOM_PATH || 'jsdom');
const dom = new JSDOM('<!doctype html><html><body></body></html>', {
  url: 'https://fixture.example',
});
for (const key of [
  'window', 'document', 'HTMLElement', 'Element', 'Node', 'NodeFilter', 'Event',
  'CustomEvent', 'MutationObserver', 'HTMLInputElement', 'HTMLTextAreaElement',
]) global[key] = dom.window[key];
Object.defineProperty(global, 'navigator', { configurable: true, value: dom.window.navigator });
global.getComputedStyle = dom.window.getComputedStyle.bind(dom.window);
global.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
global.requestAnimationFrame = callback => setTimeout(callback, 0);
global.cancelAnimationFrame = clearTimeout;
dom.window.matchMedia = query => ({
  matches: false, media: query, addEventListener() {}, removeEventListener() {},
});
global.IS_REACT_ACT_ENVIRONMENT = true;
const React = require('react');
const { createRoot } = require('react-dom/client');
const group = {
  id: '91', version: 7, name: 'Local fixture', enabled: true,
  strategy: 'ROUND_ROBIN', stickyScope: 'SESSION',
};
const settings = {
  ...group,
  healthCheckUrl: 'https://probe.example/health',
  healthPolicy: {
    intervalSeconds: 120, failureThreshold: 3, recoveryThreshold: 2, minStatus: 200, maxStatus: 299,
  },
};
const node = {
  id: '92', groupId: '91', version: 4, scheme: 'HTTP', host: '127.0.0.1', port: 7890,
  weight: 1, enabled: false, healthState: 'DISABLED', hasUsername: true, hasPassword: true,
};
function fixture(componentName, props, respond = () => settings, path = 'components/checkin/CheckinWorkflowEditors.tsx') {
  const load = createSourceLoader();
  const api = load('api/client.ts');
  api.setCsrfToken('fixture-csrf');
  const calls = [];
  const saved = [];
  const closed = [];
  api.default.defaults.adapter = async config => {
    let result;
    if (config.url.includes('/dict/')) {
      const dictionaries = {
        checkin_proxy_strategy: [
          { value: 'ROUND_ROBIN', label: '轮询' }, { value: 'WEIGHTED_RANDOM', label: '加权随机' },
          { value: 'LOWEST_LATENCY', label: '延迟优先' },
        ],
        checkin_proxy_sticky_scope: [
          { value: 'EXECUTION', label: '执行实例' }, { value: 'SESSION', label: '持久会话' },
        ],
      };
      result = (dictionaries[config.params.code] ?? []).map(option => ({
        dictValue: option.value, dictLabel: option.label,
      }));
    } else {
      const call = { config, body: config.data ? JSON.parse(config.data) : undefined };
      calls.push(call);
      result = await respond(call);
    }
    return {
      config, status: 200, statusText: 'OK', headers: {},
      data: result?.failure
        ? { code: 300, msg: result.failure, data: null }
        : { code: 200, msg: 'OK', data: result },
    };
  };
  const Component = load(path)[componentName];
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  return {
    calls, saved, closed,
    async render(next = props) {
      await React.act(async () => root.render(React.createElement(Component, {
        ...next, onSaved: () => saved.push(true), onClose: () => closed.push(true),
      })));
    },
    async close() { await React.act(async () => root.unmount()); container.remove(); },
  };
}
const control = text => [...document.querySelectorAll('label')]
  .find(element => element.textContent.trim().startsWith(text))?.querySelector('input,select');
const button = text => [...document.querySelectorAll('button')]
  .find(element => element.textContent.trim() === text);
const dialogWithTitle = title => [...document.querySelectorAll('[role="dialog"]')]
  .find(element => element.querySelector('[data-slot="dialog-title"]')?.textContent === title);
async function click(element) {
  assert.ok(element, 'expected action is available');
  await React.act(async () => {
    element.dispatchEvent(new dom.window.MouseEvent('pointerdown', { bubbles: true, button: 0 }));
    element.dispatchEvent(new dom.window.MouseEvent('mousedown', { bubbles: true, button: 0 }));
    element.click();
  });
}
async function fill(element, value) {
  assert.ok(element, 'expected configuration field is available');
  await React.act(async () => {
    Object.getOwnPropertyDescriptor(Object.getPrototypeOf(element), 'value').set.call(element, value);
    element.dispatchEvent(new dom.window.Event(element.tagName === 'SELECT' ? 'change' : 'input', { bubbles: true }));
  });
}
async function fillGroup() {
  await fill(control('名称'), 'Local fixture');
  await fill(control('选择策略'), 'ROUND_ROBIN');
  await fill(control('粘性范围'), 'SESSION');
}

test('Hysteria2 creation uses the share link and leaves hidden credentials out of the request', async () => {
  const state = fixture('ProxyNodeEditorDialog', { groupId: '91', node: null }, call => {
    if (call.config.url.endsWith('/proxy-capabilities')) return { vlessAvailable: true, hysteria2Available: true };
    return { ...node, scheme: 'HYSTERIA2' };
  });
  try {
    await state.render();
    await fill(control('用户名'), 'old-http-user');
    await fill(control('密码'), 'old-http-secret');
    await fill(control('协议'), 'HYSTERIA2');
    assert.match(document.body.textContent, /Hysteria2 内核已就绪/);
    await click(button('创建节点'));
    assert.match(document.body.textContent, /请粘贴完整的 hysteria2/);
    assert.equal(state.calls.filter(call => call.config.method === 'post').length, 0);
    const link = 'hy2://fixture@proxy.example:443?sni=tls.example';
    await fill(control('Hysteria2 分享链接'), link);
    await click(button('创建节点'));
    const write = state.calls.find(call => call.config.method === 'post');
    assert.deepEqual(write.body, { groupId: '91', scheme: 'HYSTERIA2', proxyUri: link, weight: 1, enabled: true });
    assert.equal(state.saved.length, 1);
  } finally { await state.close(); }
});

test('editing Hysteria2 retains its saved link and reports an unavailable core separately', async () => {
  const current = { ...node, scheme: 'HYSTERIA2', host: 'proxy.example', port: 443 };
  const state = fixture('ProxyNodeEditorDialog', { groupId: '91', node: current }, call =>
    call.config.url.endsWith('/proxy-capabilities') ? { vlessAvailable: true, hysteria2Available: false } : current);
  try {
    await state.render();
    assert.match(document.body.textContent, /Hysteria2 内核未就绪，可先保存节点/);
    assert.equal(control('Hysteria2 分享链接').value, '');
    await fill(control('权重'), '3');
    await click(button('保存节点'));
    const write = state.calls.find(call => call.config.method === 'put');
    assert.equal(write.body.weight, 3);
    assert.equal(write.body.scheme, 'HYSTERIA2');
    for (const key of ['host', 'port', 'proxyUri', 'username', 'password']) {
      assert.equal(key in write.body, false);
    }
  } finally { await state.close(); }
});

test('enabled group creation requires a probe URL and sends it after validation', async () => {
  const fixtureState = fixture('ProxyGroupEditorDialog', { group: null });
  try {
    await fixtureState.render();
    await fillGroup();
    await click(button('创建分组'));
    assert.equal(fixtureState.calls.length, 0, 'incomplete enabled groups must not be submitted');
    assert.match(document.body.textContent, /启用分组前请填写健康探测地址/);
    await fill(control('健康探测地址'), 'https://probe.example/health');
    await click(button('创建分组'));
    assert.equal(fixtureState.calls[0].body.healthCheckUrl, 'https://probe.example/health');
    assert.equal(fixtureState.calls[0].body.enabled, true);
    assert.equal(fixtureState.saved.length, 1);
  } finally { await fixtureState.close(); }
});

test('probe URL rejection preserves the draft and disabled drafts may omit a URL', async () => {
  const fixtureState = fixture('ProxyGroupEditorDialog', { group: null });
  try {
    await fixtureState.render();
    await fillGroup();
    for (const invalidUrl of [
      'http://probe.example/', 'https://probe.example:8443/', 'https://probe.example/?token=test',
      'https://probe.example/#fragment', 'https://user:fixture-secret@probe.example/',
    ]) {
      await fill(control('健康探测地址'), invalidUrl);
      await click(button('创建分组'));
      assert.equal(fixtureState.calls.length, 0);
      assert.equal(control('健康探测地址').value, invalidUrl);
    }
    await fill(control('健康探测地址'), '');
    await fill(control('启用状态'), 'false');
    await click(button('创建分组'));
    assert.equal(fixtureState.calls[0].body.enabled, false);
    assert.equal(Object.hasOwn(fixtureState.calls[0].body, 'healthCheckUrl'), false);
  } finally { await fixtureState.close(); }
});

test('editing loads authoritative settings and explicitly clears a disabled group URL', async () => {
  const fixtureState = fixture('ProxyGroupEditorDialog', { group }, () => ({ ...settings, version: 9 }));
  try {
    await fixtureState.render();
    assert.equal(fixtureState.calls[0]?.config.url.endsWith('/proxy-groups/91/settings'), true);
    assert.equal(control('健康探测地址').value, settings.healthCheckUrl);
    await fill(control('启用状态'), 'false');
    await fill(control('健康探测地址'), '');
    await click(button('保存分组'));
    const write = fixtureState.calls.find(call => call.config.method === 'put');
    assert.equal(write.body.expectedVersion, 9);
    assert.equal(write.body.clearHealthCheckUrl, true);
    assert.equal(Object.hasOwn(write.body, 'healthCheckUrl'), false);
    assert.equal(Object.hasOwn(write.body, 'healthPolicy'), false, 'keep the existing probe policy');
  } finally { await fixtureState.close(); }
});

test('unchanged probe settings are omitted and a failed save can be corrected and retried', async () => {
  let reject = true;
  const fixtureState = fixture('ProxyGroupEditorDialog', { group }, call =>
    call.config.method === 'get' ? settings : reject ? { failure: 'fixture save failed' } : settings);
  try {
    await fixtureState.render();
    await fill(control('名称'), 'Edited group');
    await click(button('保存分组'));
    assert.match(document.body.textContent, /fixture save failed/);
    assert.equal(control('名称').value, 'Edited group');
    assert.equal(fixtureState.saved.length, 0);
    reject = false;
    await click(button('保存分组'));
    const writes = fixtureState.calls.filter(call => call.config.method === 'put');
    assert.equal(writes.length, 2);
    assert.equal(Object.hasOwn(writes[1].body, 'healthCheckUrl'), false);
    assert.equal(Object.hasOwn(writes[1].body, 'clearHealthCheckUrl'), false);
    assert.equal(fixtureState.saved.length, 1);
  } finally { await fixtureState.close(); }
});

test('a failed settings read offers retry without allowing an incomplete save', async () => {
  let fail = true;
  const fixtureState = fixture('ProxyGroupEditorDialog', { group }, () => fail ? { failure: 'fixture read failed' } : settings);
  try {
    await fixtureState.render();
    assert.match(document.body.textContent, /fixture read failed/);
    assert.equal(button('保存分组'), undefined);
    fail = false;
    await click(button('重试'));
    assert.equal(control('健康探测地址').value, settings.healthCheckUrl);
  } finally { await fixtureState.close(); }
});

test('switching group while reading ignores the previous group settings', async () => {
  const pending = [];
  const fixtureState = fixture('ProxyGroupEditorDialog', { group }, () =>
    new Promise(resolve => pending.push(resolve)));
  try {
    await fixtureState.render();
    await fixtureState.render({ group: { ...group, id: '93' } });
    assert.equal(pending.length, 2, 'each selected group must load its own settings');
    await React.act(async () => pending[1]({ ...settings, id: '93', name: 'New group', version: 12 }));
    await React.act(async () => pending[0](settings));
    assert.equal(control('名称').value, 'New group');
    await click(button('保存分组'));
    const write = fixtureState.calls.find(call => call.config.method === 'put');
    assert.ok(write.config.url.endsWith('/proxy-groups/93'));
    assert.equal(write.body.expectedVersion, 12);
    await React.act(async () => pending[2]({ ...settings, id: '93', version: 13 }));
  } finally { await fixtureState.close(); }
});

test('nodes use supported protocol values and reject an incomplete authentication pair', async () => {
  const fixtureState = fixture('ProxyNodeEditorDialog', { groupId: '91', node: null }, () => node);
  try {
    await fixtureState.render();
    assert.deepEqual([...control('协议').options].map(option => option.value), ['HTTP', 'HTTPS', 'SOCKS5', 'VLESS', 'HYSTERIA2']);
    await fill(control('主机'), '127.0.0.1');
    await fill(control('端口'), '7890');
    await fill(control('用户名'), 'fixture-user');
    await click(button('创建节点'));
    assert.equal(fixtureState.calls.length, 0);
    assert.match(document.body.textContent, /用户名和密码须同时填写/);
    await fill(control('密码'), 'fixture-secret');
    await click(button('创建节点'));
    assert.equal(fixtureState.calls[0].body.scheme, 'HTTP');
    assert.equal(fixtureState.calls[0].body.weight, 1);
    assert.equal(fixtureState.saved.length, 1);
  } finally { await fixtureState.close(); }
});

test('SOCKS5 creation keeps protocol and enforces the UTF-8 credential limit', async () => {
  const fixtureState = fixture('ProxyNodeEditorDialog', { groupId: '91', node: null }, () => node);
  try {
    await fixtureState.render();
    await fill(control('协议'), 'SOCKS5');
    await fill(control('主机'), '127.0.0.1');
    await fill(control('端口'), '1080');
    await fill(control('用户名'), '用户'.repeat(43));
    await fill(control('密码'), 'secret');
    await click(button('创建节点'));
    assert.equal(fixtureState.calls.length, 0);
    assert.match(document.body.textContent, /255 个 UTF-8 字节/);
    await fill(control('用户名'), '用户');
    await click(button('创建节点'));
    assert.equal(fixtureState.calls[0].body.scheme, 'SOCKS5');
    assert.equal(fixtureState.calls[0].body.port, 1080);
  } finally { await fixtureState.close(); }
});

test('VLESS link creation excludes hidden credentials and displays core availability', async () => {
  const fixtureState = fixture('ProxyNodeEditorDialog', { groupId: '91', node: null }, call =>
    call.config.url.endsWith('/proxy-capabilities') ? { vlessAvailable: true } : node);
  try {
    await fixtureState.render();
    await fill(control('用户名'), 'hidden-incomplete');
    await fill(control('主机'), 'invalid://host');
    await fill(control('协议'), 'VLESS');
    assert.match(document.body.textContent, /VLESS 内核已就绪/);
    assert.equal(control('主机'), undefined);
    assert.equal(control('用户名'), undefined);
    await click(button('创建节点'));
    assert.equal(fixtureState.calls.filter(call => call.config.method === 'post').length, 0);
    const link = 'vless://11111111-1111-4111-8111-111111111111@proxy.example:443?security=tls';
    await fill(control('VLESS 分享链接'), link);
    assert.equal(control('VLESS 分享链接').type, 'password');
    await click(button('创建节点'));
    const write = fixtureState.calls.find(call => call.config.method === 'post');
    assert.deepEqual(write.body, { groupId: '91', scheme: 'VLESS', proxyUri: link, weight: 1, enabled: true });
    assert.equal(fixtureState.saved.length, 1);
  } finally { await fixtureState.close(); }
});

test('VLESS edit preserves an omitted link and switching to SOCKS5 discards the hidden link', async () => {
  const fixtureState = fixture('ProxyNodeEditorDialog', { groupId: '91', node: { ...node, scheme: 'VLESS' } }, call =>
    call.config.url.endsWith('/proxy-capabilities') ? { vlessAvailable: false } : node);
  try {
    await fixtureState.render();
    assert.match(document.body.textContent, /VLESS 内核尚未配置/);
    assert.equal(control('VLESS 分享链接').value, '');
    await click(button('保存节点'));
    const first = fixtureState.calls.find(call => call.config.method === 'put');
    assert.equal(Object.hasOwn(first.body, 'proxyUri'), false);
    assert.equal(Object.hasOwn(first.body, 'host'), false);
    await fill(control('VLESS 分享链接'), 'invalid draft');
    await fill(control('协议'), 'SOCKS5');
    await click(button('保存节点'));
    const writes = fixtureState.calls.filter(call => call.config.method === 'put');
    assert.equal(writes[1].body.scheme, 'SOCKS5');
    assert.equal(writes[1].body.host, node.host);
    assert.equal(Object.hasOwn(writes[1].body, 'proxyUri'), false);
  } finally { await fixtureState.close(); }
});

test('switching the edited node discards the previous secret and endpoint drafts', async () => {
  const fixtureState = fixture('ProxyNodeEditorDialog', { groupId: '91', node }, () => node);
  try {
    await fixtureState.render();
    await fill(control('密码'), 'old-secret');
    await fill(control('主机'), 'old.example');
    await fixtureState.render({ groupId: '91', node: { ...node, id: '93', host: 'new.example' } });
    assert.equal(control('密码').value, '');
    assert.equal(control('主机').value, 'new.example');
    await click(button('保存节点'));
    assert.equal(fixtureState.calls[0].config.url.endsWith('/proxy-nodes/93'), true);
    assert.equal(Object.hasOwn(fixtureState.calls[0].body, 'password'), false);
  } finally { await fixtureState.close(); }
});

test('node edits preserve blank credentials and reject invalid host or weight without losing input', async () => {
  const fixtureState = fixture('ProxyNodeEditorDialog', { groupId: '91', node }, () => node);
  try {
    await fixtureState.render();
    await fill(control('主机'), 'http://127.0.0.1:7890');
    await click(button('保存节点'));
    assert.equal(fixtureState.calls.length, 0);
    await fill(control('主机'), '127.0.0.1');
    await fill(control('权重'), '10001');
    await click(button('保存节点'));
    assert.equal(fixtureState.calls.length, 0);
    await fill(control('权重'), '2');
    await fill(control('协议'), 'HTTPS');
    await click(button('保存节点'));
    assert.equal(fixtureState.calls[0].body.expectedVersion, 4);
    assert.equal(fixtureState.calls[0].body.scheme, 'HTTPS');
    assert.equal(Object.hasOwn(fixtureState.calls[0].body, 'username'), false);
    assert.equal(Object.hasOwn(fixtureState.calls[0].body, 'password'), false);
  } finally { await fixtureState.close(); }
});

test('viewing nodes opens a named dialog and child editors return to the same group', async () => {
  const page = records => ({ records, total: records.length, pageNum: 1, pageSize: 20 });
  const fixtureState = fixture('default', {}, call => {
    if (call.config.url.endsWith('/proxy-groups')) return page([group]);
    if (call.config.url.endsWith('/proxy-nodes')) return page([node]);
    if (call.config.url.endsWith('/subscription')) return { configured: false, version: 7 };
    if (call.config.url.endsWith('/sites')) return page([]);
    throw new Error('Unexpected request: ' + call.config.url);
  }, 'components/checkin/CheckinManagement.tsx');
  try {
    await fixtureState.render();
    await click([...document.querySelectorAll('[role="tab"]')].find(element => element.textContent === '代理池'));
    await click(button('查看节点'));
    let dialog = dialogWithTitle('Local fixture 的节点');
    assert.ok(dialog, 'node details must open in a clearly named dialog');
    assert.match(dialog.textContent, /127\.0\.0\.1/);
    await click(button('新建节点'));
    assert.ok(dialogWithTitle('新建代理节点'));
    await click(button('取消'));
    assert.ok(dialogWithTitle('Local fixture 的节点'), 'canceling an editor must keep the nodes open');
    await click(button('订阅导入 / 更新'));
    assert.ok(dialogWithTitle('订阅导入'));
    await click(button('取消'));
    assert.ok(dialogWithTitle('Local fixture 的节点'), 'canceling import must keep the nodes open');
    dialog = dialogWithTitle('Local fixture 的节点');
    await click(dialog.querySelector('[data-slot="dialog-close"]'));
    assert.equal(document.querySelector('[role="dialog"]'), null);
    assert.equal(button('刷新节点'), undefined, 'closing details must remove the node section');
    await click(button('查看节点'));
    assert.ok(dialogWithTitle('Local fixture 的节点'));
    assert.equal(fixtureState.calls.filter(call => call.config.url.endsWith('/proxy-nodes')).length, 2);
  } finally { await fixtureState.close(); }
});

test('closing node details cancels its read and a later group cannot show stale nodes', async () => {
  const pending = [];
  const page = records => ({ records, total: records.length, pageNum: 1, pageSize: 20 });
  const fixtureState = fixture('default', {}, call => {
    if (call.config.url.endsWith('/proxy-groups')) return page([group, { ...group, id: '93', name: 'Next group' }]);
    if (call.config.url.endsWith('/proxy-nodes')) return new Promise(resolve => pending.push({ resolve, signal: call.config.signal }));
    if (call.config.url.endsWith('/sites')) return page([]);
    throw new Error('Unexpected request: ' + call.config.url);
  }, 'components/checkin/CheckinManagement.tsx');
  try {
    await fixtureState.render();
    await click([...document.querySelectorAll('[role="tab"]')].find(element => element.textContent === '代理池'));
    await click(button('查看节点'));
    const first = dialogWithTitle('Local fixture 的节点');
    assert.ok(first);
    assert.match(first.textContent, /加载/);
    await click(first.querySelector('[data-slot="dialog-close"]'));
    assert.equal(pending[0].signal.aborted, true);
    await click([...document.querySelectorAll('button')].filter(element => element.textContent === '查看节点')[1]);
    await React.act(async () => pending[1].resolve(page([{ ...node, id: '94', groupId: '93', host: 'next.example' }])));
    await React.act(async () => pending[0].resolve(page([node])));
    const current = dialogWithTitle('Next group 的节点');
    assert.ok(current);
    assert.match(current.textContent, /next\.example/);
    assert.doesNotMatch(current.textContent, /127\.0\.0\.1/);
  } finally { await fixtureState.close(); }
});

test('group probing sends one request for all pages, reports acceptance and prevents duplicate clicks', async () => {
  let complete;
  const state = fixture('default', {}, call => {
    if (call.config.url.endsWith('/proxy-groups/91/probe')) return new Promise(resolve => { complete = resolve; });
    if (call.config.url.endsWith('/proxy-groups')) return { records: [group], total: 1, pageNum: 1, pageSize: 20 };
    if (call.config.url.endsWith('/proxy-nodes')) return {
      records: [{ ...node, enabled: true, healthState: 'UNKNOWN' }],
      total: 54, pageNum: call.config.params.pageNum, pageSize: 20,
    };
    if (call.config.url.endsWith('/sites')) return { records: [], total: 0, pageNum: 1, pageSize: 20 };
    throw new Error('Unexpected request: ' + call.config.url);
  }, 'components/checkin/CheckinManagement.tsx');
  try {
    await state.render();
    await click([...document.querySelectorAll('[role="tab"]')].find(element => element.textContent === '代理池'));
    await click(button('查看节点'));
    const dialog = dialogWithTitle('Local fixture 的节点');
    const pagination = dialog.querySelector('nav[aria-label="节点分页"]');
    assert.ok(pagination);
    assert.match(pagination.textContent, /54/);
    assert.equal(dialog.querySelector('[aria-label="节点列表"]').contains(pagination), false);
    await click(button('一键探测'));
    assert.equal(button('正在提交…').disabled, true);
    await click(button('正在提交…'));
    assert.equal(state.calls.filter(call => call.config.url.endsWith('/probe')).length, 1);
    await React.act(async () => complete({ scheduled: 50, running: 2, skipped: 2 }));
    assert.match(dialog.textContent, /已提交 50 个节点，2 个正在探测，跳过 2 个/);
    assert.equal(button('一键探测').disabled, false);
    assert.equal(state.calls.some(call => call.config.url.includes('/proxy-nodes/') && call.config.url.endsWith('/probe')), false);
    await click(pagination.querySelector('[aria-label="下一页"]'));
    assert.equal(state.calls.filter(call => call.config.url.endsWith('/proxy-nodes')).at(-1).config.params.pageNum, 2);
  } finally { await state.close(); }
});

test('probe failures can retry and pending responses are cancelled when the dialog closes', async () => {
  let attempts = 0;
  let complete;
  let probeSignal;
  const state = fixture('default', {}, call => {
    if (call.config.url.endsWith('/probe')) {
      attempts++;
      if (attempts === 1) return { failure: '暂时无法受理，请重试' };
      probeSignal = call.config.signal;
      return new Promise(resolve => { complete = resolve; });
    }
    if (call.config.url.endsWith('/proxy-groups')) return { records: [group], total: 1, pageNum: 1, pageSize: 20 };
    if (call.config.url.endsWith('/proxy-nodes')) return { records: [node], total: 1, pageNum: 1, pageSize: 20 };
    if (call.config.url.endsWith('/sites')) return { records: [], total: 0, pageNum: 1, pageSize: 20 };
    throw new Error('Unexpected request: ' + call.config.url);
  }, 'components/checkin/CheckinManagement.tsx');
  try {
    await state.render();
    await click([...document.querySelectorAll('[role="tab"]')].find(element => element.textContent === '代理池'));
    await click(button('查看节点'));
    await click(button('一键探测'));
    assert.match(document.body.textContent, /暂时无法受理/);
    await click(button('一键探测'));
    await click(dialogWithTitle('Local fixture 的节点').querySelector('[data-slot="dialog-close"]'));
    assert.equal(probeSignal.aborted, true);
    await React.act(async () => complete({ scheduled: 1, running: 0, skipped: 0 }));
    assert.doesNotMatch(document.body.textContent, /已提交 1 个节点/);
  } finally { await state.close(); }
});

test('archived group restore uses current settings and can select latency priority', async () => {
  const state = fixture('ProxyGroupEditorDialog', {
    group: { ...group, enabled: false, archivedAt: '2026-11-29T01:00:00Z' },
  }, call => call.config.method === 'get' ? { ...settings, enabled: false } : { ...group, enabled: true });
  try {
    await state.render();
    assert.ok(dialogWithTitle('重新启用代理分组'));
    await fill(control('选择策略'), 'LOWEST_LATENCY');
    await click(button('重新启用'));
    const write = state.calls.find(call => call.config.method === 'post');
    assert.ok(write.config.url.endsWith('/proxy-groups/91/restore'));
    assert.equal(write.body.enabled, true);
    assert.equal(write.body.strategy, 'LOWEST_LATENCY');
    assert.equal(write.body.expectedVersion, 7);
    assert.equal(state.saved.length, 1);
  } finally { await state.close(); }
});

test('unhealthy deletion confirms the whole group, suppresses duplicates and resets an emptied last page', async () => {
  let complete;
  let deleted = false;
  const state = fixture('default', {}, call => {
    if (call.config.url.endsWith('/delete-unhealthy')) return new Promise(resolve => { complete = resolve; });
    if (call.config.url.endsWith('/proxy-groups')) return { records: [group], total: 1, pageNum: 1, pageSize: 20 };
    if (call.config.url.endsWith('/proxy-nodes')) return {
      records: [{ ...node, healthState: deleted ? 'HEALTHY' : 'UNHEALTHY' }],
      total: deleted ? 1 : 54, pageNum: call.config.params.pageNum, pageSize: 20,
    };
    if (call.config.url.endsWith('/sites')) return { records: [], total: 0, pageNum: 1, pageSize: 20 };
    throw new Error('Unexpected request: ' + call.config.url);
  }, 'components/checkin/CheckinManagement.tsx');
  try {
    await state.render();
    await click([...document.querySelectorAll('[role="tab"]')].find(element => element.textContent === '代理池'));
    await click(button('查看节点'));
    const dialog = dialogWithTitle('Local fixture 的节点');
    await click(dialog.querySelector('nav[aria-label="节点分页"] [aria-label="下一页"]'));
    await click(button('一键删除不健康'));
    let confirmation = dialogWithTitle('删除不健康节点');
    assert.match(confirmation.textContent, /整个分组（包含所有分页）/);
    assert.match(confirmation.textContent, /正在探测及仍被占用/);
    await click([...confirmation.querySelectorAll('button')].find(element => element.textContent.trim() === '取消'));
    assert.equal(state.calls.filter(call => call.config.url.endsWith('/delete-unhealthy')).length, 0);
    await click(button('一键删除不健康'));
    confirmation = dialogWithTitle('删除不健康节点');
    await click(button('删除不健康节点'));
    assert.equal(button('处理中…').disabled, true);
    await click(button('处理中…'));
    const writes = state.calls.filter(call => call.config.url.endsWith('/delete-unhealthy'));
    assert.equal(writes.length, 1);
    assert.ok(writes[0].config.url.endsWith('/proxy-groups/91/delete-unhealthy'));
    assert.deepEqual(writes[0].body, {});
    await React.act(async () => { deleted = true; complete({ deleted: 50, inUse: 2, probing: 1 }); });
    assert.equal(dialogWithTitle('删除不健康节点'), undefined);
    assert.match(dialog.textContent, /已删除 50 个不健康节点，跳过 2 个占用中、1 个正在探测/);
    assert.equal(state.calls.filter(call => call.config.url.endsWith('/proxy-nodes')).at(-1).config.params.pageNum, 1);
  } finally { await state.close(); }
});

test('unhealthy deletion can retry a rejection and handles zero matching nodes without a refresh', async () => {
  let attempts = 0;
  const state = fixture('default', {}, call => {
    if (call.config.url.endsWith('/delete-unhealthy')) {
      attempts++;
      return attempts === 1 ? { failure: '暂时无法删除' } : { deleted: 0, inUse: 0, probing: 0 };
    }
    if (call.config.url.endsWith('/proxy-groups')) return { records: [group], total: 1, pageNum: 1, pageSize: 20 };
    if (call.config.url.endsWith('/proxy-nodes')) return { records: [node], total: 1, pageNum: 1, pageSize: 20 };
    if (call.config.url.endsWith('/sites')) return { records: [], total: 0, pageNum: 1, pageSize: 20 };
    throw new Error('Unexpected request: ' + call.config.url);
  }, 'components/checkin/CheckinManagement.tsx');
  try {
    await state.render();
    await click([...document.querySelectorAll('[role="tab"]')].find(element => element.textContent === '代理池'));
    await click(button('查看节点'));
    await click(button('一键删除不健康'));
    await click(button('删除不健康节点'));
    assert.match(dialogWithTitle('删除不健康节点').textContent, /暂时无法删除/);
    await click(button('删除不健康节点'));
    assert.equal(attempts, 2);
    assert.equal(dialogWithTitle('删除不健康节点'), undefined);
    assert.match(document.body.textContent, /已删除 0 个不健康节点/);
    assert.match(document.body.textContent, /127\.0\.0\.1/);
  } finally { await state.close(); }
});

test('unmounting the node view aborts unhealthy deletion and ignores its late response', async () => {
  let complete;
  let signal;
  const state = fixture('default', {}, call => {
    if (call.config.url.endsWith('/delete-unhealthy')) {
      signal = call.config.signal;
      return new Promise(resolve => { complete = resolve; });
    }
    if (call.config.url.endsWith('/proxy-groups')) return { records: [group], total: 1, pageNum: 1, pageSize: 20 };
    if (call.config.url.endsWith('/proxy-nodes')) return { records: [node], total: 1, pageNum: 1, pageSize: 20 };
    if (call.config.url.endsWith('/sites')) return { records: [], total: 0, pageNum: 1, pageSize: 20 };
    throw new Error('Unexpected request: ' + call.config.url);
  }, 'components/checkin/CheckinManagement.tsx');
  await state.render();
  await click([...document.querySelectorAll('[role="tab"]')].find(element => element.textContent === '代理池'));
  await click(button('查看节点'));
  await click(button('一键删除不健康'));
  await click(button('删除不健康节点'));
  await state.close();
  assert.equal(signal.aborted, true);
  await React.act(async () => complete({ deleted: 1, inUse: 0, probing: 0 }));
  assert.doesNotMatch(document.body.textContent, /已删除 1 个不健康节点/);
});

test('archived VLESS restore requires a replacement link and submits an enabled node', async () => {
  const state = fixture('ProxyNodeEditorDialog', {
    groupId: '91', node: { ...node, scheme: 'VLESS', archivedAt: '2026-11-29T01:00:00Z' },
  }, call => call.config.url.endsWith('/proxy-capabilities') ? { vlessAvailable: true } : node);
  try {
    await state.render();
    assert.ok(dialogWithTitle('重新启用代理节点'));
    await click(button('重新启用'));
    assert.match(document.body.textContent, /请粘贴完整的 vless/);
    assert.equal(state.calls.filter(call => call.config.method === 'post').length, 0);
    const link = 'vless://11111111-1111-4111-8111-111111111111@proxy.example:443?security=tls';
    await fill(control('VLESS 分享链接'), link);
    await click(button('重新启用'));
    const write = state.calls.find(call => call.config.method === 'post');
    assert.ok(write.config.url.endsWith('/proxy-nodes/92/restore'));
    assert.equal(write.body.enabled, true);
    assert.equal(write.body.proxyUri, link);
    assert.equal(state.saved.length, 1);
  } finally { await state.close(); }
});

for (const entity of ['group', 'node']) {
  test(`archived ${entity} deletion removes it after confirmation and retains the list on failure`, async () => {
    let attempts = 0;
    let deleted = false;
    const state = fixture('default', {}, call => {
      if (call.config.url.endsWith('/delete')) {
        attempts++;
        if (attempts === 1) return { failure: '版本已变化，请重试' };
        deleted = true;
        return null;
      }
      if (call.config.url.endsWith('/proxy-groups')) return {
        records: deleted && entity === 'group' ? [] : [{ ...group, enabled: false, archivedAt: entity === 'group' ? 'archived' : null }],
        total: deleted && entity === 'group' ? 0 : 1, pageNum: 1, pageSize: 20,
      };
      if (call.config.url.endsWith('/proxy-nodes')) return {
        records: deleted ? [] : [{ ...node, archivedAt: 'archived' }], total: deleted ? 0 : 1, pageNum: 1, pageSize: 20,
      };
      if (call.config.url.endsWith('/sites')) return { records: [], total: 0, pageNum: 1, pageSize: 20 };
      throw new Error('Unexpected request: ' + call.config.url);
    }, 'components/checkin/CheckinManagement.tsx');
    try {
      await state.render();
      await click([...document.querySelectorAll('[role="tab"]')].find(element => element.textContent === '代理池'));
      if (entity === 'node') await click(button('查看节点'));
      assert.ok(button('重新启用'));
      await click(button('删除'));
      const confirmation = dialogWithTitle(entity === 'group' ? '删除已归档分组' : '删除已归档节点');
      assert.ok(confirmation);
      const confirmButton = [...confirmation.querySelectorAll('button')].find(element => element.textContent.trim() === '删除');
      await click(confirmButton);
      assert.match(confirmation.textContent, /版本已变化/);
      assert.equal(deleted, false);
      await click(confirmButton);
      assert.equal(deleted, true);
      assert.equal(button('删除'), undefined);
      assert.equal(state.calls.filter(call => call.config.url.endsWith('/delete')).at(-1).body.expectedVersion, entity === 'group' ? 7 : 4);
    } finally { await state.close(); }
  });
}

for (const entity of ['group', 'node']) {
  test(`${entity} archive accepts a successful empty response and refreshes the list`, async () => {
    let archived = false;
    let refreshed = false;
    const page = records => ({ records, total: records.length, pageNum: 1, pageSize: 20 });
    const fixtureState = fixture('default', {}, call => {
      if (call.config.url.endsWith('/archive')) {
        archived = true;
        return null;
      }
      if (call.config.url.endsWith('/proxy-groups')) {
        if (entity === 'group' && archived) refreshed = true;
        return page([{ ...group, enabled: false, archivedAt: entity === 'group' && archived ? '2026-11-29T01:00:00Z' : null }]);
      }
      if (call.config.url.endsWith('/proxy-nodes')) {
        if (entity === 'node' && archived) refreshed = true;
        return page([{ ...node, archivedAt: archived ? '2026-11-29T01:00:00Z' : null }]);
      }
      if (call.config.url.endsWith('/sites')) return page([]);
      throw new Error('Unexpected request: ' + call.config.url);
    }, 'components/checkin/CheckinManagement.tsx');
    try {
      await fixtureState.render();
      await click([...document.querySelectorAll('[role="tab"]')].find(element => element.textContent === '代理池'));
      if (entity === 'node') await click(button('查看节点'));
      const archives = [...document.querySelectorAll('button')].filter(element => element.textContent.trim() === '归档');
      await click(archives[entity === 'node' ? 1 : 0]);
      const dialog = dialogWithTitle(entity === 'node' ? '归档代理节点' : '归档代理分组');
      assert.ok(dialog);
      await click([...dialog.querySelectorAll('button')].find(element => element.textContent.trim() === '归档'));
      assert.equal(refreshed, true, 'successful archive must trigger a list read');
      assert.equal(dialogWithTitle(entity === 'node' ? '归档代理节点' : '归档代理分组'), undefined);
      if (entity === 'node') assert.ok(dialogWithTitle('Local fixture 的节点'));
      assert.doesNotMatch(document.body.textContent, /归档响应缺失/);
      assert.match(document.body.textContent, /已归档/);
      assert.equal([...document.querySelectorAll('button')].filter(element => element.textContent.trim() === '归档').length, entity === 'group' ? 0 : 1);
      if (entity === 'group') {
        await click(button('查看节点'));
        assert.equal(button('新建节点'), undefined);
      }
    } finally { await fixtureState.close(); }
  });
}
