const assert = require('node:assert/strict');
const { test } = require('node:test');
const { createSourceLoader } = require('./helpers/load-typescript.cjs');
const { JSDOM } = require(process.env.FRONT_TEST_JSDOM_PATH || 'jsdom');
const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'https://fixture.example', pretendToBeVisual: true });
for (const key of ['window', 'document', 'HTMLElement', 'Element', 'Node', 'NodeFilter', 'Event', 'CustomEvent', 'MutationObserver', 'HTMLInputElement']) global[key] = dom.window[key];
Object.defineProperty(global, 'navigator', { configurable: true, value: dom.window.navigator });
global.getComputedStyle = dom.window.getComputedStyle.bind(dom.window);
global.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
global.requestAnimationFrame = dom.window.requestAnimationFrame.bind(dom.window);
global.cancelAnimationFrame = dom.window.cancelAnimationFrame.bind(dom.window);
dom.window.matchMedia = query => ({ matches: false, media: query, addEventListener() {}, removeEventListener() {} });
global.IS_REACT_ACT_ENVIRONMENT = true;
const React = require('react');
const { createRoot } = require('react-dom/client');
const load = createSourceLoader();
const { Input, AutoComplete } = load('components/antd-compat/Inputs.tsx');
const { Tabs } = load('components/antd-compat/Overlay.tsx');
const { DataTable } = load('components/data-table/DataTable.tsx');
const { TablePagination } = load('components/data-table/TablePagination.tsx');
const { resolveNavigationPath } = load('lib/navigation-path.ts');
const element = React.createElement;

async function mount(component, run) {
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  const render = async next => React.act(async () => root.render(next));
  try {
    await render(component);
    await run(container, render);
  } finally {
    await React.act(async () => root.unmount());
    container.remove();
  }
}

async function click(target) {
  assert.ok(target);
  await React.act(async () => target.dispatchEvent(new dom.window.MouseEvent('click', { bubbles: true })));
}

async function key(target, name, extra = {}) {
  await React.act(async () => target.dispatchEvent(new dom.window.KeyboardEvent('keydown', { key: name, bubbles: true, cancelable: true, ...extra })));
}

test('clear supports uncontrolled input and controlled callbacks without mutating readonly values', async () => {
  const changes = [];
  await mount(element(Input, { defaultValue: '草稿', allowClear: true, onChange: event => changes.push(event.target.value) }), async (container, render) => {
    await click(container.querySelector('[aria-label="清空"]'));
    assert.equal(container.querySelector('input').value, '');
    assert.deepEqual(changes, ['']);
    await render(element(Input, { value: '固定', allowClear: true, onChange: event => changes.push(event.target.value) }));
    await click(container.querySelector('[aria-label="清空"]'));
    assert.equal(container.querySelector('input').value, '固定');
    assert.deepEqual(changes, ['', '']);
    await render(element(Input, { value: '只读', readOnly: true, allowClear: true }));
    assert.equal(container.querySelector('[aria-label="清空"]'), null);
  });
});

test('search ignores composition and loading, and respects an enter handler cancelling submission', async () => {
  const searches = [];
  const props = { defaultValue: '测试', onSearch: value => searches.push(value) };
  await mount(element(Input.Search, props), async (container, render) => {
    await key(container.querySelector('input'), 'Enter', { isComposing: true });
    assert.deepEqual(searches, []);
    await key(container.querySelector('input'), 'Enter');
    await click(container.querySelector('button'));
    assert.deepEqual(searches, ['测试', '测试']);
    await render(element(Input.Search, { ...props, loading: true }));
    await key(container.querySelector('input'), 'Enter');
    assert.equal(container.querySelector('button').disabled, true);
    assert.equal(searches.length, 2);
    await render(element(Input.Search, { ...props, onPressEnter: event => event.preventDefault() }));
    await key(container.querySelector('input'), 'Enter');
    assert.equal(searches.length, 2);
  });
});

test('password visibility control toggles and obeys disabled', async () => {
  await mount(element(Input.Password, { defaultValue: 'fixture-value' }), async (container, render) => {
    await click(container.querySelector('[aria-label="显示密码"]'));
    assert.equal(container.querySelector('input').type, 'text');
    await click(container.querySelector('[aria-label="隐藏密码"]'));
    assert.notEqual(container.querySelector('input').type, 'text');
    await render(element(Input.Password, { disabled: true }));
    assert.equal(container.querySelector('button').disabled, true);
  });
});

test('tabs skip disabled items, connect accessible panels and retain visited content', async () => {
  let mounts = 0;
  function Counter() {
    const [count, setCount] = React.useState(0);
    React.useEffect(() => { mounts += 1; }, []);
    return element('button', { onClick: () => setCount(count + 1), 'data-count': count }, count);
  }
  await mount(element(Tabs, { items: [
    { key: 'first', label: '第一页', children: element(Counter) },
    { key: 'disabled', label: '停用', disabled: true },
    { key: 'last', label: '最后一页', children: element(Counter) },
  ] }), async container => {
    assert.equal(mounts, 1);
    await click(container.querySelector('[data-count]'));
    const tabs = container.querySelectorAll('[role="tab"]');
    await key(tabs[0], 'ArrowRight');
    assert.equal(tabs[2].getAttribute('aria-selected'), 'true');
    assert.equal(document.activeElement, tabs[2]);
    assert.equal(mounts, 2);
    const panel = document.getElementById(tabs[2].getAttribute('aria-controls'));
    assert.equal(panel.getAttribute('aria-labelledby'), tabs[2].id);
    assert.equal(panel.hidden, false);
    await key(tabs[2], 'Home');
    assert.equal(container.querySelector('[data-count]').getAttribute('data-count'), '1');
    assert.equal(mounts, 2);
    await key(tabs[0], 'ArrowLeft');
    assert.equal(tabs[2].getAttribute('aria-selected'), 'true');
  });
});

test('single page pagination stays quiet, while an out of range page retains a way back', async () => {
  const changes = [];
  await mount(element(TablePagination, { total: 0, pagination: { current: 1, pageSize: 20, showTotal: (total, range) => `${total}:${range.join('-')}` } }), async (container, render) => {
    assert.match(container.textContent, /0:0-0/);
    assert.equal(container.querySelector('button'), null);
    await render(element(TablePagination, { total: 0, pagination: { current: 3, pageSize: 20, hideOnSinglePage: true, onChange: (...args) => changes.push(args) } }));
    await click(container.querySelector('[aria-label="首页"]'));
    assert.deepEqual(changes, [[1, 20]]);
  });
});

test('empty tables do not leave wide headers; loading and out of range pagination remain distinct', async () => {
  const props = { columns: [{ title: '很宽的表头', dataIndex: 'name', width: 1800 }], dataSource: [], emptyText: '没有匹配记录' };
  await mount(element(DataTable, props), async (container, render) => {
    assert.equal(container.querySelector('table'), null);
    assert.equal(container.querySelector('[role="status"]').textContent.includes('没有匹配记录'), true);
    await render(element(DataTable, { ...props, loading: true }));
    assert.ok(container.querySelector('table'));
    assert.equal(container.textContent.includes('没有匹配记录'), false);
    await render(element(DataTable, { ...props, loading: { spinning: false }, pagination: { total: 10, current: 2, pageSize: 20 } }));
    assert.equal(container.querySelector('table'), null);
    assert.equal(container.querySelector('[aria-label="首页"]').disabled, false);
  });
});

test('child pages resolve the closest registered navigation without matching sibling prefixes', () => {
  const paths = ['/dashboard', '/dashboard/cms', '/dashboard/cms/post', '/dashboard/system/user'];
  assert.equal(resolveNavigationPath('/dashboard/cms/post/42', paths), '/dashboard/cms/post');
  assert.equal(resolveNavigationPath('/dashboard/cms/tag', paths), '/dashboard/cms');
  assert.equal(resolveNavigationPath('/dashboard/cms-extra', paths), '/dashboard/cms-extra');
  assert.equal(resolveNavigationPath('/dashboard/unknown', paths), '/dashboard/unknown');
});

test('log navigation ignores stale pages and exposes recoverable read failures', async () => {
  const pending = [];
  const isolatedLoad = createSourceLoader();
  const client = isolatedLoad('api/client.ts');
  client.default.defaults.adapter = config => new Promise(resolve => pending.push({
    config,
    resolve: data => resolve({ config, status: 200, statusText: 'OK', headers: {}, data }),
  }));
  const LogPage = isolatedLoad('app/dashboard/log/page.tsx').default;
  const result = records => ({ code: 200, msg: 'OK', data: { records, total: records.length, current: 1, size: 20 } });
  const logRow = username => ({ id: 1, username, requestMethod: 'GET', executeTime: 0, status: 1, createTime: '2026-11-29T09:00:00' });
  await mount(element(LogPage), async container => {
    assert.equal(pending.length, 1);
    await click([...container.querySelectorAll('[role="tab"]')].find(tab => tab.textContent.includes('登录日志')));
    assert.equal(pending.length, 2);
    await React.act(async () => pending[1].resolve(result([{ id: 2, username: 'new-login' }])));
    await React.act(async () => pending[0].resolve(result([logRow('stale-operation')])));
    assert.ok(container.textContent.includes('new-login'));
    assert.equal(container.textContent.includes('stale-operation'), false);
    await click([...container.querySelectorAll('[role="tab"]')].find(tab => tab.textContent.includes('操作日志')));
    await React.act(async () => pending[2].resolve({ code: 500, msg: '暂时无法读取' }));
    assert.ok(container.textContent.includes('暂时无法读取'));
    await click([...container.querySelectorAll('button')].find(button => button.textContent.includes('重试')));
    await React.act(async () => pending[3].resolve(result([logRow('recovered')])));
    assert.ok(container.textContent.includes('recovered'));
    assert.ok(container.textContent.includes('0 ms'));
  });
});

function sequenceFixture(resolveRequest) {
  const sequenceLoad = createSourceLoader({
    '@/context/AuthContext': { useAuth: () => ({ user: { permissions: ['*:*:*'] } }) },
  });
  const client = sequenceLoad('api/client.ts');
  client.default.defaults.adapter = async config => ({
    config, status: 200, statusText: 'OK', headers: {},
    data: { code: 200, msg: 'OK', data: await resolveRequest(config) },
  });
  return sequenceLoad('app/dashboard/sequence/page.tsx').default;
}

async function fillInput(input, value) {
  await React.act(async () => {
    Object.getOwnPropertyDescriptor(dom.window.HTMLInputElement.prototype, 'value').set.call(input, value);
    input.dispatchEvent(new dom.window.Event('input', { bubbles: true }));
  });
}

test('clearable inputs retain their DOM node and keyboard focus as text appears and disappears', async () => {
  await mount(element(Input, { defaultValue: '', allowClear: true }), async container => {
    const input = container.querySelector('input');
    input.focus();
    await fillInput(input, 'first character');
    assert.equal(container.querySelector('input'), input);
    assert.ok(document.activeElement === input, 'the input should keep keyboard focus');
    await fillInput(input, '');
    assert.equal(container.querySelector('input'), input);
    assert.ok(document.activeElement === input, 'the input should keep keyboard focus');
    await fillInput(input, 'clear by keyboard');
    const clear = container.querySelector('[aria-label="清空"]');
    clear.focus();
    await click(clear);
    assert.equal(input.value, '');
    assert.ok(document.activeElement === input, 'clearing should return keyboard focus to the input');
  });
});

test('autocomplete suggestions preserve typing focus and restore it after an option is selected', async context => {
  const nativeMatches = dom.window.Element.prototype.matches;
  context.mock.method(dom.window.Element.prototype, 'matches', function (selector) {
    if (selector === ':modal' || selector === ':fullscreen' || selector === ':popover-open') return false;
    return nativeMatches.call(this, selector);
  });
  const selections = [];
  await mount(element(AutoComplete, {
    id: 'business-key', allowClear: true,
    options: [{ value: 'job_node_id' }, { value: 'user_id' }],
    onSelect: value => selections.push(value),
  }), async container => {
    const input = container.querySelector('input');
    await React.act(async () => input.focus());
    assert.ok(document.activeElement === input, 'opening suggestions must not steal focus');
    assert.equal(input.id, 'business-key');
    await fillInput(input, 'job_');
    assert.ok(document.activeElement === input, 'filtering suggestions must not steal focus');
    const suggestions = document.querySelectorAll('[data-slot="popover-content"] button');
    assert.equal(suggestions.length, 1);
    await click(suggestions[0]);
    assert.deepEqual(selections, ['job_node_id']);
    assert.equal(input.value, 'job_node_id');
    assert.ok(document.activeElement === input, 'selecting an option should return focus to the input');
    const clear = container.querySelector('[aria-label="清空"]');
    await React.act(async () => clear.focus());
    await click(clear);
    assert.equal(input.value, '');
    assert.ok(document.activeElement === input, 'clearing autocomplete should return focus to the input');
  });
});

test('empty chat guidance stays at the top and returning from message history resets its scroll', async context => {
  context.mock.getter(dom.window.Element.prototype, 'scrollHeight', function () {
    return this.style?.overflowY === 'auto' ? 360 : 0;
  });
  context.mock.getter(dom.window.Element.prototype, 'clientHeight', function () {
    return this.style?.overflowY === 'auto' ? 248 : 0;
  });
  const isolatedLoad = createSourceLoader({
    'next/navigation': { useRouter: () => ({ push() {} }) },
    '@/context/AuthContext': { useAuth: () => ({ user: { permissions: [] } }) },
  });
  const client = isolatedLoad('api/client.ts');
  client.default.defaults.adapter = async config => {
    let data;
    if (config.url.endsWith('/assistants')) data = [{ agentCode: 'fixture', name: '测试助手' }];
    else if (config.url.endsWith('/conversations')) data = [
      { id: 1, title: '空白对话', agentCode: 'fixture' },
      { id: 2, title: '已有对话', agentCode: 'fixture' },
    ];
    else if (config.url.endsWith('/messages')) data = {
      items: config.url.includes('/2/') ? [{ id: 21, role: 'USER', content: '已保存的问题', status: 'SUCCEEDED' }] : [],
    };
    else throw new Error(`Unexpected chat fixture request: ${config.url}`);
    return { config, status: 200, statusText: 'OK', headers: {}, data: { code: 200, msg: 'OK', data } };
  };
  const ChatPanel = isolatedLoad('components/ai/ChatPanel.tsx').default;
  await mount(element(ChatPanel, { agentCode: 'fixture', emptyTitle: '从这里开始', suggestions: ['查询系统状态'] }), async container => {
    assert.ok(container.textContent.includes('从这里开始'));
    const messages = [...container.querySelectorAll('div')].find(node => node.style.overflowY === 'auto' && node.textContent.includes('从这里开始'));
    assert.ok(messages);
    assert.equal(messages.scrollTop, 0);
    const conversation = title => [...container.querySelectorAll('button')].find(node => node.title === title);
    await click(conversation('已有对话'));
    assert.ok(messages.textContent.includes('已保存的问题'));
    assert.equal(messages.scrollTop, 360);
    await click(conversation('空白对话'));
    assert.ok(messages.textContent.includes('从这里开始'));
    assert.equal(messages.scrollTop, 0);
  });
});

test('sequence history actually paginates, and configuration preserves zero and server type labels', async () => {
  const history = Array.from({ length: 12 }, (_, index) => ({
    id: index + 1, bizKey: `history-${index + 1}`, sequenceType: 'SEGMENT',
    sequenceValue: String(index), createTime: '2026-11-29T09:00:00',
  }));
  const configs = [{ id: 1, bizKey: 'fixture-sequence', sequenceType: 'SEGMENT', currentValue: 0, step: 0, enabled: true }];
  const SequencePage = sequenceFixture(config => {
    if (config.url.endsWith('/types')) return [{ code: 'SEGMENT', description: '后端类型说明' }];
    if (config.url.endsWith('/history/recent')) return history;
    if (config.url.endsWith('/configs/page')) return { records: configs, total: 1, current: 1, size: 10 };
    return configs;
  });
  await mount(element(SequencePage), async container => {
    assert.equal(container.querySelectorAll('tbody tr').length, 5);
    assert.ok(container.textContent.includes('history-1'));
    assert.equal(container.textContent.includes('history-6'), false);
    await click(container.querySelector('[aria-label="下一页"]'));
    assert.equal(container.querySelectorAll('tbody tr').length, 5);
    assert.ok(container.textContent.includes('history-6'));
    assert.equal([...container.querySelectorAll('tbody td')].some(cell => cell.textContent === 'history-1'), false);
    await click([...container.querySelectorAll('[role="tab"]')].find(tab => tab.textContent.includes('序列配置')));
    const values = [...container.querySelectorAll('tbody td')].map(cell => cell.textContent);
    assert.ok(values.includes('后端类型说明'));
    assert.equal(values.filter(value => value === '0').length, 2);
  });
});

test('sequence search keeps the latest configuration response when requests finish out of order', async () => {
  const pending = [];
  const SequencePage = sequenceFixture(config => {
    if (config.url.endsWith('/configs/page')) return new Promise(resolve => pending.push({ config, resolve }));
    return [];
  });
  await mount(element(SequencePage), async container => {
    await click([...container.querySelectorAll('[role="tab"]')].find(tab => tab.textContent.includes('序列配置')));
    const search = container.querySelector('input');
    await fillInput(search, 'latest');
    await key(search, 'Enter');
    assert.equal(pending.length, 2);
    assert.equal(pending[1].config.params.bizKey, 'latest');
    const page = bizKey => ({ records: [{ id: 1, bizKey, sequenceType: 'FUTURE', enabled: true }], total: 1, current: 1, size: 10 });
    await React.act(async () => pending[1].resolve(page('latest-result')));
    await React.act(async () => pending[0].resolve(page('stale-result')));
    assert.ok(container.textContent.includes('latest-result'));
    assert.ok(container.textContent.includes('FUTURE'));
    assert.equal(container.textContent.includes('stale-result'), false);
  });
});

test('system entity sequences expose readonly state while custom sequences remain editable', async () => {
  const configs = [
    { id: 1, bizKey: 'sys_user_id', sequenceType: 'SEGMENT', enabled: true },
    { id: 2, bizKey: 'custom-order', sequenceType: 'SEGMENT', enabled: true },
  ];
  const SequencePage = sequenceFixture(config => {
    if (config.url.endsWith('/configs/page')) return { records: configs, total: 2, current: 1, size: 10 };
    return [];
  });
  await mount(element(SequencePage), async container => {
    await click([...container.querySelectorAll('[role="tab"]')].find(tab => tab.textContent.includes('序列配置')));
    const rows = [...container.querySelectorAll('tbody tr')];
    const systemRow = rows.find(row => row.textContent.includes('sys_user_id'));
    const customRow = rows.find(row => row.textContent.includes('custom-order'));
    assert.ok(systemRow.textContent.includes('系统内置 · 只读'));
    assert.equal(systemRow.querySelector('button'), null);
    assert.equal(customRow.querySelectorAll('button').length, 3);
    assert.equal(customRow.querySelector('[role="switch"]').disabled, false);
  });
});

test('clearing a sequence business key invalidates an in-flight type lookup without cancelling the other form', async context => {
  context.mock.timers.enable({ apis: ['setTimeout'] });
  const pending = [];
  const SequencePage = sequenceFixture(config => {
    if (config.url.endsWith('/configs/page')) return { records: [], total: 0, current: 1, size: 10 };
    if (config.url.includes('/configs/')) return new Promise(resolve => pending.push({ config, resolve }));
    if (config.url.endsWith('/types')) return [{ code: 'SEGMENT', description: '号段' }];
    return [];
  });
  await mount(element(SequencePage), async container => {
    const businessKeys = container.querySelectorAll('input[type="text"]');
    await fillInput(businessKeys[0], 'single-key');
    await fillInput(businessKeys[1], 'batch-key');
    await React.act(async () => context.mock.timers.tick(300));
    assert.equal(pending.length, 2);
    await fillInput(businessKeys[0], '');
    await React.act(async () => {
      for (const request of pending) request.resolve({ sequenceType: 'SEGMENT' });
    });
    const selectors = container.querySelectorAll('[role="combobox"]');
    assert.equal(selectors[0].getAttribute('aria-disabled'), 'false');
    assert.equal(selectors[0].textContent.includes('号段'), false);
    assert.equal(selectors[1].getAttribute('aria-disabled'), 'true');
    assert.ok(selectors[1].textContent.includes('号段'));
  });
});
