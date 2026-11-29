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
const page = records => ({ records, total: records.length, pageNum: 1, pageSize: 20 });
const draft = { id: '81', siteId: '42', versionNo: 1, state: 'DRAFT', executorType: 'BROWSER', contentHash: 'fixture-hash' };

function fixture({ existing = false, readSite, publish } = {}) {
  let site = { id: '42', version: 3, name: 'Fixture site', siteCode: 'fixture', executorType: 'BROWSER', baseUrl: 'https://fixture.example', businessTimezone: 'Asia/Shanghai', dayResetAt: '04:00', enabled: false };
  let workflows = existing ? [draft] : [];
  let siteReads = 0;
  const calls = [];
  const load = createSourceLoader();
  const api = load('api/client.ts');
  api.setCsrfToken('fixture-csrf');
  api.default.defaults.adapter = async config => {
    const body = config.data ? JSON.parse(config.data) : null;
    calls.push({ method: config.method, url: config.url, body });
    let response;
    if (config.url.includes('/dict/')) response = { data: [] };
    else if (config.method === 'get' && config.url.endsWith('/sites')) response = { data: page([site]) };
    else if (config.method === 'get' && config.url.endsWith('/sites/42')) {
      siteReads += 1;
      response = readSite ? await readSite(siteReads, { ...site }) : { data: { ...site } };
    } else if (config.method === 'get' && config.url.endsWith('/workflow-versions')) response = { data: page(workflows) };
    else if (config.method === 'post' && config.url.endsWith('/workflow-versions')) {
      if (body.expectedSiteVersion !== site.version) response = { code: 320, msg: 'Site version conflict' };
      else {
        site = { ...site, version: site.version + 1 };
        workflows = [draft];
        response = { data: draft };
      }
    } else if (config.url.endsWith('/validate')) response = { data: { valid: true, errors: [] } };
    else if (config.url.endsWith('/publish')) {
      response = publish ? await publish() : null;
      if (!response) {
        if (body.expectedSiteVersion !== site.version) response = { code: 320, msg: 'Site version conflict' };
        else {
          site = { ...site, version: site.version + 1, publishedWorkflowId: '81' };
          workflows = [{ ...draft, state: 'PUBLISHED' }];
          response = { data: workflows[0] };
        }
      }
    } else throw new Error('Unexpected request ' + config.method + ' ' + config.url);
    return { config, status: 200, statusText: 'OK', headers: {}, data: { code: 200, msg: 'OK', ...response } };
  };
  const Component = load('components/checkin/CheckinManagement.tsx').default;
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  return {
    calls,
    async render() {
      await React.act(async () => root.render(React.createElement(Component)));
      await click(button('配置'));
      await selectTab('操作流程');
    },
    async close() { await React.act(async () => root.unmount()); container.remove(); },
  };
}

const button = (text, scope = document) => [...scope.querySelectorAll('button')].find(element => element.textContent.trim() === text);
const dialog = title => [...document.querySelectorAll('[role="dialog"]')].find(element => element.querySelector('h2')?.textContent === title);
async function click(element) {
  assert.ok(element, 'action must exist');
  await React.act(async () => element.click());
}
async function selectTab(text) {
  const element = [...document.querySelectorAll('[role="tab"]')].find(item => item.textContent === text);
  assert.ok(element, text);
  await React.act(async () => element.dispatchEvent(new dom.window.MouseEvent('mousedown', { bubbles: true, button: 0 })));
}
async function saveDraft() {
  await click(button('保存新草稿'));
  const input = document.querySelector('textarea');
  assert.ok(input);
  await React.act(async () => {
    Object.getOwnPropertyDescriptor(dom.window.HTMLTextAreaElement.prototype, 'value').set.call(input, '{"schemaVersion":1,"steps":[]}');
    input.dispatchEvent(new dom.window.Event('input', { bubbles: true }));
  });
  await click(button('保存草稿'));
}

test('saving a workflow closes its editor and immediately publishes using the refreshed site version', async () => {
  const state = fixture();
  try {
    await state.render();
    await saveDraft();
    assert.ok(!dialog('保存工作流草稿 — 站点 42'), 'successful save must close the editor');
    await click(button('静态校验'));
    assert.match(document.body.textContent, /静态校验通过/);
    await click(button('发布'));
    await click(button('发布', dialog('发布工作流版本 1')));
    assert.equal(state.calls.find(call => call.url.endsWith('/publish')).body.expectedSiteVersion, 4);
    assert.ok(!dialog('发布工作流版本 1'));
    assert.match(document.body.textContent, /已发布，可查看或更新/);
    const lists = state.calls.filter(call => call.method === 'get' && call.url.endsWith('/sites'));
    assert.ok(lists.length >= 3, 'the site list must refresh after both mutations');
    await selectTab('基本信息');
    assert.match(document.body.textContent, /当前发布工作流81/);
  } finally { await state.close(); }
});

test('publish errors remain in the confirmation dialog and permit a successful retry', async () => {
  let attempts = 0;
  const state = fixture({ existing: true, publish: async () => ++attempts === 1 ? { code: 320, msg: '发布暂不可用' } : null });
  try {
    await state.render();
    await click(button('发布'));
    await click(button('发布', dialog('发布工作流版本 1')));
    const confirmation = dialog('发布工作流版本 1');
    assert.ok(confirmation, 'failed publish must keep confirmation visible');
    assert.match(confirmation.textContent, /发布暂不可用/);
    await click(button('发布', confirmation));
    assert.ok(!dialog('发布工作流版本 1'));
    assert.equal(attempts, 2);
  } finally { await state.close(); }
});

test('site refresh failures block stale-version writes until retry succeeds', async () => {
  let release;
  const delayed = new Promise(resolve => { release = resolve; });
  const state = fixture({ readSite: async (count, site) => count === 2 ? delayed : { data: site } });
  try {
    await state.render();
    await saveDraft();
    assert.equal(button('发布').disabled, true, 'publish must wait for the new parent version');
    assert.equal(button('保存新草稿').disabled, true);
    await React.act(async () => release({ code: 320, msg: '站点详情暂不可读' }));
    assert.equal(button('发布').disabled, true);
    await click(button('重试'));
    assert.equal(button('发布').disabled, false);
    await click(button('发布'));
    await click(button('发布', dialog('发布工作流版本 1')));
    assert.equal(state.calls.find(call => call.url.endsWith('/publish')).body.expectedSiteVersion, 4);
    assert.match(document.body.textContent, /已发布，可查看或更新/);
  } finally { await state.close(); }
});
