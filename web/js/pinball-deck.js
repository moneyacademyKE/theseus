// pinball-deck — wires the 5 real finktheartist/pinball-ui Web Components
// (<pinball-toggle>, <pinball-targets>, <pinball-bumper>, <pinball-drain>,
// <pinball-plunger>) to live Theseus Web Deck controls.
import { toggleFocusMode } from './cockpit-ux.js';

const LAYOUT_KEY = 'theseus-deck-layout-v2';
const SOUND_KEY = 'theseus-pinball-sound-v1';
const TARGET_COLS = ['col-flow', 'col-tools', 'col-rsi', 'col-goals'];

function readLayout() {
  try { return JSON.parse(localStorage.getItem(LAYOUT_KEY) || '{}') || {}; }
  catch (_) { return {}; }
}

function wireFocusToggle() {
  const el = document.getElementById('pb-focus');
  if (!el) return;
  let syncing = false;
  const syncFromDom = () => {
    const on = document.body.classList.contains('focus-mode');
    if (Boolean(el.checked) !== on) {
      syncing = true;
      el.checked = on;
      syncing = false;
    }
  };
  syncFromDom();
  el.addEventListener('change', (ev) => {
    if (syncing) return;
    const on = Boolean(ev.detail ? ev.detail.checked : el.checked);
    toggleFocusMode(on);
  });
  new MutationObserver(syncFromDom).observe(document.body, {
    attributes: true,
    attributeFilter: ['class'],
  });
}

function wireSoundToggle() {
  const el = document.getElementById('pb-sound');
  if (!el) return;
  let saved = true;
  try {
    const raw = localStorage.getItem(SOUND_KEY);
    if (raw !== null) saved = raw !== 'false';
  } catch (_) { /* default sound on */ }
  const applySound = (on) => {
    if (window.PinballKit) window.PinballKit.sound = on;
    try { localStorage.setItem(SOUND_KEY, String(on)); } catch (_) {}
  };
  el.checked = saved;
  applySound(saved);
  el.addEventListener('change', (ev) => {
    const on = Boolean(ev.detail ? ev.detail.checked : el.checked);
    applySound(on);
  });
}

function wireColumnTargets() {
  const el = document.getElementById('pb-columns');
  if (!el) return;
  const syncFromDom = () => {
    const active = [];
    TARGET_COLS.forEach((id, idx) => {
      const col = document.getElementById(id);
      if (col && !col.hidden) active.push(idx);
    });
    el.setAttribute('checked', active.join(','));
  };
  syncFromDom();
  el.addEventListener('change', (ev) => {
    const states = (ev.detail && Array.isArray(ev.detail.checked))
      ? ev.detail.checked
      : (Array.isArray(el.checked) ? el.checked : []);
    if (!states.length) return;
    const layout = readLayout();
    TARGET_COLS.forEach((id, idx) => {
      const col = document.getElementById(id);
      const visible = Boolean(states[idx]);
      if (col) col.hidden = !visible;
      layout[id] = visible;
    });
    try { localStorage.setItem(LAYOUT_KEY, JSON.stringify(layout)); } catch (_) {}
  });
}

function wireNewBumper() {
  const el = document.getElementById('pb-new-bumper');
  if (!el) return;
  el.addEventListener('hit', () => {
    const btn = document.getElementById('cockpit-new');
    if (btn) btn.click();
  });
}

function wireResetDrain() {
  const el = document.getElementById('pb-reset-drain');
  if (!el) return;
  const status = document.getElementById('cockpit-status');
  let prevStatus = 'idle';
  el.addEventListener('delete', () => {
    if (status) {
      prevStatus = status.textContent || 'idle';
      status.textContent = 'draining — shoot again to undo';
    }
  });
  el.addEventListener('undo', () => {
    if (status) status.textContent = prevStatus;
  });
  el.addEventListener('commit', () => {
    const input = document.getElementById('cockpit-text');
    const form = document.getElementById('cockpit-form');
    if (input && form) {
      input.value = '/new';
      form.requestSubmit();
    }
    if (status) status.textContent = 'fresh session';
    setTimeout(() => {
      if (typeof el.reset === 'function') el.reset();
    }, 800);
  });
}

function wireSendPlunger() {
  const el = document.getElementById('pb-send-plunger');
  const form = document.getElementById('cockpit-form');
  if (!el || !form) return;
  let firingFromPlunger = false;
  el.addEventListener('send', () => {
    const input = document.getElementById('cockpit-text');
    if (!input || !input.value.trim()) return;
    firingFromPlunger = true;
    try { form.requestSubmit(); }
    finally { setTimeout(() => { firingFromPlunger = false; }, 120); }
  });
  form.addEventListener('submit', () => {
    if (!firingFromPlunger && typeof el.fire === 'function') {
      try { el.fire(); } catch (_) { /* plunger busy */ }
    }
  });
}

export function bootPinballDeck() {
  wireFocusToggle();
  wireSoundToggle();
  wireColumnTargets();
  wireNewBumper();
  wireResetDrain();
  wireSendPlunger();
}
