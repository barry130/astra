const assert = require('node:assert/strict');
const { test } = require('node:test');
const { JSDOM } = require(process.env.FRONT_TEST_JSDOM_PATH || 'jsdom');
const { createSourceLoader } = require('./helpers/load-typescript.cjs');
const dom = new JSDOM('<!doctype html><html><body></body></html>', {
  url: 'https://fixture.example',
  pretendToBeVisual: true,
});
for (const key of ['window', 'document', 'HTMLElement', 'Element', 'Node', 'Event', 'MouseEvent'])
  global[key] = dom.window[key];
global.getComputedStyle = dom.window.getComputedStyle;
global.requestAnimationFrame = dom.window.requestAnimationFrame.bind(dom.window);
global.cancelAnimationFrame = dom.window.cancelAnimationFrame.bind(dom.window);
Object.defineProperty(global, 'navigator', { configurable: true, value: dom.window.navigator });
global.IS_REACT_ACT_ENVIRONMENT = true;
const React = require('react');
const { createRoot } = require('react-dom/client');
const { act } = React;
const flush = () => new Promise((resolve) => setImmediate(resolve));
const rules = {
  calmMax: 0.35,
  energeticMin: 0.65,
  bpmConfidence: 0.3,
  centroidFloor: 800,
  centroidSpan: 2700,
  onsetScale: 6,
  halfLifeDays: 45,
};
const reply = (config, data) => ({
  config,
  status: 200,
  statusText: 'OK',
  headers: {},
  data: { code: 200, data, msg: 'OK', timestamp: 1 },
});

async function fixture() {
  const load = createSourceLoader({
    '@/context/AuthContext': { useAuth: () => ({ user: { permissions: ['*:*:*'] } }) },
  });
  const client = load('api/client.ts');
  client.setCsrfToken('fixture');
  const pending = [];
  let ruleReads = 0;
  client.default.defaults.adapter = async (config) => {
    if (config.method === 'put' || config.url.endsWith('/reanalyze'))
      return new Promise((resolve, reject) => pending.push({ config, resolve, reject }));
    let data = {};
    if (config.url.endsWith('/rules')) {
      ruleReads++;
      data = { version: 1, rules };
    } else if (config.url.endsWith('/users') || config.url.endsWith('/catalog')) {
      data = { items: [], pageNum: 1, pageSize: 20, total: 0 };
    } else if (config.url.endsWith('/byCode')) data = [];
    return reply(config, data);
  };
  const Panel = load('components/qt-recommendation/recommendation-panel.tsx').default;
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  await act(async () => {
    root.render(React.createElement(Panel));
    await flush();
  });
  const tab = async (label) => {
    await act(async () => {
      const button = [...container.querySelectorAll('[role="tab"]')].find(
        (el) => el.textContent === label,
      );
      button.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, button: 0 }));
      await flush();
    });
  };
  await tab('分析规则');
  const save = () =>
    container
      .querySelector('form')
      .dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
  const close = async () => {
    await act(async () => root.unmount());
    container.remove();
  };
  return { container, pending, tab, save, close, ruleReads: () => ruleReads };
}

for (const action of ['save', 'reanalyze']) {
  test(`late ${action} result cannot refresh a remounted rules editor or discard its draft`, async () => {
    const f = await fixture();
    try {
      await act(async () => {
        if (action === 'save') f.save();
        else
          [...f.container.querySelectorAll('button')]
            .find((el) => el.textContent === '立即重算一批')
            .click();
        await flush();
      });
      assert.equal(f.pending.length, 1);
      await f.tab('共享曲库');
      await f.tab('分析规则');
      const input = f.container.querySelector('#halfLifeDays');
      await act(async () => {
        Object.getOwnPropertyDescriptor(dom.window.HTMLInputElement.prototype, 'value').set.call(
          input,
          '90',
        );
        input.dispatchEvent(new Event('input', { bubbles: true }));
        await flush();
      });
      const reads = f.ruleReads();
      await act(async () => {
        const old = f.pending[0];
        old.resolve(reply(old.config, action === 'save' ? { version: 2, rules } : 10));
        await flush();
      });
      assert.equal(f.ruleReads(), reads, 'a stale mutation must not invoke the parent refresh');
      assert.equal(f.container.querySelector('#halfLifeDays').value, '90');
      assert.equal(f.pending[0].config.signal?.aborted, true);
    } finally {
      await f.close();
    }
  });
}

test('same-turn duplicate rule saves share one in-flight request and failures allow retry', async () => {
  const f = await fixture();
  try {
    await act(async () => {
      f.save();
      f.save();
      await flush();
    });
    assert.equal(f.pending.length, 1);
    await act(async () => {
      f.pending[0].reject(new Error('save unavailable'));
      await flush();
    });
    assert.match(f.container.querySelector('[role="alert"]').textContent, /save unavailable/);
    assert.equal(f.container.querySelector('#halfLifeDays').value, '45');
    await act(async () => {
      f.save();
      await flush();
    });
    assert.equal(f.pending.length, 2);
    await act(async () => {
      f.pending[1].resolve(reply(f.pending[1].config, { version: 2, rules }));
      await flush();
    });
    assert.match(f.container.textContent, /规则已保存/);
  } finally {
    await f.close();
  }
});
