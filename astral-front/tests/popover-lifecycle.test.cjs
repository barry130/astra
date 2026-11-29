const assert = require('node:assert/strict');
const { test, before } = require('node:test');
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
before(context => {
  const nativeMatches = dom.window.Element.prototype.matches;
  context.mock.method(dom.window.Element.prototype, 'matches', function (selector) {
    if (selector === ':modal' || selector === ':fullscreen' || selector === ':popover-open') return false;
    return nativeMatches.call(this, selector);
  });
});
const { createRoot } = require('react-dom/client');
const load = createSourceLoader();
const { Modal, Drawer } = load('components/antd-compat/Overlay.tsx');
const { Popconfirm } = load('components/antd-compat/Feedback.tsx');
const { Select, AutoComplete } = load('components/antd-compat/Inputs.tsx');
const { MoreActions } = load('components/more-actions.tsx');
const { Dialog, DialogContent, DialogTitle } = load('components/ui/dialog.tsx');
const element = React.createElement;
const button = (text, scope = document) => [...scope.querySelectorAll('button')].find(item => item.textContent.trim() === text);

async function click(target) {
  assert.ok(target, 'action must exist');
  await React.act(async () => target.dispatchEvent(new dom.window.MouseEvent('click', { bubbles: true })));
}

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

function backgroundAction(Action, props = {}) {
  return element(React.Fragment, null,
    element(Modal, { title: '新建记录', open: props.editorOpen }),
    props.created && element(Action),
  );
}

test('new row confirmation remains reachable after the editor closes without a page reload', async () => {
  let confirmed = 0;
  function Action() {
    return element(Popconfirm, { title: '确认发布新记录', onConfirm: async () => { confirmed++; } }, element('button', null, '发布'));
  }
  await mount(backgroundAction(Action, { editorOpen: true }), async (container, render) => {
    await render(backgroundAction(Action, { editorOpen: true, created: true }));
    await render(backgroundAction(Action, { editorOpen: false, created: true }));
    for (let attempt = 0; attempt < 2; attempt++) {
      await click(button('发布'));
      const popup = document.querySelector('[data-slot="popover-content"]');
      assert.ok(popup, 'confirmation must be attached to the live document');
      assert.match(popup.textContent, /确认发布新记录/);
      assert.equal(popup.closest('[data-slot="dialog-content"]'), null);
      await click(button('确定', popup));
      assert.equal(confirmed, attempt + 1);
    }
  });
});

test('new row more-actions menu remains usable after an unrelated editor closes', async () => {
  let selected = 0;
  function Action() {
    return element(MoreActions, { label: '新记录' }, element('button', { onClick: () => { selected++; } }, '查看记录'));
  }
  await mount(backgroundAction(Action, { editorOpen: true }), async (container, render) => {
    await render(backgroundAction(Action, { editorOpen: true, created: true }));
    await render(backgroundAction(Action, { editorOpen: false, created: true }));
    await click(document.querySelector('[aria-label="新记录的更多操作"]'));
    const popup = document.querySelector('[data-slot="popover-content"]');
    assert.ok(popup, 'more-actions must not target the removed editor');
    await click(button('查看记录', popup));
    assert.equal(selected, 1);
  });
});

test('a select outside a closing editor keeps its options selectable', async () => {
  const selected = [];
  function Action() {
    return element(Select, { options: [{ value: 'enabled', label: '启用' }], onChange: value => selected.push(value) });
  }
  await mount(backgroundAction(Action, { editorOpen: true }), async (container, render) => {
    await render(backgroundAction(Action, { editorOpen: true, created: true }));
    await render(backgroundAction(Action, { editorOpen: false, created: true }));
    await click(document.querySelector('[role="combobox"]'));
    const option = button('启用', document.querySelector('[data-slot="popover-content"]') ?? document);
    assert.ok(option, 'options must stay in the live document');
    await click(option);
    assert.deepEqual(selected, ['enabled']);
  });
});

test('an input-anchored autocomplete outside an editor remains connected after closing it', async () => {
  function Action() {
    return element(AutoComplete, { options: [{ value: 'fixture', label: '候选值' }] });
  }
  await mount(backgroundAction(Action, { editorOpen: true }), async (container, render) => {
    await render(backgroundAction(Action, { editorOpen: true, created: true }));
    await render(backgroundAction(Action, { editorOpen: false, created: true }));
    await React.act(async () => container.querySelector('input').focus());
    const popup = document.querySelector('[data-slot="popover-content"]');
    assert.ok(popup, 'input-anchored popover must stay connected');
    assert.match(popup.textContent, /候选值/);
  });
});

test('nested dialog confirmation portals into its own dialog and works after reopening', async () => {
  let confirmed = 0;
  function Fixture({ innerOpen }) {
    return element(Modal, { title: '外层', open: true },
      element(Modal, { title: '内层', open: innerOpen },
        element(Popconfirm, { title: '内层确认', onConfirm: () => { confirmed++; } }, element('button', null, '内层操作')),
      ),
    );
  }
  await mount(element(Fixture, { innerOpen: true }), async (container, render) => {
    for (let attempt = 0; attempt < 2; attempt++) {
      await click(button('内层操作'));
      const popup = document.querySelector('[data-slot="popover-content"]');
      assert.ok(popup);
      const owner = popup.closest('[data-slot="dialog-content"]');
      assert.equal(owner?.querySelector('h2')?.textContent, '内层', 'use the nearest dialog rather than the first global dialog');
      await click(button('确定', popup));
      assert.equal(confirmed, attempt + 1);
      await render(element(Fixture, { innerOpen: false }));
      await render(element(Fixture, { innerOpen: true }));
    }
  });
});

test('drawer selection stays inside the scroll-lock subtree on every open', async () => {
  const selected = [];
  function Fixture({ open }) {
    return element(Drawer, { title: '抽屉', open },
      element(Select, { options: [{ value: 'fixture', label: '抽屉选项' }], onChange: value => selected.push(value) }),
    );
  }
  await mount(element(Fixture, { open: true }), async (container, render) => {
    for (let attempt = 0; attempt < 2; attempt++) {
      await click(document.querySelector('[role="combobox"]'));
      const popup = document.querySelector('[data-slot="popover-content"]');
      assert.ok(popup);
      assert.equal(popup.closest('[data-slot="dialog-content"]')?.querySelector('h2')?.textContent, '抽屉');
      await click(button('抽屉选项', popup));
      assert.equal(selected.length, attempt + 1);
      await render(element(Fixture, { open: false }));
      await render(element(Fixture, { open: true }));
    }
  });
});

test('dialog content continues forwarding object refs and callback-ref cleanup', async () => {
  const objectRef = React.createRef();
  let callbackNode;
  let cleanups = 0;
  const callbackRef = node => {
    callbackNode = node;
    return () => { callbackNode = null; cleanups++; };
  };
  const fixture = (open, ref) => element(Dialog, { open }, element(DialogContent, { ref }, element(DialogTitle, null, '引用测试')));
  await mount(fixture(true, objectRef), async (container, render) => {
    assert.equal(objectRef.current, document.querySelector('[data-slot="dialog-content"]'));
    await render(fixture(false, objectRef));
    assert.equal(objectRef.current, null);
    await render(fixture(true, callbackRef));
    assert.equal(callbackNode, document.querySelector('[data-slot="dialog-content"]'));
    await render(fixture(false, callbackRef));
    assert.equal(callbackNode, null);
    assert.equal(cleanups, 1);
  });
});

function fill(target, value) {
  assert.ok(target);
  Object.getOwnPropertyDescriptor(target.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype, 'value').set.call(target, value);
  target.dispatchEvent(new Event('input', { bubbles: true }));
}

function pageLoader() {
  const pageLoad = createSourceLoader({
    '@/context/AuthContext': { useAuth: () => ({ user: { permissions: ['*:*:*'] } }) },
  });
  const client = pageLoad('api/client.ts');
  client.setCsrfToken('fixture-csrf');
  return { pageLoad, client };
}

test('the real source release page creates, publishes, edits and withdraws without reloading', async () => {
  const { pageLoad, client } = pageLoader();
  const Page = pageLoad('app/dashboard/qt/SourceReleasesTab.tsx').default;
  const requests = [];
  let release;
  client.default.defaults.adapter = async config => {
    requests.push([config.method, config.url]);
    let data;
    if (config.url.includes('/dict/')) data = [];
    else if (config.url.endsWith('/updates')) data = { records: [], total: 0 };
    else if (config.url.endsWith('/source-releases') && config.method === 'get') data = { records: release ? [{ ...release }] : [], total: release ? 1 : 0 };
    else if (config.url.endsWith('/source-releases') && config.method === 'post') {
      release = { ...JSON.parse(config.data), id: 71, sourceVersionCode: 2026112901, sourceVersionName: '2026.11.29.1', published: false };
      data = { ...release };
    } else if (config.url.endsWith('/source-releases/71/publish')) {
      release.published = true;
    } else if (config.url.endsWith('/source-releases/71/unpublish')) {
      release.published = false;
    } else if (config.url.endsWith('/source-releases/71') && config.method === 'put') {
      Object.assign(release, JSON.parse(config.data));
    } else throw new Error(`Unexpected source release request ${config.method} ${config.url}`);
    return { config, status: 200, statusText: 'OK', headers: {}, data: { code: 200, data, msg: 'OK' } };
  };
  await mount(element(Page), async container => {
    await click(button('新建 release'));
    await React.act(async () => fill(document.querySelector('textarea'), '本地回归音源'));
    await click(button('确定'));
    assert.match(container.querySelector('tbody').textContent, /本地回归音源/);
    await click(button('发布'));
    let popup = document.querySelector('[data-slot="popover-content"]');
    assert.ok(popup, 'a newly created release must expose its publish confirmation');
    await click(button('取消', popup));
    assert.equal(requests.some(([, url]) => url.endsWith('/publish')), false);
    await click(button('发布'));
    popup = document.querySelector('[data-slot="popover-content"]');
    await click(button('确定', popup));
    assert.equal(requests.filter(([, url]) => url.endsWith('/publish')).length, 1);
    assert.match(container.querySelector('tbody').textContent, /已发布/);
    await click(button('编辑'));
    await React.act(async () => fill(document.querySelector('textarea'), '已编辑的回归音源'));
    await click(button('确定'));
    assert.match(container.querySelector('tbody').textContent, /已编辑的回归音源/);
    await click(button('撤回'));
    popup = document.querySelector('[data-slot="popover-content"]');
    await click(button('确定', popup));
    assert.equal(requests.filter(([, url]) => url.endsWith('/unpublish')).length, 1);
    assert.match(container.querySelector('tbody').textContent, /未发布/);
  });
});

test('the real system configuration page can confirm deletion directly after creation', async () => {
  const { pageLoad, client } = pageLoader();
  const Page = pageLoad('app/dashboard/system/config/page.tsx').default;
  let record;
  let deletions = 0;
  client.default.defaults.adapter = async config => {
    let data;
    if (config.url.includes('/dict/')) data = [];
    else if (config.url.endsWith('/config/page')) data = { records: record ? [{ ...record }] : [], current: 1, size: 10, total: record ? 1 : 0 };
    else if (config.url.endsWith('/config') && config.method === 'post') record = { ...JSON.parse(config.data), id: 81 };
    else if (config.url.endsWith('/config/81') && config.method === 'delete') { record = undefined; deletions++; }
    else throw new Error(`Unexpected config request ${config.method} ${config.url}`);
    return { config, status: 200, statusText: 'OK', headers: {}, data: { code: 200, data, msg: 'OK' } };
  };
  await mount(element(Page), async container => {
    await click(button('新建配置'));
    await React.act(async () => {
      fill(document.querySelector('input[id$="_configName"]'), '交互回归');
      fill(document.querySelector('input[id$="_configKey"]'), 'fixture.popover');
      fill(document.querySelector('textarea[id$="_configValue"]'), 'fixture');
    });
    await click(button('确定'));
    assert.match(container.querySelector('tbody').textContent, /fixture.popover/);
    await click(button('删除'));
    const popup = document.querySelector('[data-slot="popover-content"]');
    assert.ok(popup);
    await click(button('确定', popup));
    assert.equal(deletions, 1);
    assert.equal(container.querySelector('tbody'), null);
  });
});
