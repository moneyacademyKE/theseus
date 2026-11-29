// pinball-deck — wires ALL SEVEN real finktheartist/pinball-ui Web Components
// (<pinball-toggle>, <pinball-slider>, <pinball-plunger>, <pinball-stepper>,
// <pinball-targets>, <pinball-drain>, <pinball-bumper>, <pinball-bumpers>)
// plus the live Backglass Mechanical Scoreboard.
import { toggleFocusMode } from './cockpit-ux.js';

const LAYOUT_KEY = 'theseus-deck-layout-v2';
const SOUND_KEY = 'theseus-pinball-sound-v1';
const SCALE_KEY = 'theseus-pinball-scale-v1';
const TARGET_COLS = ['col-flow', 'col-tools', 'col-rsi', 'col-goals'];

let bonusScore = 0;

function padReel(n, digits = 4) {
  return String(Math.max(0, Math.floor(Number(n) || 0))).padStart(digits, '0');
}

function bumpScore(pts) {
  bonusScore += Number(pts) || 0;
  const el = document.getElementById('pb-score-val');
  if (el) el.textContent = padReel(bonusScore, 5);
}

export function updatePinballScoreboard(st) {
  if (!st || typeof st !== 'object') return;
  const turnsEl = document.getElementById('pb-turns-val');
  const toolsEl = document.getElementById('pb-tools-val');
  const goalsEl = document.getElementById('pb-goals-val');
  if (turnsEl && Array.isArray(st.turns)) turnsEl.textContent = padReel(st.turns.length, 4);
  if (toolsEl && Array.isArray(st.tools)) toolsEl.textContent = padReel(st.tools.length, 4);
  if (goalsEl && Array.isArray(st.goals)) goalsEl.textContent = padReel(st.goals.length, 4);
  const stepper = document.getElementById('pb-session-step');
  const sel = document.getElementById('cockpit-session');
  if (stepper && sel && sel.options.length > 0) {
    stepper.setAttribute('max', String(Math.min(99, sel.options.length)));
    if (sel.selectedIndex >= 0) stepper.value = sel.selectedIndex + 1;
  }
}

function readLayout() {
  try { return JSON.parse(localStorage.getItem(LAYOUT_KEY) || '{}') || {}; }
  catch (_) { return {}; }
}

function wireFocusToggle() {
  const el = document.getElementById('pb-focus');
  const say = document.getElementById('pb-focus-said');
  if (!el) return;
  let syncing = false;
  const syncFromDom = () => {
    const on = document.body.classList.contains('focus-mode');
    if (Boolean(el.checked) !== on) {
      syncing = true;
      el.checked = on;
      syncing = false;
    }
    if (say) say.textContent = on ? 'Focus On' : 'Full Table';
  };
  syncFromDom();
  el.addEventListener('change', (ev) => {
    if (syncing) return;
    const on = Boolean(ev.detail ? ev.detail.checked : el.checked);
    toggleFocusMode(on);
    if (say) say.textContent = on ? 'Focus On' : 'Full Table';
    bumpScore(50);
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

function wireScaleSlider() {
  const el = document.getElementById('pb-scale');
  const say = document.getElementById('pb-scale-said');
  if (!el) return;
  const apply = (val) => {
    const px = Math.max(12, Math.min(18, Number(val) || 14.5));
    document.documentElement.style.setProperty('--transcript-size', px + 'px');
    if (say) say.textContent = px + 'px prose';
    try { localStorage.setItem(SCALE_KEY, String(px)); } catch (_) {}
  };
  try {
    const saved = Number(localStorage.getItem(SCALE_KEY));
    if (saved >= 12 && saved <= 18) { el.value = saved; apply(saved); }
  } catch (_) { /* default */ }
  el.addEventListener('input', (ev) => apply(ev.detail ? ev.detail.value : el.value));
  el.addEventListener('change', (ev) => apply(ev.detail ? ev.detail.value : el.value));
}

function wireSessionStepper() {
  const el = document.getElementById('pb-session-step');
  const say = document.getElementById('pb-stepper-said');
  if (!el) return;
  const onStep = (ev) => {
    const idx = Math.max(1, Number(ev.detail ? ev.detail.value : el.value)) - 1;
    const sel = document.getElementById('cockpit-session');
    if (sel && sel.options[idx]) {
      sel.selectedIndex = idx;
      sel.dispatchEvent(new Event('change', { bubbles: true }));
      if (say) say.textContent = 'Session #' + String(idx + 1).padStart(2, '0');
      bumpScore(25);
    } else if (say) {
      say.textContent = 'Slot #' + String(idx + 1).padStart(2, '0');
    }
  };
  el.addEventListener('change', onStep);
  el.addEventListener('input', onStep);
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
    bumpScore(100);
  });
  el.addEventListener('bonus', () => {
    if (say) say.textContent = 'ALL FOUR LANES LIT · +1000';
    bumpScore(1000);
  });
}

function wireBumpers() {
  const single = document.getElementById('pb-new-bumper');
  const cluster = document.getElementById('pb-action-bumpers');
  const say = document.getElementById('pb-bumpers-said');
  if (single) {
    single.addEventListener('hit', () => {
      bumpScore(100);
      if (say) say.textContent = '+100 · Fresh Session';
      document.getElementById('cockpit-new')?.click();
    });
  }
  if (cluster) {
    const actions = [
      ['Skills', 'cockpit-skills-btn'],
      ['Git Diff', 'cockpit-diff-btn'],
      ['Goals Board', 'cockpit-kanban-btn'],
    ];
    let hitCount = 0;
    cluster.addEventListener('hit', (ev) => {
      const pts = (ev.detail && ev.detail.points) || 100;
      bumpScore(pts);
      const [label, btnId] = actions[hitCount % actions.length];
      hitCount += 1;
      if (say) say.textContent = '+' + pts + ' · ' + label;
      if (ev.detail && ev.detail.combo === 1) {
        document.getElementById(btnId)?.click();
      }
    });
  }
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
      status.textContent = 'draining — shoot again to undo';
    }
    if (say) say.textContent = 'Draining — press SHOOT AGAIN to undo';
  });
  el.addEventListener('undo', () => {
    if (status) status.textContent = prevStatus;
    if (say) say.textContent = 'Saved — ball kicked back';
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
      if (say) say.textContent = 'Ball served';
    }, 1200);
  });
}

function wireSendPlunger() {
  const el = document.getElementById('pb-send-plunger');
  const form = document.getElementById('cockpit-form');
  if (!el || !form) return;
  let firingFromPlunger = false;
  el.addEventListener('send', () => {
    bumpScore(500);
    const input = document.getElementById('cockpit-text');
    if (!input || !input.value.trim()) return;
    firingFromPlunger = true;
    try { form.requestSubmit(); }
    finally { setTimeout(() => { firingFromPlunger = false; }, 120); }
  });
  form.addEventListener('submit', () => {
    bumpScore(500);
    if (!firingFromPlunger && typeof el.fire === 'function') {
      try { el.fire(); } catch (_) { /* plunger busy */ }
    }
  });
}

function wireMobileNav() {
  const nav = document.getElementById('pb-mobile-nav');
  if (!nav) return;
  const setPane = (pane) => {
    document.documentElement.setAttribute('data-mobile-pane', pane);
    nav.querySelectorAll('button[data-pane]').forEach((btn) => {
      btn.setAttribute('aria-pressed', btn.dataset.pane === pane ? 'true' : 'false');
    });
  };
  setPane('cockpit');
  nav.addEventListener('click', (ev) => {
    const btn = ev.target.closest('button[data-pane]');
    if (btn) setPane(btn.dataset.pane);
  });
}

export function bootPinballDeck() {
  wireFocusToggle();
  wireSoundToggle();
  wireScaleSlider();
  wireSessionStepper();
  wireColumnTargets();
  wireBumpers();
  wireResetDrain();
  wireSendPlunger();
  wireMobileNav();
}
