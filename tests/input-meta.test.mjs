import assert from 'node:assert/strict';
import { test } from 'node:test';

const listeners = {};
const stage = {
  style: {},
  addEventListener: (type, listener) => { listeners[type] = listener; },
  append() {},
  contains: () => false,
  focus() {},
};
globalThis.window = { addEventListener() {} };
globalThis.document = { activeElement: stage, addEventListener() {}, getElementById: () => null };
Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { platform: 'Linux armv81', userAgent: '' } });
const { installInput } = await import('../web/input.js');

/** What is sent for the keys, with "clipboard" where the viewer's clipboard goes first. */
async function sent(...keys) {
  const out = [];
  const element = () => ({ style: {}, addEventListener() {} });
  installInput({
    stage,
    zoom: { frame: {}, viewport: {} },
    touchViewer: false,
    touchCursor: element(),
    softKeyboard: element(),
    mode: () => 'mouse',
    getHost: () => ({ platform: 'macos' }),
    send: (event) => { out.push(`${event.action} ${event.code} ${event.modifiers}`); return true; },
    onBeforePaste: async () => { out.push('clipboard'); },
  });
  for (const [type, code, metaKey] of keys) {
    listeners[type]({ type, code, key: code, metaKey, preventDefault() {}, getModifierState: () => false });
    await new Promise((resolve) => setTimeout(resolve, 5));
  }
  return out;
}

test('Meta+V is a paste where the browser never says that Meta is held', async () => {
  assert.deepEqual(
    await sent(['keydown', 'MetaLeft', false], ['keydown', 'KeyV', false], ['keyup', 'KeyV', false], ['keyup', 'MetaLeft', false]),
    ['down MetaLeft 8', 'clipboard', 'down KeyV 8', 'up KeyV 8', 'up MetaLeft 0'],
  );
  assert.equal((await sent(['keydown', 'MetaLeft', false], ['keyup', 'MetaLeft', false], ['keydown', 'KeyV', false])).includes('clipboard'), false);
});

test('V alone is no paste after the system kept the release of Meta', async () => {
  // As with Command+Shift+4 in a browser on a Mac.
  const keys = await sent(['keydown', 'MetaLeft', true], ['keydown', 'Digit4', true], ['keydown', 'KeyV', false]);
  assert.equal(keys.includes('clipboard'), false);
});
