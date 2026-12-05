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
  for (const code of fragment.querySelectorAll('pre > code')) {
    const pre = code.parentElement;
    const block = el('div', { class: 'code-block' });
    pre.replaceWith(block);
    block.append(copyButton(code), pre);
  }
  container.replaceChildren(fragment);
}

/** A "Copy" button for one code block: copies its plain text (without the language label of the fence). */
function copyButton(code) {
  let timer = 0;
  const button = el('button', {
    type: 'button',
    class: 'btn btn-small code-copy',
    onclick: async () => {
      const ok = await copyText(code.textContent);
      if (!ok) {
        toast(t('common.copy_failed'), 'error');
        return;
      }
      button.textContent = t('code.copied');
      clearTimeout(timer);
      timer = setTimeout(() => { button.textContent = t('common.copy'); }, COPIED_MS);
    },
  }, t('common.copy'));
  return button;
}
