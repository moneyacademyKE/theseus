import test from 'node:test';
import assert from 'node:assert/strict';
import { toolHistoryLabel } from '../../web/js/transcript.js';

test('turn history distinguishes tool outcomes in text, not just color', () => {
  assert.deepEqual(toolHistoryLabel({ name: 'write_file', outcome: 'blocked', reason: 'The permission policy blocked the call.' }), {
    outcome: 'blocked', text: 'write_file: Blocked — The permission policy blocked the call.',
  });
  assert.equal(toolHistoryLabel({ name: 'shell', outcome: 'failed' }).text, 'shell: Failed');
  assert.equal(toolHistoryLabel({ name: 'read_file', outcome: 'succeeded' }).text, 'read_file: Succeeded');
  assert.equal(toolHistoryLabel({ name: 'shell', outcome: 'unknown' }).text, 'shell: Unknown outcome');
  assert.equal(toolHistoryLabel({ name: 'git_status', ok: false }).text, 'git_status: Failed');
});
