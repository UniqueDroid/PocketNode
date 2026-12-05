// Chat: list of chats, model and system instruction, streamed answers as Markdown, text and PDF attachments, images.
// Chats stay in this browser (chatStore.js), their images in IndexedDB (imageStore.js). Titles come from the first
// user message, never from a model request.
import { api, apiStream } from '../api.js';
import { confirmDialog, el, openDialog, setChildren, toast } from '../dom.js';
import { errorText, fmtNumber, t } from '../i18n.js';
import { renderMarkdown } from '../markdown.js';
import { ACCEPT, AttachmentError, MAX_BYTES, MAX_FILES, estimateTokens, messageContent, readAttachment } from '../attachments.js';
import { IMAGE_ACCEPT, ImageError, MAX_IMAGES, dataUrl, imageFiles, isImage, prepareImage } from '../images.js';
import * as imageStore from '../imageStore.js';
import * as store from '../chatStore.js';

export const title = () => t('nav.chat');

/** Warn above this share of the model's context, or above the fixed estimate when the context is unknown. */
const CONTEXT_SHARE = 0.9;
const UNKNOWN_CONTEXT_TOKENS = 6000;
const MAX_MB = MAX_BYTES / (1024 * 1024);
/** Rough token cost of one image for the context warning (Gemma reads an image as a few hundred tokens). */
const IMAGE_TOKENS = 260;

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
  /** Images of the message being written: { name, reading, blob, mime, sha256, url }. */
  let pendingImages = [];
  /** Object URLs of the thumbnails in the conversation; revoked when it is drawn again or the page is left. */
  let thumbUrls = new Set();
  /** True while a request is being put together (images read from storage), before the answer starts. */
  let preparing = false;
  /** Counts conversation renders; a thumbnail loaded for an older render (or after unmount) is not shown. */
  let renderGeneration = 0;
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
  const imageInput = el('input', {
    type: 'file', multiple: true, accept: IMAGE_ACCEPT, class: 'offscreen', tabindex: '-1', 'aria-hidden': 'true',
    onchange: () => {
      addImages([...imageInput.files]);
      imageInput.value = '';
    },
  });
  const imageButton = el('button', {
    type: 'button', class: 'btn chat-attach', 'aria-describedby': 'chat-vision-hint', onclick: () => imageInput.click(),
  }, t('chat.add_image'));
  const visionHint = el('p', { id: 'chat-vision-hint', class: 'small chat-vision-hint', role: 'status', hidden: true });
  const imageBanner = el('p', { class: 'banner banner-warn chat-banner', hidden: true }, t('chat.images_not_saved'));
  const input = el('textarea', {
    id: 'chat-input', class: 'input chat-input', rows: '2', onkeydown: onKey, oninput: updateComposer, onpaste: onPaste,
  });
  const sendButton = el('button', { type: 'submit', class: 'btn btn-primary chat-send' }, t('chat.send'));
  const stopButton = el('button', { type: 'button', class: 'btn btn-danger chat-send', hidden: true, onclick: stop }, t('chat.stop'));
  const form = el('form', {
    class: 'chat-compose',
    onsubmit: (event) => {
      event.preventDefault();
      send();
    },
  },
  chips,
  visionHint,
  el('div', { class: 'chat-compose-row' },
    el('label', { for: 'chat-input', class: 'sr-only' }, t('chat.message')),
    input, fileInput, attachButton, imageInput, imageButton, sendButton, stopButton));

  root.append(el('div', { class: 'chat' },
    el('aside', { class: 'chat-aside', 'aria-label': t('chat.list') },
      newButton,
      listNode,
      el('p', { class: 'tiny muted chat-note' }, t('chat.browser_only'))),
    el('section', { class: 'chat-main', ondragover: onDragOver, ondrop: onDrop },
      el('header', { class: 'chat-head' },
        titleNode,
        el('div', { class: 'row wrap chat-tools' },
          renameButton, deleteButton,
          el('label', { for: 'chat-model', class: 'label' }, t('chat.model')),
          modelSelect,
          systemButton)),
      systemLine,
      storageBanner,
      imageBanner,
      log,
      form,
      el('p', { class: 'tiny muted chat-hint' },
        t('chat.hint', { max: MAX_FILES, mb: MAX_MB }), ' ', t('chat.image_hint', { max: MAX_IMAGES })))));

  window.addEventListener('storage', onStorage);
  // Closing or reloading the page stops a running answer, so it is saved as stopped rather than as a broken connection.
  window.addEventListener('beforeunload', stop);
  renderAll();
  imageStore.persistent().then((ok) => { if (!ok) imageBanner.hidden = false; });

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
    if (stream || preparing || chat === current) return;
    current = chat;
    clearComposerFiles();
    renderAll();
    input.focus();
  }

  function startNewChat() {
    if (stream || preparing) return;
    // An empty chat is reused instead of piling up empty ones.
    const empty = chats.find((c) => c.messages.length === 0);
    if (empty) {
      select(empty);
      input.focus();
      return;
    }
    current = addChat(null);
    clearComposerFiles();
    renderAll();
    input.focus();
  }

  /** Opens a new (or the empty) chat with the same model and keeps what is in the composer. */
  function moveComposerToNewChat() {
    if (stream || preparing) return;
    const model = modelSelect.value || current.model || null;
    current = chats.find((c) => c.messages.length === 0) ?? addChat(model);
    current.model = model;
    save();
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
    // Images only this chat used go too; one sent in another chat as well stays.
    const used = store.usedImages(chats);
    imageStore.deleteImages([...new Set(chat.messages.flatMap(store.imagesOf))].filter((hash) => !used.has(hash)));
    current = chats[0] ?? addChat(null);
    clearComposerFiles();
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

  /** Text and PDF files become attachments, images go to addImages. */
  function addFiles(fileList) {
    const images = [...fileList].filter(isImage);
    if (images.length > 0) addImages(images);
    for (const file of [...fileList].filter((f) => !isImage(f))) {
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

  // Images

  /** Whether the chosen model reads images: true or false from the model list, null while that is unknown. */
  function selectedVision() {
    const model = models.find((m) => m.id === modelSelect.value);
    return model ? model.vision === true : null;
  }

  function addImages(files) {
    if (files.length === 0) return;
    if (selectedVision() === false) {
      toast(t('chat.no_vision', { model: modelName(modelSelect.value) }), 'error');
      return;
    }
    for (const file of files) {
      if (pendingImages.length >= MAX_IMAGES) {
        toast(t('chat.too_many_images_message', { max: MAX_IMAGES }), 'error');
        break;
      }
      const entry = { name: file.name || t('chat.image'), reading: true, blob: null, mime: null, sha256: null, url: null };
      pendingImages.push(entry);
      prepareImage(file)
        .then((image) => {
          // Removed while it was being read.
          if (!pendingImages.includes(entry)) return;
          entry.blob = image.blob;
          entry.mime = image.mime;
          entry.sha256 = image.sha256;
          entry.url = URL.createObjectURL(image.blob);
        })
        .catch((e) => {
          pendingImages = pendingImages.filter((p) => p !== entry);
          toast(imageErrorText(e, entry.name), 'error');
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

  function removeImage(entry) {
    if (entry.url) URL.revokeObjectURL(entry.url);
    pendingImages = pendingImages.filter((p) => p !== entry);
    renderChips();
    updateComposer();
    input.focus();
  }

  /** Empties the composer's files and images (not its text). */
  function clearComposerFiles() {
    for (const entry of pendingImages) if (entry.url) URL.revokeObjectURL(entry.url);
    pending = [];
    pendingImages = [];
  }

  /**
   * A pasted image (a clipboard with an image and no text) becomes an image chip. A clipboard with text, such as a
   * copied part of a web page with pictures in it, pastes as text only.
   */
  function onPaste(event) {
    if ([...(event.clipboardData?.types || [])].includes('text/plain')) return;
    const files = imageFiles(event.clipboardData);
    if (files.length === 0) return;
    event.preventDefault();
    addImages(files);
  }

  function onDragOver(event) {
    if (!event.dataTransfer?.types?.includes('Files')) return;
    event.preventDefault();
    event.dataTransfer.dropEffect = stream ? 'none' : 'copy';
  }

  function onDrop(event) {
    if (!event.dataTransfer?.files?.length) return;
    event.preventDefault();
    if (stream) return;
    addFiles(event.dataTransfer.files);
  }

  /** Images in the chat's history that go out with the next request. */
  function historyImageCount(chat) {
    return store.history(chat).reduce((n, m) => n + (m.images?.length ?? 0), 0);
  }

  /** Why images cannot go to the chosen model right now, or null. */
  function visionProblem() {
    if (selectedVision() !== false) return null;
    const model = modelName(modelSelect.value);
    if (historyImageCount(current) > 0) return t('chat.history_images_no_vision', { model });
    if (pendingImages.length > 0) return t('chat.no_vision', { model });
    return null;
  }

  /** Keeps the new images in IndexedDB (or for this session); shows the notice when they cannot be kept. */
  async function keepImages(images) {
    const results = await Promise.all(images.map((i) => imageStore.putImage(i.sha256, i.blob, i.mime)));
    if (results.includes(false)) imageBanner.hidden = false;
  }

  /** The request's messages: images as data URLs from the exact stored bytes, before the text of their message. */
  async function requestMessages(messages, blobs) {
    const urls = new Map();
    const result = [];
    for (const m of messages) {
      if (!m.images) {
        result.push({ role: m.role, content: m.content });
        continue;
      }
      const parts = [];
      for (const hash of m.images) {
        if (!urls.has(hash)) {
          const blob = blobs.get(hash) ?? (await imageStore.getImage(hash))?.blob;
          if (!blob) throw new ImageError('missing', hash);
          urls.set(hash, await dataUrl(blob));
        }
        parts.push({ type: 'image_url', image_url: { url: urls.get(hash) } });
      }
      if (m.content) parts.push({ type: 'text', text: m.content });
      result.push({ role: m.role, content: parts });
    }
    return result;
  }

  /** The request would carry more images than the server takes. Offers a new chat for what is in the composer. */
  async function tooManyImages(total, earlier, offerNewChat) {
    const choice = await openDialog({
      title: t('chat.too_many_images_title'),
      content: [el('p', null, t('chat.too_many_images_text', { max: MAX_IMAGES, history: earlier, total }))],
      actions: [
        { label: t('common.cancel'), value: false },
        offerNewChat ? { label: t('chat.new'), kind: 'primary', value: 'new' } : null,
      ].filter(Boolean),
    });
    if (choice === 'new') moveComposerToNewChat();
  }

  function enlarge(image) {
    openDialog({
      title: image.alt,
      wide: true,
      content: [el('img', { class: 'dialog-image', src: image.src, alt: image.alt })],
      actions: [{ label: t('common.close'), kind: 'primary', value: null }],
    });
  }

  /** A thumbnail of a sent image; opens large on click. Shows a note when this browser no longer has the image. */
  function thumbnail(hash, index) {
    const alt = t('chat.image_n', { n: index + 1 });
    const image = el('img', { class: 'msg-thumb', alt });
    const generation = renderGeneration;
    const button = el('button', {
      type: 'button', class: 'msg-thumb-button', 'aria-label': t('chat.image_enlarge', { n: index + 1 }), onclick: () => enlarge(image),
    }, image);
    imageStore.getImage(hash).then((record) => {
      // Drawn again or page left meanwhile: no object URL that nobody would revoke.
      if (generation !== renderGeneration) return;
      if (!record) {
        button.replaceWith(el('span', { class: 'msg-thumb-missing tiny' }, t('chat.image_gone')));
        return;
      }
      const url = URL.createObjectURL(record.blob);
      thumbUrls.add(url);
      image.src = url;
    });
    return button;
  }

  function revokeThumbnails() {
    for (const url of thumbUrls) URL.revokeObjectURL(url);
    thumbUrls = new Set();
  }

  // Sending

  function onKey(event) {
    if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
      event.preventDefault();
      send();
    }
  }

  function canSend() {
    if (stream || preparing || pending.some((p) => p.reading) || pendingImages.some((p) => p.reading)) return false;
    if (visionProblem()) return false;
    return input.value.trim() !== '' || pending.length > 0 || pendingImages.length > 0;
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
    const images = pendingImages.filter((p) => p.blob);
    const question = { role: 'user', content: messageContent(text, files), attachments: files.map((f) => ({ name: f.name, tokens: f.tokens })) };
    if (files.length > 0) question.text = text.trim();
    if (images.length > 0) question.images = images.map((i) => i.sha256);
    const blobs = new Map(images.map((i) => [i.sha256, i.blob]));
    await ask(current, question, () => {
      input.value = '';
      clearComposerFiles();
      keepImages(images);
    }, { blobs, offerNewChat: true });
  }

  /** Sends an unanswered question again, as a new turn at the end of the chat. */
  async function resend(old) {
    if (stream || preparing) return;
    const chat = current;
    const question = { role: 'user', content: old.content, attachments: old.attachments || [] };
    if (old.text != null) question.text = old.text;
    const images = store.imagesOf(old);
    if (images.length > 0) question.images = images;
    await ask(chat, question, () => {
      chat.messages = chat.messages.filter((m) => m !== old);
    });
  }

  /**
   * Streams the answer to question. commit runs once the question is really sent (after a possible context warning).
   * If no text arrives (failure or stop), the question stays unanswered and is left out of later requests.
   * blobs: the bytes of the question's new images by hash (the others are read from the image store).
   * offerNewChat: the too-many-images dialog may move the composer to a new chat.
   */
  async function ask(chat, question, commit, { blobs = new Map(), offerNewChat = false } = {}) {
    const model = modelSelect.value || chat.model || null;
    const earlier = store.history(chat);
    const messages = [...earlier, question.images ? { role: 'user', content: question.content, images: question.images } : { role: 'user', content: question.content }];

    // The server counts the images of the whole request, history included.
    const earlierImages = earlier.reduce((n, m) => n + (m.images?.length ?? 0), 0);
    const imageCount = earlierImages + (question.images?.length ?? 0);
    if (imageCount > MAX_IMAGES) {
      await tooManyImages(imageCount, earlierImages, offerNewChat && earlierImages > 0);
      return;
    }

    const estimate = estimateTokens(messages.map((m) => m.content).join('')) + imageCount * IMAGE_TOKENS;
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

    let wire;
    preparing = true;
    updateComposer();
    try {
      wire = await requestMessages(messages, blobs);
    } catch {
      toast(t('chat.image_missing'), 'error');
      return;
    } finally {
      preparing = false;
      updateComposer();
    }
    if (stream || chat !== current) {
      // Another tab changed the chats while the request was put together; the composer keeps the message.
      toast(t('chat.not_sent_changed'), 'error');
      return;
    }

    commit();
    const answer = { role: 'assistant', content: '' };
    chat.messages.push(question, answer);
    if (!chat.title) {
      chat.title = store.titleFrom(store.shownText(question)) || store.titleFrom(question.attachments.map((a) => a.name).join(', '))
        || (question.images ? t('chat.image') : '');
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

    const body = { stream: true, messages: wire };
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
    const options = models.map((m) => {
      const name = m.vision ? t('chat.option_vision', { model: m.name }) : m.name;
      return el('option', { value: m.id }, m.loaded ? t('overview.option_loaded', { model: name }) : name);
    });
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
    renderGeneration++;
    revokeThumbnails();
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
      const images = store.imagesOf(message);
      return el('div', { class: ['msg', 'msg-user', message.unanswered ? 'msg-unanswered' : null] },
        images.length > 0 ? el('div', { class: 'msg-images' }, images.map(thumbnail)) : null,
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

  function imageChip(entry) {
    return el('li', { class: 'chip chip-image' },
      entry.url
        ? el('img', { class: 'chip-thumb', src: entry.url, alt: '' })
        : el('span', { class: 'chip-thumb chip-thumb-empty', 'aria-hidden': 'true' }),
      el('span', { class: 'chip-name' }, entry.name),
      entry.reading ? el('span', { class: 'chip-detail muted' }, t('chat.reading')) : null,
      el('button', {
        type: 'button', class: 'chip-remove', 'aria-label': t('chat.remove_file', { name: entry.name }), onclick: () => removeImage(entry),
      }, '×'));
  }

  function renderChips() {
    setChildren(chips,
      pendingImages.map(imageChip),
      pending.map((p) => chip(p.name,
        p.reading ? t('chat.reading') : t('chat.tokens_estimate', { tokens: fmtNumber(p.tokens) }),
        () => removeFile(p))));
    chips.hidden = pending.length === 0 && pendingImages.length === 0;
  }

  function updateComposer() {
    const running = Boolean(stream);
    sendButton.hidden = running;
    stopButton.hidden = !running;
    sendButton.disabled = !canSend();
    attachButton.disabled = running;
    const vision = selectedVision();
    imageButton.disabled = running || vision === false;
    const problem = visionProblem();
    // A blocking problem is a warning; otherwise a text model only gets a short note why the image button is off.
    const note = problem ?? (vision === false ? t('chat.no_vision_short', { model: modelName(modelSelect.value) }) : null);
    // Changed only when different: the hint is a live region and must not be announced again on every keystroke.
    if (visionHint.textContent !== (note ?? '')) visionHint.textContent = note ?? '';
    if (visionHint.hidden !== !note) visionHint.hidden = !note;
    if (visionHint.classList.contains('chat-vision-problem') !== Boolean(problem)) visionHint.classList.toggle('chat-vision-problem', Boolean(problem));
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
      renderGeneration++;
      revokeThumbnails();
      clearComposerFiles();
      // Leaving the page stops a running answer; it is kept as stopped.
      stream?.controller.abort();
      root.classList.remove('page-chat');
    },
  };
}

function imageErrorText(error, name) {
  if (!(error instanceof ImageError)) return t('chat.image_unreadable', { name });
  switch (error.code) {
    case 'unsupported': return t('chat.image_unsupported', { name });
    case 'too_large': return t('chat.image_too_large', { name });
    default: return t('chat.image_unreadable', { name });
  }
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
