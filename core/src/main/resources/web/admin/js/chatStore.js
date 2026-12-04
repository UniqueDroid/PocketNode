// Chats live in this browser only (localStorage key pocketnode.chats.v1). Without storage they last for the session.
//
// Chat: { id, title, model, system, messages, updatedAt }
// Message: { role: 'user', content, attachments: [{ name, tokens }], text? }  text: the typed part when files are attached
//        | { role: 'assistant', content, stats?: { tokens, tokens_per_second, reused }, stopped?, error? }
// content is exactly what goes to the model, so a follow-up re-sends identical history and the server can reuse it.

export const STORAGE_KEY = 'pocketnode.chats.v1';
const TITLE_LENGTH = 40;

/** Chats of this page session; kept across page switches when the browser has no storage. */
let memory = null;

function storage() {
  try {
    const store = window.localStorage;
    const probe = `${STORAGE_KEY}.probe`;
    store.setItem(probe, '1');
    store.removeItem(probe);
    return store;
  } catch {
    return null;
  }
}

/** True when chats survive a reload. */
export function persistent() {
  return storage() != null;
}

function valid(chat) {
  return chat && typeof chat === 'object' && typeof chat.id === 'string' && Array.isArray(chat.messages);
}

/** All chats, newest first. */
export function loadChats() {
  const store = storage();
  if (store) {
    try {
      const parsed = JSON.parse(store.getItem(STORAGE_KEY) || '[]');
      memory = Array.isArray(parsed) ? parsed.filter(valid) : [];
    } catch {
      memory = memory || [];
    }
  }
  memory = memory || [];
  return [...memory].sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
}

/** Writes all chats; false when the browser refused (no storage or quota exceeded). */
export function saveChats(chats) {
  memory = chats;
  const store = storage();
  if (!store) return false;
  try {
    store.setItem(STORAGE_KEY, JSON.stringify(chats));
    return true;
  } catch {
    return false;
  }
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

/** Messages for the server: system instruction (if set), every stored message with content, as stored. */
export function history(chat) {
  const messages = [];
  if (chat.system && chat.system.trim()) messages.push({ role: 'system', content: chat.system });
  for (const m of chat.messages) {
    // An answer that failed before its first token has no content and is left out.
    if ((m.role === 'user' || m.role === 'assistant') && typeof m.content === 'string' && m.content) {
      messages.push({ role: m.role, content: m.content });
    }
  }
  return messages;
}
