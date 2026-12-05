// Chat images in this browser: IndexedDB database "pocketnode", object store "images", key = SHA-256 (hex) of the
// bytes, value { blob, mime }. Chats (chatStore.js) keep only the hashes. Without IndexedDB, or when a write fails
// (quota), images are kept in memory for this page session only.

const STORE = 'images';

/** Images of this page session that could not be written to IndexedDB. */
const memory = new Map();
/** Images being written: readable at once, before the write has finished. */
const writing = new Map();
let opening = null;
let failedWrite = false;

function request(req) {
  return new Promise((resolve, reject) => {
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
}

/** The database, or null when the browser refuses it (blocked, private mode, no IndexedDB). */
function database() {
  if (!opening) {
    opening = new Promise((resolve) => {
      let req;
      try {
        req = window.indexedDB.open('pocketnode', 1);
      } catch {
        resolve(null);
        return;
      }
      req.onupgradeneeded = () => {
        if (!req.result.objectStoreNames.contains(STORE)) req.result.createObjectStore(STORE);
      };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => resolve(null);
      req.onblocked = () => resolve(null);
    });
  }
  return opening;
}

async function transaction(mode, work) {
  const db = await database();
  if (!db) throw new Error('no IndexedDB');
  const tx = db.transaction(STORE, mode);
  const done = new Promise((resolve, reject) => {
    tx.oncomplete = resolve;
    tx.onerror = () => reject(tx.error);
    tx.onabort = () => reject(tx.error);
  });
  // Both awaited together: a failed write rejects once, never as an unhandled rejection of the other promise.
  const [result] = await Promise.all([work(tx.objectStore(STORE)), done]);
  return result;
}

/** True when images survive a reload: the database opened and no write has failed. Only for the page's notice. */
export async function persistent() {
  return !failedWrite && (await database()) != null;
}

/** Stores an image under its hash; false when it is kept for this session only. getImage finds it at once. */
export async function putImage(sha256, blob, mime) {
  writing.set(sha256, { blob, mime });
  try {
    await transaction('readwrite', (store) => request(store.put({ blob, mime }, sha256)));
    return true;
  } catch {
    failedWrite = true;
    memory.set(sha256, { blob, mime });
    return false;
  } finally {
    writing.delete(sha256);
  }
}

/** { blob, mime } for a hash, or null when this browser does not have it. */
export async function getImage(sha256) {
  const kept = writing.get(sha256) ?? memory.get(sha256);
  if (kept) return kept;
  try {
    const record = await transaction('readonly', (store) => request(store.get(sha256)));
    return record?.blob ? { blob: record.blob, mime: record.mime || record.blob.type } : null;
  } catch {
    return null;
  }
}

/** Removes images by hash (the caller checks that no other chat still uses them). */
export async function deleteImages(hashes) {
  if (hashes.length === 0) return;
  for (const hash of hashes) memory.delete(hash);
  try {
    await transaction('readwrite', (store) => Promise.all(hashes.map((hash) => request(store.delete(hash)))));
  } catch {
    // Nothing stored or no database: nothing to remove.
  }
}
