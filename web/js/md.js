// md — markdown rendering for the deck, the safe way: marked parses,
// DOMPurify sanitizes, and only the sanitized result ever touches
// innerHTML. Adds syntax highlighting (highlight.js) and a crisp
// language header + Copy button on every code block.
let purifyHookInstalled = false;

function ensurePurifyHook(purify) {
  if (purifyHookInstalled || !purify || typeof purify.addHook !== 'function') return;
  purify.addHook('afterSanitizeAttributes', (node) => {
    if (node.tagName === 'A') {
      node.setAttribute('target', '_blank');
      node.setAttribute('rel', 'noopener noreferrer');
    }
  });
  purifyHookInstalled = true;
}

function wrapTables(container) {
  container.querySelectorAll('table').forEach((table) => {
    const wrap = document.createElement('div');
    wrap.className = 'md-table-wrap';
    table.parentNode.insertBefore(wrap, table);
    wrap.appendChild(table);
  });
}

function highlightCode(container) {
  const hljs = globalThis.hljs;
  if (!hljs || typeof hljs.highlightElement !== 'function') return;
  container.querySelectorAll('pre > code').forEach((block) => {
    try { hljs.highlightElement(block); } catch (_) { /* leave plain */ }
  });
}

function extractLang(codeEl) {
  if (!codeEl) return 'code';
  for (const cls of codeEl.classList) {
    if (cls.startsWith('language-')) return cls.slice(9) || 'code';
  }
  return 'code';
}

function decorateCodeBlocks(container) {
  container.querySelectorAll('pre').forEach((pre) => {
    if (pre.parentElement && pre.parentElement.classList.contains('code-block')) return;
    const code = pre.querySelector('code');
    const lang = extractLang(code);
    const frame = document.createElement('div');
    frame.className = 'code-block';
    const head = document.createElement('div');
    head.className = 'code-head';
    const badge = document.createElement('span');
    badge.className = 'code-lang';
    badge.textContent = lang;
    const copy = document.createElement('button');
    copy.type = 'button';
    copy.className = 'code-copy';
    copy.textContent = 'Copy';
    copy.setAttribute('aria-label', 'Copy ' + lang + ' code');
    copy.addEventListener('click', async () => {
      const raw = (code || pre).textContent || '';
      try {
        await navigator.clipboard.writeText(raw);
        copy.textContent = '✓ Copied';
        copy.dataset.copied = 'true';
        setTimeout(() => {
          copy.textContent = 'Copy';
          delete copy.dataset.copied;
        }, 1600);
      } catch (_) {
        copy.textContent = 'Failed';
        setTimeout(() => { copy.textContent = 'Copy'; }, 1200);
      }
    });
    head.append(badge);
    if (lang === 'html' || lang === 'svg' || lang === 'xml') {
      const preview = document.createElement('button');
      preview.type = 'button';
      preview.className = 'code-preview';
      preview.textContent = '▶ Preview';
      preview.setAttribute('aria-label', 'Preview ' + lang + ' artifact');
      preview.addEventListener('click', () => {
        const raw = (code || pre).textContent || '';
        window.dispatchEvent(new CustomEvent('theseus:preview-artifact', {
          detail: { code: raw, lang },
        }));
      });
      head.append(preview);
    }
    head.append(copy);
    pre.parentNode.insertBefore(frame, pre);
    frame.append(head, pre);
  });
}

export function mdToNode(text, cls) {
  const wrap = document.createElement('div');
  if (cls) wrap.className = cls;
  const src = String(text == null ? '' : text);
  const marked = globalThis.marked;
  const purify = globalThis.DOMPurify;
  if (marked && purify && typeof marked.parse === 'function'
      && typeof purify.sanitize === 'function') {
    try {
      ensurePurifyHook(purify);
      wrap.innerHTML = purify.sanitize(marked.parse(src));
      wrapTables(wrap);
      highlightCode(wrap);
      decorateCodeBlocks(wrap);
      return wrap;
    } catch (_) { /* fall through to text */ }
  }
  wrap.textContent = src;
  return wrap;
}
