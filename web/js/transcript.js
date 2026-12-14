// transcript column internals — rendering, pagination ("load older"),
// turn forking, expandable historical tool trajectories, and edit payload.
import { get, post } from './api.js';
import { mdToNode } from './md.js';
import { canLoadOlder } from './paging.js';
import { createMachine, registerMachine, createGate, projectAttr } from './fsm.js';

const el = (id) => document.getElementById(id);

const transcriptMachine = registerMachine(createMachine({
  name: 'transcript',
  initial: 'idle',
  transitions: {
    idle: ['loading'],
    loading: ['loaded', 'empty', 'error', 'loading'],
    loaded: ['loading', 'loading-older'],
    'loading-older': ['loaded', 'error', 'loading'],
    empty: ['loading'],
    error: ['loading'],
  },
  onTransition: ({ to }) => projectAttr('#cockpit-transcript', 'data-state', to),
}));

const loadGate = createGate();

export function bubble(text, cls, role) {
  const node = mdToNode(text, 'bubble ' + cls);
  const label = document.createElement('span');
  label.className = 'msg-role';
  label.textContent = role || 'theseus';
  node.prepend(label);
  return node;
}

const page = { num: 1, hasMore: false, lastUserInput: null, session: null, rows: [] };

export function getLastUserInput() { return page.lastUserInput; }
export function getLoadedSession() { return page.session; }
export function getRenderedTurns() { return page.rows.slice(); }

export function toolHistoryLabel(tool) {
  const labels = { succeeded: 'Succeeded', blocked: 'Blocked', failed: 'Failed', unknown: 'Unknown outcome' };
  const outcome = Object.hasOwn(labels, tool.outcome) ? tool.outcome : (tool.ok ? 'succeeded' : 'failed');
  const reason = tool.reason ? ` — ${tool.reason}` : '';
  return { outcome, text: `${tool.name}: ${labels[outcome]}${reason}` };
}

function attachTurnMeta(node, sessionId, turn) {
  const tools = Array.isArray(turn.tools) ? turn.tools : [];
  if (tools.length) {
    const det = document.createElement('details');
    det.className = 'turn-trajectory';
    const sum = document.createElement('summary');
    sum.textContent = '⚙ ' + tools.length + (tools.length === 1 ? ' tool' : ' tools');
    det.appendChild(sum);
    const list = document.createElement('div');
    list.className = 'trajectory-list';
    for (const tl of tools) {
      const chip = document.createElement('span');
      const { outcome, text } = toolHistoryLabel(tl);
      chip.className = 'traj-chip ' + (outcome === 'succeeded' ? 'ok' : 'err');
      chip.dataset.outcome = outcome;
      chip.textContent = text;
      list.appendChild(chip);
    }
    det.appendChild(list);
    node.appendChild(det);
  }
  if (turn.model || turn.fallbackModel || turn.selfHealed) {
    const foot = document.createElement('div');
    foot.className = 'turn-footer mono';
    if (turn.model) {
      const m = document.createElement('span');
      m.textContent = turn.model;
      foot.appendChild(m);
    }
    if (turn.fallbackModel || turn.fallbackServedBy) {
      const fb = document.createElement('span');
      fb.className = 'turn-badge warn';
      fb.textContent = '↪ fallback: ' + (turn.fallbackModel || turn.fallbackServedBy);
      foot.appendChild(fb);
    }
    if (turn.selfHealed) {
      const sh = document.createElement('span');
      sh.className = 'turn-badge ok';
      sh.textContent = '↻ self-healed' + (turn.selfHealAttempts > 1 ? ' ×' + turn.selfHealAttempts : '');
      foot.appendChild(sh);
    }
    node.appendChild(foot);
  }
  if (typeof turn.turnIndex === 'number') {
    const actions = document.createElement('div');
    actions.className = 'turn-actions';
    if (turn.final) {
      const copy = document.createElement('button');
      copy.type = 'button';
      copy.className = 'turn-fork turn-copy';
      copy.textContent = '⧉ Copy';
      copy.title = 'Copy reply markdown';
      copy.setAttribute('aria-label', 'Copy assistant reply');
      copy.addEventListener('click', () => {
        if (!navigator.clipboard || !navigator.clipboard.writeText) return;
        navigator.clipboard.writeText(String(turn.final)).then(() => {
          copy.textContent = '✓ Copied';
          setTimeout(() => { copy.textContent = '⧉ Copy'; }, 1400);
        }).catch(() => {});
      });
      actions.appendChild(copy);
    }
    const fork = document.createElement('button');
    fork.type = 'button';
    fork.className = 'turn-fork';
    fork.textContent = '⑂ Fork';
    fork.title = 'Branch a new session from this turn';
    fork.setAttribute('aria-label', 'Fork session from turn ' + (turn.turnIndex + 1));
    fork.addEventListener('click', async () => {
      fork.disabled = true;
      fork.textContent = 'Forking…';
      try {
        const res = await post('/api/session/fork', {
          session: sessionId,
          upToIndex: turn.turnIndex,
        });
        if (res && res.sessionId) {
          window.dispatchEvent(new CustomEvent('theseus:open-session', { detail: res.sessionId }));
        }
      } catch (_) {
        fork.disabled = false;
        fork.textContent = '⑂ Fork';
      }
    });
    actions.appendChild(fork);
    node.appendChild(actions);
  }
}

function olderButton(sessionId, box) {
  const b = document.createElement('button');
  b.type = 'button';
  b.className = 'older';
  b.id = 'load-older';
  b.textContent = 'load older';
  b.setAttribute('aria-label', 'load older messages');
  b.onclick = () => { b.remove(); loadOlder(sessionId, box); };
  return b;
}

async function renderPage(sessionId, box, url, prepend, token) {
  let env;
  try {
    env = await get(url);
  } catch (_) {
    if (!loadGate.isCurrent(token)) return false;
    transcriptMachine.force('error', { session: sessionId, prepend });
    box.appendChild(bubble('transcript unavailable', 'dim'));
    return false;
  }
  if (!loadGate.isCurrent(token)) return false;

  const rows = env.rows || [];
  if (!prepend && !rows.length) {
    box.appendChild(bubble('no history yet — say something', 'dim', 'note'));
  }
  const frag = document.createDocumentFragment();
  for (const t of rows) {
    if (t.input) frag.appendChild(bubble(t.input, 'in', 'you'));
    const out = bubble(t.final, t.ok ? 'out' : 'out err', 'theseus');
    attachTurnMeta(out, sessionId, t);
    frag.appendChild(out);
  }
  if (prepend) box.prepend(frag);
  else box.appendChild(frag);
  page.num = env.page || 1;
  page.hasMore = canLoadOlder(env);
  page.session = sessionId;
  page.rows = prepend ? rows.concat(page.rows) : rows.slice();
  if (page.hasMore) box.prepend(olderButton(sessionId, box));
  if (!prepend) {
    const lastUser = rows.length ? [...rows].reverse().find((t) => t.input) : null;
    page.lastUserInput = lastUser ? lastUser.input : null;
  }
  transcriptMachine.force(!prepend && !rows.length ? 'empty' : 'loaded', {
    session: sessionId,
    page: page.num,
    rows: rows.length,
  });
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent('theseus:transcript-loaded', {
      detail: { session: sessionId, page: page.num, count: rows.length, prepend },
    }));
  }
  return true;
}

export async function loadTranscript(sessionId) {
  const box = el('cockpit-transcript');
  if (!box || !sessionId) return;
  const token = loadGate.next();
  transcriptMachine.force('loading', { session: sessionId });
  box.replaceChildren();
  page.num = 1;
  page.hasMore = false;
  page.lastUserInput = null;
  page.rows = [];
  const ok = await renderPage(
    sessionId,
    box,
    '/api/transcript?id=' + encodeURIComponent(sessionId),
    false,
    token,
  );
  if (!ok || !loadGate.isCurrent(token)) return;
  let frames = 0;
  const settle = () => {
    if (!loadGate.isCurrent(token)) return;
    if (box.lastElementChild) box.lastElementChild.scrollIntoView({ block: 'end', behavior: 'instant' });
    if (++frames < 5) requestAnimationFrame(settle);
  };
  settle();
}

async function loadOlder(sessionId, box) {
  const token = loadGate.next();
  transcriptMachine.force('loading-older', { session: sessionId, page: page.num + 1 });
  const next = page.num + 1;
  const anchor = box.firstElementChild;
  const ok = await renderPage(
    sessionId,
    box,
    '/api/transcript?id=' + encodeURIComponent(sessionId) + '&page=' + next,
    true,
    token,
  );
  if (ok && loadGate.isCurrent(token) && anchor) {
    anchor.scrollIntoView({ block: 'start', behavior: 'instant' });
  }
}
