// Chats live in this browser only (localStorage key pocketnode.chats.v1). Without storage they last for the session.
//
// Chat: { id, title, model, system, messages, updatedAt }
// Message: { role: 'user', content, attachments: [{ name, tokens }], images?: [sha256], text?, unanswered?, error? }
//        | { role: 'assistant', content, stats?: { tokens, tokens_per_second, reused }, stopped?, error? }
// content is exactly what goes to the model, so a follow-up re-sends identical history and the server can reuse it.
// text: the typed part when files are attached. unanswered: the request failed or was stopped before the first token
// (error says why, if it failed); such a message is shown with "resend" and left out of later requests.
// stats is set (possibly empty) once an answer finished; an answer with none of stats, stopped, error was cut off.
// images: SHA-256 hashes of the message's images in order; the bytes are in IndexedDB (imageStore.js) and go out
// again with every later request, so the server sees identical history.

export const STORAGE_KEY = 'pocketnode.chats.v1';
const TITLE_LENGTH = 40;

/** Chats of this page session; kept across page switches when the browser has no storage. */
let memory = null;

/** The browser's storage, or null when the page may not use it. */
function storage() {
  try {
    return window.localStorage ?? null;
  } catch {
    return null;
  }
}

/** True when chats survive a reload: the browser accepts a test write. Only for the page's notice. */
export function persistent() {
  try {
    const store = window.localStorage;
    const probe = `${STORAGE_KEY}.probe`;
    store.setItem(probe, '1');
    store.removeItem(probe);
    return true;
  } catch {
    return false;
  }
}

function valid(chat) {
  return chat && typeof chat === 'object' && typeof chat.id === 'string' && Array.isArray(chat.messages);
}

/** All chats, newest first. Reading works even when writing does not (a full storage still shows its chats). */
export function loadChats() {
  try {
    const stored = storage()?.getItem(STORAGE_KEY);
    if (stored != null) {
      const parsed = JSON.parse(stored);
      memory = Array.isArray(parsed) ? parsed.filter(valid) : [];
    }
  } catch {
    // Unreadable: keep what this page session has.
  }
  memory = memory || [];
  return [...memory].sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
}

/** Writes all chats; false when the browser refused (no storage or quota exceeded). */
export function saveChats(chats) {
  memory = chats;
  try {
    const store = storage();
    if (!store) return false;
    store.setItem(STORAGE_KEY, JSON.stringify(chats));
    return true;
  } catch {
    return false;
  }
}

/**
 * Chats saved while an answer was running (the page was closed or reloaded): an answer with text is marked stopped,
 * one without text is dropped and its question marked unanswered. Changes the chats in place.
 */
export function markInterrupted(chats) {
  for (const chat of chats) {
    const kept = [];
    for (const m of chat.messages) {
      if (m?.role === 'assistant' && !m.stats && !m.content) {
        const question = kept.at(-1);
        if (question?.role === 'user') {
          question.unanswered = true;
          if (m.error) question.error = m.error;
        }
        continue;
      }
      if (m?.role === 'assistant' && !m.stats && !m.stopped && !m.error) m.stopped = true;
      kept.push(m);
    }
    chat.messages = kept;
  }
  return chats;
}

function newId() {
  if (window.crypto?.randomUUID) return window.crypto.randomUUID();
  return `${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`;
}

export function newChat(model) {
  return { id: newId(), title: '', model: model || null, system: '', messages: [], updatedAt: Date.now() };
}

/** The title from the first user message: whitespace collapsed, at most 40 characters. */
export function titleFrom(text) {
  return Array.from(String(text).replace(/\s+/g, ' ').trim()).slice(0, TITLE_LENGTH).join('').trim();
}

/** What a user message shows: the typed text without the attached file blocks. */
export function shownText(message) {
  return message.text ?? message.content;
}

/** The image hashes of a message (none for answers and older messages). */
export function imagesOf(message) {
  return message?.role === 'user' && Array.isArray(message.images) ? message.images.filter((h) => typeof h === 'string') : [];
}

/**
 * Messages for the server: system instruction (if set), then every stored message with content or images, as
 * stored; user messages with images carry `images` (hashes), which the page turns into image parts.
 * Unanswered questions are left out; resending one appends it anew.
 */
export function history(chat) {
  const messages = [];
  if (chat.system && chat.system.trim()) messages.push({ role: 'system', content: chat.system });
  for (const m of chat.messages) {
    if (m.unanswered) continue;
    if ((m.role === 'user' || m.role === 'assistant') && typeof m.content === 'string') {
      const images = imagesOf(m);
      if (!m.content && images.length === 0) continue;
      messages.push(images.length > 0 ? { role: m.role, content: m.content, images } : { role: m.role, content: m.content });
    }
  }
  return messages;
}

/** Hashes of every image the chats use, unanswered questions included (they can be resent). */
export function usedImages(chats) {
  return new Set(chats.flatMap((chat) => chat.messages.flatMap(imagesOf)));
}
