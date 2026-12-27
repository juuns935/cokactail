// Runs in the host's page before the page's own scripts. HostPage.kt calls this function
// with `desktop`: whether to open the desktop layout instead of the touch one.
(desktop) => {
  const app = window.cokacAndroid;
  const send = (message) => app.postMessage(JSON.stringify(message));

  // Chromium on Android names touch as the primary pointer even with a mouse attached, so
  // the viewer would keep its touch layout and send typing through the tablet's own keyboard.
  if (desktop) {
    const pointers = { '(pointer: coarse)': false, '(pointer: fine)': true };
    const matchMedia = window.matchMedia;
    window.matchMedia = (query) => {
      const list = matchMedia.call(window, query);
      if (query in pointers) Object.defineProperty(list, 'matches', { value: pointers[query] });
      return list;
    };
  }

  // A WebView has no permission prompt for the clipboard and refuses scripted reads.
  // The app answers each request with a text, or with null if it could not do it.
  let lastRequest = 0;
  const requests = new Map();
  const ask = (type, content) => new Promise((resolve, reject) => {
    const id = ++lastRequest;
    requests.set(id, { resolve, reject });
    send({ type, id, ...content });
  });
  app.onmessage = (event) => {
    const { id, text } = JSON.parse(event.data);
    const request = requests.get(id);
    requests.delete(id);
    if (typeof text === 'string') request?.resolve(text);
    else request?.reject(new DOMException('The tablet did not allow it', 'NotAllowedError'));
  };
  Object.defineProperty(navigator, 'clipboard', {
    configurable: true,
    value: {
      writeText: (text) => ask('clipboardWrite', { text: String(text) }).then(() => {}),
      readText: () => ask('clipboardRead'),
    },
  });

  // There are no tabs here: such a link would replace this page, and with it the session.
  document.addEventListener('click', (event) => {
    const link = event.target.closest?.('a[target="_blank"]');
    if (link?.origin === location.origin) event.preventDefault();
  }, true);

  let platform = null;
  let koreanEnglishKey;
  let reported = '';
  const report = () => {
    const viewer = document.getElementById('viewer');
    const connection = document.getElementById('connection');
    const remote = Boolean(viewer && !viewer.hidden && connection?.hidden);
    const state = JSON.stringify({ type: 'state', remote, platform, koreanEnglishKey });
    if (state === reported) return;
    reported = state;
    app.postMessage(state);
  };

  // Only the page's own signed-in status request says what kind of host this is.
  const fetch = window.fetch;
  window.fetch = async (...request) => {
    const response = await fetch.apply(window, request);
    if (request[0] === '/api/status' && response.ok) {
      response.clone().json().then((status) => {
        platform = status.platform ?? null;
        koreanEnglishKey = status.koreanEnglishKey;
        report();
      }, () => {});
    }
    return response;
  };

  document.addEventListener('DOMContentLoaded', () => {
    report();
    new MutationObserver(report).observe(document.documentElement, {
      subtree: true, attributes: true, attributeFilter: ['hidden'],
    });
  });
}
