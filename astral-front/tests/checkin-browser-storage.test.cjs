const assert = require('node:assert/strict');
const { test } = require('node:test');
const { createSourceLoader } = require('./helpers/load-typescript.cjs');
const { parseBrowserStorage } = createSourceLoader()('api/checkin-browser-storage.ts');
const allowed = ['https://fixture.example'];
const state = (name = 'session', value = 'secret') => ({
  origins: [{ origin: allowed[0], localStorage: [{ name, value }] }],
});

test('storage accepts exact legal boundaries and preserves data without evaluation', () => {
  const data = state('k'.repeat(1024), 'v'.repeat(65536));
  assert.deepEqual(parseBrowserStorage(JSON.stringify(data), allowed), data);
  assert.deepEqual(parseBrowserStorage('{"origins":[]}', allowed), { origins: [] });
});

test('storage rejects non-whitelisted origins, duplicate keys, wrong shapes and unknown fields', () => {
  const samples = [
    null,
    [],
    { origins: [{ origin: 'https://other.example', localStorage: [] }] },
    { ...state(), cookies: [] },
    {
      origins: [
        {
          origin: allowed[0],
          localStorage: [
            { name: 'a', value: 'b' },
            { name: 'a', value: 'c' },
          ],
        },
      ],
    },
    state('k'.repeat(1025)),
    state('key', 'v'.repeat(65537)),
    { origins: [{ origin: allowed[0], localStorage: [{ name: 'a', value: 1 }] }] },
  ];
  for (const sample of samples)
    assert.throws(() => parseBrowserStorage(JSON.stringify(sample), allowed));
  assert.throws(
    () => parseBrowserStorage('{broken-secret', allowed),
    (error) => !error.message.includes('broken-secret'),
  );
});

test('storage limits origins, keys and UTF8 bytes rather than character count', () => {
  const origins = Array.from({ length: 33 }, (_, i) => 'https://origin' + i + '.example');
  assert.throws(() =>
    parseBrowserStorage(
      JSON.stringify({ origins: origins.map((origin) => ({ origin, localStorage: [] })) }),
      origins,
    ),
  );
  const data = state();
  data.origins[0].localStorage = Array.from({ length: 201 }, (_, i) => ({
    name: String(i),
    value: '',
  }));
  assert.throws(() => parseBrowserStorage(JSON.stringify(data), allowed));
  assert.throws(
    () => parseBrowserStorage(JSON.stringify(state('key', '密'.repeat(90000))), allowed),
    /256 KiB/,
  );
});
