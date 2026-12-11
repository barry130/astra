const assert = require('node:assert/strict');
const { test } = require('node:test');
const { JSDOM } = require(process.env.FRONT_TEST_JSDOM_PATH || 'jsdom');
const { createSourceLoader } = require('./helpers/load-typescript.cjs');
const dom = new JSDOM('<!doctype html><html><body></body></html>', {
  url: 'https://fixture.example',
});
for (const key of ['window', 'document', 'HTMLElement', 'Element', 'Node', 'Event'])
  global[key] = dom.window[key];
Object.defineProperty(global, 'navigator', { configurable: true, value: dom.window.navigator });
global.IS_REACT_ACT_ENVIRONMENT = true;
const React = require('react');
const { createRoot } = require('react-dom/client');
const { act } = React;
const flush = () => new Promise((resolve) => setTimeout(resolve, 0));

for (const adapter of ['native', 'compound']) {
  test(`${adapter} searchable select resets its displayed value and submitted value together`, async () => {
    const load = createSourceLoader();
    const { SearchableNativeSelect } = load('components/ui/searchable-native-select.tsx');
    const { Select, SelectTrigger, SelectValue, SelectContent, SelectItem } = load(
      'components/ui/select.tsx',
    );
    const container = document.createElement('div');
    document.body.append(container);
    const root = createRoot(container);
    let changes = 0;
    const options = [
      ['qq', 'QQ音乐'],
      ['qs', '汽水音乐'],
    ];
    const control =
      adapter === 'native'
        ? React.createElement(
            SearchableNativeSelect,
            { name: 'platform', defaultValue: 'qq', onChange: () => changes++ },
            options.map(([value, label]) =>
              React.createElement('option', { key: value, value }, label),
            ),
          )
        : React.createElement(
            Select,
            { name: 'platform', defaultValue: 'qq', onValueChange: () => changes++ },
            React.createElement(SelectTrigger, null, React.createElement(SelectValue)),
            React.createElement(
              SelectContent,
              null,
              options.map(([value, label]) =>
                React.createElement(SelectItem, { key: value, value }, label),
              ),
            ),
          );
    try {
      await act(async () => {
        root.render(React.createElement('form', null, control));
        await flush();
      });
      const form = container.querySelector('form');
      const select = container.querySelector('select');
      await act(async () => {
        select.value = 'qs';
        select.dispatchEvent(new Event('change', { bubbles: true }));
        await flush();
      });
      assert.match(container.querySelector('[role="combobox"]').textContent, /汽水音乐/);
      const cancel = (event) => event.preventDefault();
      form.addEventListener('reset', cancel);
      await act(async () => {
        form.reset();
        await flush();
      });
      assert.match(container.querySelector('[role="combobox"]').textContent, /汽水音乐/);
      form.removeEventListener('reset', cancel);
      await act(async () => {
        form.reset();
        await flush();
      });
      assert.equal(new dom.window.FormData(form).get('platform'), 'qq');
      assert.match(container.querySelector('[role="combobox"]').textContent, /QQ音乐/);
      assert.equal(changes, 1, 'native form reset does not emit a selection change');
    } finally {
      await act(async () => root.unmount());
      container.remove();
    }
  });
}

test('uncontrolled native adapter follows browser selection when asynchronous options arrive or disappear', async () => {
  const load = createSourceLoader();
  const { SearchableNativeSelect } = load('components/ui/searchable-native-select.tsx');
  const container = document.createElement('div');
  const root = createRoot(container);
  const render = (options) =>
    root.render(
      React.createElement(
        SearchableNativeSelect,
        { name: 'platform' },
        options.map(([value, label]) =>
          React.createElement('option', { key: value, value }, label),
        ),
      ),
    );
  try {
    await act(async () => {
      render([]);
      await flush();
    });
    await act(async () => {
      render([
        ['qq', 'QQ音乐'],
        ['qs', '汽水音乐'],
      ]);
      await flush();
    });
    assert.equal(container.querySelector('select').value, 'qq');
    assert.match(container.querySelector('[role="combobox"]').textContent, /QQ音乐/);
    await act(async () => {
      render([['qs', '汽水音乐']]);
      await flush();
    });
    assert.equal(container.querySelector('select').value, 'qs');
    assert.match(container.querySelector('[role="combobox"]').textContent, /汽水音乐/);
  } finally {
    await act(async () => root.unmount());
  }
});

test('select triggers keep single-row flex layout even when callers pass block className', async () => {
  const load = createSourceLoader();
  const { SearchableNativeSelect } = load('components/ui/searchable-native-select.tsx');
  const { Select, SelectTrigger, SelectValue, SelectContent, SelectItem } = load(
    'components/ui/select.tsx',
  );
  const container = document.createElement('div');
  document.body.append(container);
  const root = createRoot(container);
  try {
    await act(async () => {
      root.render(
        React.createElement(
          'div',
          null,
          React.createElement(
            SearchableNativeSelect,
            { className: 'mt-1 block h-9 w-full', defaultValue: 'qq', 'aria-label': '原生平台' },
            React.createElement('option', { value: 'qq' }, 'QQ音乐'),
          ),
          React.createElement(
            Select,
            { defaultValue: 'qq' },
            React.createElement(
              SelectTrigger,
              { className: 'block w-36', 'aria-label': '组合平台' },
              React.createElement(SelectValue),
            ),
            React.createElement(
              SelectContent,
              null,
              React.createElement(SelectItem, { value: 'qq' }, 'QQ音乐'),
            ),
          ),
        ),
      );
      await flush();
    });
    for (const label of ['原生平台', '组合平台']) {
      const classes = container.querySelector(`[aria-label="${label}"]`).className.split(/\s+/);
      assert.ok(classes.includes('flex'), `${label} should keep flex`);
      assert.ok(!classes.includes('block'), `${label} should not fall back to block`);
      assert.ok(classes.includes('items-center'), `${label} should vertically center chevron`);
      assert.ok(classes.includes('justify-between'), `${label} should keep chevron at right edge`);
      assert.ok(classes.includes('whitespace-nowrap'), `${label} should stay single-line`);
    }
  } finally {
    await act(async () => root.unmount());
    container.remove();
  }
});
