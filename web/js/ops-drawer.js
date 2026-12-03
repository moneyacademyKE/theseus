// ops-drawer.js — Live Operations Drawer (Health, Outbox Replay, Orchestrator,
// Beads DAG, Modes switcher, Checkpoints) + accessible toast stack + g-chord guard.
// Zero innerHTML; uses safe DOM creation and shared api.js auth/401 transport.
import { get, post } from './api.js';
import { getActiveSession } from './cockpit.js';

export function isEditableTarget(el) {
  if (!el || !el.tagName) return false;
  const tag = String(el.tagName).toLowerCase();
  return tag === 'input' || tag === 'textarea' || tag === 'select' || Boolean(el.isContentEditable);
}

export function showToast(message, tone = 'info', durationMs = 3600) {
  if (typeof document === 'undefined' || !document.body) return null;
  let stack = document.getElementById('toast-stack');
  if (!stack) {
    stack = document.createElement('div');
    stack.id = 'toast-stack';
    stack.className = 'toast-stack';
    stack.setAttribute('aria-live', 'polite');
    document.body.appendChild(stack);
  }
  const toast = document.createElement('div');
  toast.className = `toast toast-${tone}`;
  const msg = document.createElement('span');
  msg.textContent = String(message || '');
  const close = document.createElement('button');
  close.type = 'button';
  close.className = 'toast-close';
  close.setAttribute('aria-label', 'dismiss notification');
  close.textContent = '×';
  close.addEventListener('click', () => toast.remove());
  toast.append(msg, close);
  stack.appendChild(toast);
  if (durationMs > 0) setTimeout(() => toast.remove(), durationMs);
  return toast;
}

function makeCard(title) {
  const sec = document.createElement('section');
  sec.className = 'ops-card';
  const h = document.createElement('h3');
  h.textContent = title;
  sec.appendChild(h);
  return sec;
}

async function renderOpsData(body) {
  body.replaceChildren();
  const loading = document.createElement('div');
  loading.className = 'mono dim';
  loading.textContent = 'Loading live runtime telemetry…';
  body.appendChild(loading);

  const session = getActiveSession ? (getActiveSession() || 'web') : 'web';
  const [health, orch, beads, modesRes, cps] = await Promise.allSettled([
    get('/api/health'),
    get('/api/orchestrator'),
    get('/api/beads'),
    get('/api/modes?session=' + encodeURIComponent(session)),
    get('/api/checkpoints?session=' + encodeURIComponent(session)),
  ]);
  body.replaceChildren();

  const hCard = makeCard('Runtime Health');
  if (health.status === 'fulfilled') {
    const h = health.value;
    const p = document.createElement('p');
    p.className = 'mono';
    p.textContent = `${h.version || 'theseus'} · outbox pending=${h.outbox?.pending ?? 0} dead=${h.outbox?.dead ?? 0} · pending turns=${h['pending-turns']?.count ?? 0}`;
    hCard.appendChild(p);
    if ((h.outbox?.dead ?? 0) > 0) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.textContent = 'Replay dead letters';
      btn.addEventListener('click', async () => {
        try {
          const r = await post('/api/outbox/replay', {});
          showToast(`Replayed ${r.replayed || 0} outbox message(s)`, 'ok');
          renderOpsData(body);
        } catch (ex) { showToast(`Replay failed: ${ex.message}`, 'err'); }
      });
      hCard.appendChild(btn);
    }
  } else {
    const p = document.createElement('p');
    p.className = 'dim';
    p.textContent = 'Health unavailable';
    hCard.appendChild(p);
  }
  body.appendChild(hCard);

  const mCard = makeCard(`Modes (${session})`);
  if (modesRes.status === 'fulfilled') {
    const active = modesRes.value.active;
    const row = document.createElement('div');
    row.className = 'ops-pill-row';
    for (const [k, spec] of Object.entries(modesRes.value.modes || {})) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = k === active ? 'ops-pill active' : 'ops-pill';
      btn.textContent = spec.label || k;
      btn.addEventListener('click', async () => {
        try {
          await post('/api/mode', { session, mode: k });
          showToast(`Switched mode to ${k}`, 'ok');
          renderOpsData(body);
        } catch (ex) { showToast(`Mode switch failed: ${ex.message}`, 'err'); }
      });
      row.appendChild(btn);
    }
    mCard.appendChild(row);
  }
  body.appendChild(mCard);

  const oCard = makeCard('Autonomous Orchestrator');
  const form = document.createElement('form');
  form.className = 'ops-inline-form';
  const gIn = document.createElement('input');
  gIn.type = 'text';
  gIn.placeholder = 'Launch autonomous goal…';
  gIn.setAttribute('aria-label', 'orchestrator goal');
  const gBtn = document.createElement('button');
  gBtn.type = 'submit';
  gBtn.textContent = 'Launch';
  form.append(gIn, gBtn);
  form.addEventListener('submit', async (e) => {
    e.preventDefault();
    const goal = gIn.value.trim();
    if (!goal) return;
    try {
      const res = await post('/api/orchestrator/run', { goal });
      gIn.value = '';
      showToast(`Orchestrator ${res['run-id']} launched`, 'ok');
      renderOpsData(body);
    } catch (ex) { showToast(`Launch failed: ${ex.message}`, 'err'); }
  });
  oCard.appendChild(form);
  if (orch.status === 'fulfilled') {
    for (const run of (orch.value.runs || []).slice(0, 6)) {
      const row = document.createElement('div');
      row.className = 'ops-row mono';
      const lbl = document.createElement('span');
      lbl.textContent = `${run['run-id']} [${run.status}] ${run.goal || ''}`;
      row.appendChild(lbl);
      if (run.status === 'running') {
        const stop = document.createElement('button');
        stop.type = 'button';
        stop.textContent = 'Stop';
        stop.addEventListener('click', async () => {
          await post('/api/orchestrator/stop', { run_id: run['run-id'] });
          showToast(`Stop requested for ${run['run-id']}`, 'warn');
          renderOpsData(body);
        });
        row.appendChild(stop);
      }
      oCard.appendChild(row);
    }
  }
  body.appendChild(oCard);

  const bCard = makeCard('Beads DAG Ready Queue');
  if (beads.status === 'fulfilled') {
    const ready = new Set(beads.value.ready || []);
    const list = (beads.value.beads || []).slice(0, 8);
    if (!list.length) {
      const empty = document.createElement('p');
      empty.className = 'dim';
      empty.textContent = 'No beads tracked yet.';
      bCard.appendChild(empty);
    }
    for (const b of list) {
      const row = document.createElement('div');
      row.className = 'ops-row mono';
      row.textContent = `${ready.has(b.id) ? '🟢' : '·'} ${b.id} [${b.status}/${b.priority}] ${b.title}`;
      bCard.appendChild(row);
    }
  }
  body.appendChild(bCard);

  const cCard = makeCard('Time-Travel Checkpoints');
  if (cps.status === 'fulfilled') {
    const items = cps.value.checkpoints || [];
    if (!items.length) {
      const empty = document.createElement('p');
      empty.className = 'dim';
      empty.textContent = 'No checkpoints for this session yet.';
      cCard.appendChild(empty);
    }
    for (const cp of items.slice(0, 5)) {
      const row = document.createElement('div');
      row.className = 'ops-row mono';
      row.textContent = `${cp['step-id']} — ${cp.label || ''}`;
      cCard.appendChild(row);
    }
  }
  body.appendChild(cCard);
}

export function bootOpsDrawer() {
  const dlg = document.getElementById('ops-dialog');
  const body = document.getElementById('ops-body');
  const trigger = document.getElementById('cockpit-ops-btn');
  const closeBtn = document.getElementById('ops-close');
  const refreshBtn = document.getElementById('ops-refresh');
  if (!dlg || !body) return;

  let pollTimer = null;
  const refresh = () => renderOpsData(body).catch(() => {});
  const openDrawer = () => {
    if (!dlg.open) dlg.showModal();
    refresh();
    if (!pollTimer) {
      pollTimer = setInterval(() => {
        if (dlg.open && !document.hidden) refresh();
      }, 6000);
    }
  };
  const closeDrawer = () => {
    if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
    if (dlg.open) dlg.close();
  };

  if (trigger) trigger.addEventListener('click', openDrawer);
  if (closeBtn) closeBtn.addEventListener('click', closeDrawer);
  if (refreshBtn) refreshBtn.addEventListener('click', refresh);
  dlg.addEventListener('close', () => {
    if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
  });
  window.addEventListener('theseus:open-ops', openDrawer);
}
