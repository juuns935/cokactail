import { deviceBehindMac, login, logout, sessionHeaders } from './api.js';
import { getLanguage, t } from './i18n.js';

const $ = (id) => document.getElementById(id);

export function needsPassword(code) {
  return Boolean(deviceBehindMac() || code?.startsWith('password-')) || Object.keys(sessionHeaders()).length > 0;
}

// Password strings are bundled here because locale packs are fetched by hash.
export function initPasswordAuth({ showConnection, load }) {
  const input = $('passwordInput');
  let ko = false;

  const showPassword = (code, message = '') => {
    ko = getLanguage() === 'ko';
    logout();
    const label = ko ? '비밀번호' : 'Password';
    const device = deviceBehindMac();
    if (device) showConnection(ko ? `${device}의 비밀번호를 입력하세요. Mac의 비밀번호가 아닙니다` : `Enter the password of ${device}, not that of the Mac`);
    else showConnection(ko ? '원격 접속 비밀번호를 입력하세요' : 'Enter the remote password');
    $('passwordForm').hidden = false;
    input.placeholder = label;
    input.setAttribute('aria-label', label);
    input.value = '';
    if (code === 'password-unset') {
      message = ko ? '호스트에 원격 접속 비밀번호가 없습니다. 호스트의 CokacRemote 창에서 먼저 설정하세요.'
                   : 'This host has no remote password yet. Set one in the CokacRemote window on the host first.';
    }
    $('passwordError').textContent = message;
    $('passwordError').hidden = !message;
    $('passwordSubmit').disabled = false;
    $('passwordSubmit').textContent = ko ? '접속' : 'Connect';
    $('logout').hidden = true;
    $('logout').title = ko ? '로그아웃' : 'Log out';
    $('logout').setAttribute('aria-label', $('logout').title);
    setTimeout(() => input.focus(), 0);
  };

  $('passwordForm').onsubmit = async (event) => {
    event.preventDefault();
    const password = input.value;
    if (!password || $('passwordSubmit').disabled) return;
    input.value = '';
    $('passwordSubmit').disabled = true;
    $('passwordError').hidden = true;
    try {
      if (!await login(password)) return;
      showConnection(t('conn.connecting'));
      await load();
    } catch (error) {
      let message = error.reason || (ko ? '연결하지 못했습니다. HTTPS 연결을 확인하세요.' : 'Login failed. Check the HTTPS connection.');
      const device = deviceBehindMac();
      if (error.code === 'password-invalid') message = ko ? '비밀번호가 올바르지 않습니다.' : 'Incorrect password.';
      if (error.code === 'password-invalid' && device) message += ko ? ` Mac의 비밀번호는 ${device}에 보내지 않습니다. ${device}에는 다른 비밀번호를 정하세요.` : ` That of the Mac is never sent to ${device}, which needs a different one.`;
      if (error.code === 'password-busy') message = ko ? '호스트가 바쁩니다. 잠시 후 다시 시도하세요.' : 'The host is busy. Try again shortly.';
      if (error.code === 'password-wait') message = ko ? `${error.wait}초 후 다시 시도하세요.` : `Try again in ${error.wait} seconds.`;
      showPassword(error.code || 'password-required', message);
    }
  };
  return showPassword;
}
