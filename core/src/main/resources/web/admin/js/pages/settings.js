// Settings: the fields of PATCH /settings with the app's texts; restart hint and restart button.
import { api } from '../api.js';
import { confirmDialog, el, pageHeader, setChildren, toast } from '../dom.js';
import { errorText, fmtNumber, t } from '../i18n.js';

export const title = () => t('nav.settings');

const PORT_MIN = 1024;
const PORT_MAX = 65535;
const IDLE_CHOICES = [0, 15, 30, 60, 120];
const CONTEXT_CHOICES = [4096, 8192, 16384, 32768, 65536, 131072];

export function mount(root, ctx) {
  const form = el('form', { class: 'card form', novalidate: true });
  root.append(
    pageHeader(t('nav.settings')),
    el('p', { class: 'lead' }, t('settings.restart_hint')),
    form,
    el('p', { class: 'muted small' }, t('settings.app_only')),
  );

  let saved = null;
  let saving = false;
  /** True once the form was edited: polling then leaves it alone until it is saved. */
  let touched = false;
  const fields = {};

  function check(name, label, hint) {
    const id = `set-${name}`;
    fields[name] = el('input', { id, type: 'checkbox', class: 'check' });
    return el('div', { class: 'check-row' },
      fields[name],
      el('label', { for: id }, label, hint ? el('span', { class: 'muted tiny block' }, hint) : null));
  }

  function build(s) {
    fields.port = el('input', {
      id: 'set-port', class: 'input input-short', type: 'number', min: PORT_MIN, max: PORT_MAX, inputmode: 'numeric', required: true,
    });
    const portError = el('p', { class: 'field-error', id: 'set-port-error', hidden: true }, t('settings.port_invalid'));
    fields.accelerator = el('select', { id: 'set-accelerator', class: 'input' },
      el('option', { value: 'auto' }, t('settings.acc_auto')),
      el('option', { value: 'gpu' }, t('settings.acc_gpu')),
      el('option', { value: 'cpu' }, t('settings.acc_cpu')));
    const idle = [...new Set([...IDLE_CHOICES, s.idle_unload_minutes])].sort((a, b) => a - b);
    fields.idle_unload_minutes = el('select', { id: 'set-idle', class: 'input' },
      idle.map((m) => el('option', { value: String(m) }, m === 0 ? t('settings.idle_off') : t('settings.idle_minutes', { minutes: m }))));
    fields.context_tokens = el('select', { id: 'set-context', class: 'input' },
      CONTEXT_CHOICES.map((n) => el('option', { value: String(n) }, t('settings.context_tokens', { tokens: fmtNumber(n) }))));
    const saveButton = el('button', { type: 'submit', class: 'btn btn-primary' }, t('common.save'));

    setChildren(form,
      el('div', { class: 'field' },
        el('label', { for: 'set-port', class: 'label' }, t('settings.port')),
        fields.port,
        el('p', { class: 'muted tiny' }, t('settings.port_hint')),
        portError),
      el('div', { class: 'field' },
        el('label', { for: 'set-accelerator', class: 'label' }, t('settings.accelerator')),
        fields.accelerator),
      check('auto_switch', t('settings.auto_switch')),
      check('cors_enabled', t('settings.cors')),
      check('autostart', t('settings.autostart')),
      check('conversation_reuse', t('settings.conversation_reuse'), t('settings.conversation_reuse_hint')),
      check('internet_access', t('settings.internet_access'), t('settings.internet_access_hint')),
      el('div', { class: 'field' },
        el('label', { for: 'set-idle', class: 'label' }, t('settings.idle_unload')),
        fields.idle_unload_minutes),
      el('div', { class: 'field' },
        el('label', { for: 'set-context', class: 'label' }, t('settings.context')),
        fields.context_tokens,
        el('p', { class: 'muted tiny' }, t('settings.context_hint'))),
      check('auth_disabled', t('settings.auth_off'), t('settings.auth_off_text')),
      el('div', { class: 'row wrap form-actions' },
        saveButton,
        el('button', { type: 'button', class: 'btn', onclick: restart }, t('settings.restart'))));

    fields.auth_disabled.addEventListener('change', async () => {
      if (!fields.auth_disabled.checked) return;
      const yes = await confirmDialog({ title: t('settings.auth_off'), text: t('settings.auth_off_text') });
      if (!yes) fields.auth_disabled.checked = false;
    });
    fields.port.addEventListener('input', () => { portError.hidden = true; });
    fill(s);
  }

  function fill(s) {
    fields.port.value = String(s.port);
    fields.accelerator.value = s.accelerator;
    fields.idle_unload_minutes.value = String(s.idle_unload_minutes);
    fields.context_tokens.value = String(s.context_tokens);
    for (const name of ['auto_switch', 'cors_enabled', 'autostart', 'conversation_reuse', 'internet_access', 'auth_disabled']) {
      fields[name].checked = Boolean(s[name]);
    }
  }

  /** The changed fields only, or null when the port is invalid. */
  function patch() {
    const port = Number(fields.port.value);
    if (!Number.isInteger(port) || port < PORT_MIN || port > PORT_MAX) return null;
    const current = {
      port,
      accelerator: fields.accelerator.value,
      idle_unload_minutes: Number(fields.idle_unload_minutes.value),
      context_tokens: Number(fields.context_tokens.value),
      auto_switch: fields.auto_switch.checked,
      cors_enabled: fields.cors_enabled.checked,
      autostart: fields.autostart.checked,
      conversation_reuse: fields.conversation_reuse.checked,
      internet_access: fields.internet_access.checked,
      auth_disabled: fields.auth_disabled.checked,
    };
    return Object.fromEntries(Object.entries(current).filter(([k, v]) => saved[k] !== v));
  }

  async function save(event) {
    event.preventDefault();
    if (saving || !saved) return;
    const change = patch();
    if (change == null) {
      document.getElementById('set-port-error').hidden = false;
      fields.port.focus();
      return;
    }
    if (Object.keys(change).length === 0) {
      toast(t('settings.unchanged'));
      return;
    }
    saving = true;
    try {
      const oldPort = saved.port;
      const answer = await api('settings', { method: 'PATCH', body: change });
      // Stored now: a later save must not send (and restart for) the same change again.
      saved = { ...saved, ...change };
      touched = false;
      if (answer.restarting) {
        // The page moves only when the port setting itself changed.
        ctx.restart({ oldPort, newPort: answer.port });
        return;
      }
      toast(t('settings.saved'));
      await load();
    } catch (e) {
      if (e.code === 'port_in_use') {
        // Nothing was saved: show the stored values again, the old port included.
        e.port = change.port;
        toast(errorText(e), 'error');
        await load().catch(() => {});
      } else if (e.status !== 401) {
        toast(errorText(e), 'error');
      }
    } finally {
      saving = false;
    }
  }

  async function restart() {
    const yes = await confirmDialog({ title: t('settings.restart_title'), text: t('settings.restart_text'), confirmLabel: t('settings.restart') });
    if (!yes) return;
    try {
      await api('restart', { method: 'POST' });
      // A restart on request never changes the port: wait on this address.
      ctx.restart();
    } catch (e) {
      if (e.status !== 401) toast(errorText(e), 'error');
    }
  }

  async function load() {
    apply(await api('settings'));
  }

  function apply(fresh) {
    // A value the idle select does not offer (changed in the app) needs the form built again.
    const known = fields.idle_unload_minutes && [...fields.idle_unload_minutes.options].some((o) => o.value === String(fresh.idle_unload_minutes));
    saved = fresh;
    touched = false;
    if (!known) build(fresh);
    else fill(fresh);
  }

  form.addEventListener('submit', save);
  form.addEventListener('input', () => { touched = true; });
  form.addEventListener('change', () => { touched = true; });
  setChildren(form, el('p', { class: 'muted' }, t('common.loading')));
  load().catch((e) => {
    if (e.status !== 401) setChildren(form, el('p', { class: 'field-error' }, errorText(e)));
  });
  return {
    /** Follows changes made in the app while the form is untouched; never overwrites an edit in progress. */
    async refresh() {
      if (touched || saving || !saved || document.querySelector('dialog[open]')) return;
      const fresh = await api('settings');
      if (touched || saving || JSON.stringify(fresh) === JSON.stringify(saved)) return;
      apply(fresh);
    },
  };
}
