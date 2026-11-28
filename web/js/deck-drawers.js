// deck-drawers — Waves 1-3 harness parity drawers & HUD:
// 1. Cockpit Model Picker + Per-Session Context/Cost HUD
// 2. Sandboxed Live Artifacts Preview (HTML / SVG)
// 3. 1-Click Markdown Transcript Export
// 4. Skill / Recipe Launcher Modal (all 45 skills)
// 5. Session-Scoped Read-Only Git Diff Drawer + Comment → Cockpit
// 6. Goals Kanban Board Modal (Running / Halted / Fulfilled / Other)
import { get, post } from './api.js';
import { getRenderedTurns } from './transcript.js';

const el = (id) => document.getElementById(id);

function fmtTokens(n) {
  const num = Number(n) || 0;
  if (num >= 1000) return (num / 1000).toFixed(num >= 10000 ? 0 : 1) + 'k';
  return String(num);
}

export async function refreshModelHud(sessionId) {
  const sel = el('cockpit-model');
  const hud = el('cockpit-usage-hud');
  if (!sel && !hud) return;
  try {
    const data = await get('/api/models?session=' + encodeURIComponent(sessionId || 'web'));
    if (sel && Array.isArray(data.available)) {
      sel.replaceChildren();
      for (const m of data.available) {
        const o = document.createElement('option');
        o.value = m.modelId;
        o.textContent = m.name || m.modelId;
        if (m.modelId === data.current) o.selected = true;
        sel.appendChild(o);
      }
    }
    if (hud) {
      const used = fmtTokens(data.sessionTokens);
      const ctx = fmtTokens(data.contextTokens);
      const cost = Number(data.sessionCostUsd || 0).toFixed(4);
      hud.textContent = used + ' / ' + ctx + ' · $' + cost;
    }
  } catch (_) { /* transient offline */ }
}

function exportTranscriptMarkdown(sessionId) {
  const turns = getRenderedTurns();
  const lines = ['# Theseus Session: ' + (sessionId || 'web'), ''];
  for (const t of turns) {
    if (t.input) {
      lines.push('## You', '', String(t.input), '');
    }
    if (t.final) {
      lines.push('## Theseus', '', String(t.final), '');
    }
  }
  const blob = new Blob([lines.join('\n')], { type: 'text/markdown;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = (sessionId || 'theseus-session') + '.md';
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

function openArtifactPreview(code, lang) {
  const dlg = el('artifact-preview');
  const frame = el('artifact-frame');
  const title = el('artifact-preview-title');
  if (!dlg || !frame) return;
  if (title) title.textContent = 'artifact preview · ' + (lang || 'html');
  const isSvg = (lang || '').toLowerCase() === 'svg' || /^\s*<svg[\s>]/i.test(code);
  frame.srcdoc = isSvg
    ? '<!doctype html><html><body style="margin:0;display:grid;place-items:center;min-height:100vh;background:#0b0d10;color:#edf1f7">' + code + '</body></html>'
    : code;
  if (!dlg.open) dlg.showModal();
}

async function openSkillsLauncher() {
  const dlg = el('skills-dialog');
  const list = el('skills-list');
  const search = el('skills-search');
  const input = el('skills-input');
  if (!dlg || !list) return;
  if (!dlg.open) dlg.showModal();
  list.textContent = 'Loading skills…';
  let all = [];
  try {
    const data = await get('/api/skills');
    all = Array.isArray(data.skills) ? data.skills : [];
  } catch (_) {
    list.textContent = 'Could not load skills.';
    return;
  }
  const render = () => {
    const q = (search && search.value || '').trim().toLowerCase();
    const filtered = q
      ? all.filter((s) => (s.name + ' ' + s.description).toLowerCase().includes(q))
      : all;
    list.replaceChildren();
    if (!filtered.length) {
      const empty = document.createElement('div');
      empty.className = 'empty';
      empty.textContent = 'No matching skills';
      list.appendChild(empty);
      return;
    }
    for (const sk of filtered) {
      const card = document.createElement('button');
      card.type = 'button';
      card.className = 'skill-card';
      const head = document.createElement('div');
      head.className = 'skill-name mono';
      head.textContent = '/' + sk.name;
      const desc = document.createElement('div');
      desc.className = 'skill-desc';
      desc.textContent = sk.description || '';
      card.append(head, desc);
      card.addEventListener('click', () => {
        const extra = (input && input.value || '').trim();
        const box = el('cockpit-text');
        const form = el('cockpit-form');
        dlg.close();
        if (box && form) {
          box.value = '/' + sk.name + (extra ? ' ' + extra : '');
          form.requestSubmit();
        }
      });
      list.appendChild(card);
    }
  };
  if (search) {
    search.value = '';
    search.oninput = render;
    search.focus();
  }
  render();
}

async function openDiffDrawer(sessionId) {
  const dlg = el('diff-dialog');
  const meta = el('diff-meta');
  const body = el('diff-body');
  if (!dlg || !body) return;
  if (!dlg.open) dlg.showModal();
  body.textContent = 'Loading git diff…';
  try {
    const data = await get('/api/diff?session=' + encodeURIComponent(sessionId || 'web'));
    if (meta) meta.textContent = (data.cwd || '') + (data.status ? ' · dirty' : ' · clean');
    body.replaceChildren();
    const raw = (data.diff || '').trim();
    if (!raw) {
      const empty = document.createElement('div');
      empty.className = 'empty';
      empty.textContent = data.status ? data.status : 'Working tree clean — no unstaged diff.';
      body.appendChild(empty);
      return;
    }
    const frag = document.createDocumentFragment();
    for (const line of raw.split('\n')) {
      const div = document.createElement('div');
      div.className = 'diff-line' +
        (line.startsWith('+') && !line.startsWith('+++') ? ' add'
          : line.startsWith('-') && !line.startsWith('---') ? ' del'
          : line.startsWith('@@') ? ' hunk' : '');
      div.textContent = line;
      frag.appendChild(div);
    }
    body.appendChild(frag);
  } catch (e) {
    body.textContent = 'Diff unavailable — ' + (e.message || 'error');
  }
}

let latestGoals = [];

export function updateKanbanGoals(goals) {
  if (Array.isArray(goals)) latestGoals = goals;
}

function openGoalsKanban() {
  const dlg = el('goals-kanban');
  const grid = el('kanban-grid');
  if (!dlg || !grid) return;
  const buckets = {
    Running: [],
    Halted: [],
    Fulfilled: [],
    Other: [],
  };
  for (const g of latestGoals) {
    const st = String(g.status || g.state || '').toLowerCase();
    if (st.includes('run') || st.includes('queue')) buckets.Running.push(g);
    else if (st.includes('halt') || st.includes('fail') || st.includes('pause') || st.includes('stop')) buckets.Halted.push(g);
    else if (st.includes('fulfill') || st.includes('done') || st.includes('ok')) buckets.Fulfilled.push(g);
    else buckets.Other.push(g);
  }
  grid.replaceChildren();
  for (const [colName, items] of Object.entries(buckets)) {
    const col = document.createElement('div');
    col.className = 'kanban-col';
    const h = document.createElement('div');
    h.className = 'kanban-head';
    h.textContent = colName + ' (' + items.length + ')';
    col.appendChild(h);
    if (!items.length) {
      const e = document.createElement('div');
      e.className = 'empty';
      e.textContent = 'None';
      col.appendChild(e);
    } else {
      for (const g of items) {
        const card = document.createElement('button');
        card.type = 'button';
        card.className = 'kanban-card';
        const t = document.createElement('div');
        t.className = 'title';
        t.textContent = g.name || g.id || 'goal';
        const s = document.createElement('div');
        s.className = 'sub mono';
        s.textContent = String(g.status || g.state || 'unknown');
        card.append(t, s);
        card.addEventListener('click', () => {
          dlg.close();
          window.dispatchEvent(new CustomEvent('theseus:open-goal', { detail: g.name || g.id }));
        });
        col.appendChild(card);
      }
    }
    grid.appendChild(col);
  }
  if (!dlg.open) dlg.showModal();
}

export function bootDeckDrawers({ getSession }) {
  const modelSel = el('cockpit-model');
  if (modelSel) {
    modelSel.addEventListener('change', async () => {
      const sid = getSession();
      try {
        await post('/api/model', { session: sid, modelId: modelSel.value });
        refreshModelHud(sid);
      } catch (_) { /* ignore */ }
    });
  }

  el('cockpit-md-dl')?.addEventListener('click', () => exportTranscriptMarkdown(getSession()));
  el('cockpit-skills-btn')?.addEventListener('click', openSkillsLauncher);
  el('cockpit-diff-btn')?.addEventListener('click', () => openDiffDrawer(getSession()));
  el('cockpit-kanban-btn')?.addEventListener('click', openGoalsKanban);

  el('artifact-preview-close')?.addEventListener('click', () => el('artifact-preview')?.close());
  el('skills-close')?.addEventListener('click', () => el('skills-dialog')?.close());
  el('diff-close')?.addEventListener('click', () => el('diff-dialog')?.close());
  el('kanban-close')?.addEventListener('click', () => el('goals-kanban')?.close());

  const diffCommentForm = el('diff-comment-form');
  if (diffCommentForm) {
    diffCommentForm.addEventListener('submit', (e) => {
      e.preventDefault();
      const inp = el('diff-comment-input');
      const txt = (inp && inp.value || '').trim();
      if (!txt) return;
      inp.value = '';
      el('diff-dialog')?.close();
      const box = el('cockpit-text');
      const form = el('cockpit-form');
      if (box && form) {
        box.value = 'Reviewing current git diff: ' + txt;
        form.requestSubmit();
      }
    });
  }

  window.addEventListener('theseus:preview-artifact', (e) => {
    if (e.detail && e.detail.code) openArtifactPreview(e.detail.code, e.detail.lang);
  });
  window.addEventListener('theseus:transcript-loaded', (e) => {
    if (e.detail && e.detail.session) refreshModelHud(e.detail.session);
  });
  window.addEventListener('theseus:open-skills', openSkillsLauncher);
  window.addEventListener('theseus:open-diff', () => openDiffDrawer(getSession()));
  window.addEventListener('theseus:open-kanban', openGoalsKanban);

  refreshModelHud(getSession());
}
