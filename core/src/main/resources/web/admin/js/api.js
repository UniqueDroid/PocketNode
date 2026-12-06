// Calls to /admin/api. Paths are relative to the page (/admin/), so "status" means /admin/api/status.

/** An error answer in the server's {error:{type,code,message}} shape; status 0 means no answer at all. */
export class ApiError extends Error {
  constructor(status, code, message, type = null, retryAfter = null) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
    this.type = type;
    this.retryAfter = retryAfter;
  }
}

let unauthorized = () => {};

/** Called on a 401 (session gone) unless the call opts out; the app shows the sign-in page. */
export function onUnauthorized(handler) {
  unauthorized = handler;
}

function url(path) {
  return `api/${String(path).replace(/^\/+/, '')}`;
}

function headers(method, hasBody, accept = 'application/json') {
  const h = { Accept: accept };
  // CSRF check of the server: every state-changing request carries this header.
  if (method !== 'GET' && method !== 'HEAD') h['X-PocketNode-Admin'] = '1';
  if (hasBody) h['Content-Type'] = 'application/json';
  return h;
}

async function send(path, method, body, signal, accept) {
  try {
    return await fetch(url(path), {
      method,
      headers: headers(method, body !== undefined, accept),
      body: body === undefined ? undefined : JSON.stringify(body),
      credentials: 'same-origin',
      cache: 'no-store',
      signal,
    });
  } catch (e) {
    if (e?.name === 'AbortError') throw e;
    throw new ApiError(0, 'network', 'No connection to the server');
  }
}

async function toError(response, notifyUnauthorized) {
  let detail = {};
  try {
    detail = (await response.json())?.error || {};
  } catch {
    detail = {};
  }
  const retry = Number.parseInt(response.headers.get('Retry-After') || '', 10);
  const error = new ApiError(
    response.status,
    detail.code || `http_${response.status}`,
    detail.message || response.statusText || `HTTP ${response.status}`,
    detail.type || null,
    Number.isFinite(retry) ? retry : null,
  );
  // insufficient_memory carries the model and both numbers, so the page can show them in its own language.
  if (detail.required_mb != null && detail.available_mb != null) {
    error.model = detail.model ?? null;
    error.requiredMb = detail.required_mb;
    error.availableMb = detail.available_mb;
  }
  if (response.status === 401 && notifyUnauthorized) unauthorized(error);
  return error;
}

/**
 * JSON request. Resolves with the parsed answer (null for 204 or an empty body); rejects with ApiError.
 * A 401 also tells the app to show the sign-in page, unless signInOn401 is false.
 */
export async function api(path, { method = 'GET', body, signal, signInOn401 = true } = {}) {
  const response = await send(path, method, body, signal);
  if (!response.ok) throw await toError(response, signInOn401);
  if (response.status === 204) return null;
  const text = await response.text();
  return text ? JSON.parse(text) : null;
}

/**
 * Streamed chat request (server-sent events). Calls onChunk with every parsed `data:` object until `[DONE]`.
 * An error event inside the stream, or a stream that ends without `[DONE]`, rejects with ApiError.
 */
export async function apiStream(path, body, onChunk, signal) {
  const response = await send(path, 'POST', body, signal, 'text/event-stream');
  if (!response.ok) throw await toError(response, true);
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  for (;;) {
    const { value, done } = await reader.read();
    buffer += decoder.decode(value || new Uint8Array(), { stream: !done });
    const events = buffer.split(/\r?\n\r?\n/);
    buffer = done ? '' : events.pop();
    for (const event of events) {
      const data = event.split(/\r?\n/)
        .filter((line) => line.startsWith('data:'))
        .map((line) => line.slice(5).replace(/^ /, ''))
        .join('\n');
      if (!data) continue;
      if (data === '[DONE]') return;
      const chunk = JSON.parse(data);
      if (chunk.error) {
        throw new ApiError(response.status, chunk.error.code || 'stream_error', chunk.error.message || 'Error', chunk.error.type || null);
      }
      onChunk(chunk);
    }
    if (done) throw new ApiError(response.status, 'stream_incomplete', 'The answer ended early');
  }
}
