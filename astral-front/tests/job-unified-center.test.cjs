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
global.self = dom.window;
const React = require('react');
const { createRoot } = require('react-dom/client');

function fixture({ permissions = ['*:*:*'], query = '', layout = false, menu = [], siteResponse, definitionResponse } = {}) {
  let currentQuery = query;
  const requests = [];
  const navigation = [];
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  const identity = { isLogin: true, loading: false, logout() {}, user: { username: 'fixture', roles: [], permissions } };
  const load = createSourceLoader({
    '@/context/AuthContext': { useAuth: () => identity },
    '../providers': { useTheme: () => ({ mode: 'light', toggle() {} }) },
    '@/lib/statTracker': { initStatTracker() {}, trackPage() {} },
    '@/components/NoticeBell': { __esModule: true, default: () => null },
    'next/navigation': {
      usePathname: () => '/dashboard/job',
      useSearchParams: () => new URLSearchParams(currentQuery),
      useRouter: () => ({
        replace(path) {
          navigation.push(path);
          currentQuery = path.split('?')[1] || '';
          root.render(React.createElement(Component));
        },
        push(path) { navigation.push(path); },
      }),
    },
  });
  const api = load('api/client.ts');
  api.default.defaults.adapter = async config => {
    requests.push(config);
    let data;
    if (config.url.includes('/dict/')) data = [];
    else if (config.url.endsWith('/settings')) data = { engine: { dispatcherEnabled: false } };
    else if (config.url.endsWith('/handlers')) data = [{ handlerType: 'SYSTEM_RETENTION', available: true }];
    else if (config.url.endsWith('/nav-extensions')) data = [{ path: '/dashboard/job', label: '定时任务', icon: 'CalendarClock', permission: 'admin:checkin:site:view', sort: 80 }];
    else if (config.url.endsWith('/menu/tree')) data = menu;
    else if (config.url.endsWith('/sites')) data = siteResponse ? await siteResponse(config) : { records: [], total: 0, pageSize: 20, pageNum: 1 };
    else if (config.url.endsWith('/definitions') && definitionResponse) data = await definitionResponse(config);
    else if (/\/(definitions|executions|calendars)$/.test(config.url)) data = { records: [], total: 0, size: 20, current: 1 };
    else throw new Error('Unexpected request ' + config.url);
    return { config, status: 200, statusText: 'OK', headers: {}, data: { code: 200, msg: 'OK', data } };
  };
  const Component = load(layout ? 'app/dashboard/layout.tsx' : 'components/job/JobCenter.tsx').default;
  return {
    container, requests, navigation,
    async render() { await React.act(async () => root.render(React.createElement(Component))); },
    async close() { await React.act(async () => root.unmount()); container.remove(); },
  };
}

const button = text => [...document.querySelectorAll('button')].find(item => item.textContent.trim() === text);
async function click(element) {
  assert.ok(element, 'action must be present');
  await React.act(async () => element.dispatchEvent(new dom.window.MouseEvent('click', { bubbles: true })));
}

test('one creation entry offers website setup in the same center without writing a duplicate task', async () => {
  const current = fixture();
  try {
    await current.render();
    assert.equal(document.querySelectorAll('h1').length, 1);
    await click(button('新建任务'));
    const websiteChoice = [...document.querySelectorAll('[role="dialog"] button')].find(item => item.textContent.startsWith('网站任务'));
    await click(websiteChoice);
    assert.equal(current.navigation.at(-1), '/dashboard/job?tab=sites');
    assert.ok(button('添加站点'));
    assert.ok(current.requests.some(request => request.url.endsWith('/checkin/sites')));
    assert.equal(document.querySelectorAll('h1').length, 1);
    assert.equal(document.querySelector('a[href="/dashboard/plugin/checkin"]'), null);
    assert.equal(current.requests.filter(request => request.method !== 'get').length, 0);
  } finally { await current.close(); }
});

test('system choice opens the existing scheduling wizard inside the unified center', async () => {
  const current = fixture();
  try {
    await current.render();
    await click(button('新建任务'));
    await click([...document.querySelectorAll('[role="dialog"] button')].find(item => item.textContent.startsWith('系统任务')));
    assert.match(document.querySelector('[role="dialog"]').textContent, /做什么/);
    assert.ok(button('下一步'));
    assert.equal(document.querySelector('select option[value="SYSTEM_RETENTION"]').disabled, false);
    assert.equal(current.requests.filter(request => request.method !== 'get').length, 0);
  } finally { await current.close(); }
});

test('website-only permissions default to website setup and never request host task or settings APIs', async () => {
  const current = fixture({ permissions: ['admin:checkin:site:view'], query: 'tab=settings' });
  try {
    await current.render();
    const tabs = [...document.querySelectorAll('[aria-label="定时任务分区"] [role="tab"]')];
    assert.deepEqual(tabs.map(tab => tab.textContent), ['网站与账号']);
    assert.ok(button('添加站点'));
    assert.equal(current.requests.filter(request => request.url.startsWith('/api/v1/admin/job/')).length, 0);
  } finally { await current.close(); }
});

test('deep links restore execution records and reject unknown sections to an available section', async () => {
  for (const [query, expected] of [['tab=executions', '/executions'], ['tab=unknown', '/definitions']]) {
    const current = fixture({ query, permissions: ['admin:job:definition:view', 'admin:job:execution:view'] });
    try {
      await current.render();
      assert.ok(current.requests.some(request => request.url.endsWith(expected)));
      assert.equal(current.requests.some(request => request.url.includes('/checkin/')), false);
      assert.equal(button('新建任务'), undefined);
    } finally { await current.close(); }
  }
});

test('the legacy website route redirects into the same task center', () => {
  const load = createSourceLoader({ 'next/navigation': { redirect(path) { throw new Error('redirect:' + path); } } });
  const LegacyPage = load('app/dashboard/plugin/checkin/page.tsx').default;
  assert.throws(() => LegacyPage(), /^Error: redirect:\/dashboard\/job\?tab=sites$/);
});

test('host and plugin navigation share one sidebar entry and search result', async () => {
  const current = fixture({
    layout: true,
    menu: [{ id: 1, path: '/dashboard/job', name: '定时任务', visible: 1, icon: 'CalendarClock', permission: 'admin:job:definition:view' }],
  });
  try {
    await current.render();
    assert.equal([...document.querySelectorAll('nav button')].filter(item => item.textContent.trim() === '定时任务').length, 1);
    const search = document.querySelector('input[aria-label="搜索页面"]');
    await React.act(async () => {
      Object.getOwnPropertyDescriptor(dom.window.HTMLInputElement.prototype, 'value').set.call(search, '定时任务');
      search.dispatchEvent(new dom.window.Event('input', { bubbles: true }));
    });
    const results = search.parentElement.querySelectorAll('button');
    assert.equal(results.length, 1);
    assert.equal(results[0].textContent, '定时任务');
  } finally { await current.close(); }
});

test('plugin navigation still supplies the unified entry when the host menu is not permitted', async () => {
  const current = fixture({
    layout: true,
    permissions: ['admin:checkin:site:view'],
    menu: [{ id: 1, path: '/dashboard/job', name: '定时任务', visible: 1, permission: 'admin:job:definition:view' }],
  });
  try {
    await current.render();
    assert.equal([...document.querySelectorAll('nav button')].filter(item => item.textContent.trim() === '定时任务').length, 1);
  } finally { await current.close(); }
});

test('an empty website list offers one creation action without a table or pagination', async () => {
  const current = fixture({ query: 'tab=sites' });
  try {
    await current.render();
    assert.ok(document.querySelector('[aria-label="添加第一个站点"]'));
    assert.equal(document.querySelector('table'), null);
    assert.doesNotMatch(current.container.textContent, /共\s*0\s*条|第\s*1\s*\/\s*1\s*页/);
    assert.equal([...document.querySelectorAll('button')].filter(item => item.textContent.trim() === '添加站点').length, 1);
    await click(button('添加站点'));
    assert.match(document.querySelector('[role="dialog"]').textContent, /添加站点/);
    assert.ok(document.querySelector('input[placeholder="例如：我的社区"]'));
    await click(button('取消'));
    assert.equal(document.querySelector('[role="dialog"]'), null);
    assert.equal(current.requests.filter(request => request.method !== 'get').length, 0);
  } finally { await current.close(); }
});

test('a populated task list prioritizes tasks without setup instructions or single-page controls', async () => {
  const current = fixture({
    definitionResponse: async () => ({ records: [{ id: '1', name: 'Weekly cleanup', handlerType: 'SYSTEM_RETENTION', status: 'DRAFT' }], total: 1, current: 1, size: 20 }),
  });
  try {
    await current.render();
    assert.ok(button('Weekly cleanup'));
    assert.equal(document.querySelector('[aria-label="配置步骤"]'), null);
    assert.equal(button('首页'), undefined);
    assert.equal(button('下一页'), undefined);
  } finally { await current.close(); }
});

test('empty execution records do not render an empty table or pagination', async () => {
  const current = fixture({ query: 'tab=executions' });
  try {
    await current.render();
    assert.match(current.container.textContent, /还没有执行记录/);
    assert.equal(document.querySelector('table'), null);
    assert.equal(button('下一页'), undefined);
    assert.ok(document.querySelector('select'));
  } finally { await current.close(); }
});

test('calendar empty state keeps a single create action and opens its editor', async () => {
  const current = fixture({ query: 'tab=calendars' });
  try {
    await current.render();
    assert.equal(document.querySelector('table'), null);
    assert.equal([...document.querySelectorAll('button')].filter(item => item.textContent.trim() === '新建日历').length, 1);
    await click(button('新建日历'));
    assert.ok(document.querySelector('[role="dialog"]'));
    assert.ok(button('创建日历'));
    assert.equal(current.requests.filter(request => request.method !== 'get').length, 0);
  } finally { await current.close(); }
});

test('pending website reads do not flash the first-site prompt or an empty table', async () => {
  let resolveSites;
  const response = new Promise(resolve => { resolveSites = resolve; });
  const current = fixture({ query: 'tab=sites', siteResponse: () => response });
  try {
    await current.render();
    assert.match(current.container.textContent, /正在加载站点/);
    assert.equal(document.querySelector('[aria-label="添加第一个站点"]'), null);
    assert.equal(document.querySelector('table'), null);
    await React.act(async () => resolveSites({ records: [], total: 0, pageSize: 20, pageNum: 1 }));
    assert.ok(document.querySelector('[aria-label="添加第一个站点"]'));
    assert.doesNotMatch(current.container.textContent, /正在加载站点/);
  } finally { await current.close(); }
});

test('failed website reads offer retry and only show onboarding after a successful empty response', async () => {
  let attempts = 0;
  const current = fixture({
    query: 'tab=sites',
    siteResponse: () => {
      if (++attempts === 1) throw new Error('站点读取失败');
      return { records: [], total: 0, pageSize: 20, pageNum: 1 };
    },
  });
  try {
    await current.render();
    assert.match(current.container.textContent, /站点读取失败/);
    assert.equal(document.querySelector('[aria-label="添加第一个站点"]'), null);
    assert.equal(document.querySelector('table'), null);
    await click(button('重试'));
    assert.equal(attempts, 2);
    assert.ok(document.querySelector('[aria-label="添加第一个站点"]'));
    assert.equal(document.querySelector('[role="alert"]'), null);
  } finally { await current.close(); }
});

test('existing websites keep their list and actions when refresh fails', async () => {
  let attempts = 0;
  const current = fixture({
    query: 'tab=sites',
    siteResponse: () => {
      if (++attempts > 1) throw new Error('刷新站点失败');
      return {
        records: [{ id: '42', name: '测试站点', enabled: false, executorType: 'HTTP', templateType: 'CUSTOM', version: 1 }],
        total: 1, pageSize: 20, pageNum: 1,
      };
    },
  });
  try {
    await current.render();
    assert.ok(document.querySelector('table'));
    assert.match(document.querySelector('table').textContent, /测试站点/);
    assert.ok(button('添加站点'));
    assert.ok(button('配置'));
    assert.equal(document.querySelector('[aria-label="添加第一个站点"]'), null);
    await click(button('刷新'));
    assert.match(current.container.textContent, /刷新站点失败/);
    assert.match(current.container.textContent, /上次成功加载的数据/);
    assert.match(document.querySelector('table').textContent, /测试站点/);
  } finally { await current.close(); }
});

test('an empty page with a nonzero total retains pagination instead of first-site onboarding', async () => {
  const current = fixture({
    query: 'tab=sites',
    siteResponse: () => ({ records: [], total: 21, pageSize: 20, pageNum: 1 }),
  });
  try {
    await current.render();
    assert.equal(document.querySelector('[aria-label="添加第一个站点"]'), null);
    assert.match(current.container.textContent, /当前页没有站点/);
    assert.match(current.container.textContent, /21/);
    await click(document.querySelector('[aria-label="下一页"]'));
    assert.equal(current.requests.filter(request => request.url.endsWith('/sites')).at(-1).params.pageNum, 2);
    await click(document.querySelector('[aria-label="首页"]'));
    assert.equal(current.requests.filter(request => request.url.endsWith('/sites')).at(-1).params.pageNum, 1);
  } finally { await current.close(); }
});
