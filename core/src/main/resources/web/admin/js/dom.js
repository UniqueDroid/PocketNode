// DOM helpers. Every piece of text goes in as a text node or textContent, never as HTML.
import { errorText, t } from './i18n.js';

/** Properties set after the children, so a select's value finds its options. */
const PROPERTIES = new Set(['value', 'checked', 'disabled', 'selected', 'hidden', 'indeterminate']);

/**
 * Builds an element. attrs: `class` (string or array), `on<event>` functions (anything else throws), the properties in PROPERTIES,
 * anything else as an attribute (true = empty attribute; null, undefined and false are skipped).
 * Children: nodes, strings and numbers (as text), arrays (flattened); null, undefined and false are skipped.
 */
export function el(tag, attrs, ...children) {
  const node = document.createElement(tag);
  const props = [];
  for (const [key, value] of Object.entries(attrs || {})) {
    if (value == null || value === false) continue;
    if (key === 'style') throw new Error('style attributes are blocked by the CSP; use a class');
    if (key.startsWith('on')) {
      // Never as an attribute: a string handler would be inline script (and blocked by the CSP anyway).
      if (typeof value !== 'function') throw new Error(`${key} must be a function`);
      node.addEventListener(key.slice(2).toLowerCase(), value);
    } else if (key === 'class') {
      node.className = Array.isArray(value) ? value.filter(Boolean).join(' ') : value;
    } else if (PROPERTIES.has(key)) {
      props.push([key, value]);
    } else {
      node.setAttribute(key, value === true ? '' : String(value));
    }
  }
  append(node, children);
  for (const [key, value] of props) node[key] = value;
  return node;
}

/** Appends children as el() does. */
export function append(node, children) {
  for (const child of children.flat(Infinity)) {
    if (child == null || child === false) continue;
    node.append(child instanceof Node ? child : document.createTextNode(String(child)));
  }
  return node;
}

/** Replaces all children of node. */
export function setChildren(node, ...children) {
  node.replaceChildren();
  return append(node, children);
}

/** Page title row: h1 plus optional elements on the right. */
export function pageHeader(title, ...extras) {
  return el('header', { class: 'page-head' }, el('h1', null, title), ...extras);
}

/** A pill; kind: ok, muted, warn, danger. With dot: a leading status dot. */
export function badge(text, kind = 'muted', dot = false) {
  return el('span', { class: ['badge', `badge-${kind}`] }, dot ? el('span', { class: 'badge-dot', 'aria-hidden': 'true' }) : null, text);
}

/** Bar for a fraction 0..1; null shows a running bar without a known end. */
export function meter(fraction, label) {
  const fill = el('div', { class: 'meter-fill' });
  const bar = el('div', { class: 'meter', role: 'progressbar', 'aria-label': label }, fill);
  setMeter(bar, fraction);
  return bar;
}

export function setMeter(bar, fraction) {
  const fill = bar.firstElementChild;
  const known = typeof fraction === 'number' && Number.isFinite(fraction);
  fill.classList.toggle('meter-indeterminate', !known);
  // CSSOM, not a style attribute: allowed under style-src 'self'.
  fill.style.width = known ? `${Math.round(Math.min(1, Math.max(0, fraction)) * 1000) / 10}%` : '';
  if (known) bar.setAttribute('aria-valuenow', String(Math.round(fraction * 100)));
  else bar.removeAttribute('aria-valuenow');
  bar.setAttribute('aria-valuemin', '0');
  bar.setAttribute('aria-valuemax', '100');
}

/**
 * Copies text. The Clipboard API only exists on secure origins; the admin usually runs on plain http
 * in the LAN, so the fallback selects a hidden text field and uses the copy command.
 */
export async function copyText(text) {
  if (window.isSecureContext && navigator.clipboard) {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch {
      // Fall through to the old way.
    }
  }
  const area = el('textarea', { class: 'offscreen', readonly: true, 'aria-hidden': 'true' });
  area.value = text;
  document.body.append(area);
  area.select();
  let ok = false;
  try {
    ok = document.execCommand('copy');
  } catch {
    ok = false;
  }
  area.remove();
  return ok;
}

/** Copies and says so in a toast. */
export async function copyWithToast(text) {
  const ok = await copyText(text);
  toast(ok ? t('common.copied') : t('common.copy_failed'), ok ? 'ok' : 'error');
}

/**
 * A load refused for lack of memory: the reason with both numbers, a "Load anyway" button that calls [onForce] and a
 * short warning under it. Null for any other error (the caller shows a toast then).
 */
export function loadAnywayNotice(error, onForce) {
  if (error?.code !== 'insufficient_memory') return null;
  return el('div', { class: 'banner banner-warn stack', role: 'alert' },
    el('p', null, errorText(error)),
    el('div', null, el('button', { type: 'button', class: 'btn btn-small', onclick: onForce }, t('models.load_anyway'))),
    el('p', { class: 'tiny' }, t('models.load_anyway_hint')));
}

let toastTimer = 0;

/** Short message at the bottom of the screen; kind ok or error. */
export function toast(message, kind = 'ok') {
  const box = document.getElementById('toast');
  box.textContent = message;
  box.className = `toast toast-${kind}`;
  box.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { box.hidden = true; }, kind === 'error' ? 6000 : 2500);
}

/**
 * Modal dialog. content: nodes for the body. actions: [{ label, kind, value, onClick }]; onClick may return
 * false (or a promise of false) to keep the dialog open. Resolves with the chosen value, null on Escape.
 * wide: room for a large image.
 */
export function openDialog({ title, content = [], actions = [], form = false, wide = false }) {
  return new Promise((resolve) => {
    const dialog = el('dialog', { class: ['dialog', wide ? 'dialog-wide' : null], 'aria-labelledby': 'dialog-title' });
    let result = null;
    const buttons = actions.map((action) => el('button', {
      type: action.submit ? 'submit' : 'button',
      class: ['btn', action.kind ? `btn-${action.kind}` : null],
      onclick: async (event) => {
        event.preventDefault();
        buttons.forEach((b) => { b.disabled = true; });
        let keep = false;
        try {
          keep = action.onClick ? (await action.onClick()) === false : false;
        } finally {
          buttons.forEach((b) => { b.disabled = false; });
        }
        if (!keep) {
          result = action.value ?? null;
          dialog.close();
        }
      },
    }, action.label));
    const body = el(form ? 'form' : 'div', { class: 'dialog-body', novalidate: form || null },
      el('h2', { id: 'dialog-title', class: 'dialog-title' }, title),
      content,
      el('div', { class: 'dialog-actions' }, buttons));
    if (form) {
      body.addEventListener('submit', (event) => {
        event.preventDefault();
        buttons.find((b) => b.type === 'submit')?.click();
      });
    }
    dialog.append(body);
    dialog.addEventListener('close', () => {
      dialog.remove();
      resolve(result);
    });
    document.body.append(dialog);
    dialog.showModal();
  });
}

/** Yes/no question in a page dialog. Resolves true when confirmed. */
export async function confirmDialog({ title, text, confirmLabel, danger = false }) {
  const answer = await openDialog({
    title,
    content: [el('p', null, text)],
    actions: [
      { label: t('common.cancel'), value: false },
      { label: confirmLabel || t('common.confirm'), kind: danger ? 'danger' : 'primary', value: true },
    ],
  });
  return answer === true;
}
