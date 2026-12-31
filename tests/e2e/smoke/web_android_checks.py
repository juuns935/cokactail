"""How the page controls an Android device, with real keys and a real composition from the browser."""

from typing import Any

from .web_checks import _desktop_status
from .web_desktop_checks import DIRECT_TOUCH_INIT_SCRIPT
from .web_harness import close_cdp_target, open_cdp_target

ANDROID = {"platform": "android", "viewOnly": False, "displayModes": False, "virtualDisplays": False, "audio": False}

# What went to the host since the last look: keys and texts as words, the pointer as the kind of message.
SENT = """(() => {
  const decoder = new TextDecoder();
  return window.__directInputEvents.splice(0).map(({ op, bytes }) => {
    if (op === 5 || op === 6) return (op === 5 ? 'down ' : 'up ') + decoder.decode(new Uint8Array(bytes.slice(4))) + (bytes[1] ? ' ' + bytes[1] : '');
    if (op === 7) return 'text ' + decoder.decode(new Uint8Array(bytes.slice(3)));
    return ['move', 'press', 'release', 'wheel'][op - 1] + (op === 2 ? ' ' + bytes[2] : '');
  }).filter((event) => event !== 'move');
})()"""

SHOWN = """((...ids) => ids.map((id) => {
  const element = document.getElementById(id);
  return Boolean(element) && getComputedStyle(element).display !== 'none';
}))"""


def _tap(code: str) -> list[str]:
    return [f"down {code}", f"up {code}"]


def run_android_control_check(cdp: Any, base_url: str, status_state: dict[str, Any], wait_until: Any) -> None:
    """Verify that keys, texts and buttons are those of an Android device, and that other hosts keep theirs."""
    prev_status = dict(status_state)
    target_id, sid = open_cdp_target(cdp)

    def js(expression: str) -> Any:
        return cdp.evaluate(expression, sid)

    def open_display(display_id: str, extra: dict[str, Any]) -> None:
        status_state.clear()
        status_state.update(_desktop_status(display_id), **extra)
        cdp.call("Page.navigate", {"url": f"{base_url}/display/{display_id}"}, session_id=sid)
        wait_until(
            lambda: js(f"location.pathname === '/display/{display_id}' && Boolean(window.__directInputCh?.onmessage)"),
            f"Input channel did not open for {display_id}",
        )
        js("""(async () => {
          const canvas = document.createElement('canvas');
          canvas.width = 1920; canvas.height = 1080;
          canvas.getContext('2d').fillRect(0, 0, 1920, 1080);
          const video = document.getElementById('screen');
          video.srcObject = canvas.captureStream(5); await video.play();
          video.dispatchEvent(new Event('resize'));
          await new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r)));
          document.getElementById('connection').hidden = true;
        })()""")

    def key(name: str, code: str, number: int, text: str = "", modifiers: int = 0) -> None:
        event = {"key": name, "code": code, "windowsVirtualKeyCode": number, "modifiers": modifiers}
        cdp.call("Input.dispatchKeyEvent", {"type": "keyDown", "text": text, **event} if text else {"type": "rawKeyDown", **event}, session_id=sid)
        cdp.call("Input.dispatchKeyEvent", {"type": "keyUp", **event}, session_id=sid)

    def expect(what: str, expected: list[str]) -> None:
        seen: list[str] = []

        def arrived() -> bool:
            seen.extend(js(SENT))
            return len(seen) >= len(expected)

        try:
            wait_until(arrived, what, timeout=3.0)
        except Exception as error:
            raise RuntimeError(f"{what}: {seen!r}, not {expected!r}") from error
        js("new Promise((r) => setTimeout(r, 60))")  # Nothing may follow.
        seen.extend(js(SENT))
        if seen != expected:
            raise RuntimeError(f"{what}: {seen!r}, not {expected!r}")

    def click(x: float, y: float) -> None:
        for kind in ("mousePressed", "mouseReleased"):
            cdp.call("Input.dispatchMouseEvent", {"type": kind, "x": x, "y": y, "button": "left", "clickCount": 1}, session_id=sid)

    middle = "(() => { const r = document.getElementById('stage').getBoundingClientRect(); return [r.left + r.width / 2, r.top + r.height / 2]; })()"
    try:
        cdp.call("Page.addScriptToEvaluateOnNewDocument", {"source": DIRECT_TOUCH_INIT_SCRIPT}, session_id=sid)
        open_display("android-1", ANDROID)
        if js(f"{SHOWN}('deviceKeys', 'viewOnly', 'mouseButton')") != [True, False, False]:
            raise RuntimeError("The buttons are not those of an Android device")
        js(SENT)
        click(*js(middle))
        expect("A click", ["press 0", "release"])
        key("a", "KeyA", 65, "a")
        key("A", "KeyA", 65, "A", 8)
        key(" ", "Space", 32, " ")
        expect("Letters go as text", ["text a", "text A", "text  "])
        # As an input method of the viewer puts a syllable together.
        for part in ("ㅎ", "하", "한"):
            cdp.call("Input.imeSetComposition", {"text": part, "selectionStart": 1, "selectionEnd": 1}, session_id=sid)
        expect("A syllable that is not finished", [])
        cdp.call("Input.insertText", {"text": "한"}, session_id=sid)
        expect("A finished syllable", ["text 한"])
        # Two syllables of which the second begins as the first ends, and Enter as the second does: all in one go.
        js("""(() => {
          const field = document.getElementById('softKeyboard');
          const fire = (type) => field.dispatchEvent(new CompositionEvent(type));
          fire('compositionstart'); field.value += '안'; fire('compositionend');
          fire('compositionstart');
          window.__early = window.__directInputEvents.length;
          field.value += '녕'; fire('compositionend');
          field.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true, cancelable: true }));
          field.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true, cancelable: true }));
        })()""")
        expect("Text goes before the key after it", ["text 안", "text 녕", *_tap("Enter")])
        if not js("window.__early"):
            raise RuntimeError("A finished syllable waited for the next one")
        # Whoever clicks in the middle of a word has still typed it.
        for part in ("ㄴ", "나"):
            cdp.call("Input.imeSetComposition", {"text": part, "selectionStart": 1, "selectionEnd": 1}, session_id=sid)
        click(*js(middle))
        expect("A click ends the word", ["text 나", "press 0", "release"])
        # Nor does the menu of the browser paste.
        if js("""(() => {
          const data = new DataTransfer();
          data.setData('text/plain', 'secret');
          return document.getElementById('softKeyboard').dispatchEvent(new ClipboardEvent('paste', { clipboardData: data, bubbles: true, cancelable: true }));
        })()"""):
            raise RuntimeError("The clipboard of the viewer can be pasted")
        for name, number in (("Backspace", 8), ("Enter", 13), ("ArrowLeft", 37), ("Tab", 9), ("Escape", 27)):
            key(name, name, number, "\r" if name == "Enter" else "")
            expect(name, _tap(name))
        # The clipboard of the viewer stays out of it: the device pastes what it has itself.
        key("v", "KeyV", 86, "", 2)
        expect("Control and V", ["down KeyV 2", "up KeyV"])
        # Chromium on Android never says that Meta is held.
        typed = js("""(() => {
          const field = document.getElementById('softKeyboard');
          const fire = (type, key, code) => field.dispatchEvent(new KeyboardEvent(type, { key, code, bubbles: true, cancelable: true }));
          fire('keydown', 'Meta', 'MetaLeft');
          const typed = fire('keydown', 'v', 'KeyV');
          fire('keyup', 'v', 'KeyV'); fire('keyup', 'Meta', 'MetaLeft');
          return typed;
        })()""")
        expect("Meta and V", ["down MetaLeft 8", "down KeyV 8", "up KeyV 8", "up MetaLeft"])
        if typed:
            raise RuntimeError("Meta and V also types a letter")
        for index, code in enumerate(("BrowserBack", "BrowserHome", "AppSwitch")):
            js(f"document.querySelectorAll('#deviceKeys button')[{index}].click()")
            expect(code, _tap(code))
        key("b", "KeyB", 66, "b")
        expect("Letters after a button", ["text b"])

        # The user of the device takes control away, and gives it again. A key let go in between is not held after that.
        control = {"key": "Control", "code": "ControlLeft", "windowsVirtualKeyCode": 17}
        cdp.call("Input.dispatchKeyEvent", {"type": "rawKeyDown", "modifiers": 2, **control}, session_id=sid)
        expect("Control goes down", ["down ControlLeft 2"])
        for view_only in (True, False):
            status_state["viewOnly"] = view_only
            js("window.__same = window.__directInputCh; window.__directInputCh.onmessage({ data: 'status-changed' })")
            wait_until(lambda: js(f"document.getElementById('viewOnly').hidden === {'false' if view_only else 'true'}"), "The page did not follow the device")
            if js(f"{SHOWN}('deviceKeys')") != [not view_only] or not js("window.__same === window.__directInputCh"):
                raise RuntimeError("The buttons did not follow the device, or the session began again")
            if view_only:
                js(SENT)  # What is let go because of it.
                cdp.call("Input.dispatchKeyEvent", {"type": "keyUp", **control}, session_id=sid)
            key("c", "KeyC", 67, "c")
            key("ArrowLeft", "ArrowLeft", 37)
            click(*js(middle))
            expect(f"View only: {view_only}", [] if view_only else ["text c", *_tap("ArrowLeft"), "press 0", "release"])
        if not js("""(() => {
          const transfer = new DataTransfer();
          transfer.items.add(new File(['x'], 'x.txt'));
          const drag = new DragEvent('dragover', { bubbles: true, cancelable: true, dataTransfer: transfer });
          document.getElementById('stage').dispatchEvent(drag);
          return drag.defaultPrevented && !document.body.classList.contains('dragging') && document.getElementById('dropDock').hidden;
        })()"""):
            raise RuntimeError("An Android device was offered the files of the viewer")

        open_display("mac-1", {})
        if js(f"{SHOWN}('deviceKeys')") != [False]:
            raise RuntimeError("A Mac has the buttons of an Android device")
        js(SENT)
        click(*js(middle))
        key("a", "KeyA", 65, "a")
        expect("A Mac gets keys", ["press 0", "release", *_tap("KeyA")])

        # On a touch screen.
        cdp.call("Emulation.setTouchEmulationEnabled", {"enabled": True, "maxTouchPoints": 5}, session_id=sid)
        cdp.call("Emulation.setDeviceMetricsOverride", {"width": 360, "height": 740, "deviceScaleFactor": 1, "mobile": True}, session_id=sid)
        labels = "[...document.querySelectorAll('#keyBar button')].map((button) => button.textContent).join(' ')"
        for display_id, extra, bar, mouse in (
            ("android-2", {**ANDROID, "audio": True}, "Tab ▲ ▼ ◀ ▶ Del ◁ ○ ▢ ⌄", False),
            ("mac-2", {}, "Esc Tab ▲ ▼ ◀ ▶ Del ⌃ ⌥ ⌘ ⇧ ⌘C ⌘V ⌄", True),
        ):
            open_display(display_id, extra)
            state = js(f"{SHOWN}('deviceKeys', 'mouseButton', 'mouseDock', 'touchCursor', 'dockKeyboard')")
            if state != [not mouse, mouse, mouse, mouse, True]:
                raise RuntimeError(f"Touch controls of {display_id}: {state!r}")
            js("document.getElementById('logout').hidden = false")  # As with a password.
            inside = js("(() => { const r = document.getElementById('toolbar').getBoundingClientRect(); const all = [...document.querySelectorAll('#toolbar button')].filter((b) => b.offsetWidth).map((b) => b.getBoundingClientRect()); return all.every((b) => b.left >= Math.max(0, r.left) && b.right <= Math.min(innerWidth, r.right)); })()")
            if not inside:
                raise RuntimeError(f"The toolbar of {display_id} does not fit on a phone")
            js("document.getElementById('dockKeyboard').click()")
            wait_until(lambda: js("!document.getElementById('keyBar').hidden"), "The key bar did not open")
            if js(labels) != bar:
                raise RuntimeError(f"Key bar of {display_id}: {js(labels)!r}")
        open_display("android-3", ANDROID)
        js("document.getElementById('dockKeyboard').click()")
        wait_until(lambda: js("!document.getElementById('keyBar').hidden"), "The key bar did not open")
        js(SENT)
        js("[...document.querySelectorAll('#keyBar button')].find((button) => button.textContent === '○').click()")
        expect("Home in the key bar", _tap("BrowserHome"))
    finally:
        status_state.clear()
        status_state.update(prev_status)
        close_cdp_target(cdp, target_id, sid, clear_touch=True)
