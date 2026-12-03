// command-palette & dialog enhancements:
// - Instant ⌘K / Ctrl+K command palette (zero animation for keyboard-initiated UI)
// - Global hotkeys: ⌘⇧F (Focus Mode), ⌘/ (focus composer), ⌘1–⌘8 (jump columns)
// - Declarative `closedby="any"` Safari light-dismiss fallback
// - Top-layer exit transition fallback (`data-closing` + getAnimations())
import { toggleFocusMode } from './cockpit-ux.js';
import { isEditableTarget, showToast } from './ops-drawer.js';
import { get, post } from './api.js';

const MRU_KEY = 'theseus-cmd-mru';

export function fuzzyScore(query, target) {
  const q = String(query || '').trim().toLowerCase();
  const t = String(target || '').toLowerCase();
  if (!q) return 1;
  if (t.includes(q)) return 100 + Math.max(0, 40 - t.indexOf(q));
  let qi = 0;
  let score = 0;
  let streak = 0;
  for (let ti = 0; ti < t.length && qi < q.length; ti++) {
    if (t[ti] === q[qi]) {
      qi++;
      streak++;
      score += 5 + streak * 3;
    } else {
      streak = 0;
    }
  }
  return qi === q.length ? score : 0;
}

function loadMru() {
  try { return JSON.parse(localStorage.getItem(MRU_KEY) || '[]'); } catch (_) { return []; }
}

function recordMru(label) {
  try {
    const next = [label, ...loadMru().filter((x) => x !== label)].slice(0, 12);
    localStorage.setItem(MRU_KEY, JSON.stringify(next));
  } catch (_) { /* storage full */ }
}

let supportsDisplayTransition;

function canTransitionDisplay() {
  if (supportsDisplayTransition !== undefined) return supportsDisplayTransition;
  if (!window.CSS?.supports?.('transition-behavior', 'allow-discrete') || !document.body) {
    return false;
  }
  const probe = document.createElement('div');
  probe.style.cssText = 'transition: display 1s allow-discrete !important; display: block;';
  document.body.appendChild(probe);
  getComputedStyle(probe).display;
  probe.style.display = 'none';
  supportsDisplayTransition = getComputedStyle(probe).display === 'block';
  probe.remove();
  return supportsDisplayTransition;
}

function supportsTopLayerExit() {
  return Boolean(window.CSS?.supports?.('overlay', 'auto') && canTransitionDisplay());
}

export async function closeTopLayer(dialog) {
  if (!dialog || !dialog.open) return;
  if (dialog.id !== 'cmd-palette' && !supportsTopLayerExit()) {
    dialog.setAttribute('data-closing', '');
    const anims = dialog.getAnimations({ subtree: true });
    if (anims.length > 0) {
      await Promise.race([
        Promise.allSettled(anims.map((a) => a.finished)),
        new Promise((r) => setTimeout(r, 400)),
      ]);
    }
    if (!dialog.hasAttribute('data-closing')) return;
    dialog.removeAttribute('data-closing');
  }
  dialog.close();
}

export function installDialogEnhancements() {
  const dialogs = document.querySelectorAll('dialog[closedby="any"]');
  const nativeClosedBy = 'closedBy' in HTMLDialogElement.prototype;
  for (const dialog of dialogs) {
    if (!nativeClosedBy) {
      dialog.addEventListener('click', (event) => {
        if (event.target !== dialog) return;
        const r = dialog.getBoundingClientRect();
        const inside = r.top <= event.clientY && event.clientY <= r.top + r.height &&
                       r.left <= event.clientX && event.clientX <= r.left + r.width;
        if (!inside) closeTopLayer(dialog);
      });
    }
    if (dialog.id !== 'cmd-palette' && !supportsTopLayerExit()) {
      dialog.addEventListener('cancel', (event) => {
        event.preventDefault();
        closeTopLayer(dialog);
      });
    }
  }
}

function focusColumn(id) {
  const col = document.getElementById(id);
  if (!col) return;
  col.hidden = false;
  col.scrollIntoView({ behavior: 'smooth', inline: 'nearest', block: 'nearest' });
  const focusable = col.querySelector('textarea, input, button, select');
  if (focusable) focusable.focus();
}

function runSlash(cmd) {
  const input = document.getElementById('cockpit-text');
  const form = document.getElementById('cockpit-form');
  if (!input || !form) return;
  input.value = cmd;
  form.requestSubmit();
}

function buildCommands() {
  return [
    { label: 'Open Live Ops Drawer (g o)', meta: 'ops', run: () => window.dispatchEvent(new CustomEvent('theseus:open-ops')) },
    { label: 'Open Agent Canvas (g a)', meta: 'canvas', run: () => window.dispatchEvent(new CustomEvent('theseus:open-canvas')) },
    { label: 'Check Runtime Health /doctor (g h)', meta: 'ops', run: async () => { try { const h = await get('/api/health'); showToast(`${h.version} · outbox dead=${h.outbox?.dead ?? 0} · active=${h['pending-turns']?.count ?? 0}`, 'ok'); } catch (ex) { showToast(ex.message, 'err'); } } },
    { label: 'Replay Outbox Dead Letters', meta: 'ops', run: async () => { try { const r = await post('/api/outbox/replay', {}); showToast(`Replayed ${r.replayed || 0} dead-letter(s)`, 'ok'); } catch (ex) { showToast(ex.message, 'err'); } } },
    { label: 'Run /status dashboard', meta: 'ops', run: () => runSlash('/status') },
    { label: 'Run /beads ready', meta: 'beads', run: () => runSlash('/beads ready') },
    { label: 'Switch Mode: Architect [read-only]', meta: 'mode', run: () => runSlash('/mode architect') },
    { label: 'Switch Mode: Code', meta: 'mode', run: () => runSlash('/mode code') },
    { label: 'Switch Mode: Debug', meta: 'mode', run: () => runSlash('/mode debug') },
    { label: 'Switch Mode: Review [read-only]', meta: 'mode', run: () => runSlash('/mode review') },
    { label: 'Run /checkpoints', meta: 'time-travel', run: () => runSlash('/checkpoints') },
    { label: 'Run /antislop src', meta: 'quality', run: () => runSlash('/antislop src') },
    { label: 'Toggle Cockpit Focus Mode (⌘⇧F)', meta: 'focus-mode', run: () => toggleFocusMode() },
    { label: 'Open Skills & Recipes Launcher', meta: 'skills', run: () => window.dispatchEvent(new CustomEvent('theseus:open-skills')) },
    { label: 'Open Session Git Diff', meta: 'diff', run: () => window.dispatchEvent(new CustomEvent('theseus:open-diff')) },
    { label: 'Open Goals Kanban Board', meta: 'kanban', run: () => window.dispatchEvent(new CustomEvent('theseus:open-kanban')) },
    { label: 'Focus cockpit composer (⌘/ · g c)', meta: 'cockpit', run: () => document.getElementById('cockpit-text')?.focus() },
    { label: 'New session', meta: 'session', run: () => document.getElementById('cockpit-new')?.click() },
    { label: 'Search all transcripts (FTS)', meta: 'search', run: () => document.getElementById('cockpit-search')?.click() },
    { label: 'Run /usage', meta: 'slash', run: () => runSlash('/usage') },
    { label: 'Run /goals', meta: 'slash', run: () => runSlash('/goals') },
    { label: 'Run /skills', meta: 'slash', run: () => runSlash('/skills') },
    { label: 'Run /autonomy', meta: 'slash', run: () => runSlash('/autonomy') },
    { label: 'Toggle Pinball Sound', meta: 'pinball', run: () => { const el = document.getElementById('pb-sound'); if (el) { el.checked = !el.checked; el.dispatchEvent(new CustomEvent('change', { detail: { checked: el.checked } })); } } },
    { label: 'Jump to Flow lane (⌘2)', meta: 'lane', run: () => focusColumn('col-flow') },
    { label: 'Jump to Tools lane (⌘3)', meta: 'lane', run: () => focusColumn('col-tools') },
    { label: 'Show RSI Digest lane (⌘4)', meta: 'lane', run: () => focusColumn('col-rsi') },
    { label: 'Show Schedules lane (⌘5)', meta: 'lane', run: () => focusColumn('col-schedules') },
    { label: 'Show System lane (⌘6)', meta: 'lane', run: () => focusColumn('col-system') },
    { label: 'Toggle compact density', meta: 'view', run: () => document.body.classList.toggle('compact') },
    {
      label: 'Open Telemetry Inspector',
      meta: 'debug',
      run: () => {
        const dlg = document.getElementById('deck-inspector');
        const pre = dlg?.querySelector('pre');
        if (dlg && pre && window.__THESEUS_DECK__) {
          pre.textContent = JSON.stringify(window.__THESEUS_DECK__.snapshot(), null, 2);
          if (!dlg.open) dlg.showModal();
        }
      },
    },
  ];
}

const COLUMN_HOTKEYS = [
  'col-cockpit', 'col-flow', 'col-tools', 'col-rsi',
  'col-sessions', 'col-goals', 'col-schedules', 'col-system',
];

export function bootCommandPalette() {
  const dlg = document.getElementById('cmd-palette');
  const input = document.getElementById('cmd-input');
  const list = document.getElementById('cmd-list');
  const trigger = document.getElementById('cmd-trigger');
  if (!dlg || !input || !list) return;

  const all = buildCommands();
  let filtered = all;
  let activeIdx = 0;

  const render = () => {
    const q = (input.value || '').trim();
    const mru = loadMru();
    filtered = q
      ? all
          .map((c) => {
            const base = fuzzyScore(q, `${c.label} ${c.meta}`);
            const boost = mru.includes(c.label) ? 10 : 0;
            return { c, score: base > 0 ? base + boost : 0 };
          })
          .filter((x) => x.score > 0)
          .sort((a, b) => b.score - a.score)
          .map((x) => x.c)
      : all;
    activeIdx = Math.min(activeIdx, Math.max(0, filtered.length - 1));
    list.replaceChildren();
    if (!filtered.length) {
      const empty = document.createElement('div');
      empty.className = 'empty';
      empty.textContent = 'No matching commands — try ops, mode, beads, or /status';
      list.appendChild(empty);
      return;
    }
    filtered.forEach((cmd, idx) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.id = `cmd-opt-${idx}`;
      btn.className = 'cmd-item';
      btn.setAttribute('role', 'option');
      btn.setAttribute('aria-selected', idx === activeIdx ? 'true' : 'false');
      if (idx === activeIdx) input.setAttribute('aria-activedescendant', btn.id);
      const label = document.createElement('span');
      label.textContent = cmd.label;
      const meta = document.createElement('span');
      meta.className = 'cmd-meta';
      meta.textContent = cmd.meta;
      btn.append(label, meta);
      btn.addEventListener('click', () => { recordMru(cmd.label); dlg.close(); cmd.run(); });
      list.appendChild(btn);
    });
  };

  const open = () => {
    if (dlg.open) { dlg.close(); return; }
    input.value = '';
    activeIdx = 0;
    render();
    dlg.showModal();
    input.focus();
  };

  if (trigger) trigger.addEventListener('click', open);
  input.addEventListener('input', () => { activeIdx = 0; render(); });
  input.addEventListener('keydown', (e) => {
    if (e.key === 'ArrowDown') {
      e.preventDefault();
      activeIdx = (activeIdx + 1) % Math.max(1, filtered.length);
      render();
    } else if (e.key === 'ArrowUp') {
      e.preventDefault();
      activeIdx = (activeIdx - 1 + Math.max(1, filtered.length)) % Math.max(1, filtered.length);
      render();
    } else if (e.key === 'Home') {
      e.preventDefault();
      activeIdx = 0;
      render();
    } else if (e.key === 'End') {
      e.preventDefault();
      activeIdx = Math.max(0, filtered.length - 1);
      render();
    } else if (e.key === 'Enter') {
      e.preventDefault();
      if (e.isComposing || e.keyCode === 229) return;
      const chosen = filtered[activeIdx];
      if (chosen) { recordMru(chosen.label); dlg.close(); chosen.run(); }
    }
  });

  let gChordAt = 0;
  window.addEventListener('keydown', (e) => {
    if (!e.metaKey && !e.ctrlKey && !e.altKey && !isEditableTarget(e.target) && !dlg.open) {
      const ch = e.key.toLowerCase();
      const now = Date.now();
      if (ch === 'g' && now - gChordAt > 650) {
        gChordAt = now;
        return;
      }
      if (now - gChordAt <= 650) {
        gChordAt = 0;
        if (ch === 'o') { e.preventDefault(); window.dispatchEvent(new CustomEvent('theseus:open-ops')); return; }
        if (ch === 'a') { e.preventDefault(); window.dispatchEvent(new CustomEvent('theseus:open-canvas')); return; }
        if (ch === 'c') { e.preventDefault(); document.getElementById('cockpit-text')?.focus(); return; }
        if (ch === 'h') { e.preventDefault(); get('/api/health').then((h) => showToast(`${h.version} · outbox dead=${h.outbox?.dead ?? 0}`, 'ok')).catch(() => {}); return; }
      }
    }
    const mod = e.metaKey || e.ctrlKey;
    if (!mod) return;
    const k = e.key.toLowerCase();
    if (k === 'k' && !e.shiftKey) {
      e.preventDefault();
      open();
    } else if (k === 'f' && e.shiftKey) {
      e.preventDefault();
      toggleFocusMode();
    } else if (e.key === '/') {
      e.preventDefault();
      document.getElementById('cockpit-text')?.focus();
    } else if (!e.shiftKey && e.key >= '1' && e.key <= '8') {
      const targetId = COLUMN_HOTKEYS[Number(e.key) - 1];
      if (targetId) {
        e.preventDefault();
        if (document.body.classList.contains('focus-mode') && targetId !== 'col-cockpit') {
          toggleFocusMode(false);
        }
        focusColumn(targetId);
      }
    }
  });
}
