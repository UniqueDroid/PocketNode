// Chat attachments: text and code files read as UTF-8, PDFs through pdf.js (text layer only, no OCR).
// The text goes into the user message as a fenced block named after the file.

export const MAX_FILES = 5;
export const MAX_BYTES = 2 * 1024 * 1024;

const TEXT_EXTENSIONS = new Set([
  'txt', 'md', 'markdown', 'csv', 'tsv', 'json', 'jsonl', 'log', 'xml', 'yaml', 'yml', 'toml', 'ini', 'cfg', 'conf',
  'properties', 'env', 'sql', 'html', 'htm', 'css', 'scss', 'js', 'mjs', 'cjs', 'ts', 'tsx', 'jsx', 'vue', 'svelte',
  'py', 'rb', 'go', 'rs', 'java', 'kt', 'kts', 'gradle', 'c', 'h', 'cpp', 'hpp', 'cc', 'cs', 'swift', 'm', 'php',
  'sh', 'bash', 'zsh', 'fish', 'ps1', 'bat', 'cmd', 'lua', 'pl', 'r', 'scala', 'dart', 'ex', 'exs', 'hs', 'clj',
  'tex', 'diff', 'patch', 'srt', 'vtt',
]);
const TEXT_NAMES = new Set(['dockerfile', 'makefile', 'readme', 'license', 'changelog']);

/** For the file picker. */
export const ACCEPT = ['.pdf', ...[...TEXT_EXTENSIONS].map((e) => `.${e}`)].join(',');

/** A file that cannot be attached; code: too_large, unsupported, not_text, no_text_layer, pdf_locked, pdf_unreadable. */
export class AttachmentError extends Error {
  constructor(code, name) {
    super(code);
    this.name = 'AttachmentError';
    this.code = code;
    this.fileName = name;
  }
}

/** Rough token estimate used for chips and the context warning: about four characters per token. */
export function estimateTokens(text) {
  return Math.ceil(String(text ?? '').length / 4);
}

function extension(name) {
  const dot = name.lastIndexOf('.');
  return dot > 0 ? name.slice(dot + 1).toLowerCase() : '';
}

function kind(file) {
  const ext = extension(file.name);
  if (ext === 'pdf' || file.type === 'application/pdf') return 'pdf';
  if (TEXT_EXTENSIONS.has(ext) || TEXT_NAMES.has(file.name.toLowerCase()) || file.type.startsWith('text/')) return 'text';
  return null;
}

/** Reads one file into { name, text, tokens }; rejects with AttachmentError. */
export async function readAttachment(file) {
  const type = kind(file);
  if (!type) throw new AttachmentError('unsupported', file.name);
  if (file.size > MAX_BYTES) throw new AttachmentError('too_large', file.name);
  const bytes = new Uint8Array(await file.arrayBuffer());
  const text = type === 'pdf' ? await pdfText(bytes, file.name) : utf8Text(bytes, file.name);
  return { name: file.name, text, tokens: estimateTokens(text) };
}

function utf8Text(bytes, name) {
  // A NUL byte means a binary file with a text-like name.
  if (bytes.includes(0)) throw new AttachmentError('not_text', name);
  return new TextDecoder('utf-8').decode(bytes).replace(/\r\n?/g, '\n');
}

let pdfjs = null;

/** pdf.js is large: loaded on the first PDF only, with its worker from the same folder. */
async function loadPdfJs() {
  if (!pdfjs) {
    const module = await import('../vendor/pdfjs/pdf.min.mjs');
    module.GlobalWorkerOptions.workerSrc = new URL('../vendor/pdfjs/pdf.worker.min.mjs', import.meta.url).href;
    pdfjs = module;
  }
  return pdfjs;
}

async function pdfText(bytes, name) {
  const lib = await loadPdfJs();
  const task = lib.getDocument({
    data: bytes,
    // Strict CSP: no eval, no fonts, nothing fetched (no font data, no character maps).
    isEvalSupported: false,
    disableFontFace: true,
    useSystemFonts: false,
    useWorkerFetch: false,
    disableAutoFetch: true,
    disableStream: true,
    stopAtErrors: false,
    // Without font data pdf.js warns per page; text extraction does not need it.
    verbosity: lib.VerbosityLevel.ERRORS,
  });
  let doc;
  try {
    doc = await task.promise;
  } catch (e) {
    // Ends the worker of the failed task.
    task.destroy();
    throw new AttachmentError(e?.name === 'PasswordException' ? 'pdf_locked' : 'pdf_unreadable', name);
  }
  try {
    const pages = [];
    for (let number = 1; number <= doc.numPages; number++) {
      const page = await doc.getPage(number);
      const content = await page.getTextContent();
      pages.push(content.items.map((item) => (item.str ?? '') + (item.hasEOL ? '\n' : '')).join('').trim());
      page.cleanup();
    }
    const text = pages.filter(Boolean).join('\n\n');
    if (!text.trim()) throw new AttachmentError('no_text_layer', name);
    return text;
  } catch (e) {
    if (e instanceof AttachmentError) throw e;
    throw new AttachmentError('pdf_unreadable', name);
  } finally {
    doc.destroy();
  }
}

/** A fenced block named after the file; the fence is longer than any backtick run in the text, so it cannot close early. */
export function fencedBlock(name, text) {
  const longest = (String(text).match(/`+/g) || []).reduce((max, run) => Math.max(max, run.length), 0);
  const fence = '`'.repeat(Math.max(3, longest + 1));
  const label = String(name).replace(/[\r\n`]+/g, ' ').trim();
  return `${fence}${label}\n${text}\n${fence}`;
}

/** The stored and sent user message: the typed text, then one fenced block per attachment. */
export function messageContent(text, attachments) {
  return [text.trim(), ...attachments.map((a) => fencedBlock(a.name, a.text))].filter(Boolean).join('\n\n');
}
