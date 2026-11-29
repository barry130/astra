const assert = require('node:assert/strict');
const { test } = require('node:test');
const { createSourceLoader } = require('./helpers/load-typescript.cjs');
const { JobCommandSession } = createSourceLoader()('components/job/JobCommandSession.ts');

function session(freeze = true) {
  let sequence = 0;
  return new JobCommandSession(() => `request-${++sequence}`, freeze);
}
function deferred() {
  let resolve;
  const promise = new Promise((done) => {
    resolve = done;
  });
  return { promise, resolve };
}

test('an uncertain retry preserves the original callback, arguments and request identity', async () => {
  const command = session();
  const calls = [];
  const payload = { version: 7, reason: 'checked', evidence: ['artifact:12'] };
  const original = async (id, _signal, body) => {
    calls.push({ id, body });
    if (calls.length === 1) throw new Error('connection closed after send');
    return 'receipt';
  };
  assert.equal((await command.submit(original, [payload])).kind, 'error');
  payload.version = 8;
  payload.evidence.push('artifact:13');
  assert.equal(command.retained, true);
  const result = await command.submit(async () => {
    throw new Error('changed form must not run');
  }, [payload]);
  assert.equal(result.kind, 'success');
  assert.equal(result.value, 'receipt');
  assert.equal(calls.length, 2);
  assert.deepEqual(calls[0], calls[1]);
  assert.deepEqual(calls[1].body, { version: 7, reason: 'checked', evidence: ['artifact:12'] });
  assert.equal(command.retained, false);
});

test('two clicks before React rerenders start only one network operation', async () => {
  const command = session();
  const gate = deferred();
  let calls = 0;
  const first = command.submit(async () => {
    calls++;
    return gate.promise;
  }, []);
  const duplicate = await command.submit(async () => {
    calls++;
    return 'duplicate';
  }, []);
  assert.equal(duplicate.kind, 'ignored');
  assert.equal(calls, 1);
  gate.resolve('done');
  assert.equal((await first).kind, 'success');
});

test('abort signals the transport and a late completion cannot clear a newer operation', async () => {
  const command = session();
  const oldGate = deferred();
  const newGate = deferred();
  let oldSignal;
  const old = command.submit(async (_id, signal) => {
    oldSignal = signal;
    return oldGate.promise;
  }, []);
  command.abort();
  assert.equal(oldSignal.aborted, true);
  const current = command.submit(async () => newGate.promise, []);
  oldGate.resolve('late');
  assert.equal((await old).kind, 'ignored');
  assert.equal(command.pending, true);
  newGate.resolve('current');
  assert.equal((await current).value, 'current');
  assert.equal(command.pending, false);
});

test('a definite business rejection permits a new corrected command identity', async () => {
  const command = session();
  const failure = Object.assign(new Error('version conflict'), {
    errorCode: 'JOB_VERSION_CONFLICT',
  });
  const first = await command.submit(async () => {
    throw failure;
  }, []);
  assert.equal(first.kind, 'error');
  assert.equal(command.retained, false);
  const next = await command.submit(async (id) => id, []);
  assert.equal(next.value, 'request-2');
});

test('an unexpected server failure remains uncertain and cannot change the original command', async () => {
  const command = session();
  let calls = 0;
  const run = async (id) => {
    if (++calls === 1) throw Object.assign(new Error('system error'), { errorCode: 'COMMON001' });
    return id;
  };
  await command.submit(run, []);
  assert.equal(command.retained, true);
  const retried = await command.submit(async () => 'incorrect-new-command', []);
  assert.equal(retried.value, 'request-1');
});

test('forms without frozen command payloads can correct local validation before sending', async () => {
  const command = session(false);
  await command.submit(async () => {
    throw new Error('local validation failed');
  }, []);
  const corrected = await command.submit(async () => 'corrected', []);
  assert.equal(corrected.value, 'corrected');
});
