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

  const shown = (entry) => (RANK[entry.level] ?? 0) >= RANK[filter.value];
  const visible = () => entries.filter(shown);

  function row(entry) {
    return el('div', { class: `log-entry log-${entry.level}` },
      el('span', { class: 'log-time' }, fmtTime(entry.time_millis)),
      el('span', { class: 'log-level' }, levelText(entry.level)),
      el('span', { class: 'log-message' }, entry.message, entry.detail ? el('span', { class: 'log-detail' }, entry.detail) : null));
  }

  function atBottom() {
    return list.scrollHeight - list.scrollTop - list.clientHeight < 24;
  }

  function scrollToBottom() {
    list.scrollTop = list.scrollHeight;
  }

  function renderAll() {
    const rows = visible();
    setChildren(list, rows.length ? rows.map(row) : el('p', { class: 'muted log-empty' }, t('log.empty')));
  }

  filter.addEventListener('change', () => {
    renderAll();
    scrollToBottom();
  });

  return {
    async refresh() {
      const fresh = await api(`log?after=${lastSeq}`);
      if (!first && fresh.length === 0) return;
      // Decided before anything changes: only a reader at the bottom (or the first render) is carried along.
      const follow = first || atBottom();
      entries = entries.concat(fresh);
      if (entries.length > KEEP) entries = entries.slice(entries.length - KEEP);
      if (entries.length) lastSeq = entries[entries.length - 1].seq;
      if (first || list.querySelector('.log-empty')) {
        renderAll();
      } else {
        list.append(...fresh.filter(shown).map(row));
        // Rows of entries that fell out of the kept range go from the top; the rest stays where the reader is.
        const excess = list.childElementCount - visible().length;
        for (let i = 0; i < excess; i++) list.firstElementChild.remove();
      }
      first = false;
      if (follow) scrollToBottom();
    },
  };
}

/** One line per entry, as the app copies it: `HH:mm:ss LEVEL message (detail)`. */
function line(entry) {
  return `${fmtTime(entry.time_millis)} ${entry.level.toUpperCase()} ${entry.message}${entry.detail ? ` (${entry.detail})` : ''}`;
}
