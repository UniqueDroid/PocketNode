// Entry point: sign-in gate, hash router, polling and the restart overlay.
import { api, onUnauthorized } from './api.js';
import { applyStatic, errorText, t } from './i18n.js';
import { el, pageHeader, toast } from './dom.js';
import * as login from './pages/login.js';
import * as overview from './pages/overview.js';
import * as models from './pages/models.js';
import * as keys from './pages/keys.js';
import * as settings from './pages/settings.js';
import * as optimize from './pages/optimize.js';
import * as log from './pages/log.js';

/** Placeholder until the chat page exists. */
const chat = {
  title: () => t('nav.chat'),
  mount(root) {
    root.append(pageHeader(t('nav.chat')), el('section', { class: 'card' }, el('p', { class: 'muted' }, t('chat.placeholder'))));
  },
};

const PAGES = { overview, chat, models, keys, settings, optimize, log };
const POLL_MS = 2000;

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
  restart: (port) => waitForRestart(port),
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
      const state = await api('state', { signInOn401: false });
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
  if (app.status) handle.refresh?.(app.status);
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

function sameOriginPort(port) {
  const current = location.port || (location.protocol === 'https:' ? '443' : '80');
  return String(port) === current;
}

/**
 * After a settings change or restart request: overlay, wait until the server answers again (on the new port
 * after a port change), then carry on there. The session cookie is per host, not per port, so it still applies.
 */
async function waitForRestart(port) {
  app.restarting = true;
  stopPolling();
  const overlay = $('overlay');
  $('overlay-text').textContent = t('restart.running');
  $('overlay-detail').replaceChildren();
  overlay.hidden = false;
  const target = sameOriginPort(port) ? null : `${location.protocol}//${location.hostname}:${port}/admin/`;
  if (target) $('overlay-detail').textContent = t('restart.new_address', { address: target });

  const started = Date.now();
  let sawDown = false;
  while (Date.now() - started < 90_000) {
    await sleep(1000);
    try {
      if (target) {
        // Another port is another origin: no-cors gives an opaque answer, which is enough to know it is up.
        await fetch(`${target}api/state`, { mode: 'no-cors', cache: 'no-store', credentials: 'include' });
        location.assign(`${target}${location.hash}`);
        return;
      }
      const state = await api('state', { signInOn401: false });
      // The old server may still answer for a moment before it stops; trust an answer after a gap or after 4 s.
      if (!sawDown && Date.now() - started < 4000) continue;
      overlay.hidden = true;
      app.restarting = false;
      if (state.signed_in) {
        toast(t('restart.done'));
        tick();
      } else {
        showSignIn(state);
      }
      return;
    } catch {
      sawDown = true;
    }
  }
  $('overlay-text').textContent = t('restart.timeout');
  const address = target || `${location.protocol}//${location.host}/admin/`;
  $('overlay-detail').replaceChildren(el('a', { href: address, class: 'mono' }, address));
}

boot();
