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
const page = (records) => ({
  records,
  total: records.length,
  pageNum: 1,
  pageSize: 20,
  current: 1,
  size: 20,
});
function fixture(path, name, props, respond) {
  const load = createSourceLoader();
  const api = load('api/client.ts');
  api.setCsrfToken('fixture-csrf');
  const writes = [];
  api.default.defaults.adapter = async (config) => {
    const body = config.data ? JSON.parse(config.data) : undefined;
    if (config.method !== 'get') writes.push({ config, body });
    const result = config.url.includes('/dict/') ? [] : await respond(config, body);
    return {
      config,
      status: 200,
      statusText: 'OK',
      headers: {},
      data: result?.businessFailure
        ? { code: 300, errorCode: result.businessFailure, msg: result.businessFailure, data: null }
        : { code: 200, msg: 'OK', data: result },
    };
  };
  const Component = load(path)[name];
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  return {
    writes,
    async render(next = props) {
      await React.act(async () => root.render(React.createElement(Component, next)));
    },
    async close() {
      await React.act(async () => root.unmount());
      container.remove();
    },
  };
}
const button = (text) =>
  [...document.querySelectorAll('button')].find((item) => item.textContent.trim() === text);
const control = (text) =>
  [...document.querySelectorAll('label')]
    .find((item) => item.textContent.includes(text))
    ?.querySelector('input,textarea,select');
async function click(element) {
  assert.ok(element);
  await React.act(async () =>
    element.dispatchEvent(new dom.window.MouseEvent('click', { bubbles: true })),
  );
}
async function fill(element, value) {
  assert.ok(element);
  const prototype = Object.getPrototypeOf(element);
  await React.act(async () => {
    Object.getOwnPropertyDescriptor(prototype, 'value').set.call(element, value);
    element.dispatchEvent(
      new dom.window.Event(element.tagName === 'SELECT' ? 'change' : 'input', { bubbles: true }),
    );
  });
}
const calendar = {
  id: '54',
  name: 'Fixture',
  timezone: 'UTC',
  enabled: true,
  version: 8,
  weekdayRule: [],
};
const preview = {
  calendarId: '54',
  calendarVersion: 8,
  contentHash: 'a'.repeat(64),
  total: 1,
  affected: [
    {
      executionId: '77',
      definitionId: '2',
      triggerId: '3',
      state: 'READY',
      businessDate: '2026-11-20',
      scheduledFor: '2026-11-20T10:00:00Z',
    },
  ],
  truncated: false,
};

test('calendar requires preview and an uncertain retry retains the exact command identity and snapshot', async () => {
  let attempts = 0;
  const f = fixture('components/job/CalendarManager.tsx', 'CalendarManager', {}, async (config) => {
    if (config.url.endsWith('/cancel-preview')) return preview;
    if (config.url.endsWith('/cancel')) {
      if (++attempts === 1) throw new Error('Connection lost');
      return { cancelled: 1, skipped: 0 };
    }
    return page([calendar]);
  });
  try {
    await f.render();
    await click(button('取消未来执行'));
    assert.ok(button('确认取消').disabled);
    await click(button('预览受影响执行'));
    await click(button('确认取消'));
    await fill(control('原因（可选）'), 'original reason');
    await click(button('取消执行'));
    assert.ok(button('重试同一请求'));
    assert.ok(control('原因（可选）').disabled);
    await click(button('重试同一请求'));
    const commands = f.writes.filter((row) => row.config.url.endsWith('/cancel'));
    assert.equal(commands.length, 2);
    assert.deepEqual(commands[0].body, commands[1].body);
    assert.equal(commands[0].body.calendarVersion, 8);
    assert.equal(commands[0].body.contentHash, preview.contentHash);
    assert.equal(commands[0].body.reason, 'original reason');
    assert.match(document.body.textContent, /已请求取消 1 项/);
  } finally {
    await f.close();
  }
});

test('calendar version conflict invalidates the old preview and requires a new preview', async () => {
  const f = fixture('components/job/CalendarManager.tsx', 'CalendarManager', {}, async (config) =>
    config.url.endsWith('/cancel-preview')
      ? preview
      : config.url.endsWith('/cancel')
        ? { businessFailure: 'JOB_VERSION_CONFLICT' }
        : page([calendar]),
  );
  try {
    await f.render();
    await click(button('取消未来执行'));
    await click(button('预览受影响执行'));
    await click(button('确认取消'));
    await click(button('取消执行'));
    await click(
      [...document.querySelectorAll('button')].find((item) => item.textContent.trim() === '取消'),
    );
    assert.ok(button('确认取消').disabled);
    assert.ok(!button('预览受影响执行').disabled);
  } finally {
    await f.close();
  }
});

test('dependency replay requires event id and posts trigger and definition versions', async () => {
  const props = {
    trigger: { id: '41', type: 'DEPENDENCY', version: 3 },
    definitionVersion: 9,
    onChanged() {},
  };
  const f = fixture('components/job/TriggerActions.tsx', 'TriggerActions', props, async () => ({
    executionId: '77',
    eventId: 'event-7',
    executionKey: 'key-77',
    duplicateRequest: false,
    dedupProtected: true,
    detailsRetained: true,
    dedupExpiresAt: null,
  }));
  try {
    await f.render();
    assert.equal(button('重置锚点'), undefined);
    await click(button('回放依赖事件'));
    assert.ok(button('确认回放').disabled);
    await fill(control('上游事件 ID'), 'event-7');
    await click(button('确认回放'));
    assert.equal(f.writes[0].config.url, '/api/v1/admin/job/triggers/41/replay');
    assert.equal(f.writes[0].body.expectedDefinitionVersion, 9);
    assert.equal(f.writes[0].body.expectedVersion, 3);
    assert.equal(f.writes[0].body.eventId, 'event-7');
    assert.match(document.body.textContent, /执行 77/);
    await f.render({ ...props, trigger: { id: '42', type: 'ONCE', version: 1 } });
    assert.equal(button('重置锚点'), undefined);
    await f.render({ ...props, trigger: { id: '43', type: 'CRON', version: 1 } });
    assert.ok(button('重置锚点'));
  } finally {
    await f.close();
  }
});

test('browser import requires cookies and accepts optional validated local storage', async () => {
  const f = fixture(
    'components/checkin/CheckinEditors.tsx',
    'CookieImportDialog',
    { account: { id: '21', siteId: '3', label: 'Fixture' }, onClose() {}, onDone() {} },
    async (config) =>
      config.method === 'get'
        ? {
            executorType: 'BROWSER',
            publishedWorkflowId: '9',
            allowedOrigins: ['https://fixture.example'],
          }
        : { id: '8', state: 'VERIFIED' },
  );
  try {
    await f.render();
    await fill(control('目标来源'), 'https://fixture.example');
    await fill(control('浏览器本地存储'), '{"origins":[]}');
    await click(button('提交导入'));
    assert.equal(f.writes.length, 0);
    await fill(control('Cookie 请求头'), 'session=fixture');
    await click(button('提交导入'));
    assert.deepEqual(f.writes[0].body.browserStorage, { origins: [] });
    assert.equal(f.writes[0].body.header, 'session=fixture');
  } finally {
    await f.close();
  }
});

test('cookie import keeps the draft and reports verification failure until a verified retry', async () => {
  let closes = 0;
  let completions = 0;
  let attempts = 0;
  const f = fixture(
    'components/checkin/CheckinEditors.tsx',
    'CookieImportDialog',
    {
      account: { id: '21', siteId: '3', label: 'Fixture' },
      onClose() { closes++; },
      onDone() { completions++; },
    },
    async (config) => {
      if (config.method === 'get') return { executorType: 'HTTP', publishedWorkflowId: '9' };
      return ++attempts === 1
        ? { id: '8', state: 'FAILED', failureCode: 'SUBJECT_MISMATCH' }
        : { id: '9', state: 'VERIFIED', failureCode: null };
    },
  );
  try {
    await f.render();
    await fill(control('目标来源'), 'https://fixture.example');
    await fill(control('Cookie 请求头'), 'session=fixture');
    await click(button('提交导入'));
    assert.equal(closes, 0);
    assert.equal(completions, 0);
    assert.match(document.body.textContent, /SUBJECT_MISMATCH/);
    assert.equal(control('Cookie 请求头').value, 'session=fixture');
    assert.equal(button('提交导入').disabled, false);
    await click(button('提交导入'));
    assert.equal(closes, 1);
    assert.equal(completions, 1);
    assert.equal(f.writes.length, 2);
    assert.equal('browserStorage' in f.writes[0].body, false);
  } finally {
    await f.close();
  }
});

test('cookie import explains an unpublished workflow before accepting credentials', async () => {
  const f = fixture(
    'components/checkin/CheckinEditors.tsx',
    'CookieImportDialog',
    { account: { id: '21', siteId: '3', label: 'Fixture' }, onClose() {}, onDone() {} },
    async () => ({ executorType: 'BROWSER', publishedWorkflowId: null }),
  );
  try {
    await f.render();
    assert.match(document.body.textContent, /先.*发布.*操作流程/);
    assert.equal(button('提交导入').disabled, true);
    assert.equal(f.writes.length, 0);
  } finally {
    await f.close();
  }
});

test('proxy route change explicitly revokes and saves disabled using returned account version', async () => {
  const account = {
    id: '21',
    siteId: '3',
    label: 'Fixture',
    expectedSubject: 'subject',
    authType: 'COOKIE_IMPORT',
    siteAdapterType: 'FIXTURE',
    useProxyPool: true,
    proxyGroupId: 'old',
    enabled: true,
    version: 6,
    sessionHealth: 'HEALTHY',
  };
  const f = fixture(
    'components/checkin/CheckinEditors.tsx',
    'AccountEditorDialog',
    { siteId: '3', account, onClose() {}, onSaved() {} },
    async (config) => {
      if (config.url.endsWith('/session/revoke'))
        return {
          ...account,
          version: 7,
          enabled: false,
          sessionHealth: 'REVOKED',
          hasCookie: false,
          hasAccessToken: false,
          hasRefreshToken: false,
        };
      if (config.method === 'put') return { ...account, version: 8 };
      if (config.url.endsWith('/sites/3')) return { id: '3', version: 1, executorType: 'HTTP' };
      return page(
        config.url.includes('proxy-groups')
          ? [
              { id: 'old', name: 'Old' },
              { id: 'new', name: 'New' },
              { id: 'archived', name: 'Archived', archivedAt: '2026-11-29T01:00:00Z' },
            ]
          : [],
      );
    },
  );
  try {
    await f.render();
    assert.equal(control('代理分组').querySelector('option[value="archived"]'), null);
    await fill(control('代理分组'), 'new');
    assert.ok(button('保存账号').disabled);
    await click(button('撤销会话后更换路线'));
    await fill(control('原因（写进操作审计）'), 'change route');
    await click(button('确认'));
    assert.equal(f.writes[0].body.expectedVersion, 6);
    assert.equal(f.writes[0].body.reason, 'change route');
    await click(button('保存账号'));
    assert.equal(f.writes[1].body.expectedVersion, 7);
    assert.equal(f.writes[1].body.enabled, false);
    assert.equal(f.writes[1].body.proxyGroupId, 'new');
  } finally {
    await f.close();
  }
});

test('statistics matrix shows positive complete evidence numerically and null coverage as uncomputed', async () => {
  const executions = { total: 1, succeeded: 1, failed: 0, unknown: 0 };
  const dailyResults = { verifiedSuccess: 1, verifiedAlreadyDone: 0 };
  const props = { siteId: '3', fromDate: '2026-11-20', toDate: '2026-11-20' };
  const f = fixture(
    'components/checkin/CheckinStatisticsMatrix.tsx',
    'CheckinStatisticsMatrix',
    props,
    async (config) => ({
      siteId: '3',
      businessTimezone: 'UTC',
      dayResetAt: '00:00',
      fromDate: props.fromDate,
      toDate: props.toDate,
      days: [
        {
          businessDate: props.fromDate,
          executions,
          dailyResults,
          accounts: [],
          coverage: {
            expectedAccountDays: 1,
            coveredAccountDays: 1,
            extraCoveredAccountDays: 0,
            coverageComplete: config.url.includes('/3/'),
            coverageRate: config.url.includes('/3/') ? 1 : null,
          },
        },
      ],
    }),
  );
  try {
    await f.render();
    assert.match(document.body.textContent, /100%/);
    assert.doesNotMatch(document.body.textContent, /覆盖完整度|账本/);
    await f.render({ ...props, siteId: '4' });
    assert.doesNotMatch(document.body.textContent, /100%/);
    assert.match(document.body.textContent, /未计算/);
  } finally {
    await f.close();
  }
});

test('delivery replay availability follows server eligibility even when state suggests otherwise', async () => {
  const f = fixture('components/job/JobMonitorPanel.tsx', 'JobMonitorPanel', {}, async (config) => {
    if (config.url.endsWith('/overview')) return {};
    if (config.url.endsWith('/nodes')) return [];
    if (config.url.endsWith('/event-deliveries'))
      return page([
        {
          id: '1',
          eventId: 'allow',
          state: 'NEW_STATE',
          quotaState: 'NEW_QUOTA',
          version: 2,
          canReplay: true,
        },
        {
          id: '2',
          eventId: 'deny',
          state: 'FAILED_FINAL',
          quotaState: 'NONE',
          version: 2,
          canReplay: false,
          replayBlockedReason: '服务端禁止重放',
        },
      ]);
    return page([]);
  });
  try {
    await f.render();
    await click(document.querySelector('button[aria-label="事件投递"]'));
    const buttons = [...document.querySelectorAll('button')].filter(
      (item) => item.textContent.trim() === '重放',
    );
    assert.equal(buttons.length, 2);
    assert.equal(buttons[0].disabled, false);
    assert.equal(buttons[1].disabled, true);
    assert.match(document.body.textContent, /服务端禁止重放/);
  } finally {
    await f.close();
  }
});

test('execution cancellation forwards the optional reason and keeps a cancellation-in-progress state', async () => {
  let changed = 0;
  const f = fixture(
    'components/job/ExecutionActions.tsx',
    'ExecutionActions',
    {
      execution: { id: '77', version: 3, state: 'RUNNING' },
      onChanged() {
        changed += 1;
      },
    },
    async () => ({}),
  );
  try {
    await f.render();
    await click(button('请求取消'));
    await fill(control('原因（可选）'), 'stop fixture');
    const confirm = [...document.querySelectorAll('button')]
      .filter((item) => item.textContent.trim() === '请求取消')
      .at(-1);
    await click(confirm);
    assert.equal(f.writes[0].body.reason, 'stop fixture');
    assert.equal(f.writes[0].body.expectedVersion, 3);
    assert.equal(changed, 1);
    assert.ok(button('请求取消').disabled);
    assert.match(document.body.textContent, /取消已请求，正在等待停止确认/);
  } finally {
    await f.close();
  }
});

test('log gaps display exact server attempt times and counts including unknown without inventing sequence ranges', async () => {
  const ranges = [
    { attemptId: '41', from: '2026-11-20T10:01:00Z', to: '2026-11-20T10:02:00Z', droppedCount: 7 },
    {
      attemptId: '42',
      from: null,
      to: '2026-11-20T11:03:00Z',
      droppedCount: 'unknown',
    },
  ];
  const f = fixture(
    'components/job/ExecutionDetail.tsx',
    'ExecutionDetail',
    { id: '77' },
    async (config) => {
      if (config.url.endsWith('/attempts')) return [];
      if (config.url.endsWith('/logs'))
        return {
          records: [{ sequenceNo: 5, eventCode: 'LOG_DROPPED', occurredAt: ranges[0].to }],
          nextSequence: 5,
          hasMore: false,
          logState: 'INCOMPLETE',
          incompleteRanges: ranges,
        };
      return { id: '77', state: 'SUCCEEDED', version: 3 };
    },
  );
  try {
    await f.render();
    const list = document.querySelector('[aria-label="日志缺失范围"]');
    assert.ok(list);
    assert.match(list.textContent, /尝试 41/);
    assert.match(list.textContent, /尝试 42/);
    for (const range of ranges) {
      if (range.from === null) assert.match(list.textContent, /时间 未知 至/);
      else assert.ok(list.textContent.includes(range.from));
      assert.ok(list.textContent.includes(range.to));
    }
    assert.match(list.textContent, /丢失条数：7/);
    assert.match(list.textContent, /丢失条数：未知/);
    assert.doesNotMatch(list.textContent, /序号范围/);
    assert.match(document.body.textContent, /LOG_DROPPED/);
    assert.ok(button('读取后续日志').disabled);
  } finally {
    await f.close();
  }
});

test('switching execution ids ignores a late log response from the previous execution', async () => {
  let finishOld;
  const f = fixture(
    'components/job/ExecutionDetail.tsx',
    'ExecutionDetail',
    { id: 'old' },
    async (config) => {
      if (config.url.endsWith('/attempts')) return [];
      if (config.url.includes('/old/logs'))
        return new Promise((resolve) => {
          finishOld = resolve;
        });
      if (config.url.endsWith('/logs'))
        return {
          records: [{ sequenceNo: 1, eventCode: 'NEW_EXECUTION_EVENT' }],
          nextSequence: 1,
          hasMore: false,
          logState: 'CLOSED',
          incompleteRanges: [],
        };
      return { id: config.url.includes('/old') ? 'old' : 'new', state: 'SUCCEEDED', version: 3 };
    },
  );
  try {
    await f.render();
    assert.equal(typeof finishOld, 'function');
    await f.render({ id: 'new' });
    assert.match(document.body.textContent, /NEW_EXECUTION_EVENT/);
    await React.act(async () =>
      finishOld({
        records: [{ sequenceNo: 99, eventCode: 'STALE_EXECUTION_EVENT' }],
        nextSequence: 99,
        hasMore: false,
        logState: 'INCOMPLETE',
        incompleteRanges: [],
      }),
    );
    assert.match(document.body.textContent, /NEW_EXECUTION_EVENT/);
    assert.doesNotMatch(document.body.textContent, /STALE_EXECUTION_EVENT/);
  } finally {
    await f.close();
  }
});

const detailedPreview = (overrides = {}) => ({
  moments: [],
  normalizedExpression: null,
  stopReason: null,
  scannedCandidates: 1,
  asOfUtc: '2026-01-01T00:00:00Z',
  horizonUtc: '2031-01-01T00:00:00Z',
  eventDriven: false,
  continuationRequiresCompletion: false,
  randomWindowFixed: true,
  ...overrides,
});
const triggerProps = (initial) => ({
  mode: 'edit',
  initial: {
    id: '1',
    version: 1,
    name: 'Fixture',
    timezone: 'UTC',
    type: 'CRON',
    status: 'PAUSED',
    expression: '30 8 * * *',
    ...initial,
  },
  calendars: [],
  onSubmit: async () => true,
  onCancel() {},
});

test('typed preview keeps partial moments and displays the server normalization and bounded-search reason', async () => {
  let noNext = false;
  const f = fixture('components/job/TriggerForm.tsx', 'TriggerForm', triggerProps({}), async () =>
    detailedPreview({
      normalizedExpression: '0 30 8 * * *',
      stopReason: noNext ? 'NO_NEXT_FIRE' : 'PREVIEW_LIMIT_REACHED',
      moments: noNext ? [] : [{ fireAt: '2028-02-29T08:30:00Z', utc: '2028-02-29T08:30:00Z' }],
    }),
  );
  try {
    await f.render();
    await click(button('预览未来 10 次'));
    assert.equal(f.writes[0].config.url, '/api/v1/admin/job/triggers/preview-details');
    assert.equal(f.writes[0].body.expression, '30 8 * * *');
    assert.match(document.body.textContent, /服务端归一：0 30 8/);
    assert.match(document.body.textContent, /已达到预览范围上限/);
    assert.match(document.body.textContent, /2028-02-29T08:30:00Z/);
    noNext = true;
    await click(button('预览未来 10 次'));
    assert.match(document.body.textContent, /没有更多计划时刻/);
    assert.doesNotMatch(document.body.textContent, /2028-02-29T08:30:00Z/);
  } finally {
    await f.close();
  }
});

test('all trigger preview payloads include only the selected type fields', async () => {
  const f = fixture(
    'components/job/TriggerForm.tsx',
    'TriggerForm',
    triggerProps({ type: 'DAILY_WINDOW', windowStart: '08:00', windowEnd: '09:00' }),
    async (_config, body) => detailedPreview({ randomWindowFixed: body.type !== 'DAILY_WINDOW' }),
  );
  try {
    await f.render();
    await click(button('预览未来 10 次'));
    assert.equal(f.writes[0].body.windowStart, '08:00');
    assert.equal(f.writes[0].body.windowEnd, '09:00');
    assert.match(document.body.textContent, /每日窗口尚未固定实际计划点/);
    assert.equal('expression' in f.writes[0].body, false);
    await f.render(
      triggerProps({
        id: '2',
        type: 'FIXED_DELAY',
        intervalSeconds: 60,
        anchorAt: '2026-01-02T00:00:00Z',
      }),
    );
    await click(button('预览未来 10 次'));
    assert.equal(f.writes[1].body.intervalSeconds, 60);
    assert.equal(f.writes[1].body.anchorAt, '2026-01-02T00:00:00Z');
    assert.equal('windowStart' in f.writes[1].body, false);
    await f.render(
      triggerProps({
        id: '3',
        type: 'FIXED_RATE',
        intervalSeconds: 120,
        anchorAt: '2026-01-03T00:00:00Z',
      }),
    );
    await click(button('预览未来 10 次'));
    assert.equal(f.writes[2].body.intervalSeconds, 120);
    assert.equal('fireAt' in f.writes[2].body, false);
    await f.render(triggerProps({ id: '4', type: 'ONCE', fireAt: '2026-01-04T00:00:00Z' }));
    await click(button('预览未来 10 次'));
    assert.equal(f.writes[3].body.fireAt, '2026-01-04T00:00:00Z');
    assert.equal('intervalSeconds' in f.writes[3].body, false);
    await f.render(triggerProps({ id: '5', type: 'DEPENDENCY', upstreamDefinitionId: '22' }));
    await click(button('预览未来 10 次'));
    assert.equal(f.writes[4].body.upstreamDefinitionId, '22');
    assert.equal('fireAt' in f.writes[4].body, false);
  } finally {
    await f.close();
  }
});

test('preview shows the selected timezone and preserves random candidate ranges', async () => {
  let rangeOnly = false;
  const f = fixture(
    'components/job/TriggerForm.tsx',
    'TriggerForm',
    triggerProps({ timezone: 'Asia/Shanghai' }),
    async () =>
      detailedPreview({
        randomWindowFixed: !rangeOnly,
        moments: [{
          fireAt: '2026-11-29T01:00:00Z',
          utc: '2026-11-29T01:00:00Z',
          jitterFrom: '2026-11-29T01:00:00Z',
          jitterTo: rangeOnly ? '2026-11-29T02:00:00Z' : '2026-11-29T01:00:00Z',
        }],
      }),
  );
  try {
    await f.render();
    await click(button('预览未来 10 次'));
    assert.match(document.querySelector('ol').textContent, /2026\/11\/29 09:00:00/);
    assert.doesNotMatch(document.querySelector('ol').textContent, /01:00:00Z/);
    rangeOnly = true;
    await click(button('预览未来 10 次'));
    assert.match(document.querySelector('ol').textContent, /09:00:00 ～ 2026\/11\/29 10:00:00/);
    assert.match(document.body.textContent, /候选区间/);
    assert.match(document.body.textContent, /2026-11-29T02:00:00Z/);
  } finally {
    await f.close();
  }
});

test('changing a preview draft aborts its request and rejects a late response without hiding the new result', async () => {
  let finishOld;
  const f = fixture(
    'components/job/TriggerForm.tsx',
    'TriggerForm',
    triggerProps({}),
    async (_config, body) => {
      if (body.expression === '30 8 * * *')
        return new Promise((resolve) => {
          finishOld = resolve;
        });
      return detailedPreview({ moments: [{ fireAt: 'NEW_PREVIEW' }] });
    },
  );
  try {
    await f.render();
    await click(button('预览未来 10 次'));
    assert.equal(typeof finishOld, 'function');
    const expression = document.querySelector('input[placeholder^="30 8"]');
    await fill(expression, '0 0 10 * * *');
    assert.equal(f.writes[0].config.signal.aborted, true);
    await click(button('预览未来 10 次'));
    await React.act(async () =>
      finishOld(detailedPreview({ moments: [{ fireAt: 'STALE_PREVIEW' }] })),
    );
    assert.match(document.body.textContent, /NEW_PREVIEW/);
    assert.doesNotMatch(document.body.textContent, /STALE_PREVIEW/);
  } finally {
    await f.close();
  }
});

test('malformed detailed preview is an error instead of a successful empty list', async () => {
  const f = fixture(
    'components/job/TriggerForm.tsx',
    'TriggerForm',
    triggerProps({}),
    async () => null,
  );
  try {
    await f.render();
    await click(button('预览未来 10 次'));
    assert.match(document.body.textContent, /预览响应缺失或格式错误/);
  } finally {
    await f.close();
  }
});

test('dispatcher-disabled settings explain that queued manual jobs wait for re-enabling', async () => {
  const f = fixture('components/job/JobSettingsPanel.tsx', 'JobSettingsPanel', {}, async () => ({
    version: 1,
    engine: { dispatcherEnabled: false },
  }));
  try {
    await f.render();
    assert.match(document.body.textContent, /关闭时，手动提交的任务也会排队等待/);
    assert.match(document.body.textContent, /修改后保存生效/);
    assert.doesNotMatch(document.body.textContent, /仅手动触发执行/);
  } finally {
    await f.close();
  }
});

test('daily schedule validates hours and keeps custom cron drafts when switching presets', async () => {
  const f = fixture('components/job/TriggerForm.tsx', 'TriggerForm', {
    mode: 'create', calendars: [], onSubmit: async () => true, onCancel() {},
  }, async () => detailedPreview());
  try {
    await f.render();
    await fill(document.querySelector('input[aria-label="时"]'), '25');
    await click(button('预览未来 10 次'));
    assert.equal(f.writes.length, 0);
    assert.match(document.body.textContent, /小时需为/);
    await fill(document.querySelector('input[aria-label="时"]'), '8');
    await fill(document.querySelector('input[aria-label="分"]'), '30');
    await click(button('预览未来 10 次'));
    assert.equal(f.writes[0].body.expression, '0 30 8 * * *');
    await fill(document.querySelector('select[aria-label="Cron 预设"]'), 'raw');
    await fill(document.querySelector('input[placeholder^="30 8"]'), '0 15 6 * * MON-FRI');
    await fill(document.querySelector('select[aria-label="Cron 预设"]'), 'daily');
    await fill(document.querySelector('select[aria-label="Cron 预设"]'), 'raw');
    assert.equal(document.querySelector('input[placeholder^="30 8"]').value, '0 15 6 * * MON-FRI');
  } finally { await f.close(); }
});

test('saving the visible scheduler control preserves collapsed policy fields and version', async () => {
  const settings = {
    version: 19,
    engine: { dispatcherEnabled: false, heartbeatSeconds: 10, privateSetting: 17 },
    circuit: { enabled: true, errorCategories: ['NETWORK'], failureWindowSeconds: 321 },
    retry: { strategy: 'EXPONENTIAL', maxAttempts: 3 },
    timeout: { attemptSeconds: 180 },
    retention: { logDays: 30 },
    notification: { windowSeconds: 1800, customEvent: 'fixture' },
  };
  const f = fixture('components/job/JobSettingsPanel.tsx', 'JobSettingsPanel', {}, async () => settings);
  try {
    await f.render();
    assert.equal(f.writes.length, 0);
    await fill(control('自动调度'), 'true');
    assert.equal(f.writes.length, 0, 'selecting a draft value does not enable the scheduler');
    await click(button('保存设置'));
    assert.equal(f.writes[0].body.expectedVersion, 19);
    assert.deepEqual(f.writes[0].body.engine, { ...settings.engine, dispatcherEnabled: true });
    assert.deepEqual(f.writes[0].body.circuit, settings.circuit);
    assert.deepEqual(f.writes[0].body.notification, settings.notification);
    assert.deepEqual(f.writes[0].body.retry, settings.retry);
  } finally { await f.close(); }
});

test('statistics with no sites shows configuration guidance instead of a perpetual loading state', async () => {
  let configured = 0;
  const f = fixture(
    'components/checkin/CheckinStatisticsPanel.tsx',
    'CheckinStatisticsPanel',
    { onConfigure() { configured += 1; } },
    async () => page([]),
  );
  try {
    await f.render();
    assert.match(document.body.textContent, /配置站点后查看成果/);
    assert.doesNotMatch(document.body.textContent, /正在加载|查询区间统计/);
    assert.equal(document.querySelector('select'), null);
    await click(button('前往站点配置'));
    assert.equal(configured, 1);
    assert.equal(f.writes.length, 0);
  } finally { await f.close(); }
});

test('read tables distinguish loading, errors and empty states and retain data on refresh failure', async () => {
  const base = {
    rowKey: 'id',
    columns: [{ title: 'Name', dataIndex: 'name' }],
    error: '', onRetry() {}, emptyText: 'No rows',
    pagination: { current: 1, pageSize: 20, total: 0 },
  };
  const f = fixture('components/job/JobReadTable.tsx', 'JobReadTable', base, async () => null);
  try {
    await f.render({ ...base, loading: true });
    assert.match(document.body.textContent, /正在加载/);
    assert.doesNotMatch(document.body.textContent, /No rows/);
    assert.equal(document.querySelector('table'), null);
    await f.render({ ...base, dataSource: [], error: 'Unavailable' });
    assert.match(document.body.textContent, /Unavailable/);
    assert.doesNotMatch(document.body.textContent, /No rows/);
    await f.render({ ...base, dataSource: [] });
    assert.match(document.body.textContent, /No rows/);
    assert.equal(document.querySelector('table'), null);
    await f.render({ ...base, dataSource: [{ id: '1', name: 'Saved record' }], error: 'Refresh failed' });
    assert.match(document.body.textContent, /Saved record/);
    assert.match(document.body.textContent, /Refresh failed/);
    assert.ok(document.querySelector('table'));
  } finally { await f.close(); }
});

test('monitor sections load on first expansion and preserve the queue filter when collapsed', async () => {
  const requests = [];
  const f = fixture('components/job/JobMonitorPanel.tsx', 'JobMonitorPanel', {}, async config => {
    requests.push(config);
    if (config.url.endsWith('/overview')) return { total: 4, failed: 1, unknown: 2 };
    return page([]);
  });
  try {
    await f.render();
    assert.equal(requests.some(request => request.url.endsWith('/queue')), false);
    const expand = document.querySelector('button[aria-label="执行队列"]');
    await click(expand);
    await fill(control('状态筛选'), 'UNKNOWN');
    assert.ok(requests.some(request => request.url.endsWith('/queue') && request.params.state === 'UNKNOWN'));
    await click(expand);
    assert.equal(expand.getAttribute('aria-expanded'), 'false');
    await click(expand);
    assert.equal(control('状态筛选').value, 'UNKNOWN');
  } finally { await f.close(); }
});
