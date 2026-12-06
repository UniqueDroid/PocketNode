// Models: list with size, source, profile state and an image marker for vision models; load, unload and the load progress.
import { api } from '../api.js';
import { badge, el, loadAnywayNotice, meter, pageHeader, setChildren, toast } from '../dom.js';
import { errorText, fmtBytes, sourceText, t } from '../i18n.js';

export const title = () => t('nav.models');

export function mount(root, ctx) {
  const body = el('div', { class: 'table-wrap' });
  const notice = el('div', { class: 'stack' });
  root.append(
    pageHeader(t('nav.models')),
    el('p', { class: 'lead' }, t('models.lead')),
    notice,
    el('section', { class: 'card' }, body),
  );

  let models = null;
  let status = null;
  let busy = false;
  let renderedKey = '';

  /** Loads a model; a refusal for lack of memory shows a notice that offers to load it anyway. */
  function load(id, force = false) {
    return act(() => api(`models/${encodeURIComponent(id)}/load`, { method: 'POST', body: force ? { force: true } : undefined }),
      (e) => loadAnywayNotice(e, () => load(id, true)));
  }

  async function act(call, noticeFor = () => null) {
    busy = true;
    setChildren(notice);
    render(true);
    // A load takes a while: poll at once so the progress shows, not only after the next 2 s tick.
    const early = setTimeout(ctx.refreshNow, 300);
    try {
      await call();
    } catch (e) {
      const shown = e.status !== 401 ? noticeFor(e) : null;
      if (shown) setChildren(notice, shown);
      else if (e.status !== 401) toast(errorText(e), 'error');
    } finally {
      clearTimeout(early);
      busy = false;
      render(true);
      ctx.refreshNow();
    }
  }

  function render(force = false) {
    if (!models) return;
    const loading = status?.loading ?? null;
    const progress = loading && status.load_progress != null ? Math.round(status.load_progress * 50) : null;
    const key = JSON.stringify([models, loading, progress, busy]);
    if (!force && key === renderedKey) return;
    renderedKey = key;
    if (models.length === 0) {
      setChildren(body, el('p', { class: 'muted' }, t('models.empty')));
      return;
    }
    setChildren(body, el('table', { class: 'table' },
      el('thead', null, el('tr', null,
        el('th', null, t('models.col_name')),
        el('th', { class: 'num' }, t('models.col_size')),
        el('th', null, t('models.col_source')),
        el('th', null, t('models.col_profile')),
        el('th', null, t('models.col_state')),
        el('th', null, el('span', { class: 'sr-only' }, t('common.actions'))))),
      el('tbody', null, models.map((m) => {
        const isLoading = loading === m.id;
        return el('tr', null,
          el('td', { class: 'strong break' },
            m.name,
            m.vision ? el('span', { class: 'after-badge', title: t('models.vision_title') }, badge(t('models.vision'), 'muted')) : null,
            m.name !== m.id ? el('div', { class: 'muted tiny mono' }, m.id) : null),
          el('td', { class: 'num nowrap' }, fmtBytes(m.size_bytes)),
          el('td', null, sourceText(m.source)),
          el('td', null, m.profiled ? t('models.profiled') : t('models.not_profiled')),
          el('td', null,
            m.loaded ? badge(t('models.loaded'), 'ok') : null,
            isLoading ? [badge(t('models.loading'), 'warn'), meter(status.load_progress ?? null, t('overview.load_label'))] : null),
          el('td', { class: 'actions' },
            m.loaded
              ? el('button', { type: 'button', class: 'btn btn-small', disabled: busy || Boolean(loading), onclick: () => act(() => api('unload', { method: 'POST' })) }, t('models.unload'))
              : el('button', {
                type: 'button',
                class: 'btn btn-small btn-primary',
                disabled: busy || Boolean(loading),
                onclick: () => load(m.id),
              }, t('models.load'))));
      }))));
  }

  return {
    async refresh(s) {
      status = s;
      models = await api('models');
      render();
    },
  };
}
