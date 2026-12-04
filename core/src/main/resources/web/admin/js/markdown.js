// Model answers as Markdown. The only module that turns text into HTML: marked renders, DOMPurify cleans,
// and raw HTML in the answer is shown as text, so nothing a model writes can run in the page.
import { Marked } from '../vendor/marked/marked.esm.js';
import DOMPurify from '../vendor/dompurify/purify.es.mjs';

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
  container.replaceChildren(fragment);
}
