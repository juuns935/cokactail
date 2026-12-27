import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const source = readFileSync(new URL('../../main/assets/bridge.js', import.meta.url), 'utf8');

function openPage({ desktop = false, status = { platform: 'macos' }, statusOk = true } = {}) {
  const sent = [];
  const listeners = {};
  let observe;
  const elements = { viewer: { hidden: false }, connection: { hidden: false } };
  class MediaQueryList {
    constructor(media) { this.media = media; }
    get matches() { return this.media === '(pointer: coarse)' || this.media === '(max-width: 1024px)'; }
  }
  const window = {
    cokacAndroid: { postMessage: (text) => sent.push(JSON.parse(text)) },
    matchMedia: (query) => new MediaQueryList(query),
    fetch: async () => ({
      ok: statusOk,
      clone: () => ({ json: async () => status }),
      text: async () => JSON.stringify(status),
    }),
  };
  const context = vm.createContext({
    window,
    navigator: { clipboard: { read() {}, writeText() {} } },
    document: {
      documentElement: {},
      getElementById: (id) => elements[id] ?? null,
      addEventListener: (name, run) => { listeners[name] = run; },
    },
    MutationObserver: class {
      constructor(run) { observe = run; }
      observe() {}
    },
    DOMException,
    location: { origin: 'https://host:7443' },
  });
  vm.runInContext(`(${source})(${desktop})`, context);
  return {
    window, sent, elements, navigator: context.navigator,
    loaded: () => listeners.DOMContentLoaded(),
    clicked: (event) => listeners.click(event),
    changed: () => observe(),
    reply: (message) => window.cokacAndroid.onmessage({ data: JSON.stringify(message) }),
  };
}

const settle = () => new Promise((resolve) => setImmediate(resolve));

test('the remote screen is reported only while the connection card is hidden', () => {
  const page = openPage();
  page.loaded();
  page.elements.connection.hidden = true;
  page.changed();
  page.changed();
  page.elements.connection.hidden = false;
  page.changed();
  assert.deepEqual(page.sent, [
    { type: 'state', remote: false, platform: null },
    { type: 'state', remote: true, platform: null },
    { type: 'state', remote: false, platform: null },
  ]);
});

test('the kind of host comes from the status the page asked for', async () => {
  const page = openPage();
  page.loaded();
  const response = await page.window.fetch('/api/status', { cache: 'no-store' });
  await settle();
  assert.equal(page.sent.at(-1).platform, 'macos');
  assert.equal(await response.text(), '{"platform":"macos"}');
});

test('a host that switches on the Korean/English key says so in its status', async () => {
  const page = openPage({ status: { platform: 'macos', koreanEnglishKey: true } });
  page.loaded();
  await page.window.fetch('/api/status');
  await settle();
  assert.equal(page.sent.at(-1).koreanEnglishKey, true);
});

test('a refused status and other requests do not set the kind of host', async () => {
  const refused = openPage({ statusOk: false });
  await refused.window.fetch('/api/status');
  const other = openPage();
  await other.window.fetch('/api/displays');
  await settle();
  assert.deepEqual([...refused.sent, ...other.sent], []);
});

test('desktop mode reports a mouse as the primary pointer and leaves other queries alone', () => {
  const { window } = openPage({ desktop: true });
  assert.equal(window.matchMedia('(pointer: coarse)').matches, false);
  assert.equal(window.matchMedia('(pointer: fine)').matches, true);
  assert.equal(window.matchMedia('(max-width: 1024px)').matches, true);
});

test('touch mode leaves the pointer as the tablet reports it', () => {
  const { window } = openPage();
  assert.equal(window.matchMedia('(pointer: coarse)').matches, true);
  assert.equal(window.matchMedia('(pointer: fine)').matches, false);
});

test('copied text goes to the app, and the copy is done when the app says so', async () => {
  const page = openPage();
  let done = false;
  const copy = page.navigator.clipboard.writeText('가나다').then(() => { done = true; });
  assert.deepEqual(page.sent, [{ type: 'clipboardWrite', id: 1, text: '가나다' }]);
  await settle();
  assert.equal(done, false);
  page.reply({ id: 1, text: '' });
  await copy;
});

test('a copy the tablet could not take fails, so the page does not count it as copied', async () => {
  const page = openPage();
  const copy = page.navigator.clipboard.writeText('too much');
  page.reply({ id: 1, text: null });
  await assert.rejects(copy, { name: 'NotAllowedError' });
});

test('a link that opens another tab of the host is stopped, as it would end the session', () => {
  const page = openPage();
  const click = (origin, target) => {
    let stopped = false;
    page.clicked({
      target: { closest: () => (target === '_blank' ? { origin } : null) },
      preventDefault: () => { stopped = true; },
    });
    return stopped;
  };
  assert.equal(click('https://host:7443', '_blank'), true);
  assert.equal(click('https://github.com', '_blank'), false);
  assert.equal(click('https://host:7443', ''), false);
});

test('each clipboard read gets its own answer', async () => {
  const page = openPage();
  const first = page.navigator.clipboard.readText();
  const second = page.navigator.clipboard.readText();
  const [a, b] = page.sent;
  assert.equal(a.type, 'clipboardRead');
  page.reply({ id: b.id, text: 'second' });
  page.reply({ id: a.id, text: 'first' });
  assert.deepEqual([await first, await second], ['first', 'second']);
});

test('a refused clipboard read fails the way a browser refuses it', async () => {
  const page = openPage();
  const read = page.navigator.clipboard.readText();
  page.reply({ id: page.sent[0].id, text: null });
  await assert.rejects(read, { name: 'NotAllowedError' });
});

test('the page falls back to text because images cannot be read', () => {
  assert.equal(openPage().navigator.clipboard.read, undefined);
});
