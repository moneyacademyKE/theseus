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

test('neuromorphic layout controls stay local and composable', () => {
  const layout = readFileSync(join(here, '../../web/js/layout.js'), 'utf8');
  assert.ok(layout.includes('localStorage'), 'layout persists locally');
  assert.ok(layout.includes('pinned watchlist'), 'pinned watchlist stream');
  assert.ok(layout.includes('setupColumnDrag'), 'column drag-and-drop');
  assert.ok(layout.includes('setupCardDrops'), 'card and telemetry row drag-and-drop');
  assert.ok(layout.includes("add stream"), 'stream deployment control');
  assert.ok(!layout.includes('.innerHTML'), 'layout.js must construct stream headers with DOM nodes, not innerHTML');
  assert.ok(layout.includes('STREAM_KEY') && layout.includes('filter('),
    'removing a custom stream also removes it from persisted STREAM_KEY');
  assert.ok(layout.includes('export function reapplyFilter'), 'filter survives SSE re-renders');
  assert.ok(layout.includes('UI_KEY') && layout.includes('[ORDER_KEY, LAYOUT_KEY, PIN_KEY, STREAM_KEY, UI_KEY]'),
    'reset clears UI_KEY alongside layout keys');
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
  present('id="cockpit-focus"', 'Cockpit Focus Mode expand toggle');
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
  present('<pinball-slider id="pb-scale"', 'Prose scale 10-lamp pinball slider');
  present('<pinball-stepper id="pb-session-step"', 'Session flipper score reel stepper');
  present('<pinball-targets id="pb-columns"', 'Column visibility drop targets');
  present('<pinball-bumpers id="pb-action-bumpers"', 'Action pop bumper cluster');
  present('<pinball-bumper id="pb-new-bumper"', 'Fresh session pop bumper');
  present('<pinball-drain id="pb-reset-drain"', 'Session reset outhole drain');
  present('<pinball-plunger id="pb-send-plunger"', 'Message launch spring plunger');
  present('id="pb-scoreboard"', 'Backglass mechanical drum-reel scoreboard');
  present('id="pb-mobile-nav"', 'Mobile playfield apron tab bar');
  present('viewport-fit=cover', 'iOS safe-area viewport support');
  present('/vendor/pinball/plunger.js', 'vendored pinball-ui plunger script');
  present('/vendor/pinball/slider.js', 'vendored pinball-ui slider script');
  present('/vendor/pinball/stepper.js', 'vendored pinball-ui stepper script');
  present('/css/pinball.css', 'dedicated pinball playfield stylesheet');
  present("style-src 'self' 'unsafe-inline'", 'CSP permits Shadow DOM styles for pinball-ui');
  const pb = readFileSync(join(here, '../../web/js/pinball-deck.js'), 'utf8');
  const tokens = readFileSync(join(here, '../../web/css/tokens.css'), 'utf8');
  assert.ok(pb.includes('bootPinballDeck') && pb.includes('updatePinballScoreboard') && pb.includes('PinballKit'),
    'pinball-deck.js wires PinballKit sound, scoreboard, and all 7 controls');
  assert.ok(tokens.includes('--pb-page: #f3efe5'),
    'tokens.css matches pinball-ui chrome ball environment to cream playfield');
});
