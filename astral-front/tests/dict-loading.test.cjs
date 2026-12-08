const assert = require('node:assert/strict');
const { test } = require('node:test');
const { createSourceLoader } = require('./helpers/load-typescript.cjs');
const { JSDOM } = require(process.env.FRONT_TEST_JSDOM_PATH || 'jsdom');
const dom = new JSDOM('<!doctype html><html><body></body></html>', {
  url: 'https://fixture.example',
});
for (const key of [
  'window',
  'document',
  'HTMLElement',
  'Element',
  'Node',
  'NodeFilter',
  'Event',
  'CustomEvent',
  'MutationObserver',
  'HTMLInputElement',
])
  global[key] = dom.window[key];
Object.defineProperty(global, 'navigator', { configurable: true, value: dom.window.navigator });
global.getComputedStyle = dom.window.getComputedStyle.bind(dom.window);
global.ResizeObserver = class {
  observe() {}
  unobserve() {}
  disconnect() {}
};
global.requestAnimationFrame = (callback) => setTimeout(callback, 0);
global.cancelAnimationFrame = clearTimeout;
dom.window.matchMedia = (query) => ({
  matches: false,
  media: query,
  addEventListener() {},
  removeEventListener() {},
});
global.IS_REACT_ACT_ENVIRONMENT = true;
const React = require('react');
const { createRoot } = require('react-dom/client');
const { act } = React;
const flush = () => new Promise((resolve) => setImmediate(resolve));
const reply = (config, data) => ({
  config,
  status: 200,
  statusText: 'OK',
  headers: {},
  data: { code: 200, data, msg: 'OK', timestamp: 1 },
});

async function mountPage(strict = false) {
  const load = createSourceLoader({
    '@/context/AuthContext': { useAuth: () => ({ user: { permissions: ['*:*:*'] } }) },
  });
  const client = load('api/client.ts').default;
  const pending = [];
  client.defaults.adapter = (config) => {
    if (config.url.endsWith('/type/all'))
      return Promise.resolve(
        reply(config, [
          { id: 1, dictCode: 'qt_rec_platform', dictName: '推荐音源平台', status: 1 },
          { id: 2, dictCode: 'qt_rec_style', dictName: '推荐曲风', status: 1 },
        ]),
      );
    if (config.url.endsWith('/data/byCode')) return Promise.resolve(reply(config, []));
    if (config.url.endsWith('/data/page'))
      return new Promise((resolve, reject) => pending.push({ config, resolve, reject }));
    throw new Error(`Unexpected request: ${config.url}`);
  };
  const Page = load('app/dashboard/system/dict/page.tsx').default;
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  const click = async (element) => {
    assert.ok(element, 'expected an interactive element');
    await act(async () => {
      element.click();
      await flush();
    });
  };
  const button = (text) =>
    [...document.querySelectorAll('button')].find((b) => b.textContent === text);
  try {
    await act(async () => {
      root.render(
        React.createElement(
          strict ? React.StrictMode : React.Fragment,
          null,
          React.createElement(Page),
        ),
      );
      await flush();
    });
    await click(button('字典数据'));
  } catch (error) {
    await act(async () => root.unmount());
    container.remove();
    throw error;
  }
  return {
    container,
    pending,
    button,
    loading: () => !!container.querySelector('.animate-spin'),
    async close() {
      await act(async () => root.unmount());
      container.remove();
    },
  };
}

test('dictionary data starts idle without a selected type, including StrictMode replay', async () => {
  const page = await mountPage(true);
  try {
    assert.equal(page.pending.length, 0);
    assert.equal(page.loading(), false, 'no data request means no loading overlay');
    assert.match(page.container.textContent, /请先选择字典类型/);
    assert.equal(page.button('新建数据').disabled, true);
  } finally {
    await page.close();
  }
});

async function mountLoader() {
  const load = createSourceLoader();
  const { useAdminLoader } = load('components/admin/use-admin-task.ts');
  const pending = [];
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  function Harness() {
    const loader = useAdminLoader('加载失败');
    const [value, setValue] = React.useState('');
    return React.createElement(
      'div',
      { 'data-loading': loader.loading },
      React.createElement(
        'button',
        {
          onClick: () =>
            loader.run(
              () => new Promise((resolve, reject) => pending.push({ resolve, reject })),
              setValue,
            ),
        },
        '加载',
      ),
      React.createElement('button', { onClick: loader.invalidate }, '清空'),
      React.createElement('output', null, value),
      React.createElement('p', { role: 'alert' }, loader.error),
    );
  }
  await act(async () => {
    root.render(React.createElement(React.StrictMode, null, React.createElement(Harness)));
    await flush();
  });
  return {
    container,
    pending,
    loading: () => container.firstChild.dataset.loading === 'true',
    async click(label) {
      await act(async () => {
        [...container.querySelectorAll('button')].find((b) => b.textContent === label).click();
        await flush();
      });
    },
    async settle(index, value) {
      await act(async () => {
        pending[index].resolve(value);
        await flush();
      });
    },
    async close() {
      await act(async () => root.unmount());
      container.remove();
    },
  };
}

test('invalidating a pending loader ends loading and ignores late success and failure', async () => {
  const page = await mountLoader();
  try {
    await page.click('加载');
    assert.equal(page.pending.length, 1);
    assert.equal(page.loading(), true);
    await page.click('清空');
    assert.equal(page.loading(), false, 'clearing selection immediately returns to idle');
    await page.settle(0, '过期音源');
    assert.doesNotMatch(page.container.textContent, /过期音源/);
    await page.click('加载');
    await page.click('清空');
    await act(async () => {
      page.pending[1].reject(new Error('过期错误'));
      await flush();
    });
    assert.equal(page.loading(), false);
    assert.doesNotMatch(page.container.textContent, /过期错误/);
    await page.click('加载');
    await page.settle(2, '摇滚');
    assert.equal(page.loading(), false);
    assert.match(page.container.textContent, /摇滚/);
  } finally {
    await page.close();
  }
});

test('latest loader stays loading after stale completion; failures can be cleared or retried', async () => {
  const page = await mountLoader();
  try {
    await page.click('加载');
    await page.click('加载');
    await page.settle(0, '旧平台');
    assert.equal(page.loading(), true, 'old completion must not settle the new request');
    assert.doesNotMatch(page.container.textContent, /旧平台/);
    await act(async () => {
      page.pending[1].reject(new Error('当前加载失败'));
      await flush();
    });
    assert.equal(page.loading(), false);
    assert.match(page.container.textContent, /当前加载失败/);
    await page.click('加载');
    assert.equal(page.loading(), true);
    await page.settle(2, '爵士');
    assert.match(page.container.textContent, /爵士/);
    assert.equal(page.loading(), false);
    await page.click('加载');
    await act(async () => {
      page.pending[3].reject(new Error('另一错误'));
      await flush();
    });
    await page.click('清空');
    assert.doesNotMatch(page.container.textContent, /另一错误/);
    assert.equal(page.loading(), false);
  } finally {
    await page.close();
  }
});
