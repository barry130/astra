const assert = require('node:assert/strict');
const { test } = require('node:test');
const { createSourceLoader } = require('./helpers/load-typescript.cjs');
const { JSDOM } = require(process.env.FRONT_TEST_JSDOM_PATH || 'jsdom');
const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'https://fixture.example' });
for (const key of ['window', 'document', 'HTMLElement', 'Element', 'Node', 'Event']) global[key] = dom.window[key];
Object.defineProperty(global, 'navigator', { configurable: true, value: dom.window.navigator });
global.IS_REACT_ACT_ENVIRONMENT = true;
const React = require('react');
const { createRoot } = require('react-dom/client');
const { act } = React;
const reply = (config, data) => ({ config, status: 200, statusText: 'OK', headers: {}, data: { code: 200, data, msg: 'OK', timestamp: 1 } });
const flush = () => new Promise(resolve => setImmediate(resolve));

test('recommendation API whitelists rules and preview parameters and preserves opaque user IDs', async () => {
  const load = createSourceLoader();
  const api = load('api/qt-recommendation.ts').recommendationAdminApi;
  const client = load('api/client.ts'); client.setCsrfToken('fixture');
  const seen = []; client.default.defaults.adapter = async config => {
    seen.push(config); return reply(config, {});
  };
  const rules = { calmMax: .35, energeticMin: .65, bpmConfidence: .3, centroidFloor: 0, centroidSpan: 2700, onsetScale: 6, halfLifeDays: 45 };
  await api.saveRules({ version: 7, rules: { ...rules, modelUrl: 'must-not-send' }, uid: 'untrusted' });
  assert.deepEqual(JSON.parse(seen[0].data), { version: 7, rules });
  await api.preview('9007199254740997', ['qq']);
  assert.equal(seen[1].url, '/api/v1/admin/qt/recommend/users/9007199254740997/preview');
  assert.deepEqual(JSON.parse(seen[1].data), { platforms: ['qq'], taste: 'heart', limit: 20, excludeSongIds: [] });
  await api.preview('1', ['bd'], 'explore');
  assert.equal(JSON.parse(seen[2].data).taste, 'explore');
  await api.catalog('', '', '42');
  assert.deepEqual(seen[3].params, { after: '42' });
});

test('switching users discards pending old analysis and preview, including after unmount', async () => {
  const load = createSourceLoader(); const client = load('api/client.ts'); client.setCsrfToken('fixture');
  const pending = [];
  client.default.defaults.adapter = config => new Promise(resolve => pending.push({ config, resolve }));
  const Panel = load('components/qt-recommendation/user-analysis.tsx').UserMusicPanel;
  const container = document.createElement('div'); document.body.append(container); const root = createRoot(container);
  const render = uid => React.createElement(Panel, { uid, platform: '', dictionaries: {}, revision: 0 });
  try {
    await act(async () => { root.render(render('1')); await flush(); });
    await act(async () => { root.render(render('2')); await flush(); });
    assert.equal(pending.length, 4);
    assert.equal(pending[0].config.signal.aborted, true);
    await act(async () => {
      for (const p of pending.slice(2)) p.resolve(reply(p.config, p.config.url.endsWith('/analysis')
        ? { uid: '2', sampledSongs: 2, interests: { jazz: 1 }, history: [] } : { items: [], status: 'insufficient_candidates' }));
      await flush();
    });
    assert.match(container.textContent, /jazz/); assert.match(container.textContent, /候选不足/);
    await act(async () => {
      for (const p of pending.slice(0,2)) p.resolve(reply(p.config, p.config.url.endsWith('/analysis')
        ? { uid: '1', sampledSongs: 1, interests: { rock: 1 }, history: [] } : { items: [] })); await flush();
    });
    assert.match(container.textContent, /jazz/); assert.doesNotMatch(container.textContent, /rock/);
    await act(async () => { root.render(render('3')); await flush(); });
    await act(async () => root.unmount());
    assert.equal(pending[4].config.signal.aborted, true);
    await act(async () => { for (const p of pending.slice(4)) p.resolve(reply(p.config, {})); await flush(); });
  } finally { container.remove(); }
});

test('analysis request failures render an error instead of an empty recommendation', async () => {
  const load = createSourceLoader(); const client = load('api/client.ts'); client.setCsrfToken('fixture');
  client.default.defaults.adapter = async () => { throw new Error('fixture unavailable'); };
  const Panel = load('components/qt-recommendation/user-analysis.tsx').UserMusicPanel;
  const container = document.createElement('div'); const root = createRoot(container);
  try {
    await act(async () => { root.render(React.createElement(Panel, { uid: '1', platform: '', dictionaries: {}, revision: 0 })); await flush(); });
    assert.match(container.querySelector('[role="alert"]').textContent, /fixture unavailable/);
    assert.doesNotMatch(container.textContent, /候选不足/);
  } finally { await act(async () => root.unmount()); }
});


test('taste switches cancel stale previews without refetching the user profile and remain usable after errors', async () => {
  const load = createSourceLoader(); const client = load('api/client.ts'); client.setCsrfToken('fixture');
  const pending = []; let analyses = 0;
  client.default.defaults.adapter = config => {
    if (config.url.endsWith('/analysis')) {
      analyses++;
      return Promise.resolve(reply(config, { uid:'1', sampledSongs:1, interests:{rock:1}, history:[] }));
    }
    return new Promise((resolve,reject) => pending.push({config,resolve,reject}));
  };
  const Panel = load('components/qt-recommendation/user-analysis.tsx').UserMusicPanel;
  const container=document.createElement('div'); const root=createRoot(container);
  const button = label => [...container.querySelectorAll('button')].find(b => b.textContent===label);
  try {
    await act(async () => { root.render(React.createElement(Panel, {uid:'1',platform:'bd',dictionaries:{},revision:0})); await flush(); });
    assert.equal(JSON.parse(pending[0].config.data).taste, 'heart');
    await act(async () => { button('探索模式').click(); await flush(); });
    assert.equal(pending[0].config.signal.aborted,true);
    assert.equal(JSON.parse(pending[1].config.data).taste,'explore');
    assert.deepEqual(JSON.parse(pending[1].config.data).platforms,['bd']);
    assert.equal(analyses,1);
    assert.equal(button('探索模式').getAttribute('aria-pressed'),'true');
    await act(async () => { pending[1].resolve(reply(pending[1].config,{taste:'explore',items:[],coldStart:false})); await flush(); });
    await act(async () => { pending[0].resolve(reply(pending[0].config,{taste:'heart',items:[{songId:'old',trackId:'old',title:'STALE',platform:'bd',artists:[],reason:'taste'}]})); await flush(); });
    assert.doesNotMatch(container.textContent,/STALE/);
    await act(async () => { button('常听模式').click(); await flush(); });
    assert.equal(JSON.parse(pending[2].config.data).taste,'familiar');
    await act(async () => { pending[2].reject(new Error('preview failed')); await flush(); });
    assert.match(container.querySelector('[role="alert"]').textContent,/preview failed/);
    assert.match(container.textContent,/rock/);
    await act(async () => { button('心动模式').click(); await flush(); });
    assert.equal(JSON.parse(pending[3].config.data).taste,'heart');
    assert.equal(analyses,1);
    await act(async () => root.unmount());
    assert.equal(pending[3].config.signal.aborted,true);
    await act(async () => { pending[3].resolve(reply(pending[3].config,{})); await flush(); });
  } finally { container.remove(); }
});
