// Chat: list of chats, model and system instruction, streamed answers as Markdown, text and PDF attachments.
// Chats stay in this browser (chatStore.js). Titles come from the first user message, never from a model request.
import { api, apiStream } from '../api.js';
import { confirmDialog, el, openDialog, setChildren, toast } from '../dom.js';
import { errorText, fmtNumber, t } from '../i18n.js';
import { renderMarkdown } from '../markdown.js';
import { ACCEPT, AttachmentError, MAX_BYTES, MAX_FILES, estimateTokens, messageContent, readAttachment } from '../attachments.js';
import * as store from '../chatStore.js';

export const title = () => t('nav.chat');

/** Warn above this share of the model's context, or above the fixed estimate when the context is unknown. */
const CONTEXT_SHARE = 0.9;
const UNKNOWN_CONTEXT_TOKENS = 6000;
const MAX_MB = MAX_BYTES / (1024 * 1024);

const sleep = (ms) => new Promise((resolve) => { setTimeout(resolve, ms); });

export function mount(root, ctx) {
  root.classList.add('page-chat');

  // Answers cut off by a reload or a closed page count as stopped.
  let chats = store.markInterrupted(store.loadChats());
  let current = chats[0] ?? addChat(null);
  let models = [];
  let modelsKey = null;
  let status = ctx.status();
  /** Attachments of the message being written: { name, text, tokens, reading }. */
  let pending = [];
  /** The running answer: { chat, answer, controller, id, waiting }. */
  let stream = null;
  /** Rendered nodes of each message, so a streamed answer updates only its own part. */
  let nodes = new WeakMap();
  let frame = 0;

  const listNode = el('ul', { class: 'chat-items' });
  const newButton = el('button', { type: 'button', class: 'btn btn-primary', onclick: startNewChat }, t('chat.new'));
  const titleNode = el('h1', { class: 'chat-title' });
  const renameButton = el('button', { type: 'button', class: 'btn btn-small', onclick: renameChat }, t('chat.rename'));
  const deleteButton = el('button', { type: 'button', class: 'btn btn-small btn-danger', onclick: deleteChat }, t('chat.delete'));
  const modelSelect = el('select', { id: 'chat-model', class: 'input chat-model', onchange: chooseModel });
  const systemButton = el('button', { type: 'button', class: 'btn btn-small', onclick: editSystem }, t('chat.system'));
  const systemLine = el('p', { class: 'chat-system muted small' });
  const storageBanner = el('p', { class: 'banner banner-warn chat-banner', hidden: store.persistent() }, t('chat.not_saved'));
  const log = el('div', { class: 'chat-log', role: 'log', 'aria-label': t('chat.history') });
  const chips = el('ul', { class: 'chips', 'aria-label': t('chat.attachments') });
  const fileInput = el('input', {
    type: 'file', multiple: true, accept: ACCEPT, class: 'offscreen', tabindex: '-1', 'aria-hidden': 'true',
    onchange: () => {
      addFiles(fileInput.files);
      fileInput.value = '';
    },
  });
  const attachButton = el('button', { type: 'button', class: 'btn chat-attach', onclick: () => fileInput.click() }, t('chat.attach'));
  const input = el('textarea', {
    id: 'chat-input', class: 'input chat-input', rows: '2', onkeydown: onKey, oninput: updateComposer,
  });
  const sendButton = el('button', { type: 'submit', class: 'btn btn-primary chat-send' }, t('chat.send'));
  const stopButton = el('button', { type: 'button', class: 'btn btn-danger chat-send', hidden: true, onclick: stop }, t('chat.stop'));
  const form = el('form', {
    class: 'chat-compose',
    onsubmit: (event) => {
      event.preventDefault();
      send();
    },
    ondragover: (event) => event.preventDefault(),
    ondrop: (event) => {
      event.preventDefault();
      if (event.dataTransfer?.files?.length) addFiles(event.dataTransfer.files);
    },
  },
  chips,
  el('div', { class: 'chat-compose-row' },
    el('label', { for: 'chat-input', class: 'sr-only' }, t('chat.message')),
    input, fileInput, attachButton, sendButton, stopButton));

  root.append(el('div', { class: 'chat' },
    el('aside', { class: 'chat-aside', 'aria-label': t('chat.list') },
      newButton,
      listNode,
      el('p', { class: 'tiny muted chat-note' }, t('chat.browser_only'))),
    el('section', { class: 'chat-main' },
      el('header', { class: 'chat-head' },
        titleNode,
        el('div', { class: 'row wrap chat-tools' },
          renameButton, deleteButton,
          el('label', { for: 'chat-model', class: 'label' }, t('chat.model')),
          modelSelect,
          systemButton)),
      systemLine,
      storageBanner,
      log,
      form,
      el('p', { class: 'tiny muted chat-hint' }, t('chat.hint', { max: MAX_FILES, mb: MAX_MB })))));

  window.addEventListener('storage', onStorage);
  // Closing or reloading the page stops a running answer, so it is saved as stopped rather than as a broken connection.
  window.addEventListener('beforeunload', stop);
  renderAll();

  // Chats

  function addChat(model) {
    const chat = store.newChat(model);
    chats.unshift(chat);
    return chat;
  }

  function save() {
    if (!store.saveChats(chats)) toast(t('chat.save_failed'), 'error');
  }

  function select(chat) {
    if (stream || chat === current) return;
    current = chat;
    pending = [];
    renderAll();
    input.focus();
  }

  function startNewChat() {
    if (stream) return;
    // An empty chat is reused instead of piling up empty ones.
    const empty = chats.find((c) => c.messages.length === 0);
    if (empty) {
      select(empty);
      input.focus();
      return;
    }
    current = addChat(null);
    pending = [];
    renderAll();
    input.focus();
  }

  async function renameChat() {
    const chat = current;
    const field = el('input', { id: 'chat-rename', class: 'input', maxlength: '40', value: chat.title || '' });
    const ok = await openDialog({
      title: t('chat.rename_title'),
      form: true,
      content: [el('label', { for: 'chat-rename', class: 'label' }, t('chat.title_label')), field],
      actions: [
        { label: t('common.cancel'), value: false },
        { label: t('common.save'), kind: 'primary', value: true, submit: true },
      ],
    });
    if (ok !== true) return;
    chat.title = store.titleFrom(field.value);
    save();
    renderList();
    renderHead();
  }

  async function deleteChat() {
    const chat = current;
    if (stream) return;
    const ok = await confirmDialog({
      title: t('chat.delete_title', { title: chat.title || t('chat.untitled') }),
      text: t('chat.delete_text'),
      confirmLabel: t('chat.delete'),
      danger: true,
    });
    if (!ok) return;
    chats = chats.filter((c) => c !== chat);
    save();
    current = chats[0] ?? addChat(null);
    pending = [];
    renderAll();
  }

  async function editSystem() {
    const chat = current;
    const field = el('textarea', { id: 'chat-system', class: 'input chat-system-input', rows: '6' });
    field.value = chat.system || '';
    const ok = await openDialog({
      title: t('chat.system_title'),
      form: true,
      content: [
        el('label', { for: 'chat-system', class: 'label' }, t('chat.system')),
        field,
        el('p', { class: 'muted small' }, t('chat.system_hint')),
      ],
      actions: [
        { label: t('common.cancel'), value: false },
        { label: t('common.save'), kind: 'primary', value: true },
      ],
    });
    if (ok !== true) return;
    chat.system = field.value.trim();
    save();
    renderHead();
  }

  function chooseModel() {
    current.model = modelSelect.value || null;
    save();
    updateComposer();
  }

  function onStorage(event) {
    // Another tab changed the chats: show its state, unless an answer is running here.
    if (event.key !== store.STORAGE_KEY || stream) return;
    chats = store.loadChats();
    current = chats.find((c) => c.id === current.id) ?? chats[0] ?? addChat(null);
    renderAll();
  }

  // Attachments

  function addFiles(fileList) {
    for (const file of [...fileList]) {
      if (pending.length >= MAX_FILES) {
        toast(t('chat.too_many_files', { max: MAX_FILES }), 'error');
        break;
      }
      const entry = { name: file.name, text: null, tokens: 0, reading: true };
      pending.push(entry);
      readAttachment(file)
        .then((read) => {
          entry.text = read.text;
          entry.tokens = read.tokens;
        })
        .catch((e) => {
          pending = pending.filter((p) => p !== entry);
          toast(attachmentErrorText(e, file.name), 'error');
        })
        .finally(() => {
          entry.reading = false;
          renderChips();
          updateComposer();
        });
    }
    renderChips();
    updateComposer();
  }

  function removeFile(entry) {
    pending = pending.filter((p) => p !== entry);
    renderChips();
    updateComposer();
    input.focus();
  }

  // Sending

  function onKey(event) {
    if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
      event.preventDefault();
      send();
    }
  }

  function canSend() {
    if (stream || pending.some((p) => p.reading)) return false;
    return input.value.trim() !== '' || pending.length > 0;
  }

  /** Context of the chosen model if it is the loaded one; otherwise unknown. */
  function contextLimit(model) {
    const known = status?.context_tokens;
    if (known != null && (!model || model === status?.model)) return { tokens: Math.floor(known * CONTEXT_SHARE), context: known };
    return { tokens: UNKNOWN_CONTEXT_TOKENS, context: null };
  }

  /** Sends what is in the composer. */
  async function send() {
    if (!canSend()) return;
    const text = input.value;
    const files = pending.filter((p) => p.text != null);
    const question = { role: 'user', content: messageContent(text, files), attachments: files.map((f) => ({ name: f.name, tokens: f.tokens })) };
    if (files.length > 0) question.text = text.trim();
    await ask(current, question, () => {
      input.value = '';
      pending = [];
    });
  }

  /** Sends an unanswered question again, as a new turn at the end of the chat. */
  async function resend(old) {
    if (stream) return;
    const chat = current;
    const question = { role: 'user', content: old.content, attachments: old.attachments || [] };
    if (old.text != null) question.text = old.text;
    await ask(chat, question, () => {
      chat.messages = chat.messages.filter((m) => m !== old);
    });
  }

  /**
   * Streams the answer to question. commit runs once the question is really sent (after a possible context warning).
   * If no text arrives (failure or stop), the question stays unanswered and is left out of later requests.
   */
  async function ask(chat, question, commit) {
    const model = modelSelect.value || chat.model || null;
    const messages = [...store.history(chat), { role: 'user', content: question.content }];

    const estimate = estimateTokens(messages.map((m) => m.content).join(''));
    const limit = contextLimit(model);
    if (estimate > limit.tokens) {
      const go = await confirmDialog({
        title: t('chat.context_title'),
        text: limit.context != null
          ? t('chat.context_text', { tokens: fmtNumber(estimate), context: fmtNumber(limit.context) })
          : t('chat.context_text_unknown', { tokens: fmtNumber(estimate) }),
        confirmLabel: t('chat.send_anyway'),
      });
      if (!go || stream || chat !== current) return;
    }

    commit();
    const answer = { role: 'assistant', content: '' };
    chat.messages.push(question, answer);
    if (!chat.title) {
      chat.title = store.titleFrom(store.shownText(question)) || store.titleFrom(question.attachments.map((a) => a.name).join(', '));
    }
    chat.model = model;
    chat.updatedAt = Date.now();
    chats = [chat, ...chats.filter((c) => c !== chat)];
    save();

    stream = { chat, answer, controller: new AbortController(), id: null, waiting: true };
    renderAll();
    scrollToEnd(true);
    // Another model is loaded first: poll soon so its loading state shows.
    if (model && model !== status?.model) setTimeout(ctx.refreshNow, 300);

    const body = { stream: true, messages };
    if (model) body.model = model;
    let finished = false;
    try {
      await apiStream('chat/completions', body, onChunk, stream.controller.signal);
      finished = true;
      // Marks the answer as complete; the figures follow from the request record.
      answer.stats = {};
    } catch (e) {
      // A TypeError from reading the body means the connection broke mid-answer.
      const error = e?.name === 'AbortError' ? null
        : e instanceof TypeError ? { code: 'network', status: 0 }
          : { code: e?.code ?? 'unknown', status: e?.status ?? null };
      if (answer.content) {
        if (error) answer.error = error;
        else answer.stopped = true;
      } else {
        chat.messages = chat.messages.filter((m) => m !== answer);
        question.unanswered = true;
        if (error) question.error = error;
      }
    }
    const id = stream.id;
    stream = null;
    chat.updatedAt = Date.now();
    save();
    if (question.unanswered) {
      if (chat === current) renderMessages();
    } else {
      renderAnswer(answer);
    }
    renderList();
    updateComposer();
    // The request may have loaded another model: update status and model list now, not at the next poll.
    ctx.refreshNow();
    if (finished) {
      const stats = await fetchStats(id);
      if (stats) {
        answer.stats = stats;
        save();
        renderAnswer(answer);
      }
    }
  }

  function onChunk(chunk) {
    if (!stream) return;
    if (!stream.id && chunk.id) stream.id = chunk.id;
    const delta = chunk.choices?.[0]?.delta?.content;
    if (!delta) return;
    stream.waiting = false;
    stream.answer.content += delta;
    if (!frame) {
      frame = requestAnimationFrame(() => {
        frame = 0;
        if (stream) renderAnswer(stream.answer);
      });
    }
  }

  function stop() {
    stream?.controller.abort();
  }

  /** Tokens, speed and reuse of a finished answer, from the server's record of the request. */
  async function fetchStats(id) {
    if (!id) return null;
    // The record is written as the request ends, which can be a moment after [DONE] arrived.
    for (let attempt = 0; attempt < 5; attempt++) {
      try {
        const record = await api(`requests/${encodeURIComponent(id)}`);
        const tokens = record.completion_tokens;
        if (tokens == null) return null;
        const seconds = record.duration_ms / 1000;
        return { tokens, tokens_per_second: seconds > 0 ? tokens / seconds : null, reused: record.reused_tokens > 0 };
      } catch (e) {
        if (e?.status !== 404) return null;
        await sleep(300);
      }
    }
    return null;
  }

  // Rendering

  function renderAll() {
    renderList();
    renderHead();
    renderModels();
    renderMessages();
    renderChips();
    updateComposer();
  }

  function renderList() {
    setChildren(listNode, chats.map((chat) => el('li', null,
      el('button', {
        type: 'button',
        class: 'chat-item',
        'aria-current': chat === current ? 'true' : null,
        disabled: Boolean(stream) && chat !== current,
        onclick: () => select(chat),
      }, chat.title || t('chat.untitled')))));
    newButton.disabled = Boolean(stream);
  }

  function renderHead() {
    titleNode.textContent = current.title || t('chat.untitled');
    systemLine.textContent = current.system ? t('chat.system_line', { text: current.system }) : '';
    systemLine.hidden = !current.system;
    systemButton.setAttribute('aria-pressed', current.system ? 'true' : 'false');
  }

  function modelName(id) {
    return models.find((m) => m.id === id)?.name ?? id;
  }

  function renderModels() {
    // The polled status is fresher than the model list, which is fetched only when the loaded model changes.
    const loaded = status?.model ?? models.find((m) => m.loaded)?.id ?? null;
    const options = models.map((m) => el('option', { value: m.id }, m.loaded ? t('overview.option_loaded', { model: m.name }) : m.name));
    // A chat keeps its model even if it is no longer installed; sending then reports that.
    if (current.model && !models.some((m) => m.id === current.model)) {
      options.push(el('option', { value: current.model }, t('chat.model_missing', { model: current.model })));
    }
    if (options.length === 0) options.push(el('option', { value: '' }, t('models.none')));
    setChildren(modelSelect, options);
    modelSelect.value = current.model ?? loaded ?? models[0]?.id ?? '';
    modelSelect.disabled = Boolean(stream) || models.length === 0;
  }

  function renderMessages() {
    nodes = new WeakMap();
    if (current.messages.length === 0) {
      setChildren(log, el('p', { class: 'muted chat-empty' }, t('chat.empty')));
      return;
    }
    setChildren(log, el('div', { class: 'chat-thread' }, current.messages.map(messageNode)));
    scrollToEnd(true);
  }

  function messageNode(message) {
    if (message.role === 'user') {
      const shown = store.shownText(message);
      return el('div', { class: ['msg', 'msg-user', message.unanswered ? 'msg-unanswered' : null] },
        shown ? el('div', { class: 'msg-text' }, shown) : null,
        (message.attachments || []).length > 0
          ? el('ul', { class: 'chips chips-sent', 'aria-label': t('chat.attachments') },
            message.attachments.map((a) => chip(a.name, t('chat.tokens_estimate', { tokens: fmtNumber(a.tokens) }))))
          : null,
        message.unanswered ? el('div', { class: 'msg-unanswered-row' },
          el('span', { class: 'tiny msg-error' }, [message.error ? errorText(message.error) : t('chat.stopped'), t('chat.not_answered')].join(' · ')),
          el('button', {
            type: 'button', class: 'btn btn-small msg-resend', disabled: Boolean(stream), onclick: () => resend(message),
          }, t('chat.resend'))) : null);
    }
    const body = el('div', { class: 'msg-body md' });
    const meta = el('div', { class: 'msg-meta tiny muted' });
    nodes.set(message, { body, meta });
    const node = el('div', { class: 'msg msg-assistant' }, body, meta);
    fillAnswer(message, body, meta);
    return node;
  }

  /** Updates one answer in place (streaming, end of stream, stats). */
  function renderAnswer(message) {
    const parts = nodes.get(message);
    if (!parts) return;
    const follow = nearEnd();
    fillAnswer(message, parts.body, parts.meta);
    if (follow) scrollToEnd(false);
  }

  function fillAnswer(message, body, meta) {
    if (message.content) renderMarkdown(body, message.content);
    else body.replaceChildren();
    body.hidden = !message.content;
    const running = stream?.answer === message;
    meta.classList.toggle('msg-error', Boolean(message.error));
    if (running) {
      setChildren(meta, el('span', { class: 'live-dot', 'aria-hidden': 'true' }), runningText());
    } else if (message.error) {
      setChildren(meta, errorText(message.error));
    } else if (message.stopped) {
      setChildren(meta, t('chat.stopped'));
    } else if (message.stats?.tokens != null) {
      setChildren(meta, [
        t('chat.stats_tokens', { tokens: fmtNumber(message.stats.tokens) }),
        message.stats.tokens_per_second != null ? t('chat.stats_speed', { value: fmtNumber(message.stats.tokens_per_second, 1) }) : null,
        message.stats.reused ? t('chat.stats_reused') : null,
      ].filter(Boolean).join(' · '));
    } else {
      meta.replaceChildren();
    }
  }

  function runningText() {
    if (stream?.waiting && status?.loading) return t('chat.loading_model', { model: modelName(status.loading) });
    return t('chat.running');
  }

  function chip(name, detail, onRemove) {
    return el('li', { class: 'chip' },
      el('span', { class: 'chip-name' }, name),
      el('span', { class: 'chip-detail muted' }, detail),
      onRemove ? el('button', {
        type: 'button', class: 'chip-remove', 'aria-label': t('chat.remove_file', { name }), onclick: onRemove,
      }, '×') : null);
  }

  function renderChips() {
    setChildren(chips, pending.map((p) => chip(p.name,
      p.reading ? t('chat.reading') : t('chat.tokens_estimate', { tokens: fmtNumber(p.tokens) }),
      () => removeFile(p))));
    chips.hidden = pending.length === 0;
  }

  function updateComposer() {
    const running = Boolean(stream);
    sendButton.hidden = running;
    stopButton.hidden = !running;
    sendButton.disabled = !canSend();
    attachButton.disabled = running;
    deleteButton.disabled = running;
    for (const button of log.querySelectorAll('.msg-resend')) button.disabled = running;
    log.setAttribute('aria-busy', running ? 'true' : 'false');
    modelSelect.disabled = running || models.length === 0;
    const model = modelSelect.value ? modelName(modelSelect.value) : null;
    input.placeholder = model ? t('chat.placeholder_model', { model }) : t('chat.message');
  }

  function nearEnd() {
    return log.scrollHeight - log.scrollTop - log.clientHeight < 80;
  }

  function scrollToEnd(force) {
    if (force || nearEnd()) log.scrollTop = log.scrollHeight;
  }

  return {
    async refresh(s) {
      status = s;
      const key = `${s.model ?? ''}|${s.loading ?? ''}`;
      if (key !== modelsKey) {
        models = await api('models');
        modelsKey = key;
        renderModels();
        updateComposer();
      }
      if (stream?.waiting) renderAnswer(stream.answer);
    },
    unmount() {
      window.removeEventListener('storage', onStorage);
      window.removeEventListener('beforeunload', stop);
      cancelAnimationFrame(frame);
      // Leaving the page stops a running answer; it is kept as stopped.
      stream?.controller.abort();
      root.classList.remove('page-chat');
    },
  };
}

function attachmentErrorText(error, name) {
  if (!(error instanceof AttachmentError)) return t('chat.file_unreadable', { name });
  switch (error.code) {
    case 'too_large': return t('chat.file_too_large', { name, mb: MAX_MB });
    case 'unsupported': return t('chat.file_unsupported', { name });
    case 'not_text': return t('chat.file_not_text', { name });
    case 'no_text_layer': return t('chat.file_no_text_layer', { name });
    case 'pdf_locked': return t('chat.file_locked', { name });
    default: return t('chat.file_unreadable', { name });
  }
}
