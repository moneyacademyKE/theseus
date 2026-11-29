// deck columns — one renderer per column. All content goes through
// textContent (el()); the two markdown surfaces (rsi digest, cockpit
// transcript) go through md.js — marked + DOMPurify, never raw
// innerHTML with data.

import { mdToNode } from './md.js';
import { get, post } from './api.js';
import { isReadOnly } from './state.js';
import { relTime, eatFull } from './time.js';
import { createMachine, registerMachine, createGate, projectAttr } from './fsm.js';

const goalDetailMachine = registerMachine(createMachine({
  name: 'goalDetail',
  initial: 'closed',
  transitions: {
    closed: ['loading'],
    loading: ['open', 'error', 'closed', 'loading'],
    open: ['acting', 'loading', 'closed'],
    acting: ['loading', 'open', 'error', 'closed'],
    error: ['loading', 'closed'],
  },
  onTransition: ({ to }) => projectAttr('#goal-detail', 'data-state', to),
}));

const goalGate = createGate();
let goalRefreshTimer = null;

function clearGoalRefreshTimer() {
  if (goalRefreshTimer) {
    clearTimeout(goalRefreshTimer);
    goalRefreshTimer = null;
  }
}

export function el(tag, cls, text) {
  const n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text != null) n.textContent = text;
  return n;
}

function pill(kind, text) {
  const p = el('span', 'pill ' + kind, text);
  return p;
}

function timeNode(value) {
  const ms = typeof value === 'number' ? value : Date.parse(value);
  const iso = Number.isFinite(ms) ? new Date(ms).toISOString() : '';
  const node = el('time', 'ts', relTime(value));
  if (iso) {
    node.dateTime = iso;
    node.dataset.ts = iso;
    node.title = eatFull(value);
  }
  return node;
}

export function refreshTimes() {
  document.querySelectorAll('time[data-ts]').forEach((node) => {
    node.textContent = relTime(node.dataset.ts);
  });
}

function clearInto(colKey) {
  const body = document.querySelector(`[data-body="${colKey}"]`);
  const count = document.querySelector(`[data-count="${colKey}"]`);
  if (body) body.replaceChildren();
  return { body, count };
}

function done(colKey, n, shown) {
  const count = document.querySelector(`[data-count="${colKey}"]`);
  if (count) {
    const total = n != null ? n : 0;
    const label = typeof n === 'number'
      ? colKey + ': ' + total + (total === 1 ? ' item' : ' items')
      : (n ? colKey + ': ' + n : colKey);
    count.textContent = shown != null && shown < total
      ? shown + '+'
      : (n != null ? String(n) : '');
    count.title = label;
    count.setAttribute('aria-label', label);
  }
  const col = document.getElementById('col-' + colKey);
  if (col) {
    col.classList.remove('flash');
    void col.offsetWidth; // restart the animation
    col.classList.add('flash');
  }
}

function card(body, parts) {
  const c = el('article', 'card');
  const r1 = el('div', 'row1');
  if (parts.ts) r1.append(timeNode(parts.ts));
  if (parts.pill) r1.append(pill(parts.pill[0], parts.pill[1]));
  c.append(r1);
  if (parts.title) c.append(el('div', 'title', parts.title));
  if (parts.sub) c.append(el('div', 'sub', parts.sub));
  body.append(c);
  return c;
}

function empty(body, text) {
  body.append(el('div', 'empty', text || 'nothing yet'));
}

// ---- flow: live turn triage + 1-click session jump ----
let flowFilter = 'all';
let lastTurns = [];

function fmtTok(n) {
  const v = Number(n);
  if (!Number.isFinite(v)) return '–';
  return v >= 1e6 ? (v / 1e6).toFixed(1) + 'M' : v >= 1e3 ? (v / 1e3).toFixed(1) + 'k' : String(v);
}

function fmtUsd(n) {
  const v = Number(n);
  if (!Number.isFinite(v) || v <= 0) return '';
  return v < 0.01 ? '$' + v.toFixed(4) : '$' + v.toFixed(2);
}

export function renderTurns(turns) {
  const { body } = clearInto('flow');
  if (!body) return;
  lastTurns = Array.isArray(turns) ? turns : [];
  if (!lastTurns.length) return empty(body, 'no turns yet — the ledger starts with the first LLM call'), done('flow', 0);

  const okCount = lastTurns.filter((t) => t.ok).length;
  const failCount = lastTurns.length - okCount;
  const passPct = Math.round((okCount / lastTurns.length) * 100);
  const totalCost = lastTurns.reduce((sum, t) => sum + (Number(t.cost) || 0), 0);

  const bar = el('div', 'lane-summary');
  const kpi = el('span', 'lane-kpi mono', `${passPct}% ok${totalCost > 0 ? ' · ' + fmtUsd(totalCost) : ''}`);
  const pills = el('div', 'lane-pills');
  const mkFilter = (key, label) => {
    const b = el('button', 'lane-pill', label);
    b.type = 'button';
    b.setAttribute('aria-pressed', flowFilter === key ? 'true' : 'false');
    b.addEventListener('click', () => { flowFilter = key; renderTurns(lastTurns); });
    return b;
  };
  pills.append(mkFilter('all', `All ${lastTurns.length}`), mkFilter('fail', `Fail ${failCount}`));
  bar.append(kpi, pills);
  body.append(bar);

  const visible = flowFilter === 'fail' ? lastTurns.filter((t) => !t.ok) : lastTurns;
  if (!visible.length) {
    empty(body, 'zero failed turns in recent flow');
  } else {
    for (const t of visible.slice(0, 60)) {
      const btn = el('button', 'card flow-card');
      btn.type = 'button';
      btn.setAttribute('aria-label', `open session ${t.session || 'default'} in cockpit`);
      const r1 = el('div', 'row1');
      if (t.ts) r1.append(timeNode(t.ts));
      r1.append(pill(t.ok ? 'ok' : 'fail', t.ok ? 'ok' : 'fail'));
      btn.append(r1, el('div', 'title', t.model || 'unknown model'));
      const meta = el('div', 'flow-meta mono');
      const costStr = fmtUsd(t.cost);
      meta.append(
        el('span', 'flow-sess', t.session || 'default'),
        el('span', 'flow-num', `${fmtTok(t.tokens)} tok${costStr ? ' · ' + costStr : ''}`),
      );
      btn.append(meta);
      btn.addEventListener('click', () => {
        if (t.session) window.dispatchEvent(new CustomEvent('theseus:open-session', { detail: t.session }));
        if (window.innerWidth <= 640) {
          document.documentElement.setAttribute('data-mobile-pane', 'cockpit');
          document.querySelectorAll('#pb-mobile-nav button[data-pane]').forEach((b) => {
            b.setAttribute('aria-pressed', b.dataset.pane === 'cockpit' ? 'true' : 'false');
          });
        }
      });
      body.append(btn);
    }
  }
  done('flow', lastTurns.length, Math.min(visible.length, 60));
}

// ---- tools: reliability & failure-rate triage ----
let toolsSort = 'failures';
let lastToolRows = [];

export function renderTools(rows) {
  const { body } = clearInto('tools');
  if (!body) return;
  lastToolRows = Array.isArray(rows) ? rows : [];
  if (!lastToolRows.length) return empty(body, 'no tool events yet'), done('tools', 0);

  const totCalls = lastToolRows.reduce((s, r) => s + (Number(r.calls) || 0), 0);
  const totOk = lastToolRows.reduce((s, r) => s + (Number(r.ok) || 0), 0);
  const totFail = lastToolRows.reduce((s, r) => s + (Number(r.fail) || 0), 0);
  const overallPct = totCalls > 0 ? Math.round((totOk / totCalls) * 100) : 100;

  const bar = el('div', 'lane-summary');
  bar.append(el('span', 'lane-kpi mono', totFail ? `${overallPct}% ok · ${totFail} fail` : `${overallPct}% ok · ${totCalls} calls`));
  const pills = el('div', 'lane-pills');
  const mkSort = (key, label) => {
    const b = el('button', 'lane-pill', label);
    b.type = 'button';
    b.setAttribute('aria-pressed', toolsSort === key ? 'true' : 'false');
    b.addEventListener('click', () => { toolsSort = key; renderTools(lastToolRows); });
    return b;
  };
  pills.append(mkSort('failures', 'Fail'), mkSort('volume', 'Vol'));
  bar.append(pills);
  body.append(bar);

  const sorted = [...lastToolRows].sort((a, b) => {
    if (toolsSort === 'volume') return (b.calls || 0) - (a.calls || 0);
    const diff = ((b.fail || 0) + (b.denied || 0)) - ((a.fail || 0) + (a.denied || 0));
    return diff !== 0 ? diff : (b.calls || 0) - (a.calls || 0);
  });

  const table = el('table', 'stat-table');
  table.append(el('caption', 'sr-only', 'tool call reliability'));
  const headRow = el('tr');
  for (const label of ['tool', 'ok%', 'call', 'fail']) {
    const th = el('th', label === 'tool' ? 'tool' : 'n', label);
    th.scope = 'col';
    headRow.append(th);
  }
  const thead = el('thead');
  thead.append(headRow);
  table.append(thead);
  const tbody = el('tbody');
  for (const r of sorted) {
    const calls = Math.max(0, Number(r.calls) || 0);
    const ok = Math.max(0, Number(r.ok) || 0);
    const fail = Math.max(0, Number(r.fail) || 0);
    const denied = Math.max(0, Number(r.denied) || 0);
    const pct = calls > 0 ? Math.round((ok / calls) * 100) : 100;
    const tone = pct >= 95 ? 'good' : pct >= 80 ? 'warn' : 'bad';
    const row = el('tr', 'tool-row');
    const nameTd = el('td', 'tool');
    nameTd.append(el('span', 'tool-name', r.tool));
    const meter = el('span', 'tool-meter');
    const fill = el('span', 'tool-meter-fill ' + tone);
    fill.style.width = pct + '%';
    meter.append(fill);
    nameTd.append(meter);
    row.append(
      nameTd,
      el('td', 'n ' + tone, pct + '%'),
      el('td', 'n', String(calls)),
      el('td', 'n ' + (fail + denied > 0 ? 'bad' : ''), String(fail + denied)),
    );
    row.title = `${r.tool}: ${ok}/${calls} ok, ${fail} fail, ${denied} denied`;
    row.addEventListener('click', () => {
      const dlg = document.getElementById('deck-inspector');
      if (!dlg) return;
      dlg.querySelector('pre').textContent = JSON.stringify({
        tool: r.tool, calls, ok, fail, denied, passRatePct: pct,
      }, null, 2);
      if (!dlg.open) dlg.showModal();
    });
    tbody.append(row);
  }
  table.append(tbody);
  body.append(table);
  done('tools', lastToolRows.length);
}

// ---- rsi: the digest, rendered as sanitized markdown ----

export function renderRsi(snap) {
  const { body } = clearInto('rsi');
  if (!snap || !snap.md) return empty(body, 'no digest yet — RSI writes the first one'), done('rsi', '');
  body.append(mdToNode(snap.md, 'digest'));
  const when = el('div', 'sub', snap.ms ? 'written ' + relTime(snap.ms) + ' ago' : '');
  when.style.padding = '8px 14px';
  body.append(when);
  done('rsi', relTime(snap.ms));
}

// ---- sessions ----
function sessionCard(body, s) {
  const c = el('button', 'card session-card');
  c.type = 'button';
  c.setAttribute('aria-label', 'open session ' + (s.id || 'session') + ' in the cockpit');
  const r1 = el('div', 'row1');
  if (s.updated) r1.append(timeNode(s.updated));
  c.append(r1);
  c.append(el('div', 'title', s.id || 'session'));
  if (s.summary) c.append(el('div', 'sub', s.summary));
  c.addEventListener('click', () => {
    window.dispatchEvent(new CustomEvent('theseus:open-session', { detail: s.id }));
  });
  body.append(c);
}

export function renderSessions(rows) {
  const { body } = clearInto('sessions');
  if (!body) return;
  if (!Array.isArray(rows) || !rows.length) return empty(body, 'no sessions yet — say something in the cockpit'), done('sessions', 0);
  for (const s of rows.slice(0, 30)) sessionCard(body, s);
  done('sessions', rows.length, Math.min(rows.length, 30));
}

// ---- goals ----
export function renderGoals(rows) {
  const { body } = clearInto('goals');
  if (!body) return;
  if (!Array.isArray(rows) || !rows.length) return empty(body, 'no goal workspaces yet'), done('goals', 0);
  for (const g of rows) {
    const c = card(body, {
      ts: g.updated || '',
      pill: g.active ? ['ok', 'live'] : ['idle', 'idle'],
      title: g.name || g.dir,
      sub: g.last || '',
    });
    c.style.cursor = 'pointer';
    c.setAttribute('role', 'button');
    c.setAttribute('tabindex', '0');
    c.setAttribute('aria-label', 'open goal detail for ' + (g.name || g.dir));
    c.addEventListener('click', () => openGoalDetail(g.dir));
    c.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); openGoalDetail(g.dir); }
    });
  }
  done('goals', rows.length);
}

// ---- goal detail: the operator drawer (run log + control verbs) ----

async function openGoalDetail(dir) {
  const dialog = document.getElementById('goal-detail');
  if (!dialog || !dir) return;
  if (!dialog.dataset.wired) {
    dialog.dataset.wired = '1';
    dialog.addEventListener('close', () => {
      clearGoalRefreshTimer();
      goalGate.invalidate();
      goalDetailMachine.force('closed');
    });
  }
  const close = document.getElementById('goal-detail-close');
  if (close && !close.dataset.wired) {
    close.dataset.wired = '1';
    close.addEventListener('click', () => dialog.close());
  }
  clearGoalRefreshTimer();
  const token = goalGate.next();
  goalDetailMachine.force('loading', { dir });

  const title = document.getElementById('goal-detail-title');
  const meta = document.getElementById('goal-detail-meta');
  const log = document.getElementById('goal-detail-log');
  const actions = document.getElementById('goal-detail-actions');
  const note = document.getElementById('goal-detail-note');
  if (title) title.textContent = dir;
  if (log) log.replaceChildren(el('div', 'dim', 'loading…'));
  if (meta) meta.replaceChildren();
  if (note) { note.textContent = ''; note.hidden = true; }
  // Guard .open so post-action refreshes never throw InvalidStateError.
  if (!dialog.open) dialog.showModal();
  try {
    const g = await get('/api/goal-detail?id=' + encodeURIComponent(dir));
    if (!goalGate.isCurrent(token) || !dialog.open) return;
    if (meta) {
      meta.append(
        el('span', 'pill ' + (g.verdict === 'fulfilled' ? 'ok' : g.verdict === 'halted' ? 'fail' : 'idle'), g.verdict),
        el('span', 'dim', ' · control: ' + (g.control && g.control.state ? g.control.state : '?')),
        el('span', 'dim', ' · ' + (g['log-lines'] || 0) + ' log lines'));
    }
    if (log) {
      log.replaceChildren();
      for (const line of (g.log || [])) log.append(el('div', 'logline', line));
      if (!(g.log || []).length) log.append(el('div', 'dim', 'no run.log yet — authored or never launched'));
    }
    if (actions) {
      actions.replaceChildren();
      const ro = isReadOnly();
      for (const verb of ['pause', 'resume', 'stop', 'cancel']) {
        const b = el('button', 'goal-verb ' + (verb === 'stop' || verb === 'cancel' ? 'danger' : ''), verb);
        b.disabled = ro;
        b.setAttribute('aria-label', verb + ' goal ' + dir);
        b.onclick = async () => {
          b.disabled = true;
          goalDetailMachine.force('acting', { dir, verb });
          try {
            const result = await post('/api/goal-control', { id: dir, action: verb });
            if (!goalGate.isCurrent(token) || !dialog.open) return;
            if (note) { note.textContent = verb + ': ' + (result.state || result['command'] || JSON.stringify(result)); note.hidden = false; }
            clearGoalRefreshTimer();
            goalRefreshTimer = setTimeout(() => {
              goalRefreshTimer = null;
              if (dialog.open) openGoalDetail(dir);
            }, 800);
          } catch (e) {
            if (!goalGate.isCurrent(token) || !dialog.open) return;
            goalDetailMachine.force('error', { dir, verb, error: e && e.message });
            if (note) { note.textContent = verb + ' failed — ' + e.message; note.hidden = false; }
            b.disabled = false;
          }
        };
        actions.append(b);
      }
    }
    goalDetailMachine.force('open', { dir });
  } catch (e) {
    if (!goalGate.isCurrent(token)) return;
    goalDetailMachine.force('error', { dir, error: e && e.message });
    if (log) log.replaceChildren(el('div', 'empty', 'detail unavailable — ' + e.message));
  }
}

// ---- schedules ----
export function renderSchedules(rows) {
  const { body } = clearInto('schedules');
  if (!Array.isArray(rows) || !rows.length) return empty(body, 'no schedule runs yet'), done('schedules', 0);
  for (const r of rows.slice(0, 40)) {
    card(body, {
      ts: r.at,
      pill: r.status === 'ok' ? ['ok', 'ok'] : ['fail', r.status || 'fail'],
      title: r.id || 'schedule',
      sub: r.final || '',
    });
  }
  done('schedules', rows.length, Math.min(rows.length, 40));
}

// ---- system ----
export function renderSystem(st) {
  const { body } = clearInto('system');
  if (!st) return empty(body, 'no status snapshot'), done('system', '');
  const list = el('dl', 'system-list');
  body.append(list);
  const kv = (k, v, cls) => {
    const row = el('div', 'kv');
    row.append(el('dt', 'k', k), el('dd', 'v' + (cls ? ' ' + cls : ''), v));
    list.append(row);
  };
  kv('poller', st.poller && st.poller.alive ? 'up (' + (st.poller.pid || '?') + ')' : 'DOWN',
     st.poller && st.poller.alive ? 'good' : 'bad');
  kv('events', String(st.events));
  kv('tool events', String(st.tool_events));
  kv('last event', st.last_event ? relTime(st.last_event) + ' ago' : '—');
  kv('digest', st.digest_ms ? relTime(st.digest_ms) + ' ago' : '—');
  kv('schedules', String(st.schedules));
  kv('goals', String(st.goal_count));
  kv('server time', st.now ? eatFull(st.now) : '—');
  done('system', '');
}
