// Model answers as Markdown. The only module that turns text into HTML: marked renders, DOMPurify cleans,
// and raw HTML in the answer is shown as text, so nothing a model writes can run in the page.
// Copy buttons for code blocks are added afterwards as DOM nodes, never as part of the HTML.
import { Marked } from '../vendor/marked/marked.esm.js';
import DOMPurify from '../vendor/dompurify/purify.es.mjs';
import { el, copyText, toast } from './dom.js';
import { t } from './i18n.js';

function escapeHtml(text) {
  return String(text)
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#39;');
}

const markdown = new Marked({
  gfm: true,
  renderer: {
    // Raw HTML (a block or inline tag) is shown as written, not interpreted.
    html({ text }) {
      return escapeHtml(text);
    },
    // Images are never loaded (no request leaves the page because of an answer): the alt text stands in.
    image({ text }) {
      return escapeHtml(text);
    },
  },
});

const SANITIZE = {
  USE_PROFILES: { html: true },
  FORBID_TAGS: ['style', 'form', 'input', 'button', 'iframe', 'img', 'textarea', 'select'],
  FORBID_ATTR: ['style', 'ping'],
  ALLOW_DATA_ATTR: false,
  RETURN_DOM_FRAGMENT: true,
};

/** How long a copy button says "Copied". */
const COPIED_MS = 2000;

// Links open in a new tab without access to this page.
DOMPurify.addHook('afterSanitizeAttributes', (node) => {
  if (node.tagName === 'A') {
    node.setAttribute('rel', 'noopener noreferrer');
    node.setAttribute('target', '_blank');
  }
});

/** Replaces the content of container with text rendered as sanitized Markdown. */
export function renderMarkdown(container, text) {
  const fragment = DOMPurify.sanitize(markdown.parse(String(text ?? '')), SANITIZE);
  let number = 0;
  for (const code of fragment.querySelectorAll('pre > code')) {
    number++;
    const pre = code.parentElement;
    const block = el('div', { class: 'code-block' });
    pre.replaceWith(block);
    block.append(copyButton(code, number), pre);
  }
  container.replaceChildren(fragment);
}

/** One polite live region for the page that says "Copied" (a changed button label alone is not announced). */
let announcer = null;

function announce(text) {
  if (!announcer || !announcer.isConnected) {
    announcer = el('span', { class: 'sr-only', 'aria-live': 'polite' });
    document.body.append(announcer);
  }
  announcer.textContent = '';
  // Set in a later task so the same text is announced again on a second copy.
  setTimeout(() => { announcer.textContent = text; }, 50);
}

/** The language of a fenced block from marked's `language-…` class, if it is a plain name. */
function language(code) {
  const name = [...code.classList].find((c) => c.startsWith('language-'))?.slice('language-'.length) ?? '';
  return /^[\w+#.-]{1,20}$/.test(name) ? name : null;
}

/**
 * A "Copy" button for code block number n: copies its plain text (without the language label of the fence). Its
 * accessible name starts with the visible label and says which block (language or number).
 */
function copyButton(code, n) {
  let timer = 0;
  const lang = language(code);
  const button = el('button', {
    type: 'button',
    class: 'btn btn-small code-copy',
    'aria-label': lang ? t('code.copy_language', { lang }) : t('code.copy_number', { n }),
    onclick: async () => {
      const ok = await copyText(code.textContent);
      if (!ok) {
        toast(t('common.copy_failed'), 'error');
        return;
      }
      button.textContent = t('code.copied');
      announce(t('code.copied'));
      clearTimeout(timer);
      timer = setTimeout(() => { button.textContent = t('common.copy'); }, COPIED_MS);
    },
  }, t('common.copy'));
  return button;
}
