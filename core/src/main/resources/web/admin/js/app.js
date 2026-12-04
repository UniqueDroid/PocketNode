// Entry point: sign-in gate, hash router, polling and the restart overlay.
import { api, onUnauthorized } from './api.js';
import { applyStatic, errorText, t } from './i18n.js';
import { el, toast } from './dom.js';
import * as login from './pages/login.js';
import * as overview from './pages/overview.js';
import * as models from './pages/models.js';
import * as keys from './pages/keys.js';
import * as settings from './pages/settings.js';
import * as optimize from './pages/optimize.js';
import * as log from './pages/log.js';
import * as chat from './pages/chat.js';

const PAGES = { overview, chat, models, keys, settings, optimize, log };
const POLL_MS = 2000;
/** A probe of the server that hangs is given up after this, so the boot and restart loops keep going. */
const PROBE_TIMEOUT_MS = 5000;

const app = {
  signedIn: false,
  status: null,
  /** { name, handle } of the shown page; handle may have refresh(status) and unmount(). */
  page: null,
  timer: 0,
  ticking: false,
  tickAgain: false,
  restarting: false,
};

const $ = (id) => document.getElementById(id);
const sleep = (ms) => new Promise((resolve) => { setTimeout(resolve, ms); });

/** Given to every page. */
const ctx = {
  status: () => app.status,
  refreshNow: () => tick(),
  restart: (ports) => waitForRestart(ports),
};

async function boot() {
  applyStatic(document);
  onUnauthorized(() => showSignIn());
  window.addEventListener('hashchange', () => { if (app.signedIn) route(); });
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) stopPolling();
    else tick();
  });
  $('logout').addEventListener('click', signOut);
  login.init({ onSignedIn: enterApp });

  for (;;) {
    try {
      const state = await api('state', { signInOn401: false, signal: AbortSignal.timeout(PROBE_TIMEOUT_MS) });
      $('boot').hidden = true;
      setVersion(state.version);
      if (state.signed_in) enterApp(state);
      else showSignIn(state);
      return;
    } catch (e) {
      $('boot').textContent = errorText(e);
      await sleep(POLL_MS);
    }
  }
}

function setVersion(version) {
  if (!version) return;
  $('side-version').textContent = t('common.version', { version });
  $('login-version').textContent = t('common.version', { version });
}

function enterApp(state) {
  if (state?.version) setVersion(state.version);
  app.signedIn = true;
  login.hide();
  $('app-view').hidden = false;
  route();
}

function showSignIn(state) {
  app.signedIn = false;
  unmountPage();
  document.querySelectorAll('dialog[open]').forEach((d) => d.close());
  $('app-view').hidden = true;
  login.show(state);
  schedule();
}

async function signOut() {
  try {
    await api('logout', { method: 'POST', signInOn401: false });
  } catch (e) {
    // A session that already expired answers 401: signed out as well.
    if (e.status !== 401) {
      toast(errorText(e), 'error');
      return;
    }
  }
  showSignIn();
}

function unmountPage() {
  app.page?.handle?.unmount?.();
  app.page = null;
  $('page').replaceChildren();
}

function route() {
  const requested = location.hash.replace(/^#/, '');
  const name = Object.hasOwn(PAGES, requested) ? requested : 'overview';
  if (name !== requested) history.replaceState(null, '', '#overview');
  unmountPage();
  const module = PAGES[name];
  for (const link of document.querySelectorAll('.side-link[data-page]')) {
    if (link.dataset.page === name) link.setAttribute('aria-current', 'page');
    else link.removeAttribute('aria-current');
  }
  document.title = `${module.title()} · PocketNode`;
  const root = $('page');
  const handle = module.mount(root, ctx) || {};
  app.page = { name, handle };
  // A failed first refresh is not reported here: the tick below repeats it and shows connection problems.
  if (app.status) Promise.resolve(handle.refresh?.(app.status)).catch(() => {});
  root.focus({ preventScroll: true });
  window.scrollTo(0, 0);
  tick();
}

function stopPolling() {
  clearTimeout(app.timer);
  app.timer = 0;
}

/** Next poll in POLL_MS, only while the page is visible. */
function schedule() {
  stopPolling();
  if (document.hidden || app.restarting) return;
  app.timer = setTimeout(tick, POLL_MS);
}

/** One poll: /status and the page's own data when signed in, /state on the sign-in page. */
async function tick() {
  if (app.restarting) return;
  if (app.ticking) {
    app.tickAgain = true;
    return;
  }
  stopPolling();
  app.ticking = true;
  try {
    if (app.signedIn) await refreshSignedIn();
    else await login.poll();
  } finally {
    app.ticking = false;
    if (app.tickAgain) {
      app.tickAgain = false;
      tick();
    } else {
      schedule();
    }
  }
}

async function refreshSignedIn() {
  try {
    const status = await api('status');
    if (!app.signedIn) return;
    app.status = status;
    $('conn-banner').hidden = true;
    await app.page?.handle?.refresh?.(status);
  } catch (e) {
    if (e.status === 401 || !app.signedIn) return;
    $('conn-banner').hidden = false;
    $('conn-text').textContent = e.status === 0 ? t('conn.lost') : errorText(e);
  }
}

function showOverlay(text) {
  $('overlay-text').textContent = text;
  $('overlay-detail').replaceChildren();
  $('overlay').hidden = false;
  // Modal: nothing behind the overlay can be reached by keyboard or screen reader.
  $('app-view').inert = true;
  $('overlay-text').focus();
}

function hideOverlay() {
  $('overlay').hidden = true;
  $('app-view').inert = false;
  app.restarting = false;
}

/**
 * After a settings change or restart request: overlay, wait for the server, carry on. ports: { oldPort, newPort }
 * of the port setting; the page moves only when that setting changed. The page's own location.port is never compared:
 * behind a forwarded port or proxy it differs from the server's port.
 */
async function waitForRestart(ports = {}) {
  app.restarting = true;
  stopPolling();
  showOverlay(t('restart.running'));
  const moving = ports.newPort != null && ports.oldPort != null && ports.newPort !== ports.oldPort;
  if (moving) await waitForPortChange(ports.newPort);
  else await waitForSameAddress();
}

async function answers() {
  try {
    return await api('state', { signInOn401: false, signal: AbortSignal.timeout(PROBE_TIMEOUT_MS) });
  } catch {
    return null;
  }
}

/** Same address: wait until it answers again; the old server may still answer for a moment before it stops. */
async function waitForSameAddress() {
  const started = Date.now();
  let sawDown = false;
  while (Date.now() - started < 90_000) {
    await sleep(1000);
    const state = await answers();
    if (!state) {
      sawDown = true;
      continue;
    }
    // Trust an answer after a gap, or after 4 s (a quick restart may fall between two polls).
    if (!sawDown && Date.now() - started < 4000) continue;
    hideOverlay();
    if (state.signed_in) {
      toast(t('restart.done'));
      tick();
    } else {
      showSignIn(state);
    }
    return;
  }
  $('overlay-text').textContent = t('restart.timeout');
  const address = `${location.protocol}//${location.host}/admin/`;
  $('overlay-detail').replaceChildren(el('a', { href: address, class: 'mono' }, address));
}

/**
 * New port: the CSP only allows this origin, so the page watches this address go down, then moves after a
 * short countdown. If this address answers again, the server could not take the new port and came back on the old.
 */
async function waitForPortChange(port) {
  const target = `${location.protocol}//${location.hostname}:${port}/admin/${location.hash}`;
  const link = el('a', { href: target, class: 'mono' }, target);
  $('overlay-detail').replaceChildren(t('restart.new_address_label'), ' ', link);

  const started = Date.now();
  let down = false;
  while (!down && Date.now() - started < 15_000) {
    await sleep(500);
    down = (await answers()) == null;
  }
  if (!down) {
    portFailed(port);
    return;
  }
  for (let seconds = 3; seconds > 0; seconds--) {
    $('overlay-text').textContent = t('restart.moving', { seconds });
    await sleep(1000);
    if (await answers()) {
      portFailed(port);
      return;
    }
  }
  location.assign(target);
}

function portFailed(port) {
  hideOverlay();
  toast(t('restart.port_failed', { port }), 'error');
  tick();
}

boot();
