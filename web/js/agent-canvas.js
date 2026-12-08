// agent-canvas.js — Unified Visual Agent Canvas (#canvas-dialog, g a chord):
// Beads Kanban, 7-Slot Context & Cache Meter, Review Queue, and Control Plane.
// Zero innerHTML; pure DOM nodes and shared api.js auth/401 transport.
import { get, post } from './api.js';
import { getActiveSession } from './cockpit.js';
import { showToast } from './ops-drawer.js';

// Last beads command result, kept across the board re-render that follows a
// successful verb: refreshing the kanban replaces the pane, and a confirmation
// that vanishes with it is not a confirmation.
let lastBeadsOutput = '';

export function groupBeadsByColumn(beads, readyIds = []) {
  const readySet = new Set((readyIds || []).map(String));
  const cols = { ready: [], in_progress: [], blocked: [], done: [] };
  for (const b of beads || []) {
    const st = String(b.status || 'open').toLowerCase();
    if (st === 'done' || st === 'closed') cols.done.push(b);
    else if (st === 'blocked') cols.blocked.push(b);
    else if (st === 'in_progress' || st === 'claimed') cols.in_progress.push(b);
    else if (readySet.size === 0 || readySet.has(String(b.id))) cols.ready.push(b);
    else cols.blocked.push(b);
  }
  return cols;
}

export function computeSlotWidthPct(tokens, total) {
  const t = Number(tokens) || 0;
  const tot = Number(total) || 0;
  if (tot <= 0 || t <= 0) return 0;
  return Math.max(0, Math.min(100, Math.round((t / tot) * 100)));
}

export function formatCostGuardPill(cg) {
  if (!cg) return { tone: 'ok', text: 'Cost Guard: unavailable' };
  const status = String(cg.status || 'ok').toLowerCase();
  const tone = status === 'halt' ? 'halt' : (status === 'warn' ? 'warn' : 'ok');
  const usd = Number(cg['daily-usd'] || 0).toFixed(4);
  const turns = Number(cg['daily-turns'] || 0);
  const unpriced = Number(cg['daily-unpriced-tokens'] || 0);
  const cap = cg['daily-cap-usd'];
  const pct = cap ? ` (${Math.round(Number(cg.utilization || 0) * 100)}% of $${Number(cap).toFixed(2)})` : '';
  const unp = unpriced > 0 ? ` · ${unpriced} unpriced tok` : '';
  return {
    tone,
    text: `Cost Guard [${tone.toUpperCase()}] · 24h $${usd}${pct} · ${turns} turns${unp}`,
  };
}

export function formatToolBreakersPill(data) {
  const breakers = (data && data.breakers) || {};
  const entries = Object.entries(breakers);
  const open = entries.filter(([, v]) => String(v?.state || '').toLowerCase() === 'open').map(([k]) => k);
  const half = entries.filter(([, v]) => String(v?.state || '').toLowerCase() === 'half-open').map(([k]) => k);
  if (open.length > 0) {
    return { tone: 'halt', text: `Tool Breakers [OPEN] · ${open.length} open (${open.join(', ')})` };
  }
  if (half.length > 0) {
    return { tone: 'warn', text: `Tool Breakers [PROBING] · ${half.length} half-open (${half.join(', ')})` };
  }
  return { tone: 'ok', text: 'Tool Breakers [OK] · all closed' };
}

function el(tag, cls, text) {
  const node = document.createElement(tag);
  if (cls) node.className = cls;
  if (text !== undefined && text !== null) node.textContent = String(text);
  return node;
}

function renderKanbanTab(pane, data, refresh) {
  pane.replaceChildren();
  const addForm = el('form', 'ops-inline-form');
  const titleIn = document.createElement('input');
  titleIn.type = 'text';
  titleIn.placeholder = 'New bead task title…';
  titleIn.setAttribute('aria-label', 'New bead title');
  const addBtn = el('button', null, '+ Add Bead');
  addBtn.type = 'submit';
  addForm.append(titleIn, addBtn);
  addForm.addEventListener('submit', async (e) => {
    e.preventDefault();
    const title = titleIn.value.trim();
    if (!title) return;
    try {
      await post('/api/beads', { action: 'add', title, priority: 'p1' });
      titleIn.value = '';
      showToast('Added bead task', 'ok');
      refresh();
    } catch (ex) { showToast(`Add failed: ${ex.message}`, 'err'); }
  });
  pane.appendChild(addForm);

  const grouped = groupBeadsByColumn(data?.beads || [], data?.ready || []);
  const grid = el('div', 'canvas-kanban');
  const columns = [
    ['ready', 'Ready'],
    ['in_progress', 'In Progress'],
    ['blocked', 'Blocked'],
    ['done', 'Done'],
  ];
  for (const [key, label] of columns) {
    const col = el('section', 'canvas-col');
    col.appendChild(el('h4', null, `${label} (${grouped[key].length})`));
    const list = el('div', 'canvas-col-list');
    if (grouped[key].length === 0) {
      list.appendChild(el('p', 'dim mono', 'Empty'));
    } else {
      for (const b of grouped[key].slice(0, 12)) {
        const card = el('div', 'canvas-bead-card');
        card.appendChild(el('div', 'mono', `${b.id || ''} · ${b.priority || 'p2'}`));
        card.appendChild(el('div', null, b.title || 'Untitled'));
        if (key !== 'done') {
          const doneBtn = el('button', null, 'Mark Done');
          doneBtn.type = 'button';
          doneBtn.addEventListener('click', async () => {
            try {
              await post('/api/beads', { action: 'done', id: b.id, witness: 'agent-canvas' });
              showToast(`Closed ${b.id}`, 'ok');
              refresh();
            } catch (ex) { showToast(`Close failed: ${ex.message}`, 'err'); }
          });
          card.appendChild(doneBtn);
        }
        list.appendChild(card);
      }
    }
    col.appendChild(list);
    grid.appendChild(col);
  }
  pane.appendChild(grid);

  // The full `bb beads` verb table, reachable from the deck. The board above
  // covers add/done; everything else (claim, renew, reclaim, complete --witness,
  // dep, show, blocked, waves) runs here through the same parser the terminal
  // and Telegram use, so no verb needs a second UI.
  const cmdForm = el('form', 'ops-inline-form');
  const cmdIn = document.createElement('input');
  cmdIn.type = 'text';
  cmdIn.placeholder = 'beads <verb> [args] — e.g. claim bd-123 moe';
  cmdIn.setAttribute('aria-label', 'Beads command');
  const cmdBtn = el('button', null, 'Run');
  cmdBtn.type = 'submit';
  const cmdOut = el('pre', 'mono dim');
  cmdOut.setAttribute('aria-live', 'polite');
  cmdOut.textContent = lastBeadsOutput;
  cmdForm.append(cmdIn, cmdBtn);
  cmdForm.addEventListener('submit', async (e) => {
    e.preventDefault();
    const argv = cmdIn.value.trim().split(/\s+/).filter(Boolean);
    if (argv.length === 0) return;
    cmdOut.textContent = 'running…';
    try {
      const r = await post('/api/beads', { action: 'cli', argv });
      lastBeadsOutput = r.output || '(no output)';
      if (r.ok) {
        cmdIn.value = '';
        refresh();
      } else {
        cmdOut.textContent = lastBeadsOutput;
      }
    } catch (ex) {
      lastBeadsOutput = `error: ${ex.message}`;
      cmdOut.textContent = lastBeadsOutput;
    }
  });
  pane.appendChild(cmdForm);
  pane.appendChild(cmdOut);
}

function renderContextTab(pane, budget, costGuard, toolBreakers, refresh) {
  pane.replaceChildren();
  const card = el('section', 'ops-card');
  card.appendChild(el('h3', null, '7-Slot Context & Prompt-Cache Telemetry'));
  if (costGuard) {
    const pill = formatCostGuardPill(costGuard);
    const pillEl = el('div', `ops-pill cost-pill-${pill.tone}`, pill.text);
    pillEl.setAttribute('role', 'status');
    pillEl.setAttribute('aria-live', 'polite');
    card.appendChild(pillEl);
  }
  if (toolBreakers) {
    const bPill = formatToolBreakersPill(toolBreakers);
    const row = el('div', 'ops-pill-row');
    const bEl = el('div', `ops-pill cost-pill-${bPill.tone}`, bPill.text);
    bEl.setAttribute('role', 'status');
    bEl.setAttribute('aria-live', 'polite');
    row.appendChild(bEl);
    if (bPill.tone !== 'ok') {
      const resetBtn = el('button', null, 'Reset Breakers');
      resetBtn.type = 'button';
      resetBtn.setAttribute('aria-label', 'Reset tool circuit breakers');
      resetBtn.addEventListener('click', async () => {
        try {
          await post('/api/tool-breakers/reset', {});
          showToast('Tool circuit breakers reset', 'ok');
          if (refresh) refresh();
        } catch (ex) { showToast(`Reset failed: ${ex.message}`, 'err'); }
      });
      row.appendChild(resetBtn);
    }
    card.appendChild(row);
  }
  if (!budget) {
    card.appendChild(el('p', 'dim', 'Context budget unavailable.'));
    pane.appendChild(card);
    return;
  }
  const acct = budget.account || {};
  const cache = budget.cache || {};
  const rot = budget.rot || {};
  const econ = budget.economics || {};
  const total = Math.max(1, Number(acct['total-tokens']) || 1);

  card.appendChild(el('p', 'mono',
    `Total ${acct['total-tokens'] ?? 0} / ${acct['window-tokens'] ?? 200000} tok · ` +
    `Cache: ${cache['cache-safe?'] ? 'STABLE' : 'BUSTED'} · ` +
    `Rot Health: ${rot.score ?? 100}/100 (${rot.band || 'healthy'}) · ` +
    `Saved: ${Math.round(Number(econ['savings-pct']) || 0)}%`));

  const bar = el('div', 'canvas-meter');
  const slots = acct.slots || {};
  const order = ['system', 'rules', 'tools', 'repo-map', 'memory', 'history', 'scratchpad'];
  for (const name of order) {
    const info = slots[name] || { tokens: 0 };
    const pct = computeSlotWidthPct(info.tokens, total);
    const seg = el('div', `canvas-seg canvas-seg-${name}`);
    seg.style.width = `${Math.max(4, pct)}%`;
    seg.title = `${name}: ${info.tokens} tok (${pct}%)`;
    bar.appendChild(seg);
  }
  card.appendChild(bar);

  for (const name of order) {
    const info = slots[name] || { tokens: 0 };
    const row = el('div', 'ops-row');
    row.appendChild(el('span', 'mono', name));
    row.appendChild(el('span', 'mono dim', `${info.tokens} tok (${computeSlotWidthPct(info.tokens, total)}%)`));
    card.appendChild(row);
  }
  pane.appendChild(card);
}

function renderReviewsTab(pane, reviewData, refresh) {
  pane.replaceChildren();
  const card = el('section', 'ops-card');
  card.appendChild(el('h3', null, 'Async Multi-Lens Review Queue'));
  const items = reviewData?.reviews || [];
  if (items.length === 0) {
    card.appendChild(el('p', 'dim', 'Review queue is clear — no pending change packets.'));
    pane.appendChild(card);
    return;
  }
  for (const pkt of items.slice(0, 12)) {
    const row = el('div', 'ops-row');
    row.appendChild(el('span', 'mono', `${pkt.id} · ${pkt.title} · risk=${pkt['risk-score']}/100 [${pkt.status}]`));
    if (pkt.status === 'pending') {
      const actions = el('div', 'ops-pill-row');
      const okBtn = el('button', null, 'Approve');
      okBtn.type = 'button';
      okBtn.addEventListener('click', async () => {
        try {
          await post('/api/reviews', { action: 'approve', id: pkt.id, reviewer: 'owner' });
          showToast(`Approved ${pkt.id}`, 'ok');
          refresh();
        } catch (ex) { showToast(`Approve failed: ${ex.message}`, 'err'); }
      });
      const rejBtn = el('button', null, 'Reject');
      rejBtn.type = 'button';
      rejBtn.addEventListener('click', async () => {
        try {
          await post('/api/reviews', { action: 'reject', id: pkt.id, reviewer: 'owner', reason: 'Requested changes from Canvas' });
          showToast(`Requested changes on ${pkt.id}`, 'warn');
          refresh();
        } catch (ex) { showToast(`Reject failed: ${ex.message}`, 'err'); }
      });
      actions.append(okBtn, rejBtn);
      row.appendChild(actions);
    }
    card.appendChild(row);
  }
  pane.appendChild(card);
}

function renderControlTab(pane, hooksRes, policyRes, recipesRes, bbRes, refresh) {
  pane.replaceChildren();
  const strip = el('div', 'canvas-strip');

  const hCard = el('section', 'ops-card');
  hCard.appendChild(el('h3', null, 'Lifecycle Hooks'));
  hCard.appendChild(el('p', 'mono', `${(hooksRes?.hooks || []).length} loaded rules`));
  strip.appendChild(hCard);

  const pCard = el('section', 'ops-card');
  pCard.appendChild(el('h3', null, 'Permission Policy'));
  pCard.appendChild(el('p', 'mono', `Profile: ${policyRes?.profile || 'workspace-write'} · Audit: ${(policyRes?.audit || []).length}`));
  strip.appendChild(pCard);

  const rCard = el('section', 'ops-card');
  rCard.appendChild(el('h3', null, 'Typed Recipes'));
  rCard.appendChild(el('p', 'mono', `${recipesRes?.count ?? 0} discovered`));
  const firstId = recipesRes?.recipes?.[0]?.id;
  if (firstId) {
    const planBtn = el('button', null, `Dry-run ${firstId}`);
    planBtn.type = 'button';
    planBtn.addEventListener('click', async () => {
      try {
        const res = await post('/api/recipes', { action: 'plan', id: firstId, params: {} });
        showToast(`${firstId}: ${(res.steps || []).length} resolved step(s)`, 'ok');
      } catch (ex) { showToast(`Plan failed: ${ex.message}`, 'err'); }
    });
    rCard.appendChild(planBtn);
  }
  strip.appendChild(rCard);

  const bCard = el('section', 'ops-card');
  bCard.appendChild(el('h3', null, 'Swarm Blackboard'));
  bCard.appendChild(el('p', 'mono', bbRes?.summary || '0 active leases'));
  const sweepBtn = el('button', null, 'Sweep Expired Leases');
  sweepBtn.type = 'button';
  sweepBtn.addEventListener('click', async () => {
    try {
      const r = await post('/api/blackboard', { action: 'sweep' });
      showToast(`Swept ${r.swept ?? 0} expired lease(s)`, 'ok');
      refresh();
    } catch (ex) { showToast(`Sweep failed: ${ex.message}`, 'err'); }
  });
  bCard.appendChild(sweepBtn);
  strip.appendChild(bCard);

  pane.appendChild(strip);
}

export function bootAgentCanvas() {
  const dlg = document.getElementById('canvas-dialog');
  const body = document.getElementById('canvas-body');
  const trigger = document.getElementById('cockpit-canvas-btn');
  const closeBtn = document.getElementById('canvas-close');
  const refreshBtn = document.getElementById('canvas-refresh');
  const tabBtns = Array.from(document.querySelectorAll('#canvas-dialog [data-canvas-tab]'));
  if (!dlg || !body) return;

  let activeTab = 'kanban';
  let pollTimer = null;

  const setActiveTabUi = () => {
    for (const btn of tabBtns) {
      const on = btn.dataset.canvasTab === activeTab;
      btn.classList.toggle('active', on);
      btn.setAttribute('aria-selected', on ? 'true' : 'false');
    }
  };

  const refresh = async () => {
    setActiveTabUi();
    const session = getActiveSession ? (getActiveSession() || 'web') : 'web';
    const [beadsRes, budgetRes, costRes, breakersRes, reviewsRes, hooksRes, policyRes, recipesRes, bbRes] = await Promise.allSettled([
      get('/api/beads'),
      get('/api/context-budget'),
      get('/api/cost-guard?session=' + encodeURIComponent(session)),
      get('/api/tool-breakers'),
      get('/api/reviews'),
      get('/api/hooks'),
      get('/api/policy?session=' + encodeURIComponent(session)),
      get('/api/recipes'),
      get('/api/blackboard'),
    ]);
    const val = (r) => (r.status === 'fulfilled' ? r.value : null);
    if (activeTab === 'kanban') renderKanbanTab(body, val(beadsRes), () => refresh());
    else if (activeTab === 'context') renderContextTab(body, val(budgetRes), val(costRes), val(breakersRes), () => refresh());
    else if (activeTab === 'reviews') renderReviewsTab(body, val(reviewsRes), () => refresh());
    else renderControlTab(body, val(hooksRes), val(policyRes), val(recipesRes), val(bbRes), () => refresh());
  };

  const openCanvas = () => {
    document.body.classList.remove('focus-mode');
    if (!dlg.open) dlg.showModal();
    refresh().catch(() => {});
    if (!pollTimer) {
      pollTimer = setInterval(() => {
        if (dlg.open && !document.hidden) refresh().catch(() => {});
      }, 7000);
    }
  };

  const closeCanvas = () => {
    if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
    if (dlg.open) dlg.close();
  };

  for (const btn of tabBtns) {
    btn.addEventListener('click', () => {
      activeTab = btn.dataset.canvasTab || 'kanban';
      refresh().catch(() => {});
    });
  }
  if (trigger) trigger.addEventListener('click', openCanvas);
  if (closeBtn) closeBtn.addEventListener('click', closeCanvas);
  if (refreshBtn) refreshBtn.addEventListener('click', () => refresh().catch(() => {}));
  dlg.addEventListener('close', () => {
    if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
  });
  window.addEventListener('theseus:open-canvas', openCanvas);
}
