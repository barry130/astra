const assert = require('node:assert/strict');
const { test } = require('node:test');
const { createSourceLoader } = require('./helpers/load-typescript.cjs');
const { JSDOM } = require(process.env.FRONT_TEST_JSDOM_PATH || 'jsdom');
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
const reply = (config, data) => ({
  config,
  status: 200,
  statusText: 'OK',
  headers: {},
  data: { code: 200, data, msg: 'OK', timestamp: 1 },
});
const flush = () => new Promise((resolve) => setImmediate(resolve));

function assertFixedPagination(container, content) {
  const footer = container.querySelector('[data-slot="table-pagination"]');
  assert.ok(footer.classList.contains('shrink-0'));
  assert.ok(footer.parentElement.classList.contains('flex-col'));
  assert.ok(!footer.closest('.overflow-auto, .overflow-y-auto'));
  const scroller = content.closest('.overflow-auto, .overflow-y-auto');
  assert.ok(scroller && scroller.classList.contains('flex-1'));
  assert.ok(!scroller.contains(footer));
}

test('recommendation API whitelists rules and preview parameters and preserves opaque user IDs', async () => {
  const load = createSourceLoader();
  const api = load('api/qt-recommendation.ts').recommendationAdminApi;
  const client = load('api/client.ts');
  client.setCsrfToken('fixture');
  const seen = [];
  client.default.defaults.adapter = async (config) => {
    seen.push(config);
    return reply(config, {});
  };
  const rules = {
    calmMax: 0.35,
    energeticMin: 0.65,
    bpmConfidence: 0.3,
    centroidFloor: 0,
    centroidSpan: 2700,
    onsetScale: 6,
    halfLifeDays: 45,
  };
  await api.saveRules({
    version: 7,
    rules: { ...rules, modelUrl: 'must-not-send' },
    uid: 'untrusted',
  });
  assert.deepEqual(JSON.parse(seen[0].data), { version: 7, rules });
  await api.preview('9007199254740997', ['qq']);
  assert.equal(seen[1].url, '/api/v1/admin/qt/recommend/users/9007199254740997/preview');
  assert.deepEqual(JSON.parse(seen[1].data), {
    platforms: ['qq'],
    taste: 'heart',
    limit: 20,
    excludeSongIds: [],
  });
  await api.preview('1', ['bd'], 'explore');
  assert.equal(JSON.parse(seen[2].data).taste, 'explore');
  assert.deepEqual(seen[2].params, {});
  await api.preview('1', ['bd'], 'explore', 'nonce-1');
  assert.deepEqual(seen[3].params, { nonce: 'nonce-1' });
  assert.equal(JSON.parse(seen[3].data).taste, 'explore');
  await api.catalog('', '', 3, 25);
  assert.deepEqual(seen[4].params, { pageNum: 3, pageSize: 25 });
});

test('switching users discards pending old analysis; preview only requests after a click', async () => {
  const load = createSourceLoader();
  const client = load('api/client.ts');
  client.setCsrfToken('fixture');
  const pending = [];
  client.default.defaults.adapter = (config) =>
    new Promise((resolve) => pending.push({ config, resolve }));
  const Panel = load('components/qt-recommendation/user-analysis.tsx').UserMusicPanel;
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  const render = (uid) =>
    React.createElement(Panel, { uid, platform: '', dictionaries: {}, revision: 0 });
  const button = (label) =>
    [...container.querySelectorAll('button')].find((b) => b.textContent === label);
  try {
    await act(async () => {
      root.render(render('1'));
      await flush();
    });
    await act(async () => {
      root.render(render('2'));
      await flush();
    });
    assert.equal(pending.length, 2, 'switching users only refetches analysis');
    assert.equal(pending[0].config.signal.aborted, true);
    assert.match(container.textContent, /点击「生成推荐」后才会请求候选/);
    await act(async () => {
      pending[1].resolve(
        reply(pending[1].config, {
          uid: '2',
          sampledSongs: 2,
          interests: { jazz: 1 },
          history: [],
          historyPageNum: 1,
          historyPageSize: 20,
          historyTotal: 0,
        }),
      );
      await flush();
    });
    assert.match(container.textContent, /jazz/);
    await act(async () => {
      button('生成推荐').click();
      await flush();
    });
    assert.equal(pending.length, 3);
    const preview = pending[2];
    assert.ok(preview.config.params.nonce, 'preview carries a nonce seed');
    assert.equal(JSON.parse(preview.config.data).taste, 'heart');
    await act(async () => {
      preview.resolve(reply(preview.config, { taste: 'heart', coldStart: false, items: [] }));
      await flush();
    });
    assert.match(container.textContent, /候选不足/);
    await act(async () => {
      button('换一批').click();
      await flush();
    });
    assert.equal(pending.length, 4);
    const regenerated = pending[3];
    assert.notEqual(regenerated.config.params.nonce, preview.config.params.nonce);
    await act(async () => {
      root.render(render('3'));
      await flush();
    });
    assert.equal(
      regenerated.config.signal.aborted,
      true,
      'switching users aborts the in-flight preview',
    );
    assert.equal(pending.length, 5);
    await act(async () => root.unmount());
    assert.equal(pending[4].config.signal.aborted, true);
    await act(async () => {
      pending[4].resolve(reply(pending[4].config, {}));
      await flush();
    });
  } finally {
    container.remove();
  }
});

test('analysis request failures render an error instead of an empty recommendation', async () => {
  const load = createSourceLoader();
  const client = load('api/client.ts');
  client.setCsrfToken('fixture');
  client.default.defaults.adapter = async () => {
    throw new Error('fixture unavailable');
  };
  const Panel = load('components/qt-recommendation/user-analysis.tsx').UserMusicPanel;
  const container = document.createElement('div');
  const root = createRoot(container);
  try {
    await act(async () => {
      root.render(
        React.createElement(Panel, { uid: '1', platform: '', dictionaries: {}, revision: 0 }),
      );
      await flush();
    });
    assert.match(container.querySelector('[role="alert"]').textContent, /fixture unavailable/);
    assert.doesNotMatch(container.textContent, /候选不足/);
  } finally {
    await act(async () => root.unmount());
  }
});

test('history evidence uses shared server pagination and keeps its own page state', async () => {
  const load = createSourceLoader();
  const client = load('api/client.ts');
  client.setCsrfToken('fixture');
  const requests = [];
  const history = (songId, title) => ({
    song: {
      songId,
      platform: 'qq',
      trackId: `t-${songId}`,
      title,
      artists: ['Artist'],
      album: null,
      picUrl: null,
      durationMs: 180000,
      recordingVersion: null,
      isrc: null,
      analysis: {
        labels: { pop: 1 },
        energy: 'mid',
        tempoBand: 'mid',
        evidenceCount: 1,
        ruleVersion: 1,
        evidenceFamilies: ['tag'],
      },
    },
    plays: 3,
    listenedMs: 120000,
    completedCount: 1,
    lastPlayedAt: 1,
  });
  client.default.defaults.adapter = async (config) => {
    if (config.url.endsWith('/analysis')) {
      requests.push(config.params);
      return reply(config, {
        uid: '1',
        sampledSongs: 1,
        interests: { pop: 1 },
        history: [
          history(
            config.params.pageNum === 1 ? '101' : '201',
            config.params.pageNum === 1 ? '第一页证据' : '第二页证据',
          ),
        ],
        historyPageNum: config.params.pageNum,
        historyPageSize: config.params.pageSize,
        historyTotal: 40,
      });
    }
    return reply(config, {});
  };
  const Panel = load('components/qt-recommendation/user-analysis.tsx').UserMusicPanel;
  const container = document.createElement('div');
  const root = createRoot(container);
  try {
    await act(async () => {
      root.render(
        React.createElement(Panel, {
          uid: '1',
          platform: '',
          dictionaries: {},
          revision: 0,
          editable: true,
        }),
      );
      await flush();
    });
    await act(async () => {
      const details = container.querySelector('[aria-label="用户详情"]');
      [...details.querySelectorAll('button')]
        .find((button) => button.textContent.startsWith('收听记录'))
        .click();
      await flush();
    });
    assert.match(container.textContent, /第一页证据/);
    assertFixedPagination(container, container.querySelector('table'));
    assert.ok(container.querySelector('[aria-label="每页条数"]'));
    assert.ok(container.querySelector('[aria-label="跳至页码"]'));
    await act(async () => {
      container.querySelector('button[aria-label="下一页"]').click();
      await flush();
    });
    assert.deepEqual(
      requests.map((p) => ({ pageNum: p.pageNum, pageSize: p.pageSize })),
      [
        { pageNum: 1, pageSize: 20 },
        { pageNum: 2, pageSize: 20 },
      ],
    );
    assert.match(container.textContent, /第二页证据/);
    assert.ok(container.querySelector('button[aria-label="编辑收听记录"]'));
    assert.ok(container.querySelector('button[aria-label="删除收听记录"]'));
  } finally {
    await act(async () => root.unmount());
    container.remove();
  }
});

test('preview requests only on demand, switches cancel stale previews, and nonces stay fresh after errors', async () => {
  const load = createSourceLoader();
  const client = load('api/client.ts');
  client.setCsrfToken('fixture');
  const pending = [];
  let analyses = 0;
  client.default.defaults.adapter = (config) => {
    if (config.url.endsWith('/analysis')) {
      analyses++;
      return Promise.resolve(
        reply(config, {
          uid: '1',
          sampledSongs: 1,
          interests: { rock: 1 },
          history: [],
          historyPageNum: 1,
          historyPageSize: 20,
          historyTotal: 0,
        }),
      );
    }
    return new Promise((resolve, reject) => pending.push({ config, resolve, reject }));
  };
  const Panel = load('components/qt-recommendation/user-analysis.tsx').UserMusicPanel;
  const container = document.createElement('div');
  const root = createRoot(container);
  const button = (label) =>
    [...container.querySelectorAll('button')].find((b) => b.textContent === label);
  try {
    await act(async () => {
      root.render(
        React.createElement(Panel, { uid: '1', platform: 'bd', dictionaries: {}, revision: 0 }),
      );
      await flush();
    });
    assert.equal(pending.length, 0, 'analysis alone must not request a preview');
    assert.equal(analyses, 1);
    assert.equal(button('生成推荐').getAttribute('aria-pressed'), null);
    await act(async () => {
      button('生成推荐').click();
      await flush();
    });
    assert.equal(JSON.parse(pending[0].config.data).taste, 'heart');
    assert.deepEqual(JSON.parse(pending[0].config.data).platforms, ['bd']);
    assert.ok(pending[0].config.params.nonce);
    assert.equal(button('生成推荐').disabled, true);
    await act(async () => {
      button('探索模式').click();
      await flush();
    });
    assert.equal(pending[0].config.signal.aborted, true);
    assert.equal(button('探索模式').getAttribute('aria-pressed'), 'true');
    assert.equal(
      pending.length,
      1,
      'switching taste clears the preview but does not request a new one',
    );
    assert.match(container.textContent, /点击「生成推荐」后才会请求候选/);
    await act(async () => {
      button('生成推荐').click();
      await flush();
    });
    assert.equal(JSON.parse(pending[1].config.data).taste, 'explore');
    assert.deepEqual(JSON.parse(pending[1].config.data).platforms, ['bd']);
    assert.notEqual(pending[1].config.params.nonce, pending[0].config.params.nonce);
    assert.equal(analyses, 1);
    await act(async () => {
      pending[1].resolve(
        reply(pending[1].config, { taste: 'explore', items: [], coldStart: false }),
      );
      await flush();
    });
    await act(async () => {
      pending[0].resolve(
        reply(pending[0].config, {
          taste: 'heart',
          items: [
            {
              songId: 'old',
              trackId: 'old',
              title: 'STALE',
              platform: 'bd',
              artists: [],
              reason: 'taste',
            },
          ],
        }),
      );
      await flush();
    });
    assert.doesNotMatch(container.textContent, /STALE/);
    await act(async () => {
      button('常听模式').click();
      await flush();
    });
    assert.equal(pending.length, 2);
    await act(async () => {
      button('生成推荐').click();
      await flush();
    });
    assert.equal(JSON.parse(pending[2].config.data).taste, 'familiar');
    await act(async () => {
      pending[2].reject(new Error('preview failed'));
      await flush();
    });
    assert.match(container.querySelector('[role="alert"]').textContent, /preview failed/);
    assert.match(container.textContent, /rock/);
    await act(async () => {
      button('心动模式').click();
      await flush();
    });
    await act(async () => {
      button('生成推荐').click();
      await flush();
    });
    assert.equal(JSON.parse(pending[3].config.data).taste, 'heart');
    assert.notEqual(pending[3].config.params.nonce, pending[2].config.params.nonce);
    assert.equal(analyses, 1);
    await act(async () => root.unmount());
    assert.equal(pending[3].config.signal.aborted, true);
    await act(async () => {
      pending[3].resolve(reply(pending[3].config, {}));
      await flush();
    });
  } finally {
    container.remove();
  }
});

test('catalog renders cover image with no-referrer/lazy, retains rows during reload, and clamps empty out-of-range page', async () => {
  const load = createSourceLoader({
    '@/context/AuthContext': { useAuth: () => ({ user: { permissions: ['*:*:*'] } }) },
    '@/components/ui/avatar': {
      Avatar: ({ children, ...props }) =>
        React.createElement('span', { 'data-slot': 'avatar', ...props }, children),
      AvatarImage: (props) => React.createElement('img', { 'data-slot': 'avatar-image', ...props }),
      AvatarFallback: ({ children, ...props }) =>
        React.createElement('span', { 'data-slot': 'avatar-fallback', ...props }, children),
    },
  });
  const client = load('api/client.ts');
  client.setCsrfToken('fixture');
  const catalogRequests = [];
  let pendingPage2 = null;
  client.default.defaults.adapter = async (config) => {
    if (config.url.endsWith('/catalog')) {
      catalogRequests.push(config.params);
      if (catalogRequests.length === 1) {
        return reply(config, {
          items: [
            {
              songId: '101',
              platform: 'qq',
              trackId: 't-101',
              title: 'First Page Song',
              artists: ['Artist A'],
              picUrl: 'https://cdn.example.com/cover.jpg',
              analysis: {
                labels: { pop: 0.9 },
                energy: 'unknown',
                tempoBand: 'unknown',
                evidenceCount: 1,
                ruleVersion: 1,
                evidenceFamilies: ['model:discogs-effnet'],
              },
            },
          ],
          pageNum: 1,
          pageSize: 20,
          total: 40,
        });
      }
      if (catalogRequests.length === 2) {
        return new Promise((resolve) => {
          pendingPage2 = { config, resolve };
        });
      }
      return reply(config, {
        items: [
          {
            songId: '101',
            platform: 'qq',
            trackId: 't-101',
            title: 'Clamped First Page Song',
            artists: ['Artist A'],
            picUrl: null,
            analysis: null,
          },
        ],
        pageNum: 1,
        pageSize: 20,
        total: 15,
      });
    }
    if (config.url.endsWith('/byCode')) return reply(config, []);
    if (config.url.endsWith('/overview'))
      return reply(config, {
        listeners: 1,
        songs: 15,
        analyzedSongs: 15,
        pendingAnalysis: 0,
        qualifiedPlays: 20,
      });
    return reply(config, { items: [], pageNum: 1, pageSize: 20, total: 0 });
  };
  const Panel = load('components/qt-recommendation/recommendation-panel.tsx').default;
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  try {
    await act(async () => {
      root.render(React.createElement(Panel));
      await flush();
    });
    await act(async () => {
      const tab = [...container.querySelectorAll('[role="tab"]')].find(
        (el) => el.textContent === '共享曲库',
      );
      tab.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, button: 0 }));
      await flush();
    });
    const img = container.querySelector('img[data-slot="avatar-image"]');
    assert.ok(img, 'expected cover image to render');
    assertFixedPagination(container, img);
    const row = img.closest('tr');
    assert.match(row.textContent, /pop/);
    assert.doesNotMatch(row.textContent, /unknown|未知/);
    assert.equal(row.querySelector('[title="暂无能量或速度数据"]').textContent, '—');
    assert.equal(img.getAttribute('src'), 'https://cdn.example.com/cover.jpg');
    assert.equal(img.getAttribute('referrerpolicy'), 'no-referrer');
    assert.equal(img.getAttribute('loading'), 'lazy');
    await act(async () => {
      container.querySelector('button[aria-label="下一页"]').click();
      await flush();
    });
    assert.ok(pendingPage2, 'expected page 2 request to be in flight');
    assert.match(
      container.textContent,
      /First Page Song/,
      'previous page rows should stay visible while loading next page',
    );
    await act(async () => {
      pendingPage2.resolve(
        reply(pendingPage2.config, { items: [], pageNum: 2, pageSize: 20, total: 15 }),
      );
      await flush();
    });
    assert.deepEqual(
      catalogRequests.map((p) => p.pageNum),
      [1, 2, 1],
    );
    assert.match(container.textContent, /Clamped First Page Song/);
  } finally {
    await act(async () => root.unmount());
    container.remove();
  }
});

test('users sidebar pagination uses the shared size changer and quick jumper and clamps out-of-range page', async () => {
  const load = createSourceLoader({
    '@/context/AuthContext': { useAuth: () => ({ user: { permissions: ['*:*:*'] } }) },
  });
  const client = load('api/client.ts');
  client.setCsrfToken('fixture');
  const userRequests = [];
  client.default.defaults.adapter = async (config) => {
    if (config.url.endsWith('/users')) {
      userRequests.push(config.params);
      if (userRequests.length === 1) {
        return reply(config, {
          items: [{ uid: '1', username: 'alice', songs: 3, plays: 9 }],
          pageNum: 1,
          pageSize: 20,
          total: 40,
        });
      }
      if (userRequests.length === 2) {
        return reply(config, { items: [], pageNum: 2, pageSize: 20, total: 10 });
      }
      return reply(config, {
        items: [{ uid: '1', username: 'alice', songs: 3, plays: 9 }],
        pageNum: 1,
        pageSize: 20,
        total: 10,
      });
    }
    if (config.url.endsWith('/byCode')) return reply(config, []);
    if (config.url.endsWith('/overview'))
      return reply(config, {
        listeners: 10,
        songs: 1,
        analyzedSongs: 1,
        pendingAnalysis: 0,
        qualifiedPlays: 9,
      });
    return reply(config, { items: [], pageNum: 1, pageSize: 20, total: 0 });
  };
  const Panel = load('components/qt-recommendation/recommendation-panel.tsx').default;
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  try {
    await act(async () => {
      root.render(React.createElement(Panel));
      await flush();
    });
    await act(async () => {
      const tab = [...container.querySelectorAll('[role="tab"]')].find(
        (el) => el.textContent === '用户兴趣',
      );
      tab.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, button: 0 }));
      await flush();
    });
    assert.ok(container.querySelector('[aria-label="每页条数"]'), 'expected shared size changer');
    assertFixedPagination(container, container.querySelector('button[aria-pressed]'));
    assert.ok(container.querySelector('[aria-label="跳至页码"]'), 'expected shared quick jumper');
    await act(async () => {
      container.querySelector('button[aria-label="下一页"]').click();
      await flush();
    });
    assert.deepEqual(
      userRequests.map((p) => ({ pageNum: p.pageNum, pageSize: p.pageSize })),
      [
        { pageNum: 1, pageSize: 20 },
        { pageNum: 2, pageSize: 20 },
        { pageNum: 1, pageSize: 20 },
      ],
    );
    assert.match(container.textContent, /alice/);
  } finally {
    await act(async () => root.unmount());
    container.remove();
  }
});
