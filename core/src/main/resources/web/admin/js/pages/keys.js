// API keys: list, create (secret shown once), rename, block/unblock, delete with confirmation.
import { api } from '../api.js';
import { badge, confirmDialog, copyWithToast, el, openDialog, pageHeader, setChildren, toast } from '../dom.js';
import { errorText, fmtDateTime, fmtNumber, fmtRelative, t } from '../i18n.js';

export const title = () => t('nav.keys');

const NAME_MAX = 40;

export function mount(root) {
  const authNote = el('p', { class: 'banner banner-warn', hidden: true }, t('keys.auth_off'));
  const created = el('div');
  const body = el('div', { class: 'table-wrap' });
  root.append(
    pageHeader(t('nav.keys'), el('div', { class: 'spacer' }),
      el('button', { type: 'button', class: 'btn btn-primary', onclick: createKey }, t('keys.new'))),
    el('p', { class: 'lead' }, t('keys.lead')),
    authNote,
    created,
    el('section', { class: 'card card-table' }, body, el('p', { class: 'muted tiny footnote' }, t('keys.footnote'))),
  );

  let keys = null;
  let renderedKey = '';

  async function reload() {
    keys = await api('keys');
    render();
  }

  /** Runs a change and reloads; errors as a toast. */
  async function change(call, done) {
    try {
      await call();
      if (done) toast(done);
    } catch (e) {
      if (e.status !== 401) toast(errorText(e), 'error');
    }
    await reload().catch(() => {});
  }

  function nameProblem(name, ownId) {
    const clean = name.trim();
    if (clean.length < 1 || clean.length > NAME_MAX) return t('keys.name_length');
    if ((keys || []).some((k) => k.id !== ownId && k.name.toLowerCase() === clean.toLowerCase())) return t('keys.name_taken');
    return null;
  }

  function serverNameProblem(e) {
    if (e.code !== 'invalid_key_name') return errorText(e);
    return /exists/i.test(e.message) ? t('keys.name_taken') : t('keys.name_length');
  }

  /** Dialog with one name field. save(name) returns an error text or null. */
  function nameDialog(dialogTitle, initial, actionLabel, save) {
    const input = el('input', { id: 'key-name', class: 'input', type: 'text', maxlength: NAME_MAX, autocomplete: 'off', value: initial });
    const problem = el('p', { class: 'field-error', role: 'alert', hidden: true });
    const open = openDialog({
      title: dialogTitle,
      form: true,
      content: [
        el('label', { for: 'key-name', class: 'label' }, t('keys.name')),
        input,
        el('p', { class: 'muted tiny' }, t('keys.name_hint')),
        problem,
      ],
      actions: [
        { label: t('common.cancel') },
        {
          label: actionLabel,
          kind: 'primary',
          submit: true,
          onClick: async () => {
            const text = await save(input.value.trim());
            problem.hidden = !text;
            problem.textContent = text || '';
            if (text) input.focus();
            return !text;
          },
        },
      ],
    });
    input.focus();
    return open;
  }

  function createKey() {
    nameDialog(t('keys.new'), '', t('keys.create'), async (name) => {
      const local = nameProblem(name, null);
      if (local) return local;
      try {
        const answer = await api('keys', { method: 'POST', body: { name } });
        showSecret(answer.key.name, answer.secret);
        await reload().catch(() => {});
        return null;
      } catch (e) {
        return serverNameProblem(e);
      }
    });
  }

  function renameKey(key) {
    nameDialog(t('keys.rename_title', { name: key.name }), key.name, t('common.save'), async (name) => {
      if (name === key.name) return null;
      const local = nameProblem(name, key.id);
      if (local) return local;
      try {
        await api(`keys/${encodeURIComponent(key.id)}`, { method: 'PATCH', body: { name } });
        await reload().catch(() => {});
        return null;
      } catch (e) {
        return serverNameProblem(e);
      }
    });
  }

  async function deleteKey(key) {
    const yes = await confirmDialog({
      title: t('keys.delete_title', { name: key.name }),
      text: t('keys.delete_text'),
      confirmLabel: t('keys.delete'),
      danger: true,
    });
    if (yes) await change(() => api(`keys/${encodeURIComponent(key.id)}`, { method: 'DELETE' }), t('keys.deleted', { name: key.name }));
  }

  function setBlocked(key, blocked) {
    change(() => api(`keys/${encodeURIComponent(key.id)}`, { method: 'PATCH', body: { blocked } }),
      blocked ? t('keys.blocked_done', { name: key.name }) : t('keys.unblocked_done', { name: key.name }));
  }

  /** The one-time secret: stays until "Done" or until the page is left. */
  function showSecret(name, secret) {
    setChildren(created, el('section', { class: 'secret', role: 'status' },
      el('div', { class: 'strong' }, t('keys.created', { name })),
      el('div', { class: 'secret-hint' }, t('keys.copy_now')),
      el('div', { class: 'row wrap' },
        el('code', { class: 'secret-value' }, secret),
        el('button', { type: 'button', class: 'btn btn-dark', onclick: () => copyWithToast(secret) }, t('common.copy')),
        el('button', { type: 'button', class: 'btn', onclick: () => setChildren(created) }, t('common.done')))));
  }

  function render() {
    // The minute is part of the key so that "2 min ago" moves on.
    const key = JSON.stringify([keys, Math.floor(Date.now() / 60000)]);
    if (key === renderedKey) return;
    renderedKey = key;
    if (keys.length === 0) {
      setChildren(body, el('p', { class: 'muted empty' }, t('keys.empty')));
      return;
    }
    setChildren(body, el('table', { class: 'table table-wide' },
      el('thead', null, el('tr', null,
        el('th', null, t('keys.col_name')),
        el('th', null, t('keys.col_key')),
        el('th', null, t('keys.col_last_used')),
        el('th', { class: 'num' }, t('keys.col_requests')),
        el('th', null, t('keys.col_status')),
        el('th', null, el('span', { class: 'sr-only' }, t('common.actions'))))),
      el('tbody', null, keys.map((k) => el('tr', { class: k.blocked ? 'row-muted' : null },
        el('td', { class: 'strong break' }, k.name),
        el('td', { class: 'mono nowrap' }, `${k.prefix}…`),
        el('td', { class: k.last_used_at == null ? 'nowrap muted' : 'nowrap', title: k.last_used_at == null ? null : fmtDateTime(k.last_used_at) },
          k.last_used_at == null ? t('keys.never') : fmtRelative(k.last_used_at)),
        el('td', { class: 'num' }, fmtNumber(k.requests)),
        el('td', null, k.blocked ? badge(t('keys.blocked'), 'muted') : badge(t('keys.active'), 'ok')),
        el('td', { class: 'actions' },
          el('button', { type: 'button', class: 'btn btn-small', onclick: () => renameKey(k) }, t('keys.rename')),
          el('button', { type: 'button', class: 'btn btn-small', onclick: () => setBlocked(k, !k.blocked) }, k.blocked ? t('keys.unblock') : t('keys.block')),
          el('button', { type: 'button', class: 'btn btn-small btn-danger', onclick: () => deleteKey(k) }, t('keys.delete'))))))));
  }

  return {
    async refresh(s) {
      authNote.hidden = !s.auth_disabled;
      await reload();
    },
  };
}
