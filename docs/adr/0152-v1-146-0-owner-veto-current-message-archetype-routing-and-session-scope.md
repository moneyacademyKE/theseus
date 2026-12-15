# ADR 0152 — Owner Full Veto, Current-Message Archetype Routing & Session-Scoped `/archetype` (`v1.146.0`)

- **Date:** 2026-12-15
- **Status:** Accepted & Shipped (`v1.146.0`)

## Context

Working from a Telegram group hit a compound friction defect class:

1. **Historical group chatter hijacked auto-routing:** `telegram_intake.clj` prepended `[Recent group history ...]` and `[Replying to ...]` to `input-message :text`, and `archetypes/infer-archetype` scanned the entire wrapped string. A word like `"security"` in the bot's own reply 3 turns earlier triggered `:security-auditor` (`"Do not modify files."`) on an unrelated edit turn.
2. **Read-only archetypes fought explicit owner instructions:** Blanket `"Do not modify files."` directives and `:mode-fence` / approval keyboards forced ceremonial workarounds (`/archetype off` → retry → restore) when the owner gave direct instructions in a group.
3. **Bot-wide `/archetype` mutation:** `/archetype off` wrote to global `config.edn` instead of scoping to the current session.

## Decision

Fix the entire defect class at its seams:

1. **Route strictly on what the user just asked (`bb-agent.archetypes`, `bb-agent.telegram-intake`, `bb-agent.core`):**
   - `telegram_intake` passes `:archetype/route-text composed-text` explicitly on `cfg` (both normal turns and edited-reply reruns).
   - `archetypes/extract-current-user-text` strips `[Recent group history ... --- end history ---]`, `[Telegram group ...]`, `[Replying to ...]`, and `[Earlier edit ...]` envelopes so direct callers of `infer-archetype` also ignore prior chatter.
   - When the user's current message contains explicit action/edit intent (`fix`, `edit`, `write`, `update`, `implement`, `refactor`, `delete`, `ship`, `build`, `run`, `do it`, `proceed`, etc.), `infer-archetype` skips all `:read-only? true` archetypes.
2. **Owner full veto (`bb-agent.telegram-intake`, `bb-agent.archetypes`, `bb-agent.autonomy-wiring`):**
   - `telegram_intake` sets `:owner/veto? true` whenever a non-bot configured operator (`guard/operator?`) sends instructions in any DM or Telegram group.
   - `archetypes/format-directive` strips `"Do not modify files."` on owner-veto or `:auto` turns and states that the owner's explicit instruction always has full veto (explicit read-only subagents preserve their Spec-ulation contract).
   - `approver-for-turn` returns `(constantly :approved)` when `:owner/veto?` is true — no ceremonial approval buttons against the owner.
   - `autonomy_wiring/pre-tool-gate` bypasses ceremonial `:mode-fence` when `:owner/veto?` is true (non-owner turns remain fenced).
3. **Session-scoped `/archetype` (`bb-agent.telegram-intake`, `bb-agent.core`):**
   - `/archetype off|auto|<name>` persists `:archetype/mode` in per-session metadata (`session/save-metadata!`), never mutating global `config.edn` unless explicitly invoked with `/archetype global <mode>`.

## Verification Receipts

- Red/Green TDD (`archetype-live-wiring-test` + `archetypes-test` + `telegram-docs-test`): `13` tests / `157` assertions (`0` failures, `0` errors)
- `bb lint`: `0` errors, `0` warnings (`exit=0`)
- `bb certify`: **100/100 (Grade A+)**, Certified: YES, **220/220 chaos probes** (`exit=0`)
