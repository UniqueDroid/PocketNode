// Sign-in page. Its markup is static in index.html; this module fills and drives it.
import { api } from '../api.js';
import { errorText, t } from '../i18n.js';

const $ = (id) => document.getElementById(id);

let onSignedIn = () => {};
let lockTimer = 0;
let lockedUntil = 0;

export function init(options) {
  onSignedIn = options.onSignedIn;
  $('login-form').addEventListener('submit', submit);
}

/** Shows the page; without a state it asks the server first. */
export async function show(state) {
  $('login-view').hidden = false;
  $('login-host').textContent = location.host;
  if (state) update(state);
  else await poll();
  if (!$('login-fields').hidden) $('login-password').focus();
}

export function hide() {
  $('login-view').hidden = true;
  $('login-password').value = '';
  setMessage(null);
}

/** Polled every 2 s while the page shows: notices a password set in the app or a sign-in in another tab. */
export async function poll() {
  try {
    update(await api('state', { signInOn401: false }));
  } catch (e) {
    if (!lockedUntil) setMessage(errorText(e));
  }
}

function update(state) {
  if (state.signed_in) {
    onSignedIn(state);
    return;
  }
  const noPassword = !state.password_set;
  // Without a password only the hint shows: there is nothing to sign in with.
  $('login-fields').hidden = noPassword;
  $('login-note').hidden = noPassword;
  $('login-no-password').hidden = !noPassword;
  if (!noPassword && $('login-message').dataset.kind === 'network') setMessage(null);
}

function setMessage(text, kind = 'error') {
  const box = $('login-message');
  box.hidden = !text;
  box.textContent = text || '';
  box.dataset.kind = text ? kind : '';
}

async function submit(event) {
  event.preventDefault();
  if (lockedUntil) return;
  const field = $('login-password');
  const password = field.value;
  if (!password) {
    setMessage(t('login.empty'));
    field.focus();
    return;
  }
  const button = $('login-submit');
  button.disabled = true;
  try {
    const state = await api('login', { method: 'POST', body: { password }, signInOn401: false });
    field.value = '';
    setMessage(null);
    onSignedIn(state);
  } catch (e) {
    if (e.status === 429) {
      startLock(e.retryAfter ?? 60);
    } else if (e.status === 409) {
      update({ signed_in: false, password_set: false });
    } else if (e.status === 401) {
      setMessage(t('login.wrong'));
      field.select();
    } else {
      setMessage(errorText(e), e.status === 0 ? 'network' : 'error');
    }
  } finally {
    if (!lockedUntil) button.disabled = false;
  }
}

/** Lock-out after too many failures: counts down the seconds from Retry-After. */
function startLock(seconds) {
  lockedUntil = Date.now() + seconds * 1000;
  $('login-submit').disabled = true;
  clearInterval(lockTimer);
  const step = () => {
    const left = Math.ceil((lockedUntil - Date.now()) / 1000);
    if (left <= 0) {
      clearInterval(lockTimer);
      lockedUntil = 0;
      $('login-submit').disabled = false;
      setMessage(null);
      return;
    }
    setMessage(left >= 120 ? t('login.locked_minutes', { minutes: Math.ceil(left / 60) }) : t('login.locked', { seconds: left }));
  };
  step();
  lockTimer = setInterval(step, 1000);
}
