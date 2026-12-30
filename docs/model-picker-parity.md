# Model picker: OpenCrabs parity design

Status: design (2026-12-30). Tracking: plan "Bring Theseus model picker to OpenCrabs parity".

## Problem

Theseus `/models` (Telegram) is a text wall: routing summary plus a hint to type
`/models default <provider> <model>`. `/model` prints a static `:models` array
from `config.edn` that drifts from what the provider actually serves. OpenCrabs
ships a two-step inline-keyboard picker: `/models` draws one button per
provider, a tap swaps the same message to one button per model (live
`/v1/models` unioned behind the config seed, 20 per page, name filter, `✓`
current), and a model tap switches the session without typing anything.

## Target state

| Capability | OpenCrabs | Theseus today | After |
|---|---|---|---|
| Provider step | inline keyboard, `✓` current | none (text) | inline keyboard |
| Model step | inline keyboard, edited in place | none | inline keyboard |
| Catalogue | live `/v1/models` ∪ config `models` | static `:models` array | live ∪ seed |
| Paging | 20/page, ◀ ▶ row | none | 20/page |
| Filter | case-insensitive substring | none | `/models filter <text>` |
| Current marker | `✓` on the button | `← current` in text | `✓` on the button |
| Switch | tap persists per-session | `/model <p/m>` writes config | tap saves session model |
| Direct switch | `/models <p/m>` | `/model <p/m>` | both keep working |

## Seams

1. **`bb-agent.model-picker` — new, pure.** Owns every derivation: catalogue
   merge (`merge-catalogue` seed ∪ live, dedupe, current present), paging and
   filter (`page-of`: 20/page, case-insensitive substring, page clamped to the
   last existing page), the two message bodies and their inline keyboards, the
   callback codec (≤ 64 UTF-8 bytes, index encoding for long model names with a
   per-provider rendered-list registry), and the tap handler
   (`handle-callback!`). No config writes, no HTTP, no clock.
2. **IO stays in `bb-agent.model-commands`.** `advertised-models` (private,
   set-returning) is replaced by a public `advertised-model-ids` that keeps the
   live `/v1/models` order; `model-advertised?` and the picker both read it, so
   validation and the menu cannot disagree.
3. **Selection persists per session** through the existing seam
   `model/save-session-model!` (the same one inline auto-switch and `/model`
   use). A tap never rewrites global `config.edn`: the button edits one topic's
   routing, which is what `model/effective-config` already merges per turn.
4. **Telegram wiring.** `handle-chat-command` keeps returning a string (web/ACP
   callers unchanged). `model-picker/command-menu` answers what the picker adds
   to a command: bare `/models` and bare `/model` keep their own body (routing
   summary / model list) and gain the provider keyboard as `:reply-markup`;
   `/models filter <text>` draws the filtered page body plus its keyboard. The
   command lane sends through `delivery/send-html!`, which already carries
   `:reply-markup`. Callback taps ride the existing `telegram_lifecycle`
   dispatch chain ahead of `approval-ui`, gated by
   `guard/callback-allowed? cfg query` — the guard takes the callback_query
   map, not the update envelope (passing the envelope reads the clicker as
   anonymous and answers every tap "Not authorized"; the e2e test pins this).
5. **Callback namespace.** `provider:<name>` (step 2), `mp:<page>|<provider>[|<filter>]`
   (paging), `model:<provider>|<model|#index>` (select), `noop` (page indicator).
   Mirrors OpenCrabs' payloads; the 64-byte cap is enforced at encode time.

## Deliberately NOT built

- **Locked/unconfigured providers.** OpenCrabs keeps a provider registry of
  providers it knows but has no key for and renders them `🔒 (setup)`. Theseus
  has no registry: `:providers` in `config.edn` *is* the inventory, so every
  provider in the picker is tappable.
- **"Agent-handled" provider branch.** OpenCrabs hands OpenRouter/custom
  providers to an LLM follow-up. Theseus models are plain `/v1/models`
  respondents; the picker lists what the endpoint advertises, no LLM round.
- **Guessing a stale index.** If a position-encoded button outlives the
  rendered registry (daemon restart), the tap answers "stale — send /models
  again" instead of resolving against a possibly different catalogue.
- **`/models <text>` as an implicit filter.** `/models bogus` must keep parsing
  as `:help` (`telegram_docs_test` gates it); the filter is explicit:
  `/models filter <text>`.

## Verification

- `bb lint` exits 0.
- `test/bb_agent/model_picker_test.clj` — pure: merge order/dedupe/current,
  paging + clamp + filter, ✓ marker, callback encode/decode + byte cap, index
  registry round-trip and stale-index refusal, provider keyboard content.
- `test/e2e/model_commands_test.clj` — extended: `filter` parse, picker step
  text. Existing default/fallback/clear-fallback cases untouched.
- `test/e2e/telegram_commands_test.clj` — existing assertions still hold
  (`/models` body still starts with "Model routing"), plus a run that sends
  bare `/models` and asserts the reply carries an inline keyboard.
- Focused suites run bare (no pipe) with exit codes recorded.
