import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const source = readFileSync(new URL('../../main/assets/bridge.js', import.meta.url), 'utf8');

function openPage({ desktop = false, savePassword = false, status = { platform: 'macos' }, statusOk = true } = {}) {
  const sent = [];
  const listeners = {};
  let observe;
  const passwordInput = { value: '' };
  const passwordForm = {
    hidden: true,
    submitted: [],
    requestSubmit() { this.submitted.push(passwordInput.value); },
  };
  const elements = { viewer: { hidden: false }, connection: { hidden: false }, passwordForm, passwordInput };
  class MediaQueryList {
    constructor(media) { this.media = media; }
    get matches() { return this.media === '(pointer: coarse)' || this.media === '(max-width: 1024px)'; }
  }
  const window = {
    cokacAndroid: { postMessage: (text) => sent.push(JSON.parse(text)) },
    matchMedia: (query) => new MediaQueryList(query),
    fetch: async () => {
      if (answer instanceof Error) throw answer;
      return {
        ok,
        clone: () => ({ ok, json: async () => answer }),
        text: async () => JSON.stringify(answer),
      };
    },
  };
  let answer = status;
  let ok = statusOk;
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
    TextDecoder,
    location: { origin: 'https://host:7443' },
  });
  vm.runInContext(`(${source})(${desktop}, ${savePassword})`, context);
  return {
    window, sent, elements, navigator: context.navigator,
    loaded: () => listeners.DOMContentLoaded(),
    clicked: (event) => listeners.click(event),
    changed: () => observe(),
    answerSignIn: (next, nextOk = false) => { answer = next; ok = nextOk; },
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

// Saved passwords

const GRANTED = { session: 'ab'.repeat(32) };

/** The page's own sign-in, as web/api.js sends it, and the host's answer to it. */
async function signIn(page, password, answer, ok = false) {
  page.answerSignIn(answer, ok);
  await page.window.fetch('/api/auth/password', { method: 'POST', body: new TextEncoder().encode(password) });
  await settle();
}

function openSignIn(options) {
  const page = openPage(options);
  page.elements.passwordForm.hidden = false;
  page.loaded();
  page.passwords = () => page.sent.filter(({ type }) => type !== 'state');
  return page;
}

test('with saving off, the app is neither asked for a password nor given one', async () => {
  const page = openSignIn();
  await signIn(page, 'typed', GRANTED, true);
  assert.deepEqual(page.passwords(), []);
});

test('the app is asked for the saved password once, when the page wants one', () => {
  const page = openPage({ savePassword: true });
  page.loaded();
  assert.deepEqual(page.sent.map(({ type }) => type), ['state']);
  page.elements.passwordForm.hidden = false;
  page.changed();
  page.changed();
  assert.deepEqual(page.sent.slice(1), [{ type: 'savedPassword', id: 1 }]);
});

test('the saved password is entered in the form of the page', async () => {
  const page = openSignIn({ savePassword: true });
  page.reply({ id: 1, text: '저장된 비밀번호' });
  await settle();
  assert.deepEqual(page.elements.passwordForm.submitted, ['저장된 비밀번호']);
});

test('with no saved password, or without the consent of the user, the form is left alone', async () => {
  const page = openSignIn({ savePassword: true });
  page.reply({ id: 1, text: null });
  await settle();
  assert.deepEqual(page.elements.passwordForm.submitted, []);
});

test('a saved password that comes after the form is gone is not entered', async () => {
  const page = openSignIn({ savePassword: true });
  page.elements.passwordForm.hidden = true;
  page.reply({ id: 1, text: 'saved' });
  await settle();
  assert.deepEqual(page.elements.passwordForm.submitted, []);
  assert.equal(page.elements.passwordInput.value, '');
});

test('a typed password goes to the app only after the host has accepted it', async () => {
  const page = openSignIn({ savePassword: true });
  page.reply({ id: 1, text: null });
  await signIn(page, 'wrong', { code: 'password-invalid' });
  await signIn(page, 'early', { code: 'password-wait' });
  assert.deepEqual(page.passwords().slice(1), []);
  await signIn(page, '맞는 비밀번호', GRANTED, true);
  assert.deepEqual(page.passwords().slice(1), [{ type: 'signedIn', password: '맞는 비밀번호' }]);
});

test('a saved password that the host accepts is not given to the app again', async () => {
  const page = openSignIn({ savePassword: true });
  page.reply({ id: 1, text: 'saved' });
  await settle();
  await signIn(page, 'saved', GRANTED, true);
  assert.deepEqual(page.passwords().slice(1), []);
});

test('a saved password that the host refuses is reported, and not asked for again', async () => {
  const page = openSignIn({ savePassword: true });
  page.reply({ id: 1, text: 'old' });
  await settle();
  await signIn(page, 'old', { code: 'password-invalid' });
  page.changed();
  assert.deepEqual(page.passwords().slice(1), [{ type: 'savedPasswordRefused' }]);
  // What is typed next is the user's own.
  await signIn(page, 'new', GRANTED, true);
  assert.deepEqual(page.passwords().slice(2), [{ type: 'signedIn', password: 'new' }]);
});

test('a host that is busy or counting wrong passwords does not make the saved one wrong', async () => {
  for (const code of ['password-wait', 'password-busy', 'password-unset', undefined]) {
    const page = openSignIn({ savePassword: true });
    page.reply({ id: 1, text: 'saved' });
    await settle();
    await signIn(page, 'saved', { code });
    assert.deepEqual(page.passwords().slice(1), [], String(code));
  }
});

test('after a saved password that never arrived, a mistyped one does not count as the saved one', async () => {
  const page = openSignIn({ savePassword: true });
  page.reply({ id: 1, text: 'saved' });
  await settle();
  page.answerSignIn(new TypeError('Failed to fetch'));
  await assert.rejects(page.window.fetch('/api/auth/password', { body: new Uint8Array() }));
  await signIn(page, 'mistyped', { code: 'password-invalid' });
  assert.deepEqual(page.passwords().slice(1), []);
});

test('the password of the Mac account, asked for on its lock screen, never goes to the app', async () => {
  // The body and the answers are those of the host's password: only the address tells them apart.
  for (const [saved, answer, ok] of [[null, GRANTED, true], ['saved', { code: 'password-invalid' }, false]]) {
    const page = openSignIn({ savePassword: true });
    page.reply({ id: 1, text: saved });
    await settle();
    page.answerSignIn(answer, ok);
    await page.window.fetch('/api/unlock', { method: 'POST', body: new TextEncoder().encode('account') });
    await settle();
    assert.deepEqual(page.passwords().slice(1), []);
  }
});
