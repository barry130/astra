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
global.self = dom.window;
const { createRoot } = require('react-dom/client');

function definition(id, name, version = 7) {
  return { id, name, version, jobCode: 'fixture-' + id, ownerNamespace: 'system', handlerType: 'FIXTURE', status: 'PAUSED', parameters: {}, policy: { circuit: { enabled: false, failureWindowSeconds: 301, errorCategories: ['NETWORK'] }, notification: { enabled: false } }, priority: 4, maxParallel: 1, concurrencyPolicy: 'SERIAL' };
}

function fixture() {
  const load = createSourceLoader();
  const api = load('api/client.ts');
  api.setCsrfToken('fixture-csrf');
  const { JobEditDialog } = load('components/job/JobEditDialog.tsx');
  const reads = [];
  const writes = [];
  const saved = [];
  const closed = [];
  api.default.defaults.adapter = async config => {
    let data;
    if (config.method === 'put' || config.method === 'post') {
      data = await new Promise(resolve => writes.push({ config, body: JSON.parse(config.data), resolve }));
    } else if (config.url.includes('/dict/')) data = {};
    else if (config.url.endsWith('/handlers')) data = [{ handlerType: 'FIXTURE', displayName: 'Fixture', available: true }, { handlerType: 'CHECKIN', displayName: 'Website task', available: true }];
    else if (config.url.endsWith('/calendars')) data = { records: [], total: 0, size: 100, current: 1 };
    else if (config.url.endsWith('/settings')) data = { version: 1, values: {} };
    else if (config.url.endsWith('/triggers')) data = [];
    else if (new RegExp('/definitions/[^/]+$').test(config.url)) data = await new Promise(resolve => reads.push({ config, resolve }));
    else throw new Error('Unexpected fixture request ' + config.url);
    return { config, status: 200, statusText: 'OK', headers: {}, data: { code: 200, msg: 'OK', data } };
  };
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  return {
    reads, writes, saved, closed,
    async render(id, open = true) {
      await React.act(async () => root.render(React.createElement(JobEditDialog, { definitionId: id, open, onSaved: row => saved.push(row), onClose: () => closed.push(true) })));
    },
    async resolveRead(index, row) { await React.act(async () => reads[index].resolve(row)); },
    async close() { await React.act(async () => root.unmount()); container.remove(); },
  };
}
const button = text => [...document.querySelectorAll('button')].find(item => item.textContent.trim() === text);
async function click(element) {
  assert.ok(element, 'action must be present');
  await React.act(async () => element.dispatchEvent(new dom.window.MouseEvent('click', { bubbles: true })));
}
async function confirmStep() {
  for (let index = 0; index < 2; index += 1) await click(button('下一步'));
  assert.ok(button('保存修改'));
}
function nameInput() {
  return [...document.querySelectorAll('label')].find(label => label.textContent.trim() === '任务名称')?.querySelector('input');
}

test('changing the definition while its details are pending never submits the previous draft to the new id', async () => {
  const f = fixture();
  try {
    await f.render('101');
    await f.resolveRead(0, definition('101', 'Task A'));
    await confirmStep();
    await f.render('202');
    const oldSave = button('保存修改');
    if (oldSave && !oldSave.disabled) await click(oldSave);
    assert.equal(f.writes.length, 0, 'Task A draft must never be sent to Task B');
    assert.notEqual(nameInput()?.value, 'Task A');
    assert.ok(button('下一步').disabled, 'editing waits for matching details');
    await f.resolveRead(1, definition('202', 'Task B', 11));
    assert.equal(nameInput().value, 'Task B');
    await confirmStep();
    await click(button('保存修改'));
    assert.equal(f.writes.length, 1);
    assert.ok(f.writes[0].config.url.endsWith('/definitions/202'));
    assert.equal(f.writes[0].body.name, 'Task B');
    assert.equal(f.writes[0].body.expectedVersion, 11);
    assert.deepEqual(f.writes[0].body.policy.circuit, { enabled: false, failureWindowSeconds: 301, errorCategories: ['NETWORK'] });
    assert.deepEqual(f.writes[0].body.policy.notification, { enabled: false });
    await React.act(async () => f.writes[0].resolve(definition('202', 'Task B', 12)));
  } finally { await f.close(); }
});

test('reopening the same definition starts a fresh read and ignores the previous opening response', async () => {
  const f = fixture();
  try {
    await f.render('101');
    await f.render('101', false);
    await f.render('101');
    assert.equal(f.reads.length, 2, 'each opening owns a new detail request');
    await f.resolveRead(1, definition('101', 'Current opening', 9));
    await f.resolveRead(0, definition('101', 'Old opening', 7));
    assert.equal(nameInput().value, 'Current opening');
    await confirmStep();
    await click(button('保存修改'));
    assert.equal(f.writes[0].body.expectedVersion, 9);
    await React.act(async () => f.writes[0].resolve(definition('101', 'Current opening', 10)));
  } finally { await f.close(); }
});

test('a save response from a closed editor cannot close or update the reopened editor', async () => {
  const f = fixture();
  try {
    await f.render('101');
    await f.resolveRead(0, definition('101', 'Old draft'));
    await confirmStep();
    await click(button('保存修改'));
    assert.equal(f.writes.length, 1);
    await f.render('101', false);
    await f.render('101');
    assert.equal(f.reads.length, 2);
    await f.resolveRead(1, definition('101', 'Fresh draft', 8));
    await React.act(async () => f.writes[0].resolve(definition('101', 'Saved old draft', 8)));
    assert.equal(f.saved.length, 0);
    assert.equal(f.closed.length, 0);
    assert.equal(nameInput().value, 'Fresh draft');
  } finally { await f.close(); }
});

async function fillControl(element, value) {
  assert.ok(element);
  await React.act(async () => {
    Object.getOwnPropertyDescriptor(Object.getPrototypeOf(element), 'value').set.call(element, value);
    element.dispatchEvent(new dom.window.Event(element.tagName === 'SELECT' ? 'change' : 'input', { bubbles: true }));
  });
}

test('new task wizard generates a system identity and waits for its schedule before completing', async () => {
  const f = fixture();
  try {
    await f.render(null);
    assert.equal(document.querySelector('a[href="/dashboard/job?tab=sites"]'), null);
    assert.equal(document.querySelector('select option[value="CHECKIN"]'), null);
    await fillControl(nameInput(), 'Morning maintenance');
    await fillControl([...document.querySelectorAll('label')].find(label => label.textContent.startsWith('任务类型')).querySelector('select'), 'FIXTURE');
    await click(button('下一步'));
    await click(button('添加执行计划'));
    assert.ok(button('下一步').disabled, 'unfinished schedule cannot be silently discarded');
    await click(button('添加到任务'));
    assert.match(document.body.textContent, /每天 09:00/);
    await click(button('下一步'));
    await click(button('创建任务'));
    assert.equal(f.writes.length, 1);
    assert.equal(f.writes[0].body.ownerNamespace, 'system');
    assert.match(f.writes[0].body.jobCode, /^task-.+/);
    assert.equal(f.writes[0].body.priority, 0);
    await React.act(async () => f.writes[0].resolve(definition('301', 'Morning maintenance', 1)));
    assert.equal(f.writes.length, 2);
    assert.equal(f.saved.length, 0);
    assert.ok(button('保存中…').disabled);
    assert.equal(f.writes[1].body.expression, '0 0 9 * * *');
    assert.equal(f.writes[1].body.timezone, 'Asia/Shanghai');
    assert.equal(f.writes[1].body.expectedDefinitionVersion, 1);
    await React.act(async () => f.writes[1].resolve({ id: '401' }));
    assert.equal(f.saved.length, 1);
  } finally { await f.close(); }
});

test('a missing schedule receipt keeps the saved task visible and prevents duplicate creation', async () => {
  const f = fixture();
  try {
    await f.render('101');
    await f.resolveRead(0, definition('101', 'Existing task'));
    await click(button('下一步'));
    await click(button('添加执行计划'));
    await click(button('添加到任务'));
    await click(button('下一步'));
    await click(button('保存修改'));
    await React.act(async () => f.writes[0].resolve(definition('101', 'Existing task', 8)));
    await React.act(async () => f.writes[1].resolve(null));
    assert.equal(f.saved.length, 0);
    assert.match(document.body.textContent, /任务已保存，但执行计划未全部确认/);
    await click(button('保存修改'));
    assert.equal(f.writes.length, 2);
    await click(button('返回列表检查已保存任务'));
    assert.equal(f.saved[0].version, 8);
  } finally { await f.close(); }
});
