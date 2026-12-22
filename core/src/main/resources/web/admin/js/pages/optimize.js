// Engine optimization: pick a model, start, progress, cancel, and the result as the app shows it.
import { api } from '../api.js';
import { el, meter, pageHeader, setChildren, setMeter, toast } from '../dom.js';
import { errorText, fmtNumber, t } from '../i18n.js';

export const title = () => t('nav.optimize');

/** Same yardstick as the app (OptimizationRules.kt): 1500 tokens read, 300 written. */
const REFERENCE_PROMPT_TOKENS = 1500;
const REFERENCE_ANSWER_TOKENS = 300;

export function mount(root) {
  const picker = el('select', { id: 'opt-model', class: 'input' });
  const startButton = el('button', { type: 'button', class: 'btn btn-primary', onclick: start }, t('opt.start'));
  const cancelButton = el('button', { type: 'button', class: 'btn btn-danger', onclick: cancel, hidden: true }, t('common.cancel'));
  const progressText = el('p', { class: 'strong', hidden: true });
  const progressBar = meter(null, t('opt.progress_label'));
  progressBar.hidden = true;
  const result = el('div', { class: 'stack' });

  root.append(
    pageHeader(t('opt.title')),
    el('p', { class: 'lead' }, t('opt.hint')),
    el('p', { class: 'banner banner-warn' }, t('opt.pause_warning')),
    el('section', { class: 'card stack' },
      el('div', { class: 'field' }, el('label', { for: 'opt-model', class: 'label' }, t('opt.model')), picker),
      el('div', { class: 'row wrap' }, startButton, cancelButton),
      progressText,
      progressBar),
    el('section', { class: 'card stack' }, el('h2', null, t('opt.result')), result),
  );

  let modelsKey = '';
  let resultKey = '';
  let running = false;
  let busy = false;
  let hasModels = false;

  function updateButtons() {
    startButton.hidden = running;
    cancelButton.hidden = !running;
    startButton.disabled = busy || !hasModels;
    cancelButton.disabled = busy;
  }

  async function start() {
    busy = true;
    updateButtons();
    try {
      render(await api('optimize', { method: 'POST', body: { model_id: picker.value || null } }));
    } catch (e) {
      if (e.status === 409) toast(t('opt.not_started'), 'error');
      else if (e.status !== 401) toast(errorText(e), 'error');
    } finally {
      busy = false;
      updateButtons();
    }
  }

  async function cancel() {
    busy = true;
    updateButtons();
    try {
      await api('optimize/cancel', { method: 'POST' });
      render(await api('optimize'));
    } catch (e) {
      if (e.status !== 401) toast(errorText(e), 'error');
    } finally {
      busy = false;
      updateButtons();
    }
  }

  function renderModels(list, loadedId) {
    const key = JSON.stringify(list.map((m) => [m.id, m.name, m.profiled]));
    hasModels = list.length > 0;
    if (key === modelsKey) return;
    modelsKey = key;
    const chosen = picker.value;
    setChildren(picker, list.length === 0
      ? el('option', { value: '' }, t('models.none'))
      : list.map((m) => el('option', { value: m.id }, m.profiled ? t('opt.model_measured', { model: m.name }) : m.name)));
    picker.value = list.some((m) => m.id === chosen) ? chosen : (loadedId ?? list[0]?.id ?? '');
  }

  function render(state) {
    running = state.running;
    picker.disabled = running;
    progressText.hidden = !running;
    progressBar.hidden = !running;
    if (running) {
      const p = parseProgress(state.progress);
      progressText.textContent = [state.model_id, p.text].filter(Boolean).join(' · ');
      setMeter(progressBar, p.fraction);
    }
    updateButtons();
    const key = JSON.stringify(state.result ?? null);
    if (key === resultKey) return;
    resultKey = key;
    setChildren(result, state.result ? measurement(state.result) : el('p', { class: 'muted' }, t('opt.no_result')));
  }

  return {
    async refresh(s) {
      const [list, state] = await Promise.all([api('models'), api('optimize')]);
      renderModels(list, s.model);
      render(state);
    },
  };
}

/** The server's English progress line ("Candidate 2 of 6: CPU, 4 threads" or "Starting") in the page's language. */
function parseProgress(progress) {
  const m = /^Candidate (\d+) of (\d+): (\w+)(?:, (\d+) threads)?$/.exec(progress || '');
  if (!m) return { text: progress === 'Starting' || !progress ? t('opt.starting') : progress, fraction: null };
  const candidate = m[3] === 'CPU' && m[4] ? t('opt.candidate_cpu', { threads: m[4] }) : m[3];
  return { text: t('opt.running', { index: m[1], total: m[2], candidate }), fraction: Number(m[1]) / Math.max(1, Number(m[2])) };
}

/** Result as in the app's profile card: one block per candidate, winner in bold, winner line and options. */
function measurement(r) {
  const choice = r.choice ?? null;
  const optionTexts = choice ? [
    choice.speculativeDecoding ? (choice.speculativeAdaptive ? t('opt.winner_speculative_adaptive') : t('opt.winner_speculative_on')) : null,
    choice.ynnpack ? t('opt.winner_ynnpack_on') : null,
  ].filter(Boolean) : [];
  return [
    el('div', { class: 'label' }, r.measuredOn ? t('opt.measured', { model: r.modelName, date: r.measuredOn }) : r.modelName),
    el('ul', { class: 'candidates' }, (r.candidates || []).map((c) => {
      const metrics = [
        c.loadMs != null ? t('opt.metric_load', { value: fmtNumber(c.loadMs / 1000, 1) }) : null,
        c.prefillTps != null ? t('opt.metric_prefill', { value: fmtNumber(c.prefillTps, 1) }) : null,
        c.decodeTps != null ? t('opt.metric_decode', { value: fmtNumber(c.decodeTps, 1) }) : null,
        c.memoryMb != null ? t('opt.metric_memory', { value: fmtNumber(c.memoryMb) }) : null,
        typicalSeconds(c) != null ? t('opt.metric_typical', { value: fmtNumber(typicalSeconds(c), 1) }) : null,
      ].filter(Boolean);
      const detail = errorDetail(c.error);
      return el('li', { class: isWinner(c, choice) ? 'candidate winner' : 'candidate' },
        el('div', null, t('opt.row_title', { candidate: candidateLabel(c), outcome: outcomeLabel(c.outcome) })),
        metrics.length ? el('div', { class: 'muted small' }, metrics.join(' · ')) : null,
        detail ? el('div', { class: 'muted small' }, detail) : null);
    })),
    choice ? el('p', { class: 'strong' }, winnerText(choice)) : null,
    optionTexts.length ? el('p', { class: 'muted small' }, optionTexts.join(' · ')) : null,
    r.refinementSkipped ? el('p', { class: 'muted small' }, t('opt.options_not_tested')) : null,
  ];
}

function typicalSeconds(c) {
  const prefill = c.longPrefillTps > 0 ? c.longPrefillTps : c.prefillTps;
  if (c.outcome !== 'OK' || !(prefill > 0) || !(c.decodeTps > 0)) return null;
  // Like typicalRequestSeconds in the server: the mean of the times for prose and code.
  const prose = REFERENCE_ANSWER_TOKENS / c.decodeTps;
  const write = c.codeDecodeTps > 0 ? (prose + REFERENCE_ANSWER_TOKENS / c.codeDecodeTps) / 2 : prose;
  return REFERENCE_PROMPT_TOKENS / prefill + write;
}

function isWinner(c, choice) {
  return choice != null && c.accelerator === choice.accelerator &&
    (c.accelerator !== 'CPU' || c.cpuThreads === choice.cpuThreads) &&
    Boolean(c.speculativeDecoding) === Boolean(choice.speculativeDecoding) &&
    Boolean(c.speculativeAdaptive) === Boolean(choice.speculativeAdaptive) &&
    Boolean(c.ynnpack) === Boolean(choice.ynnpack);
}

function candidateLabel(c) {
  let label = c.accelerator === 'CPU' && c.cpuThreads != null ? t('opt.candidate_cpu', { threads: c.cpuThreads }) : c.accelerator;
  if (c.speculativeDecoding) label = t('opt.with_option', { label, option: c.speculativeAdaptive ? t('opt.candidate_speculative_adaptive') : t('opt.candidate_speculative') });
  if (c.ynnpack) label = t('opt.with_option', { label, option: 'YNNPACK' });
  return label;
}

function outcomeLabel(outcome) {
  switch (outcome) {
    case 'OK': return t('opt.outcome_ok');
    case 'FAILED': return t('opt.outcome_failed');
    case 'OUT_OF_MEMORY': return t('opt.outcome_oom');
    case 'UNAVAILABLE': return t('opt.outcome_unavailable');
    default: return String(outcome);
  }
}

/** Known error codes translated, anything else (engine text) unchanged. */
function errorDetail(error) {
  const text = (error || '').trim();
  if (!text) return null;
  if (text === 'gpu_unavailable') return t('opt.error_gpu_unavailable');
  if (text === 'npu_libraries_missing') return t('opt.error_npu_libraries_missing');
  if (text === 'too_few_tokens') return t('opt.error_too_few_tokens');
  let m = /^insufficient_memory: (\d+) MiB required, (\d+) MiB free$/.exec(text);
  if (m) return t('opt.error_insufficient_memory', { required: m[1], free: m[2] });
  m = /^too_few_tokens: (\d+) tokens$/.exec(text);
  if (m) return t('opt.error_too_few_tokens_count', { tokens: m[1] });
  return text;
}

function winnerText(choice) {
  const factor = Number(choice.memoryFactor).toFixed(2);
  return choice.accelerator === 'CPU'
    ? t('opt.winner_cpu', { threads: choice.cpuThreads, factor })
    : t('opt.winner_other', { accelerator: choice.accelerator, factor });
}
