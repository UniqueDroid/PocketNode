// Overview: status, endpoint, loaded model with switch, four figures, recent requests.
import { api } from '../api.js';
import { badge, copyWithToast, el, loadAnywayNotice, meter, pageHeader, setChildren, setMeter, toast } from '../dom.js';
import {
  acceleratorText, callerText, errorText, fmtMb, fmtNumber, fmtPercent, fmtSeconds, fmtTime,
  outcomeText, profileText, t, thermalText,
} from '../i18n.js';

export const title = () => t('nav.overview');

export function mount(root, ctx) {
  const statusSlot = el('span');
  const endpoints = el('div', { class: 'endpoints' });
  const alerts = el('div', { class: 'stack' });

  const modelName = el('div', { class: 'model-name' });
  const modelDetail = el('div', { class: 'muted small' });
  const memoryBar = meter(null, t('overview.memory_label'));
  const memoryText = el('div', { class: 'muted tiny' });
  const picker = el('select', { id: 'model-pick', class: 'input', onchange: () => updateButtons() });
  const loadButton = el('button', { type: 'button', class: 'btn btn-primary grow', onclick: load }, t('models.load'));
  const unloadButton = el('button', { type: 'button', class: 'btn grow', onclick: unload }, t('models.unload'));
  const loadNotice = el('div', { class: 'stack' });

  const figures = {
    queue: figure(t('overview.queue')),
    battery: figure(t('overview.battery')),
    today: figure(t('overview.requests_today')),
    reuse: figure(t('overview.reuse')),
  };
  const requestsBody = el('div', { class: 'table-wrap' });

  root.append(
    pageHeader(t('nav.overview'), statusSlot, el('div', { class: 'spacer' }), endpoints),
    alerts,
    el('section', { class: 'card model-card' },
      el('div', { class: 'model-info' },
        el('div', { class: 'label' }, t('overview.loaded_model')),
        modelName, modelDetail, memoryBar, memoryText),
      el('div', { class: 'model-switch' },
        el('label', { for: 'model-pick', class: 'label' }, t('overview.switch_model')),
        picker,
        el('div', { class: 'row' }, loadButton, unloadButton),
        loadNotice)),
    el('section', { class: 'figures', 'aria-label': t('overview.figures') }, Object.values(figures).map((f) => f.node)),
    el('section', { class: 'card' }, el('h2', null, t('overview.recent')), requestsBody),
  );

  let status = null;
  let modelsKey = '';
  let requestsKey = '';
  let endpointsKey = '';
  let busy = false;

  async function load() {
    const id = picker.value;
    if (!id) return;
    await loadModel(id);
  }

  /** A refusal for lack of memory shows a notice under the buttons that offers to load the model anyway. */
  function loadModel(id, force = false) {
    return act(() => api(`models/${encodeURIComponent(id)}/load`, { method: 'POST', body: force ? { force: true } : undefined }),
      (e) => loadAnywayNotice(e, () => loadModel(id, true)));
  }

  async function unload() {
    await act(() => api('unload', { method: 'POST' }));
  }

  async function act(call, noticeFor = () => null) {
    busy = true;
    setChildren(loadNotice);
    updateButtons();
    // A load takes a while: poll at once so the progress shows, not only after the next 2 s tick.
    const early = setTimeout(ctx.refreshNow, 300);
    try {
      await call();
    } catch (e) {
      const shown = e.status !== 401 ? noticeFor(e) : null;
      if (shown) setChildren(loadNotice, shown);
      else if (e.status !== 401) toast(errorText(e), 'error');
    } finally {
      clearTimeout(early);
      busy = false;
      updateButtons();
      ctx.refreshNow();
    }
  }

  function updateButtons() {
    const loading = Boolean(status?.loading);
    loadButton.disabled = busy || loading || !picker.value || picker.value === status?.model;
    unloadButton.disabled = busy || loading || !status?.model;
  }

  function renderStatus(s) {
    const hot = s.heat !== 'admit';
    setChildren(statusSlot, !s.running ? badge(t('status.stopped'), 'muted', true)
      : hot ? badge(t('status.too_hot'), 'warn', true) : badge(t('status.running'), 'ok', true));

    const key = JSON.stringify(s.endpoints || []);
    if (key !== endpointsKey) {
      endpointsKey = key;
      setChildren(endpoints, (s.endpoints || []).length === 0
        ? el('span', { class: 'muted small' }, t('overview.no_address'))
        : s.endpoints.map((url) => el('div', { class: 'endpoint' },
          el('code', { class: 'code-chip' }, url),
          el('button', { type: 'button', class: 'btn btn-small', onclick: () => copyWithToast(url) }, t('common.copy')))));
    }

    setChildren(alerts,
      s.auth_disabled ? el('p', { class: 'banner banner-warn' }, t('overview.auth_off')) : null,
      hot ? el('p', { class: 'banner banner-warn' }, t('overview.too_hot', { level: thermalText(s.thermal) })) : null);

    if (s.loading) {
      modelName.textContent = t('overview.loading', { model: s.loading });
      modelDetail.textContent = s.model ? t('overview.still_loaded', { model: s.model }) : '';
      memoryBar.hidden = false;
      setMeter(memoryBar, s.load_progress ?? null);
      memoryBar.setAttribute('aria-label', t('overview.load_label'));
      memoryText.textContent = '';
    } else {
      modelName.textContent = s.model || t('overview.no_model');
      modelDetail.textContent = s.model ? [
        acceleratorText(s.accelerator),
        profileText(s.profile),
        s.tokens_per_second != null ? t('overview.speed', { value: fmtNumber(s.tokens_per_second, 1) }) : null,
        s.context_tokens != null
          ? t('overview.context', { tokens: fmtNumber(s.context_tokens) }) + (s.context_fixed ? ` · ${t('overview.context_fixed')}` : '')
          : null,
      ].filter(Boolean).join(' · ') : '';
      const used = s.model ? s.model_memory_mb : null;
      const free = s.free_memory_mb;
      memoryBar.hidden = used == null || free == null;
      memoryBar.setAttribute('aria-label', t('overview.memory_label'));
      if (!memoryBar.hidden) setMeter(memoryBar, used / Math.max(1, used + free));
      memoryText.textContent = [
        used != null ? t('overview.memory_used', { used: fmtMb(used) }) : null,
        free != null ? t('overview.memory_free', { free: fmtMb(free) }) : null,
      ].filter(Boolean).join(' · ');
    }

    figures.queue.set(fmtNumber(s.queue), s.running_requests > 0 ? t('overview.running_one') : t('overview.running_none'));
    figures.battery.set(s.battery_c != null ? t('overview.celsius', { value: fmtNumber(s.battery_c, 1) }) : '–',
      t('overview.thermal', { level: thermalText(s.thermal) }));
    figures.today.set(fmtNumber(s.requests_today), t('overview.keys_active', { count: fmtNumber(s.active_keys) }));
    figures.reuse.set(s.reuse_share != null ? fmtPercent(s.reuse_share) : '–', t('overview.reuse_of'));
  }

  function renderModels(list) {
    const key = JSON.stringify(list.map((m) => [m.id, m.name, m.loaded]));
    if (key === modelsKey) return;
    modelsKey = key;
    const chosen = picker.value;
    setChildren(picker, list.length === 0
      ? el('option', { value: '' }, t('models.none'))
      : list.map((m) => el('option', { value: m.id }, m.loaded ? t('overview.option_loaded', { model: m.name }) : m.name)));
    const loaded = list.find((m) => m.loaded)?.id;
    picker.value = list.some((m) => m.id === chosen) ? chosen : (loaded ?? list[0]?.id ?? '');
  }

  function renderRequests(records) {
    const key = JSON.stringify(records);
    if (key === requestsKey) return;
    requestsKey = key;
    if (records.length === 0) {
      setChildren(requestsBody, el('p', { class: 'muted' }, t('overview.no_requests')));
      return;
    }
    const head = [t('overview.col_time'), t('overview.col_key'), t('overview.col_model'), t('overview.col_tokens'), t('overview.col_duration'), t('overview.col_result')];
    setChildren(requestsBody, el('table', { class: 'table' },
      el('thead', null, el('tr', null, head.map((text, i) => el('th', { class: i === 3 || i === 4 ? 'num' : null }, text)))),
      el('tbody', null, records.map((r) => {
        const tokens = r.prompt_tokens == null && r.completion_tokens == null ? null : (r.prompt_tokens ?? 0) + (r.completion_tokens ?? 0);
        return el('tr', null,
          el('td', { class: 'mono' }, fmtTime(r.time_millis)),
          el('td', null, callerText(r.caller, r.key_name)),
          el('td', null, r.model ?? '–'),
          el('td', {
            class: 'num',
            title: tokens == null ? null : t('overview.tokens_split', { prompt: fmtNumber(r.prompt_tokens ?? 0), completion: fmtNumber(r.completion_tokens ?? 0) }),
          }, tokens == null ? '–' : fmtNumber(tokens)),
          el('td', { class: 'num' }, fmtSeconds(r.duration_ms)),
          el('td', null,
            badge(outcomeText(r.outcome) + (r.error_code ? ' · ' + r.error_code : ''), r.outcome === 'ok' ? 'ok' : r.outcome === 'cancelled' ? 'muted' : 'danger'),
            r.reused_tokens > 0 ? el('span', { class: 'muted tiny after-badge' }, t('overview.reused')) : null));
      }))));
  }

  return {
    async refresh(s) {
      status = s;
      renderStatus(s);
      const [list, records] = await Promise.all([api('models'), api('requests')]);
      renderModels(list);
      renderRequests(records);
      updateButtons();
    },
  };
}

function figure(label) {
  const value = el('div', { class: 'figure-value' }, '–');
  const sub = el('div', { class: 'muted tiny' });
  return {
    node: el('div', { class: 'figure' }, el('div', { class: 'muted small' }, label), value, sub),
    set(v, s) {
      value.textContent = v;
      sub.textContent = s;
    },
  };
}
