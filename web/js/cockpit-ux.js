// cockpit-ux — T3 Code & MonoCode UX/DX parity upgrades:
// 1. Cockpit Focus Mode (full-width centered reading canvas, ⌘⇧F)
// 2. Quick recent session tab strip
// 3. Inline `/` slash-command autocomplete above composer (zero animation, IME-safe)
// 4. Drag-and-drop file upload onto composer + large-paste (≥16KB) auto-chip

const FOCUS_KEY = 'theseus-focus-mode';
const DRAFTS_KEY = 'theseus-drafts-v1';
const SEEN_KEY = 'theseus-seen-v1';
const LARGE_PASTE_BYTES = 16384;
const bootedAt = new Date().toISOString();

function readMap(key) {
  try { return JSON.parse(localStorage.getItem(key) || '{}') || {}; }
  catch (_) { return {}; }
}

function writeMap(key, obj) {
  try {
    const keys = Object.keys(obj);
    if (keys.length > 40) {
      for (const k of keys.slice(0, keys.length - 40)) delete obj[k];
    }
    localStorage.setItem(key, JSON.stringify(obj));
  } catch (_) { /* ignore quota */ }
}

export function saveDraft(sessionId, text) {
  if (!sessionId) return;
  const map = readMap(DRAFTS_KEY);
  const v = String(text || '');
  if (!v.trim()) delete map[sessionId];
  else map[sessionId] = v.slice(0, 120000);
  writeMap(DRAFTS_KEY, map);
}

export function loadDraft(sessionId) {
  if (!sessionId) return '';
  return String(readMap(DRAFTS_KEY)[sessionId] || '');
}

export function clearDraft(sessionId) {
  if (!sessionId) return;
  const map = readMap(DRAFTS_KEY);
  if (Object.prototype.hasOwnProperty.call(map, sessionId)) {
    delete map[sessionId];
    writeMap(DRAFTS_KEY, map);
  }
}

export function markSessionSeen(sessionId, updated) {
  if (!sessionId) return;
  const map = readMap(SEEN_KEY);
  map[sessionId] = updated || new Date().toISOString();
  writeMap(SEEN_KEY, map);
}

const SLASH_COMMANDS = [
  { cmd: '/usage', desc: 'Token & cost usage summary', autoSubmit: true },
  { cmd: '/goals', desc: 'List goal runs and status', autoSubmit: true },
  { cmd: '/skills', desc: 'List all commands and skills', autoSubmit: true },
  { cmd: '/autonomy', desc: 'Show RSI autonomy tier status', autoSubmit: true },
  { cmd: '/model ', desc: 'Show or switch LLM model', autoSubmit: false },
  { cmd: '/models', desc: 'Configure default & fallback models', autoSubmit: true },
  { cmd: '/goal ', desc: 'Launch supervised goal build', autoSubmit: false },
  { cmd: '/new', desc: 'Reset current session context', autoSubmit: true },
  { cmd: '/reset', desc: 'Clear conversation state', autoSubmit: true },
  { cmd: '/help', desc: 'Show available commands', autoSubmit: true },
];

export function toggleFocusMode(force) {
  const on = typeof force === 'boolean'
    ? force
    : !document.body.classList.contains('focus-mode');
  document.body.classList.toggle('focus-mode', on);
  try { localStorage.setItem(FOCUS_KEY, on ? '1' : '0'); } catch (_) { /* ignore */ }
  const btn = document.getElementById('cockpit-focus');
  if (btn) {
    btn.setAttribute('aria-pressed', on ? 'true' : 'false');
    btn.title = on ? 'Exit Focus Mode (⌘⇧F)' : 'Focus Mode (⌘⇧F)';
  }
  return on;
}

export function bootFocusMode() {
  try {
    if (localStorage.getItem(FOCUS_KEY) === '1') toggleFocusMode(true);
  } catch (_) { /* ignore */ }
  const btn = document.getElementById('cockpit-focus');
  if (btn) btn.addEventListener('click', () => toggleFocusMode());
}

export function renderSessionTabs(rows, activeId, onPick, runningSet, approvalSet) {
  const bar = document.getElementById('cockpit-tabs');
  if (!bar) return;
  const list = Array.isArray(rows) ? rows : [];
  const seen = new Set();
  const top = [];
  const add = (id, title) => {
    if (!id || seen.has(id)) return;
    seen.add(id);
    top.push({ id, label: title || id });
  };
  const seenMap = readMap(SEEN_KEY);
  const activeRow = list.find((r) => r.id === activeId);
  if (activeId) markSessionSeen(activeId, activeRow && activeRow.updated);
  add(activeId, activeRow && activeRow.title);
  for (const r of list) {
    if (top.length >= 6) break;
    add(r.id, r.title);
  }
  bar.replaceChildren();
  for (const item of top) {
    const btn = document.createElement('button');
    btn.type = 'button';
    const row = list.find((r) => r.id === item.id);
    const selected = item.id === activeId;
    const needsApproval = Boolean(approvalSet && approvalSet.has(item.id));
    const isRunning = Boolean(!needsApproval && runningSet && runningSet.has(item.id));
    const isUnread = Boolean(
      !selected && !needsApproval && !isRunning && row && row.updated && String(row.updated) > String(seenMap[item.id] || bootedAt),
    );
    const mod = needsApproval ? ' needs-approval' : (isRunning ? ' running' : (isUnread ? ' unread' : ''));
    btn.className = 'session-tab' + mod;
    btn.setAttribute('role', 'tab');
    btn.setAttribute('aria-selected', selected ? 'true' : 'false');
    btn.textContent = item.label.length > 22 ? item.label.slice(0, 20) + '…' : item.label;
    btn.title = needsApproval
      ? item.id + ' (approval needed)'
      : (isRunning ? item.id + ' (running)' : (isUnread ? item.id + ' (new activity)' : item.id));
    btn.addEventListener('click', () => {
      if (item.id !== activeId) onPick(item.id);
    });
    bar.appendChild(btn);
  }
}

export function bootSlashMenu({ input, form }) {
  const menu = document.getElementById('cockpit-slash-menu');
  if (!input || !menu) return { isOpen: () => false };

  let matches = [];
  let activeIdx = 0;

  const close = () => {
    menu.hidden = true;
    menu.replaceChildren();
    matches = [];
  };

  const applyItem = (item) => {
    input.value = item.cmd;
    close();
    input.focus();
    if (item.autoSubmit && form) {
      form.requestSubmit();
    }
  };

  const render = () => {
    const val = input.value || '';
    if (!val.startsWith('/') || val.includes('\n')) {
      close();
      return;
    }
    const q = val.toLowerCase();
    matches = SLASH_COMMANDS.filter((c) => c.cmd.toLowerCase().startsWith(q));
    if (!matches.length) {
      close();
      return;
    }
    activeIdx = Math.min(activeIdx, matches.length - 1);
    menu.replaceChildren();
    matches.forEach((item, idx) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'slash-item';
      btn.setAttribute('role', 'option');
      btn.setAttribute('aria-selected', idx === activeIdx ? 'true' : 'false');
      const name = document.createElement('span');
      name.className = 'mono';
      name.textContent = item.cmd.trim();
      const desc = document.createElement('span');
      desc.className = 'dim';
      desc.textContent = item.desc;
      btn.append(name, desc);
      btn.addEventListener('mousedown', (e) => {
        e.preventDefault();
        applyItem(item);
      });
      menu.appendChild(btn);
    });
    menu.hidden = false;
  };

  input.addEventListener('input', () => { activeIdx = 0; render(); });
  input.addEventListener('blur', () => setTimeout(close, 120));
  input.addEventListener('keydown', (e) => {
    if (menu.hidden || !matches.length) return;
    if (e.key === 'ArrowDown') {
      e.preventDefault();
      activeIdx = (activeIdx + 1) % matches.length;
      render();
    } else if (e.key === 'ArrowUp') {
      e.preventDefault();
      activeIdx = (activeIdx - 1 + matches.length) % matches.length;
      render();
    } else if (e.key === 'Tab' || (e.key === 'Enter' && !e.shiftKey)) {
      e.preventDefault();
      e.stopImmediatePropagation();
      if (e.isComposing || e.keyCode === 229) return;
      applyItem(matches[activeIdx]);
    } else if (e.key === 'Escape') {
      e.preventDefault();
      close();
    }
  }, true);

  return { isOpen: () => !menu.hidden };
}

export function bootDropAndPaste({ dropZone, input, onFiles }) {
  if (dropZone && onFiles) {
    let depth = 0;
    dropZone.addEventListener('dragenter', (e) => {
      if (e.dataTransfer && [...e.dataTransfer.types].includes('Files')) {
        depth += 1;
        dropZone.classList.add('drop-active');
      }
    });
    dropZone.addEventListener('dragover', (e) => {
      if (e.dataTransfer && [...e.dataTransfer.types].includes('Files')) {
        e.preventDefault();
        e.dataTransfer.dropEffect = 'copy';
      }
    });
    dropZone.addEventListener('dragleave', () => {
      depth = Math.max(0, depth - 1);
      if (depth === 0) dropZone.classList.remove('drop-active');
    });
    dropZone.addEventListener('drop', (e) => {
      depth = 0;
      dropZone.classList.remove('drop-active');
      if (e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files.length) {
        e.preventDefault();
        onFiles([...e.dataTransfer.files]);
      }
    });
  }

  if (input && onFiles) {
    input.addEventListener('paste', (e) => {
      const cd = e.clipboardData;
      if (!cd) return;
      if (cd.files && cd.files.length) {
        e.preventDefault();
        onFiles([...cd.files]);
        return;
      }
      const text = cd.getData('text/plain');
      if (text && text.length >= LARGE_PASTE_BYTES) {
        e.preventDefault();
        const file = new File([text], 'paste-' + Date.now() + '.txt', { type: 'text/plain' });
        onFiles([file]);
      }
    });
  }
}
