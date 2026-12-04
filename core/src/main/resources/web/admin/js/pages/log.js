// Log: the app's event log with a level filter and copy-all; follows new entries while scrolled to the bottom.
import { api } from '../api.js';
import { copyWithToast, el, pageHeader, setChildren } from '../dom.js';
import { fmtTime, levelText, t } from '../i18n.js';

export const title = () => t('nav.log');

const KEEP = 2000;
const RANK = { info: 0, warn: 1, error: 2 };

export function mount(root) {
  const filter = el('select', { id: 'log-level', class: 'input' },
    el('option', { value: 'info' }, t('log.filter_all')),
    el('option', { value: 'warn' }, t('log.filter_warn')),
    el('option', { value: 'error' }, t('log.filter_error')));
  const list = el('div', { class: 'log', role: 'log', 'aria-live': 'off', tabindex: '0' });
  root.append(
    pageHeader(t('nav.log'), el('div', { class: 'spacer' }),
      el('label', { for: 'log-level', class: 'sr-only' }, t('log.filter')),
      filter,
      el('button', { type: 'button', class: 'btn', onclick: () => copyWithToast(visible().map(line).join('\n')) }, t('log.copy_all'))),
    el('section', { class: 'card card-flush' }, list),
  );

  let entries = [];
  let lastSeq = 0;
  let first = true;

  const visible = () => entries.filter((e) => (RANK[e.level] ?? 0) >= RANK[filter.value]);

  function row(e) {
    return el('div', { class: `log-entry log-${e.level}` },
      el('span', { class: 'log-time' }, fmtTime(e.time_millis)),
      el('span', { class: 'log-level' }, levelText(e.level)),
      el('span', { class: 'log-message' }, e.message, e.detail ? el('span', { class: 'log-detail' }, e.detail) : null));
  }

  function atBottom() {
    return list.scrollHeight - list.scrollTop - list.clientHeight < 24;
  }

  function renderAll() {
    const shown = visible();
    setChildren(list, shown.length ? shown.map(row) : el('p', { class: 'muted log-empty' }, t('log.empty')));
    list.scrollTop = list.scrollHeight;
  }

  filter.addEventListener('change', renderAll);

  return {
    async refresh() {
      const fresh = await api(`log?after=${lastSeq}`);
      if (!first && fresh.length === 0) return;
      const follow = first || atBottom();
      entries = entries.concat(fresh).slice(-KEEP);
      lastSeq = entries.length ? entries[entries.length - 1].seq : lastSeq;
      if (first || list.querySelector('.log-empty') || entries.length === KEEP) {
        renderAll();
      } else {
        const add = fresh.filter((e) => (RANK[e.level] ?? 0) >= RANK[filter.value]);
        list.append(...add.map(row));
      }
      first = false;
      if (follow) list.scrollTop = list.scrollHeight;
    },
  };
}

/** One line per entry, as the app copies it: `HH:mm:ss LEVEL message (detail)`. */
function line(e) {
  return `${fmtTime(e.time_millis)} ${e.level.toUpperCase()} ${e.message}${e.detail ? ` (${e.detail})` : ''}`;
}
