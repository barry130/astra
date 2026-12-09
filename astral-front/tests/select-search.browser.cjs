const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const esbuild = require(process.env.FRONT_TEST_ESBUILD_PATH || 'esbuild');
const { chromium } = require(process.env.FRONT_TEST_PLAYWRIGHT_PATH || 'playwright');
const front = path.resolve(__dirname, '..');

(async () => {
  const built = await esbuild.build({
    absWorkingDir: front,
    entryPoints: ['tests/fixtures/select-search.tsx'],
    bundle: true,
    write: false,
    format: 'iife',
    jsx: 'automatic',
    tsconfig: 'tsconfig.json',
    define: {
      'process.env.NODE_ENV': '"development"',
      'process.env.NEXT_PUBLIC_API_URL': '""',
      'process.env': '{}',
    },
    plugins: [
      {
        name: 'auth-boundary',
        setup(build) {
          build.onResolve({ filter: /^@\/context\/AuthContext$/ }, () => ({
            path: 'auth-fixture',
            namespace: 'fixture',
          }));
          build.onLoad({ filter: /.*/, namespace: 'fixture' }, () => ({
            contents: 'export const useAuth = () => ({user:{permissions:["*:*:*"]}});',
            loader: 'js',
          }));
        },
      },
    ],
  });
  const cssRoot = path.join(front, '.next/static');
  const styles = fs
    .readdirSync(cssRoot, { recursive: true })
    .filter((name) => String(name).endsWith('.css'));
  const server = http.createServer((req, res) => {
    if (req.url === '/bundle.js') {
      res.setHeader('Content-Type', 'application/javascript');
      res.end(built.outputFiles[0].contents);
    } else if (req.url.startsWith('/style-')) {
      const index = Number(req.url.slice(7));
      if (!Number.isInteger(index) || !styles[index]) {
        res.writeHead(404);
        return res.end();
      }
      res.setHeader('Content-Type', 'text/css');
      res.end(fs.readFileSync(path.join(cssRoot, styles[index])));
    } else {
      res.setHeader('Content-Type', 'text/html; charset=utf-8');
      res.end(
        `<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">${styles.map((_, i) => `<link rel="stylesheet" href="/style-${i}">`).join('')}</head><body><div id="root"></div><script src="/bundle.js"></script></body></html>`,
      );
    }
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  let browser;
  const checks = [];
  try {
    browser = await chromium.launch({
      headless: true,
      ...(process.env.FRONT_TEST_BROWSER_PATH
        ? { executablePath: process.env.FRONT_TEST_BROWSER_PATH }
        : {}),
    });
    const page = await browser.newPage({ viewport: { width: 1100, height: 900 } });
    page.setDefaultTimeout(8000);
    const errors = [];
    page.on('pageerror', (error) => {
      errors.push(error.message);
      console.error('Browser error:', error.stack);
    });
    const origin = `http://127.0.0.1:${server.address().port}`;
    const input = () => page.getByRole('textbox', { name: '搜索选项' });
    const closePopup = async () => {
      await page.keyboard.press('Escape');
      await input().waitFor({ state: 'hidden' });
    };
    const choose = async (name, query, option) => {
      const trigger = page.getByRole('combobox', { name, exact: true });
      await trigger.click();
      await input().fill(query);
      await page.getByRole('option', { name: option, exact: true }).click();
      if ((await trigger.getAttribute('aria-expanded')) !== 'true')
        await input().waitFor({ state: 'hidden' });
    };
    await page.goto(origin);
    await page.getByRole('combobox', { name: '通用单选', exact: true }).click();
    await input().fill(' Migu ');
    assert.equal(await page.getByRole('option').count(), 1);
    assert.match(await page.getByRole('option').innerText(), /咪咕音乐/);
    await input().fill('完全没有这个选项');
    assert.equal(await page.getByRole('option').count(), 0);
    assert.equal(await page.getByText('无匹配选项', { exact: true }).isVisible(), true);
    assert.equal(await page.locator('#single output').innerText(), '"qq"');
    await input().fill('咪咕');
    await input().press('ArrowDown');
    await page.keyboard.press('Enter');
    assert.equal(await page.locator('#single output').innerText(), '"migu"');
    await page.getByRole('combobox', { name: '通用单选', exact: true }).click();
    assert.equal(await input().inputValue(), '');
    await closePopup();
    await page.locator('#single').getByRole('button', { name: '清空' }).focus();
    await page.keyboard.press('Enter');
    assert.equal(await page.locator('#single output').innerText(), 'null');
    assert.equal(await input().count(), 0);
    checks.push(
      'default label/code/rich-label search; empty results; keyboard selection; reset and clear',
    );
    await choose('多选', 'qs', '汽水音乐');
    assert.equal(await page.locator('#multi output').innerText(), '["qq","qs"]');
    await closePopup();
    await page.getByRole('combobox', { name: '自由标签', exact: true }).click();
    await input().fill('中文标签');
    await input().dispatchEvent('keydown', { key: 'Enter', code: 'Enter', isComposing: true });
    assert.equal(await page.locator('#tags output').innerText(), '["first"]');
    await input().press('Enter');
    assert.equal(await page.locator('#tags output').innerText(), '["first","中文标签"]');
    await closePopup();
    checks.push('multi-select preserves prior selection; IME confirmation never creates a tag');
    await page.getByRole('combobox', { name: '远程搜索', exact: true }).click();
    await input().fill('server-only-query');
    assert.equal(await page.locator('#remote output').innerText(), 'server-only-query');
    assert.equal(await page.getByRole('option').count(), 4);
    assert.equal(await page.getByRole('option', { name: '停用平台' }).isDisabled(), true);
    await closePopup();
    checks.push('remote callback and filterOption=false; disabled options');
    await page.getByRole('combobox', { name: '选择树形平台', exact: true }).click();
    await input().fill('qs');
    assert.equal(await page.getByRole('checkbox').count(), 2);
    assert.equal(
      await page
        .locator('[data-slot="popover-content"]')
        .getByText('QQ音乐', { exact: true })
        .count(),
      0,
    );
    await page.getByRole('checkbox').first().click();
    assert.equal(await page.locator('#tree output').innerText(), '["root","qq","qs"]');
    await closePopup();
    checks.push('tree search retains ancestors and original parent selection semantics');
    await choose('组合选择框', '汽水', '汽水音乐');
    assert.equal(await page.locator('#compound output').innerText(), 'qs');
    await page.getByRole('button', { name: '更新标签', exact: true }).click();
    assert.match(
      await page.getByRole('combobox', { name: '组合选择框' }).innerText(),
      /汽水音乐（更新）/,
    );
    await choose('表单平台', '0', '零值');
    await page.getByRole('button', { name: '读取表单', exact: true }).click();
    assert.deepEqual(JSON.parse(await page.locator('#native output').innerText()), {
      nativeValue: '0',
      formValue: '0',
    });
    await choose('表单平台', '全部', '全部平台');
    assert.equal(JSON.parse(await page.locator('#native output').innerText()).nativeValue, '');
    checks.push(
      'compound selected labels update; native change events/form values preserve zero and empty strings',
    );
    await choose('嵌套标签音源', 'qs', '汽水音乐');
    assert.match(
      await page.getByRole('combobox', { name: '嵌套标签音源' }).innerText(),
      /汽水音乐/,
    );
    assert.equal(await page.getByRole('combobox', { name: '禁用选择' }).isDisabled(), true);
    checks.push('implicit native labels and disabled triggers retain their behavior');
    await choose('原生重置音源', '汽水', '汽水音乐');
    await choose('组合重置音源', '汽水', '汽水音乐');
    assert.deepEqual(
      await page.locator('#resets form').evaluate((form) => Object.fromEntries(new FormData(form))),
      { native: 'qs', compound: 'qs' },
    );
    await page.getByRole('button', { name: '重置表单音源', exact: true }).click();
    await page
      .waitForFunction(() =>
        [...document.querySelectorAll('#resets [role="combobox"]')].every((el) =>
          el.textContent.includes('QQ音乐'),
        ),
      )
      .catch(async (error) => {
        console.error(
          'Reset state:',
          await page.locator('#resets').evaluate((section) => ({
            labels: [...section.querySelectorAll('[role="combobox"]')].map((el) => el.textContent),
            values: [...section.querySelectorAll('select')].map((el) => ({
              name: el.name,
              value: el.value,
            })),
          })),
        );
        throw error;
      });
    assert.deepEqual(
      await page.locator('#resets form').evaluate((form) => Object.fromEntries(new FormData(form))),
      { native: 'qq', compound: 'qq' },
    );
    checks.push('native browser form reset restores both displayed labels and submitted values');
    await page.getByRole('button', { name: '加载音源', exact: true }).click();
    assert.equal(
      await page.getByRole('combobox', { name: '异步音源', exact: true }).innerText(),
      'qq',
    );
    await page.getByRole('button', { name: '移除首个音源', exact: true }).click();
    assert.equal(
      await page.getByRole('combobox', { name: '异步音源', exact: true }).innerText(),
      'qs',
    );
    assert.equal(await page.locator('#async-options select').inputValue(), 'qs');
    checks.push('async native options follow browser selection when loaded or removed');
    await page.getByRole('button', { name: '打开测试弹窗', exact: true }).click();
    await page.getByRole('combobox', { name: '弹窗音源', exact: true }).click();
    await page.getByRole('listbox').hover();
    await page.mouse.wheel(0, 400);
    await page.waitForFunction(() => document.querySelector('[role="listbox"]').scrollTop > 0);
    await input().fill('migu');
    await page.getByRole('option', { name: '咪咕音乐（更新）', exact: true }).click();
    await input().waitFor({ state: 'hidden' });
    assert.match(await page.getByRole('dialog').innerText(), /选择值：migu/);
    await page.keyboard.press('Escape');
    checks.push('wheel scrolling, search and selection inside a real Radix dialog');
    await page.goto(origin + '/dict');
    await page.getByRole('tab', { name: '字典数据', exact: true }).click();
    await page.getByRole('combobox', { name: '选择字典类型', exact: true }).click();
    await input().fill('推荐音源');
    assert.equal(await page.getByRole('option').count(), 1);
    await input().fill('qt_rec_platform');
    assert.equal(await page.getByRole('option').count(), 1);
    await page.getByRole('option', { name: '推荐音源平台', exact: true }).click();
    await page.getByRole('cell', { name: '汽水音乐', exact: true }).waitFor();
    checks.push('actual dictionary page searches and loads selected type');
    await page.getByRole('combobox', { name: '选择字典类型', exact: true }).click();
    await input().fill('qt_rec_platform');
    if (process.env.FRONT_TEST_SCREENSHOT)
      await page.screenshot({
        path: process.env.FRONT_TEST_SCREENSHOT.replace(/\.png$/, '-desktop.png'),
        fullPage: true,
        animations: 'disabled',
      });
    await closePopup();
    await page.setViewportSize({ width: 390, height: 780 });
    await page.getByRole('combobox', { name: '选择字典类型', exact: true }).click();
    await input().fill('曲风');
    const box = await page.locator('[data-slot="popover-content"]').boundingBox();
    assert.ok(box.x >= 0 && box.x + box.width <= 391, 'mobile dropdown stays within viewport');
    if (process.env.FRONT_TEST_SCREENSHOT)
      await page.screenshot({
        path: process.env.FRONT_TEST_SCREENSHOT,
        fullPage: true,
        animations: 'disabled',
      });
    await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
    if (process.env.FRONT_TEST_SCREENSHOT)
      await page.screenshot({
        path: process.env.FRONT_TEST_SCREENSHOT.replace(/\.png$/, '-dark.png'),
        fullPage: true,
        animations: 'disabled',
      });
    checks.push('mobile popup width and search');
    assert.deepEqual(errors, []);
    console.log(JSON.stringify({ status: 'PASS', browser: browser.version(), checks }, null, 2));
  } finally {
    await browser?.close();
    await new Promise((resolve) => server.close(resolve));
  }
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
