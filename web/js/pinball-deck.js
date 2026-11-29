// pinball-deck — wires the 4 high-utility finktheartist/pinball-ui Web Components
// (<pinball-toggle>, <pinball-targets>, <pinball-drain>, <pinball-plunger>),
// the live Backglass Telemetry Scoreboard (TURNS, TOOLS, GOALS, COST), and
// the mobile Playfield Apron tab switcher.
import { toggleFocusMode } from './cockpit-ux.js';

const LAYOUT_KEY = 'theseus-deck-layout-v2';
const SOUND_KEY = 'theseus-pinball-sound-v1';
const TARGET_COLS = ['col-flow', 'col-tools', 'col-rsi', 'col-system'];

function padReel(n, digits = 4) {
  return String(Math.max(0, Math.floor(Number(n) || 0))).padStart(digits, '0');
}

function syncCostReel() {
  const hud = document.getElementById('cockpit-usage-hud');
  if (!hud) return;
  const m = String(hud.textContent || '').match(/\$[0-9]+(?:\.[0-9]+)?/);
  if (!m) return;
  const costEl = document.getElementById('pb-cost-val');
  const mCostEl = document.getElementById('pb-m-cost');
  if (costEl) costEl.textContent = m[0];
  if (mCostEl) mCostEl.textContent = m[0];
}

export function updatePinballScoreboard(st) {
  if (!st || typeof st !== 'object') return;
  const setPair = (a, b, arr) => {
    if (!Array.isArray(arr)) return;
    const v = padReel(arr.length, 4);
    const ea = document.getElementById(a);
    const eb = document.getElementById(b);
    if (ea) ea.textContent = v;
    if (eb) eb.textContent = v;
  };
  setPair('pb-turns-val', 'pb-m-turns', st.turns);
  setPair('pb-tools-val', 'pb-m-tools', st.tools);
  setPair('pb-goals-val', 'pb-m-goals', st.goals);
  syncCostReel();
}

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
  const say = document.getElementById('pb-targets-said');
  if (!el) return;
  const updateSaid = () => {
    if (!say) return;
    const sel = Array.isArray(el.selected) ? el.selected : [];
    say.textContent = sel.length ? sel.join(' · ') : 'Cockpit Only';
  };
  const syncFromDom = () => {
    const active = [];
    TARGET_COLS.forEach((id, idx) => {
      const col = document.getElementById(id);
      if (col && !col.hidden) active.push(idx);
    });
    el.setAttribute('checked', active.join(','));
    updateSaid();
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
    updateSaid();
  });
  el.addEventListener('bonus', () => {
    if (say) say.textContent = 'ALL FOUR LANES LIT';
  });
}

function wireResetDrain() {
  const el = document.getElementById('pb-reset-drain');
  const say = document.getElementById('pb-drain-said');
  const status = document.getElementById('cockpit-status');
  if (!el) return;
  let prevStatus = 'idle';
  el.addEventListener('delete', () => {
    if (status) {
      prevStatus = status.textContent || 'idle';
      status.textContent = 'draining — shoot again';
    }
    if (say) say.textContent = 'Press SHOOT AGAIN to undo';
  });
  el.addEventListener('undo', () => {
    if (status) status.textContent = prevStatus;
    if (say) say.textContent = 'Saved';
  });
  el.addEventListener('commit', () => {
    const input = document.getElementById('cockpit-text');
    const form = document.getElementById('cockpit-form');
    if (input && form) {
      input.value = '/new';
      form.requestSubmit();
    }
    if (status) status.textContent = 'fresh session';
    if (say) say.textContent = 'Session reset (/new)';
    setTimeout(() => {
      if (typeof el.reset === 'function') el.reset();
      if (say) say.textContent = 'Drain /new';
    }, 1200);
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

function wireCostObserver() {
  const hud = document.getElementById('cockpit-usage-hud');
  if (!hud) return;
  syncCostReel();
  new MutationObserver(syncCostReel).observe(hud, {
    childList: true,
    characterData: true,
    subtree: true,
  });
}

function setMobilePane(pane) {
  if (pane !== 'cockpit' && document.body.classList.contains('focus-mode')) {
    toggleFocusMode(false);
  }
  document.documentElement.setAttribute('data-mobile-pane', pane);
  if (pane !== 'apron') {
    const col = document.getElementById('col-' + pane);
    if (col) col.hidden = false;
  }
  document.querySelectorAll('#pb-mobile-nav button[data-pane]').forEach((btn) => {
    btn.setAttribute('aria-pressed', btn.dataset.pane === pane ? 'true' : 'false');
  });
}

function wireApronQuick() {
  const apron = document.getElementById('pb-apron');
  if (!apron) return;
  apron.addEventListener('click', (ev) => {
    const btn = ev.target.closest('button[data-apron-action]');
    if (!btn) return;
    const act = btn.dataset.apronAction;
    if (act === 'skills') window.dispatchEvent(new CustomEvent('theseus:open-skills'));
    else if (act === 'diff') window.dispatchEvent(new CustomEvent('theseus:open-diff'));
    else if (act === 'kanban') window.dispatchEvent(new CustomEvent('theseus:open-kanban'));
    else if (act === 'rsi' || act === 'schedules' || act === 'system') {
      const col = document.getElementById('col-' + act);
      if (col) {
        col.hidden = false;
        if (window.innerWidth <= 640) setMobilePane(act);
        else col.scrollIntoView({ behavior: 'smooth', inline: 'nearest' });
      }
    }
  });
}

function wireMobileNav() {
  const nav = document.getElementById('pb-mobile-nav');
  if (!nav) return;
  setMobilePane('cockpit');
  nav.addEventListener('click', (ev) => {
    const btn = ev.target.closest('button[data-pane]');
    if (btn) setMobilePane(btn.dataset.pane);
  });
}

export function bootPinballDeck() {
  wireFocusToggle();
  wireSoundToggle();
  wireColumnTargets();
  wireResetDrain();
  wireSendPlunger();
  wireCostObserver();
  wireApronQuick();
  wireMobileNav();
}
