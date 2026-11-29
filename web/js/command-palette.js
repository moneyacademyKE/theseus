// command-palette & dialog enhancements:
// - Instant ⌘K / Ctrl+K command palette (zero animation for keyboard-initiated UI)
// - Global hotkeys: ⌘⇧F (Focus Mode), ⌘/ (focus composer), ⌘1–⌘8 (jump columns)
// - Declarative `closedby="any"` Safari light-dismiss fallback
// - Top-layer exit transition fallback (`data-closing` + getAnimations())
import { toggleFocusMode } from './cockpit-ux.js';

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
    { label: 'Toggle Cockpit Focus Mode (⌘⇧F)', meta: 'focus-mode', run: () => toggleFocusMode() },
    { label: 'Open Skills & Recipes Launcher', meta: 'skills', run: () => window.dispatchEvent(new CustomEvent('theseus:open-skills')) },
    { label: 'Open Session Git Diff', meta: 'diff', run: () => window.dispatchEvent(new CustomEvent('theseus:open-diff')) },
    { label: 'Open Goals Kanban Board', meta: 'kanban', run: () => window.dispatchEvent(new CustomEvent('theseus:open-kanban')) },
    { label: 'Focus cockpit composer (⌘/)', meta: 'cockpit', run: () => document.getElementById('cockpit-text')?.focus() },
    { label: 'New session', meta: 'session', run: () => document.getElementById('cockpit-new')?.click() },
    { label: 'Search all transcripts (FTS)', meta: 'search', run: () => document.getElementById('cockpit-search')?.click() },
    { label: 'Run /usage', meta: 'slash', run: () => runSlash('/usage') },
    { label: 'Run /goals', meta: 'slash', run: () => runSlash('/goals') },
    { label: 'Run /skills', meta: 'slash', run: () => runSlash('/skills') },
    { label: 'Run /autonomy', meta: 'slash', run: () => runSlash('/autonomy') },
    { label: 'Jump to Playfield Controls', meta: 'pinball', run: () => focusColumn('col-playfield') },
    { label: 'Toggle Pinball Sound', meta: 'pinball', run: () => { const el = document.getElementById('pb-sound'); if (el) { el.checked = !el.checked; el.dispatchEvent(new CustomEvent('change', { detail: { checked: el.checked } })); } } },
    { label: 'Jump to Flow column (⌘2)', meta: 'column', run: () => focusColumn('col-flow') },
    { label: 'Jump to Tools column (⌘3)', meta: 'column', run: () => focusColumn('col-tools') },
    { label: 'Jump to RSI Digest column (⌘4)', meta: 'column', run: () => focusColumn('col-rsi') },
    { label: 'Jump to Sessions column (⌘5)', meta: 'column', run: () => focusColumn('col-sessions') },
    { label: 'Jump to Goals column (⌘6)', meta: 'column', run: () => focusColumn('col-goals') },
    { label: 'Jump to Schedules column (⌘7)', meta: 'column', run: () => focusColumn('col-schedules') },
    { label: 'Jump to System column (⌘8)', meta: 'column', run: () => focusColumn('col-system') },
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
    const q = (input.value || '').trim().toLowerCase();
    filtered = q ? all.filter((c) => (c.label + ' ' + c.meta).toLowerCase().includes(q)) : all;
    activeIdx = Math.min(activeIdx, Math.max(0, filtered.length - 1));
    list.replaceChildren();
    if (!filtered.length) {
      const empty = document.createElement('div');
      empty.className = 'empty';
      empty.textContent = 'No matching commands';
      list.appendChild(empty);
      return;
    }
    filtered.forEach((cmd, idx) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'cmd-item';
      btn.setAttribute('role', 'option');
      btn.setAttribute('aria-selected', idx === activeIdx ? 'true' : 'false');
      const label = document.createElement('span');
      label.textContent = cmd.label;
      const meta = document.createElement('span');
      meta.className = 'cmd-meta';
      meta.textContent = cmd.meta;
      btn.append(label, meta);
      btn.addEventListener('click', () => { dlg.close(); cmd.run(); });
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
    } else if (e.key === 'Enter') {
      e.preventDefault();
      if (e.isComposing || e.keyCode === 229) return;
      const chosen = filtered[activeIdx];
      if (chosen) { dlg.close(); chosen.run(); }
    }
  });

  window.addEventListener('keydown', (e) => {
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
