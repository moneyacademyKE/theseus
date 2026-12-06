// node --test pins for the static shell (parity rows 12-16): the DOM
// affordances the cockpit needs MUST exist in index.html — the spec
// check's teeth. Parses the shell as text; no browser needed.
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const here = dirname(fileURLToPath(import.meta.url));
const shell = readFileSync(join(here, '../../web/index.html'), 'utf8');

const present = (needle, why) => {
  assert.ok(shell.includes(needle), `index.html must carry ${needle} — ${why}`);
};

test('transcript affordances: pagination + edit (rows 12, 16)', () => {
  present('id="cockpit-transcript"', 'the history column');
  present('id="cockpit-edit"', 'edit-last button');
});

test('media affordances: mic + camera (rows 14, 15)', () => {
  present('id="cockpit-mic"', 'microphone record button');
  present('id="cockpit-camera-input"', 'the hidden capture input');
  present('capture="environment"', 'rear-camera capture attribute');
  present('id="cockpit-file"', 'the file attach input');
});

test('media modules are imported by the shell entry point', () => {
  const main = readFileSync(join(here, '../../web/js/main.js'), 'utf8');
  assert.ok(main.includes('cockpit.js') || main.includes('bootCockpit'),
    'main.js must boot the cockpit');
});

test('cockpit module wires the new affordances (source pins)', () => {
  const cockpit = readFileSync(join(here, '../../web/js/cockpit.js'), 'utf8');
  assert.ok(cockpit.includes("reloadTarget"), 'cross-channel reload decision');
  assert.ok(cockpit.includes('state.busySession'), 'busy-session exclusion');
  assert.ok(cockpit.includes('micToggle'), 'mic wiring');
  assert.ok(cockpit.includes('captureAndSend'), 'camera wiring');
  assert.ok(cockpit.includes('editLast'), 'edit-last wiring');
  assert.ok(cockpit.includes('loadOlder') || cockpit.includes('load-older') ||
    JSON.stringify(cockpit).includes('transcript.js'), 'pagination import');
});

test('a snapshot missing the watched job must not end the watch (issue #35)', () => {
  const cockpit = readFileSync(join(here, '../../web/js/cockpit.js'), 'utf8');
  // a stale poll/push frame can predate the POST that created the job;
  // only a real 404 from the job route may declare it gone
  assert.ok(cockpit.includes("/api/job/"), 'missing-job verification fetch');
  assert.ok(cockpit.includes('status === 404') || cockpit.includes("status===404"),
    'gone is decided by the job route 404, not a missing snapshot entry');
  const api = readFileSync(join(here, '../../web/js/api.js'), 'utf8');
  // the fetch helper must carry the status code so the 404 is decidable
  assert.match(api, /export async function get\(path\) \{[\s\S]*?status: res\.status/,
    'get() attaches the HTTP status to its thrown error');
});

test('transcript.js owns paging + untruncated render (row 12)', () => {
  const t = readFileSync(join(here, '../../web/js/transcript.js'), 'utf8');
  assert.ok(t.includes('has-more') || t.includes('hasMore'), 'envelope field');
  assert.ok(t.includes('&page='), 'page parameter in the fetch');
  assert.ok(t.includes('getLastUserInput'), 'edit payload source');
});

test('layout persistence and telemetry inspector stay local and composable', () => {
  const layout = readFileSync(join(here, '../../web/js/layout.js'), 'utf8');
  assert.ok(layout.includes('localStorage'), 'layout persists locally');
  assert.ok(layout.includes('setupColumnDrag'), 'column drag-and-drop');
  assert.ok(layout.includes('setupCardDrops'), 'telemetry double-click inspector');
  assert.ok(!layout.includes('.innerHTML'), 'layout.js must never use innerHTML');
  assert.ok(!layout.includes('prompt('), 'layout.js must not use blocking prompt()');
  assert.ok(layout.includes('export function reapplyFilter'), 'filter hook retained for SSE re-renders');
});

test('explicit state machines & AX/DX/UX hardening pins', () => {
  const main = readFileSync(join(here, '../../web/js/main.js'), 'utf8');
  const cockpit = readFileSync(join(here, '../../web/js/cockpit.js'), 'utf8');
  const columns = readFileSync(join(here, '../../web/js/columns.js'), 'utf8');
  const media = readFileSync(join(here, '../../web/js/media.js'), 'utf8');
  const state = readFileSync(join(here, '../../web/js/state.js'), 'utf8');
  present('id="rotate-dialog"', 'non-blocking password rotation dialog');
  assert.ok(main.includes('installDeckInspector'), 'AX read-only deck inspector installed');
  assert.ok(!main.includes('prompt(') && !main.includes('alert('),
    'main.js must not use blocking prompt()/alert() dialogs');
  assert.ok(!cockpit.includes('async function post(') && !columns.includes('async function post('),
    'cockpit.js and columns.js must share api.js post() for unified 401 handling');
  assert.ok(cockpit.includes('decidingApprovalId'),
    'approval buttons stay locked across 1s SSE ticks while decision is in flight');
  assert.ok(!media.includes('if (r && r.state'),
    'media.js must not reference undeclared r in stop callback');
  assert.ok(state.includes('data-role'), 'role (owner/ro) projected onto html[data-role]');
});

test('refactored precision observatory design system & modern web invariants', () => {
  present('/css/tokens.css', 'single-source design token stylesheet');
  present('id="cmd-palette"', 'instant ⌘K command palette dialog');
  present('closedby="any"', 'declarative light-dismiss on modal dialogs');
  assert.ok(!shell.includes('cyberpunk.css'), 'retired legacy cyberpunk skin');
  const cockpit = readFileSync(join(here, '../../web/js/cockpit.js'), 'utf8');
  const palette = readFileSync(join(here, '../../web/js/command-palette.js'), 'utf8');
  assert.ok(cockpit.includes('isComposing') && cockpit.includes('229'),
    'cockpit composer Enter-submit is IME-safe');
  assert.ok(palette.includes('closedBy') && palette.includes('data-closing'),
    'dialog enhancements include Safari closedby + top-layer exit fallbacks');
  assert.ok(cockpit.split('\n').length < 500, 'cockpit.js stays under 500 LOC');
});

test('T3 Code & MonoCode UX/DX parity upgrades (focus mode, code copy, slash menu, drag-drop, paste chip, tabs, hotkeys)', () => {
  present('id="pb-focus"', 'Cockpit Focus Mode pinball toggle');
  present('id="cockpit-tabs"', 'Quick session tab strip');
  present('id="cockpit-slash-menu"', 'Inline / slash-command autocomplete menu');
  const md = readFileSync(join(here, '../../web/js/md.js'), 'utf8');
  assert.ok(md.includes('code-copy') && md.includes('clipboard'),
    'md.js decorates code fences with a Copy button');
  const ux = readFileSync(join(here, '../../web/js/cockpit-ux.js'), 'utf8');
  assert.ok(ux.includes('focus-mode'), 'Focus Mode toggle implemented');
  assert.ok(ux.includes('dragover') && ux.includes('drop'), 'Composer drag-and-drop upload');
  assert.ok(ux.includes('16384') || ux.includes('LARGE_PASTE_BYTES'), 'Large paste auto-chip conversion');
  assert.ok(ux.includes('renderSessionTabs'), 'Quick session tabs renderer');
  assert.ok(ux.includes('isComposing') && ux.includes('229'), 'Slash menu Enter is IME-safe');
  const palette = readFileSync(join(here, '../../web/js/command-palette.js'), 'utf8');
  assert.ok(palette.includes('focus-mode'), 'Command palette includes Focus Mode & hotkeys');
});

test('Waves 1-3 7-harness parity (HUD, artifacts preview, turn fork, trajectory, skills, diff, kanban, streaming)', () => {
  present('id="cockpit-hud"', 'Model picker + per-session token/cost HUD');
  present('id="artifact-preview"', 'Sandboxed live HTML/SVG artifact preview dialog');
  present('id="skills-dialog"', 'Skills & Recipes launcher dialog');
  present('id="diff-dialog"', 'Session git diff drawer');
  present('id="goals-kanban"', 'Goals Kanban board modal');
  const drawers = readFileSync(join(here, '../../web/js/deck-drawers.js'), 'utf8');
  const transcript = readFileSync(join(here, '../../web/js/transcript.js'), 'utf8');
  const jobs = readFileSync(join(here, '../../web/js/cockpit-jobs.js'), 'utf8');
  const md = readFileSync(join(here, '../../web/js/md.js'), 'utf8');
  assert.ok(drawers.includes('/api/models') && drawers.includes('/api/skills') && drawers.includes('/api/diff'),
    'deck-drawers wires models, skills, and diff endpoints');
  assert.ok(transcript.includes('/api/session/fork') && transcript.includes('turn-trajectory'),
    'transcript supports turn forking and expandable historical tool trajectory');
  assert.ok(jobs.includes('job.partial') && jobs.includes('job-stream'),
    'cockpit-jobs renders live streaming partial prose');
  assert.ok(md.includes('theseus:preview-artifact'),
    'md.js adds live preview trigger on HTML/SVG code blocks');
});

test('Pinball UI Web Deck electromechanical controls & playfield theme', () => {
  present('<pinball-toggle id="pb-focus"', 'Focus mode pinball toggle');
  present('<pinball-toggle id="pb-sound"', 'Sound pinball toggle');
  present('<pinball-targets id="pb-columns"', 'Column visibility drop targets');
  present('<pinball-drain id="pb-reset-drain"', 'Session reset outhole drain');
  present('<pinball-plunger id="pb-send-plunger"', 'Message launch spring plunger');
  present('id="pb-scoreboard"', 'Backglass mechanical drum-reel scoreboard');
  present('id="pb-cost-val"', 'Live session cost drum reel (no fake score)');
  present('id="pb-apron"', 'Slim playfield apron strip');
  present('id="pb-mobile-nav"', 'Mobile playfield apron tab bar');
  present('viewport-fit=cover', 'iOS safe-area viewport support');
  present('/vendor/pinball/plunger.js', 'vendored pinball-ui plunger script');
  present('/css/pinball.css', 'dedicated pinball playfield stylesheet');
  present("style-src 'self' 'unsafe-inline'", 'CSP permits Shadow DOM styles for pinball-ui');
  assert.ok(!shell.includes('col-playfield') && !shell.includes('col-sessions'),
    'dissolved redundant gimmick sidebar and duplicate sessions column');
  const pb = readFileSync(join(here, '../../web/js/pinball-deck.js'), 'utf8');
  const tokens = readFileSync(join(here, '../../web/css/tokens.css'), 'utf8');
  assert.ok(pb.includes('bootPinballDeck') && pb.includes('updatePinballScoreboard') && pb.includes('PinballKit'),
    'pinball-deck.js wires PinballKit sound, scoreboard, and all 4 high-utility controls');
  assert.ok(pb.includes('toggleFocusMode(false)') && pb.includes('col.hidden = false'),
    'setMobilePane clears focus-mode and hidden state so mobile Flow/Tools/Apron never render blank');
  const pbCss = readFileSync(join(here, '../../web/css/pinball.css'), 'utf8');
  assert.ok(pbCss.includes('html[data-mobile-pane="apron"] body.focus-mode #pb-apron'),
    'mobile Apron explicitly overrides body.focus-mode hiding');
  assert.ok(tokens.includes('--pb-page: #f3efe5'),
    'tokens.css matches pinball-ui chrome ball environment to cream playfield');
});

test('Akeru Bot high-ROI steals (settled-turn badges, silence watchdog, durable drafts, unread dots, anti-slop gate)', () => {
  const transcript = readFileSync(join(here, '../../web/js/transcript.js'), 'utf8');
  const jobs = readFileSync(join(here, '../../web/js/cockpit-jobs.js'), 'utf8');
  const ux = readFileSync(join(here, '../../web/js/cockpit-ux.js'), 'utf8');
  const usage = readFileSync(join(here, '../../web/js/usage.js'), 'utf8');
  assert.ok(transcript.includes('turn-footer') && transcript.includes('selfHealed') && transcript.includes('fallbackModel'),
    'transcript.js renders settled-turn model, fallback, and self-heal footer');
  assert.ok(jobs.includes('silenceTrack') && jobs.includes('job-silence') && jobs.includes('!job.approval'),
    'cockpit-jobs.js runs approval-aware silence watchdog');
  assert.ok(ux.includes('saveDraft') && ux.includes('loadDraft') && ux.includes('markSessionSeen') && ux.includes('unread'),
    'cockpit-ux.js persists per-session drafts and client-local unread dots');
  assert.ok(usage.includes('--accent') && !usage.includes('#b3322b'),
    'usage.js reads palette from CSS tokens instead of raw hex strings');
});

test('Deep utility paper-cut fixes (live silence ticker, persistent errors/artifacts, safe draft clear, copy reply, kind label, unread boot seed)', () => {
  const cockpit = readFileSync(join(here, '../../web/js/cockpit.js'), 'utf8');
  const jobs = readFileSync(join(here, '../../web/js/cockpit-jobs.js'), 'utf8');
  const ux = readFileSync(join(here, '../../web/js/cockpit-ux.js'), 'utf8');
  const transcript = readFileSync(join(here, '../../web/js/transcript.js'), 'utf8');
  assert.ok(cockpit.includes('jobTicker') && cockpit.includes('setInterval'),
    'cockpit.js runs a 1s ticker while a job is active so elapsed time and 45s silence watchdog update live');
  assert.ok(cockpit.includes("job.status === 'done'") && cockpit.includes('job.artifacts'),
    'cockpit.js keeps failed/interrupted/canceled/artifact jobs visible instead of auto-hiding in 5s');
  assert.ok(cockpit.includes("job['session/id'] === state.session"),
    'cockpit.js only reloads transcript when the finished job belongs to the active session');
  assert.ok(!cockpit.match(/function submitFromComposer[\s\S]{0,220}clearDraft/),
    'cockpit.js clears draft only after POST /api/turn succeeds, not before');
  assert.ok(jobs.includes("(ev.kind || 'retry')"),
    'cockpit-jobs.js displays ev.kind (e.g. self-heal #1) in flowLine');
  assert.ok(ux.includes('bootedAt'),
    'cockpit-ux.js seeds bootedAt so brand-new background sessions light up unread');
  assert.ok(transcript.includes('turn-copy') && transcript.includes('navigator.clipboard.writeText'),
    'transcript.js provides a one-click Copy button on assistant replies');
});

test('Parallel per-session job tracking & background running tab indicator', () => {
  const cockpit = readFileSync(join(here, '../../web/js/cockpit.js'), 'utf8');
  const ux = readFileSync(join(here, '../../web/js/cockpit-ux.js'), 'utf8');
  const css = readFileSync(join(here, '../../web/css/cockpit.css'), 'utf8');
  assert.ok(cockpit.includes('activeJobForSession') && cockpit.includes('runningSessions'),
    'cockpit.js resolves active job per session from SSE jobs map and tracks running sessions');
  assert.ok(ux.includes('runningSet') && ux.includes('running'),
    'cockpit-ux.js marks background sessions with active jobs as .running');
  assert.ok(css.includes('.session-tab.running'),
    'cockpit.css styles live running indicator on background session tabs');
  assert.ok(cockpit.includes('approvalSessions') && ux.includes('needs-approval') && css.includes('.session-tab.needs-approval'),
    'background sessions awaiting tool approval show a distinct .needs-approval indicator');
});

test('v1.17.0 Web Deck UX: fuzzy command palette, live Ops Drawer, toasts & g-chord guard', async () => {
  present('id="cockpit-ops-btn"', 'Ops drawer trigger button');
  present('id="ops-dialog"', 'Live Ops drawer dialog');
  const main = readFileSync(join(here, '../../web/js/main.js'), 'utf8');
  const palette = readFileSync(join(here, '../../web/js/command-palette.js'), 'utf8');
  const drawer = readFileSync(join(here, '../../web/js/ops-drawer.js'), 'utf8');
  const pinballCss = readFileSync(join(here, '../../web/css/pinball.css'), 'utf8');
  assert.ok(main.includes('bootOpsDrawer'), 'main.js boots the Ops drawer');
  assert.ok(!drawer.includes('.innerHTML'), 'ops-drawer.js uses safe DOM creation, never innerHTML');
  assert.ok(palette.includes('fuzzyScore') && palette.includes('theseus:open-ops'),
    'command-palette.js uses fuzzyScore and wires the Ops drawer');
  assert.ok(pinballCss.includes('#ops-dialog') && pinballCss.includes('.toast-stack'),
    'pinball.css styles the Ops drawer and toast stack with semantic tokens');
  // Provide minimal localStorage mock in Node test context for top-level state reads
  const prevLS = globalThis.localStorage;
  globalThis.localStorage = { getItem: () => null, setItem: () => {}, removeItem: () => {} };
  try {
    const { fuzzyScore } = await import('../../web/js/command-palette.js');
    const { isEditableTarget } = await import('../../web/js/ops-drawer.js');
    assert.ok(fuzzyScore('opdrw', 'Open Live Ops Drawer') > 0, 'subsequence fuzzy matching works');
    assert.equal(fuzzyScore('zzz', 'Open Live Ops Drawer'), 0, 'non-match returns 0');
    assert.equal(isEditableTarget({ tagName: 'TEXTAREA' }), true, 'guards g-chords in inputs');
    assert.equal(isEditableTarget({ tagName: 'BODY' }), false, 'allows g-chords on body');
  } finally {
    globalThis.localStorage = prevLS;
  }
});

test('v1.28.0 Agent Canvas: Beads Kanban, Context Meter, Review Queue & Control Plane', async () => {
  present('id="cockpit-canvas-btn"', 'Agent Canvas trigger button');
  present('id="canvas-dialog"', 'Agent Canvas dialog');
  const main = readFileSync(join(here, '../../web/js/main.js'), 'utf8');
  const palette = readFileSync(join(here, '../../web/js/command-palette.js'), 'utf8');
  const canvas = readFileSync(join(here, '../../web/js/agent-canvas.js'), 'utf8');
  const pinballCss = readFileSync(join(here, '../../web/css/pinball.css'), 'utf8');
  assert.ok(main.includes('bootAgentCanvas'), 'main.js boots the Agent Canvas');
  assert.ok(!canvas.includes('.innerHTML'), 'agent-canvas.js uses safe DOM creation, never innerHTML');
  assert.ok(palette.includes('theseus:open-canvas'), 'command-palette.js wires Open Agent Canvas & g a chord');
  assert.ok(pinballCss.includes('#canvas-dialog') && pinballCss.includes('.canvas-kanban'),
    'pinball.css styles #canvas-dialog and .canvas-kanban with semantic tokens');
  const prevLS = globalThis.localStorage;
  globalThis.localStorage = { getItem: () => null, setItem: () => {}, removeItem: () => {} };
  try {
    const { groupBeadsByColumn, computeSlotWidthPct } = await import('../../web/js/agent-canvas.js');
    const grouped = groupBeadsByColumn([
      { id: 'b1', status: 'open' },
      { id: 'b2', status: 'in_progress' },
      { id: 'b3', status: 'blocked' },
      { id: 'b4', status: 'done' },
    ], []);
    assert.equal(grouped.ready.length, 1);
    assert.equal(grouped.in_progress.length, 1);
    assert.equal(grouped.blocked.length, 1);
    assert.equal(grouped.done.length, 1);
    assert.equal(computeSlotWidthPct(250, 1000), 25);
  } finally {
    globalThis.localStorage = prevLS;
  }
});

test('v1.33.0 Web Deck Cost-Guard Pill formatting & /api/cost-guard wiring', async () => {
  const canvas = readFileSync(join(here, '../../web/js/agent-canvas.js'), 'utf8');
  assert.ok(canvas.includes('/api/cost-guard'), 'agent-canvas.js fetches live /api/cost-guard telemetry');
  const prevLS = globalThis.localStorage;
  globalThis.localStorage = { getItem: () => null, setItem: () => {}, removeItem: () => {} };
  try {
    const { formatCostGuardPill } = await import('../../web/js/agent-canvas.js');
    const okPill = formatCostGuardPill({ status: 'ok', 'daily-usd': 0.42, 'daily-turns': 5, 'daily-unpriced-tokens': 12000 });
    assert.equal(okPill.tone, 'ok');
    assert.ok(okPill.text.includes('$0.4200'));
    const warnPill = formatCostGuardPill({ status: 'warn', 'daily-usd': 1.6, 'daily-cap-usd': 2.0, utilization: 0.8 });
    assert.equal(warnPill.tone, 'warn');
    assert.ok(warnPill.text.includes('80%'));
    const haltPill = formatCostGuardPill({ status: 'halt', 'daily-usd': 2.1, 'daily-cap-usd': 2.0, utilization: 1.05 });
    assert.equal(haltPill.tone, 'halt');
  } finally {
    globalThis.localStorage = prevLS;
  }
});

test('v1.37.0 Web Deck Tool-Breakers Pill formatting & /api/tool-breakers wiring', async () => {
  const canvas = readFileSync(join(here, '../../web/js/agent-canvas.js'), 'utf8');
  assert.ok(canvas.includes('/api/tool-breakers'), 'agent-canvas.js fetches live /api/tool-breakers telemetry');
  const prevLS = globalThis.localStorage;
  globalThis.localStorage = { getItem: () => null, setItem: () => {}, removeItem: () => {} };
  try {
    const { formatToolBreakersPill } = await import('../../web/js/agent-canvas.js');
    const okPill = formatToolBreakersPill({ breakers: {} });
    assert.equal(okPill.tone, 'ok');
    assert.ok(okPill.text.toLowerCase().includes('closed'));
    const openPill = formatToolBreakersPill({
      breakers: { web_search: { state: 'open', failures: 3 } },
    });
    assert.equal(openPill.tone, 'halt');
    assert.ok(openPill.text.includes('web_search'));
  } finally {
    globalThis.localStorage = prevLS;
  }
});

test('v1.40.0 Web Deck interactive Reset Breakers control & aria-live telemetry pills', () => {
  const canvas = readFileSync(join(here, '../../web/js/agent-canvas.js'), 'utf8');
  assert.ok(canvas.includes('/api/tool-breakers/reset'), 'agent-canvas.js wires POST /api/tool-breakers/reset');
  assert.ok(canvas.includes('aria-live'), 'agent-canvas.js marks live telemetry pills with aria-live');
  assert.ok(canvas.includes('Reset Breakers'), 'agent-canvas.js exposes interactive Reset Breakers button');
});

test('v1.75.0 Web Deck SSE lastEventId dedup & server_shutdown drain handling', () => {
  const api = readFileSync(join(here, '../../web/js/api.js'), 'utf8');
  assert.ok(api.includes('e.lastEventId'), 'api.js tracks EventSource lastEventId for gapless dedup');
  assert.ok(api.includes("addEventListener('server_shutdown'"), 'api.js handles graceful server_shutdown SSE frames');
  assert.ok(api.includes('restarting…'), 'api.js surfaces restarting status on graceful drain');
});
