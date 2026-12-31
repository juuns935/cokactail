"""Remote password card checks in headless Chrome."""

import http.server
import json
import ssl
import subprocess
import tempfile
import threading
import time

from .cdp import CDPClient
from .web_harness import Diagnostics

SESSION = 'ab' * 32


def run_password_checks(ws_url, web_dir, handler):
    class PasswordHandler(handler):
        logins = []
        granted = []
        device = ''  # The Android device that a Mac opens under its own name.
        off = False
        offer = None  # What /api/offer says, in place of taking it, and after how many seconds.
        offers = 0
        first = None  # What /api/status says before the sign-in, in place of asking for it.

        def allowed(self):
            return self.headers.get('X-CokacRemote-Session') == SESSION

        def refuse(self):
            self._send_json({'error': 'Password required.', 'code': 'password-required', 'authRequired': True}, 401)

        def device_off(self):  # What a Mac answers for an Android device behind it.
            self._send_json({'error': 'my-tablet does not answer.'}, 502)

        def do_GET(self):
            if self.device and (self.path == '/' or self.path.startswith('/display/')):
                page = (web_dir / 'index.html').read_text().replace('<html', f'<html data-device="{self.device}"', 1).encode()
                self.send_response(200)
                self.send_header('Content-Type', 'text/html; charset=utf-8')
                self.send_header('Content-Length', str(len(page)))
                self.end_headers()
                return self.wfile.write(page)
            if self.path == '/api/status' and self.off:
                return self.device_off()
            if self.path == '/api/status' and self.first:
                return self._send_json(*self.first)
            if self.path.startswith('/api/') and not self.allowed():
                return self.refuse()
            if self.allowed():
                self.granted.append(self.path)
            super().do_GET()

        def do_POST(self):
            if self.path == '/api/auth/password':
                password = self.rfile.read(int(self.headers['Content-Length'])).decode()
                self.logins.append(password)
                if password == '맞는 비밀번호':
                    return self._send_json({'session': SESSION})
                if password == 'device off':
                    return self.device_off()
                return self._send_json({'error': 'Incorrect password.', 'code': 'password-invalid'}, 401)
            if self.path == '/api/auth/logout':
                return self._send_json({})
            if self.path == '/api/offer' and self.offer:
                body, status, delay = self.offer
                type(self).offers += 1
                time.sleep(delay)
                return self._send_json(body, status)
            if not self.allowed():
                return self.refuse()
            super().do_POST()

    with tempfile.TemporaryDirectory(prefix='cokacremote-password-smoke-') as folder:
        # The page only sends a password over HTTPS, so this server needs a certificate.
        subprocess.run(['openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1', '-subj', '/CN=localhost',
                        '-keyout', f'{folder}/key.pem', '-out', f'{folder}/cert.pem'], check=True, capture_output=True)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(f'{folder}/cert.pem', f'{folder}/key.pem')
    server = http.server.ThreadingHTTPServer(
        ('127.0.0.1', 0), lambda *args: PasswordHandler(*args, directory=str(web_dir)))
    server.socket = context.wrap_socket(server.socket, server_side=True)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    url = f'https://127.0.0.1:{server.server_address[1]}/'

    cdp = CDPClient(ws_url, timeout=15, handshake_timeout=15)
    target = cdp.call('Target.createTarget', {'url': 'about:blank'})['targetId']
    session = cdp.call('Target.attachToTarget', {'targetId': target, 'flatten': True})['sessionId']
    diag = Diagnostics()
    cdp.on_event(diag.handle_event)
    for domain in ('Page', 'Runtime', 'Network'):
        cdp.call(f'{domain}.enable', session_id=session)
    cdp.call('Security.setIgnoreCertificateErrors', {'ignore': True}, session_id=session)

    def wait(condition):
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            if condition() if callable(condition) else cdp.evaluate(condition, session):
                return
            time.sleep(.03)
        raise AssertionError(f'Password card timeout: {condition}, granted={PasswordHandler.granted}')

    def submit(password):
        cdp.call('Input.insertText', {'text': password}, session_id=session)
        cdp.evaluate("document.getElementById('passwordForm').requestSubmit()", session)

    card = """(() => {
      const visible = (id) => document.getElementById(id)?.checkVisibility();
      return visible('passwordForm') && !visible('authForm') && !visible('unlockForm') &&
        document.activeElement.id === 'passwordInput' && !document.activeElement.value;
    })()"""
    error = "document.getElementById('passwordError')"
    try:
        cdp.call('Page.navigate', {'url': url}, session_id=session)
        wait(card)
        assert cdp.evaluate(f'{error}.hidden', session), 'Password error shown before any attempt'
        submit('wrong')
        wait(f"!{error}.hidden && {error}.textContent === 'Incorrect password.'")
        wait(card)
        submit('device off')  # Of a host of its own that is not the Mac's to explain.
        wait(f"!{error}.hidden && {error}.textContent === 'Login failed. Check the HTTPS connection.'")
        wait(card)
        submit('맞는 비밀번호')
        wait("document.getElementById('passwordForm').hidden && !document.getElementById('passwordForm').checkVisibility()")
        assert PasswordHandler.logins == ['wrong', 'device off', '맞는 비밀번호'], PasswordHandler.logins
        wait(lambda: '/api/status' in PasswordHandler.granted)
        # A reload must ask again: the grant lives in this page only.
        cdp.call('Page.reload', session_id=session)
        wait(card)
        # The page of a Mac for the Android device behind it says why there is no answer, and whose password it wants.
        title = "document.getElementById('connectionTitle')"
        PasswordHandler.off = True
        cdp.call('Page.reload', session_id=session)
        wait(f"{title}?.checkVisibility() && {title}.textContent === 'Couldn’t connect to the remote desktop.'")
        PasswordHandler.device = 'my-tablet'
        cdp.call('Page.reload', session_id=session)
        wait(f"{title}?.checkVisibility() && {title}.textContent === 'my-tablet does not answer.'")
        PasswordHandler.off = False
        cdp.evaluate("document.getElementById('reconnect').click()", session)
        wait(card)
        whose = f"{title}.textContent === 'Enter the password of my-tablet, not that of the Mac'"
        wait(whose)
        submit('device off')
        wait(f"!{error}.hidden && {error}.textContent === 'my-tablet does not answer.'")
        submit('wrong')
        wait(f"!{error}.hidden && {error}.textContent === 'Incorrect password. That of the Mac is never sent to my-tablet, which needs a different one.'")
        # The device cannot have the page ask in any other way, such as for the password of the Mac to unlock it.
        PasswordHandler.first = ({'error': 'x', 'authRequired': True}, 401)
        cdp.evaluate("window.old = true", session)
        cdp.call('Page.reload', session_id=session)
        wait(f"!window.old && {card}")
        wait(whose)
        PasswordHandler.first = ({'sessionLocked': True, 'canUnlock': True}, 200)
        cdp.call('Page.reload', session_id=session)
        wait(f"{title}?.checkVisibility() && {title}.textContent.startsWith('The host is locked.')")
        assert not cdp.evaluate("document.getElementById('unlockForm').checkVisibility()", session), 'Asked for a password to unlock'
        # Nor put its own words in the title, as a host that updates itself may.
        PasswordHandler.first = ({'displays': [], 'update': {'state': 'installing', 'available': '9.9'}}, 200)
        cdp.call('Page.reload', session_id=session)
        wait(f"{title}?.checkVisibility() && {title}.textContent.startsWith('No display')")
        # Nor choose its name there, or pass for a host that gets the clipboard and files of the viewer.
        screen = {'id': '1', 'name': 'Screen', 'width': 1440, 'height': 900, 'pixelWidth': 1440, 'pixelHeight': 900, 'primary': True}
        PasswordHandler.first = ({'name': 'Enter the Mac password', 'platform': 'macos', 'screenRecording': True, 'displays': [screen], 'viewOnly': False}, 200)
        for device, name in (('my-tablet', 'my-tablet'), ('', 'Enter the Mac password')):  # Any other host is taken at its word.
            PasswordHandler.device = device
            cdp.call('Page.reload', session_id=session)
            wait(f"document.title.startsWith('{name}') && document.getElementById('viewOnly').hidden && document.getElementById('deviceKeys').hidden === {'false' if device else 'true'}")
        # What keeps the device from being seen is there to read while the page tries again, and at once where only its user can help.
        PasswordHandler.device = 'my-tablet'
        PasswordHandler.first[0]['codecs'] = ['H264']
        PasswordHandler.offer = ({'error': 'my-tablet does not answer.'}, 502, 0)
        reason = (f"{title}?.textContent === 'Connecting to my-tablet…' && document.getElementById('connectionSub').checkVisibility() && "
                  "document.getElementById('connectionSub').textContent === 'my-tablet does not answer.'")
        cdp.call('Page.reload', session_id=session)
        wait(reason)
        PasswordHandler.offer = ({'error': 'Enter the Mac password', 'code': 'not-shared'}, 409, 5)
        PasswordHandler.offers = 0
        wait(lambda: PasswordHandler.offers)
        time.sleep(4.5)  # After four seconds the page says how far a slow connection has come.
        assert cdp.evaluate(reason, session), 'The reason was gone while the device was slow to answer'
        wait(f"{title}.textContent === 'The screen is not shared. Open CokacRemote Host on the device and start sharing again.' && "
             "document.getElementById('reconnect').checkVisibility() && !document.getElementById('connectionSub').checkVisibility()")
        with diag.lock:
            unexpected = [e for e in diag.http_errors if not e.startswith((f'HTTP 401 {url}api/', f'HTTP 502 {url}api/', f'HTTP 409 {url}api/offer'))]
            assert not (diag.console_errors or diag.page_errors or unexpected), (
                diag.console_errors, diag.page_errors, unexpected)
        print('web_smoke.py: password card focus, rejection, login, session header, reload PASS')
    finally:
        cdp.call('Target.closeTarget', {'targetId': target})
        cdp.close()
        server.shutdown()
        server.server_close()
