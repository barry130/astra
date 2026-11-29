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
  'HTMLTextAreaElement',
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
const VIEW = 'admin:checkin:site:view';
const EDIT = 'admin:checkin:site:edit';
const config = (siteId = 21, extra = {}) => ({
  siteId,
  siteVersion: 3,
  definitionId: '51',
  definitionVersion: 5,
  definitionStatus: 'ACTIVE',
  triggerId: '71',
  triggerVersion: 7,
  triggerStatus: 'ACTIVE',
  timezone: 'Asia/Shanghai',
  localTime: '00:30',
  nextFireAt: '2026-11-21 00:30:00',
  ...extra,
});
function fixture(permissions, respond) {
  const identity = { user: { id: 1, username: 'fixture', permissions } };
  const load = createSourceLoader({ '@/context/AuthContext': { useAuth: () => identity } });
  const api = load('api/client.ts');
  api.setCsrfToken('fixture-csrf');
  const { CheckinDailySummaryPanel, summaryNextTime } = load(
    'components/checkin/CheckinDailySummaryPanel.tsx',
  );
  const calls = [];
  api.default.defaults.adapter = async (request) => {
    if (request.url.includes('/dict/'))
      return {
        config: request,
        status: 200,
        statusText: 'OK',
        headers: {},
        data: { code: 200, msg: 'OK', data: {} },
      };
    const body = request.data ? JSON.parse(request.data) : undefined;
    calls.push({ request, body });
    const response = await respond(request, body);
    return {
      config: request,
      status: 200,
      statusText: 'OK',
      headers: {},
      data: response?.failure
        ? { code: 300, msg: response.failure, data: null }
        : { code: 200, msg: 'OK', data: response },
    };
  };
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  return {
    calls,
    identity,
    summaryNextTime,
    async render(siteId = '21') {
      await React.act(async () =>
        root.render(React.createElement(CheckinDailySummaryPanel, { siteId })),
      );
    },
    async close() {
      await React.act(async () => root.unmount());
      container.remove();
    },
  };
}
const button = (text) =>
  [...document.querySelectorAll('button')].find((item) => item.textContent.trim() === text);
const time = () => document.querySelector('input[type=time]');
const toggle = () => document.querySelector('input[type=checkbox]');
async function click(element) {
  assert.ok(element);
  await React.act(async () =>
    element.dispatchEvent(new dom.window.MouseEvent('click', { bubbles: true })),
  );
}
async function fill(element, value) {
  assert.ok(element);
  await React.act(async () => {
    Object.getOwnPropertyDescriptor(dom.window.HTMLInputElement.prototype, 'value').set.call(
      element,
      value,
    );
    element.dispatchEvent(new dom.window.Event('input', { bubbles: true }));
  });
}

test('summary permissions prevent reads without view and provide a read-only view without edit', async () => {
  const f = fixture([], async () => config());
  try {
    await f.render();
    assert.equal(f.calls.length, 0);
    assert.match(document.body.textContent, /无权查看/);
    f.identity.user.permissions = [VIEW];
    await f.render();
    assert.equal(f.calls.length, 1);
    assert.equal(button('保存每日汇总'), undefined);
    assert.ok(time().closest('fieldset').disabled);
    assert.match(document.body.textContent, /当前为只读配置/);
  } finally {
    await f.close();
  }
});

test('unconfigured summary loads its default and creates with only site version, local time and enabled', async () => {
  const f = fixture([VIEW, EDIT], async (request) =>
    request.method === 'get'
      ? config(21, {
          definitionId: null,
          definitionVersion: null,
          definitionStatus: 'NOT_CONFIGURED',
          triggerId: null,
          triggerVersion: null,
          triggerStatus: null,
        })
      : config(21, { localTime: '23:59:59' }),
  );
  try {
    await f.render();
    assert.equal(time().value, '00:30');
    assert.equal(toggle().checked, false);
    await fill(time(), '23:59:59');
    await click(toggle());
    await click(button('保存每日汇总'));
    assert.deepEqual(f.calls[1].body, {
      expectedSiteVersion: 3,
      enabled: true,
      localTime: '23:59:59',
    });
    assert.match(document.body.textContent, /每日汇总配置已保存/);
    assert.equal(f.calls[1].request.url, '/api/v1/admin/plugin/checkin/sites/21/daily-summary');
  } finally {
    await f.close();
  }
});

test('save conflicts preserve confirmed state and draft while single-flight prevents duplicate writes', async () => {
  let failSave;
  const f = fixture([VIEW, EDIT], async (request) =>
    request.method === 'get'
      ? config()
      : new Promise((resolve) => {
          failSave = resolve;
        }),
  );
  try {
    await f.render();
    await fill(time(), '01:02:03');
    await click(toggle());
    const save = button('保存每日汇总');
    await click(save);
    await click(save);
    assert.equal(f.calls.filter((row) => row.request.method === 'put').length, 1);
    assert.deepEqual(f.calls[1].body, {
      expectedSiteVersion: 3,
      expectedDefinitionVersion: 5,
      expectedTriggerVersion: 7,
      enabled: false,
      localTime: '01:02:03',
    });
    await React.act(async () => failSave({ failure: 'Summary version conflict' }));
    assert.match(document.body.textContent, /Summary version conflict/);
    assert.equal(time().value, '01:02:03');
    assert.equal(toggle().checked, false);
    assert.match(document.body.textContent, /00:30/);
    assert.match(document.body.textContent, /ACTIVE/);
    assert.ok(!button('保存每日汇总').disabled);
  } finally {
    await f.close();
  }
});

test('changing sites aborts an old read and a late response cannot replace the new site', async () => {
  let finishOld;
  const f = fixture([VIEW, EDIT], async (request) =>
    request.url.includes('/21/')
      ? new Promise((resolve) => {
          finishOld = resolve;
        })
      : config(22, { localTime: '10:00', timezone: 'UTC' }),
  );
  try {
    await f.render('21');
    assert.match(document.body.textContent, /正在读取每日汇总配置/);
    await f.render('22');
    assert.equal(f.calls[0].request.signal.aborted, true);
    assert.equal(time().value, '10:00');
    await React.act(async () => finishOld(config(21, { localTime: '20:00' })));
    assert.equal(time().value, '10:00');
    assert.doesNotMatch(document.body.textContent, /20:00/);
    await click(button('保存每日汇总'));
    assert.equal(f.calls.at(-1).request.url, '/api/v1/admin/plugin/checkin/sites/22/daily-summary');
  } finally {
    await f.close();
  }
});

test('changing sites aborts an old save and does not apply its response or notice to the next site', async () => {
  let finishSave;
  const f = fixture([VIEW, EDIT], async (request) =>
    request.method === 'put'
      ? new Promise((resolve) => {
          finishSave = resolve;
        })
      : config(request.url.includes('/21/') ? 21 : 22, {
          localTime: request.url.includes('/21/') ? '01:00' : '02:00',
        }),
  );
  try {
    await f.render('21');
    await click(button('保存每日汇总'));
    const old = f.calls[1];
    await f.render('22');
    assert.equal(old.request.signal.aborted, true);
    await React.act(async () => finishSave(config(21, { localTime: '11:00' })));
    assert.equal(time().value, '02:00');
    assert.doesNotMatch(document.body.textContent, /配置已保存/);
  } finally {
    await f.close();
  }
});

test('read failures and cross-site payloads are errors and never enable a save', async () => {
  let fail = true;
  const f = fixture([VIEW, EDIT], async () => {
    if (fail) throw new Error('read fixture failed');
    return config(999);
  });
  try {
    await f.render();
    assert.match(document.body.textContent, /read fixture failed/);
    assert.equal(button('保存每日汇总'), undefined);
    fail = false;
    await click(button('重试'));
    assert.match(document.body.textContent, /站点不匹配/);
    assert.equal(button('保存每日汇总'), undefined);
  } finally {
    await f.close();
  }
});

test('clearing time sends explicit null and pausing keeps definition and trigger versions', async () => {
  const f = fixture([VIEW, EDIT], async (request) =>
    request.method === 'get'
      ? config()
      : config(21, {
          definitionVersion: 6,
          triggerVersion: 8,
          definitionStatus: 'PAUSED',
          triggerStatus: 'PAUSED',
          localTime: '00:30',
        }),
  );
  try {
    await f.render();
    await fill(time(), '');
    await click(toggle());
    await click(button('保存每日汇总'));
    assert.deepEqual(f.calls[1].body, {
      expectedSiteVersion: 3,
      expectedDefinitionVersion: 5,
      expectedTriggerVersion: 7,
      enabled: false,
      localTime: null,
    });
    assert.match(document.body.textContent, /51/);
    assert.match(document.body.textContent, /PAUSED/);
  } finally {
    await f.close();
  }
});

test('next schedule uses explicit UTC for old database timestamps and respects the DTO timezone across DST', async () => {
  const f = fixture([VIEW], async () => config());
  try {
    const old = f.summaryNextTime('2026-11-21 00:30:00', 'Asia/Shanghai');
    const iso = f.summaryNextTime('2026-11-21T00:30:00Z', 'Asia/Shanghai');
    assert.deepEqual(old, iso);
    assert.equal(old.utc, '2026-11-21T00:30:00.000Z');
    assert.match(old.local, /08:30:00/);
    assert.match(f.summaryNextTime('2026-03-08T06:30:00Z', 'America/New_York').local, /01:30:00/);
    assert.match(f.summaryNextTime('2026-03-08T07:30:00Z', 'America/New_York').local, /03:30:00/);
    assert.equal(f.summaryNextTime(null, 'UTC'), null);
    await f.render();
    assert.ok(document.body.textContent.includes('Asia/Shanghai'));
    assert.match(document.body.textContent, /08:30:00/);
  } finally {
    await f.close();
  }
});

test('losing edit permission aborts an in-flight save and cannot restore a writable session', async () => {
  let finishSave;
  const f = fixture([VIEW, EDIT], async (request) =>
    request.method === 'put'
      ? new Promise((resolve) => {
          finishSave = resolve;
        })
      : config(),
  );
  try {
    await f.render();
    await click(button('保存每日汇总'));
    const pending = f.calls[1];
    f.identity.user.permissions = [VIEW];
    await f.render();
    assert.equal(pending.request.signal.aborted, true);
    await React.act(async () => finishSave(config(21, { localTime: '12:00' })));
    assert.equal(button('保存每日汇总'), undefined);
    assert.equal(time().value, '00:30');
    assert.doesNotMatch(document.body.textContent, /配置已保存/);
  } finally {
    await f.close();
  }
});

test('a failed refresh retains confirmed config and draft but disables writes until a successful reload', async () => {
  let reads = 0;
  const f = fixture([VIEW, EDIT], async () => {
    reads += 1;
    if (reads === 2) throw new Error('refresh failed');
    return config();
  });
  try {
    await f.render();
    await fill(time(), '02:03');
    await click(button('重新读取汇总配置'));
    assert.match(document.body.textContent, /refresh failed/);
    assert.equal(time().value, '02:03');
    assert.ok(button('保存每日汇总').disabled);
    assert.match(document.body.textContent, /00:30/);
    await click(button('重新读取汇总配置'));
    assert.equal(time().value, '00:30');
    assert.ok(!button('保存每日汇总').disabled);
  } finally {
    await f.close();
  }
});
