// cockpit-jobs — live job flow, approval bar, artifacts, and retry/cancel rendering.
// Extracted from cockpit.js to keep every web module cohesive and < 400 LOC.

export function elapsedLabel(ms) {
  const total = Math.max(0, Math.floor(ms / 1000));
  if (total < 60) return total + 's';
  const minutes = Math.floor(total / 60);
  if (minutes < 60) return minutes + 'm ' + (total % 60) + 's';
  return Math.floor(minutes / 60) + 'h ' + (minutes % 60) + 'm';
}

export function flowLine(ev) {
  const row = document.createElement('div');
  const kind = ev.type === 'call' ? 'call' : (ev.type === 'retry' ? 'retry' : (ev.ok ? 'done' : 'err'));
  row.className = 'flow flow-pill ' + kind;
  const dot = document.createElement('span');
  dot.className = 'flow-dot';
  const name = document.createElement('span');
  name.className = 'flow-name';
  name.textContent = ev.type === 'retry'
    ? ((ev.kind || 'retry') + ' #' + (ev.attempt || '?'))
    : String(ev.tool || 'step');
  row.append(dot, name);
  const ctxText = ev.type === 'retry' ? ev.reason : ev.context;
  if (ctxText) {
    const ctx = document.createElement('span');
    ctx.className = 'flow-ctx';
    ctx.textContent = String(ctxText);
    row.appendChild(ctx);
  }
  return row;
}

export function renderJobCard(box, job, ctx) {
  const { state, approvalMachine, getToken, onDecide, onAction } = ctx;
  const head = document.createElement('div');
  head.className = 'job-head ' + job.status;
  const started = job['started-at'] || job['submitted-at'];
  const ended = job['finished-at'] || Date.now();
  const elapsed = started ? Math.max(0, ended - started) : 0;
  const steps = (job.events || []).length;
  head.textContent = job.status + (job['cancel-requested'] ? ' · cancel requested' : '') +
    ' · ' + elapsedLabel(elapsed) + ' · ' + steps + (steps === 1 ? ' step' : ' steps');
  box.appendChild(head);

  const flow = document.createElement('div');
  flow.className = 'job-flow';
  for (const ev of (job.events || [])) flow.appendChild(flowLine(ev));
  box.appendChild(flow);

  if (job.partial && (job.status === 'running' || job.status === 'queued')) {
    const stream = document.createElement('div');
    stream.className = 'job-stream';
    stream.textContent = job.partial;
    box.appendChild(stream);
  }

  // Approval-aware silence watchdog (pauses while waiting for user approval)
  if (job.status === 'running' || job.status === 'queued') {
    const jid = job['job/id'] || 'active';
    const sig = String((job.partial || '').length) + ':' + String((job.events || []).length) + ':' + String(job.status);
    const now = Date.now();
    if (!state.silenceTrack || state.silenceTrack.id !== jid || state.silenceTrack.sig !== sig || job.approval) {
      state.silenceTrack = { id: jid, sig, at: now };
    }
    const silentMs = now - state.silenceTrack.at;
    if (!job.approval && silentMs >= 45000) {
      const warn = document.createElement('div');
      warn.className = 'job-silence mono';
      warn.setAttribute('role', 'status');
      warn.textContent = '⏳ No response from provider · ' + elapsedLabel(silentMs) + ' — still listening';
      box.appendChild(warn);
    }
  } else {
    state.silenceTrack = null;
  }

  if (job.approval) {
    const isNewApproval = state.lastApprovalId !== job.approval.id;
    const isDeciding = state.decidingApprovalId === job.approval.id;
    if (isNewApproval) {
      state.lastApprovalId = job.approval.id;
      if (!isDeciding) approvalMachine.force('pending', { id: job.approval.id });
    }
    const ap = document.createElement('div');
    ap.className = 'approval';
    const txt = document.createElement('div');
    txt.textContent = '🔒 ' + job.approval.tool +
      (job.approval.context ? ' · ' + job.approval.context : '') +
      (isDeciding ? ' · deciding…' : '');
    ap.appendChild(txt);
    const bar = document.createElement('div');
    bar.className = 'approval-bar';
    const choices = [['approve', 'approve'], ['approve rest', 'approve-rest'], ['deny', 'deny']];
    for (const [label, dec] of choices) {
      const b = document.createElement('button');
      b.textContent = label;
      b.className = dec === 'deny' ? 'deny' : 'approve';
      b.disabled = isDeciding;
      b.setAttribute('aria-label', dec + ' ' + job.approval.tool +
        (job.approval.context ? ' — ' + job.approval.context : ''));
      b.onclick = () => {
        if (state.decidingApprovalId === job.approval.id) return;
        [...bar.querySelectorAll('button')].forEach((btn) => { btn.disabled = true; });
        onDecide(job.approval.id, dec);
      };
      bar.appendChild(b);
    }
    if (isNewApproval && !isDeciding) {
      const first = bar.querySelector('button');
      if (first) first.focus();
    }
    ap.appendChild(bar);
    box.appendChild(ap);
  } else {
    state.lastApprovalId = null;
    state.decidingApprovalId = null;
    approvalMachine.force('none');
  }

  if (job.status === 'failed' || job.status === 'interrupted' || job.status === 'canceled') {
    if (job.status !== 'canceled') {
      const err = document.createElement('div');
      err.className = 'job-error';
      err.textContent = job.error || 'failed';
      box.appendChild(err);
    }
    const retry = document.createElement('button');
    retry.type = 'button';
    retry.className = 'job-retry';
    retry.textContent = '↻ retry';
    retry.setAttribute('aria-label', 'retry this message as a new turn');
    retry.onclick = () => { retry.disabled = true; onAction(job['job/id'], 'retry'); };
    box.appendChild(retry);
  }

  if (job.artifacts && job.artifacts.length) {
    const chips = document.createElement('div');
    chips.className = 'job-artifacts';
    for (const a of job.artifacts) {
      const link = document.createElement('a');
      link.className = 'artifact-chip';
      link.href = '/api/artifact/' + encodeURIComponent(a['artifact/id']) +
        '?token=' + encodeURIComponent(getToken());
      link.textContent = '⬇ ' + a.name + ' (' + (a.bytes || 0) + 'B)';
      if (a.caption) link.title = a.caption;
      link.setAttribute('download', a.name);
      chips.appendChild(link);
    }
    box.appendChild(chips);
  }

  if (job.status === 'queued' || job.status === 'running') {
    const cancel = document.createElement('button');
    cancel.type = 'button';
    cancel.className = 'job-cancel';
    cancel.textContent = '✕ cancel';
    cancel.setAttribute('aria-label', 'cancel this turn');
    cancel.onclick = () => { cancel.disabled = true; onAction(job['job/id'], 'cancel'); };
    box.appendChild(cancel);
  }
}
