# Hill-climb report — Theseus turns-per-step

## Baseline correction (important)

Earlier claim in this thread: "main is red: 5 assertion failures across 3 core-test vars".
Measured again from a fresh git worktree, the first run reported **26 failures / 18 errors**.
That number was a measurement artifact, not repo state:

- `bb lint` resolves clj-kondo via `../.tools/bin/clj-kondo` relative to the checkout
  (`bb.edn:121-125`). A worktree's `../.tools` does not exist.
- `src/bb_agent/graph_changes.clj:71` shells **bare** `clj-kondo`, so it throws
  `IOException: Cannot run program "clj-kondo"` instead of reporting a missing tool.
- `repo_map_test` then NPEs (`clojure.string/split-lines` on nil) rather than skipping.
- With `~/theseus/.tools/bin` on PATH the same run is **8 failures / 0 errors**, which is
  exactly the "8 pre-existing baseline failures" bar prior releases used.

So: 21 of 26 failures and 18 of 18 errors were phantom. The code-graph test cluster is
environment-dependent and **fails loudly instead of naming its missing dependency** — every
agent that tests from a worktree burns turns chasing those ghosts.

## Classification of the 8 real failures

| # | test var | verdict | evidence |
|---|---|---|---|
| 1 | `core_test` `blank-final-reply-triggers-closing-summary...` (3 assertions) | **CODE** | `core.clj` ~1734: `recon-only-stall?` short-circuits the branch that owns the closing-summary retry. ADR 0283 decision 2 only mandates bypassing `ti/synthesize-silent-receipt` — it does not mandate skipping the retry. Stall message must stay the fallback, `:turn/ok false` must stay false. |
| 2 | `core_test` `reasoning-without-answering-gets-nudged-not-killed` | **TEST STALE** | ADR 0283 decision 1 raised `default-reasoning-nudge-threshold` 2→3 (`core.clj:136`), so the nudge says "Empty round 1 of 2" (`core.clj:146` prints `(dec threshold)`). Test hardcodes the pre-ADR literal. |
| 3 | `core_test` `live-tool-loop-prunes-old-tool-results-when-over-budget` | **CODE** | `core.clj:848-855`: the hysteresis latch `last-pruned-chars` is reset from a prune that may be a **no-op** (fewer tool msgs than `live-tool-keep-recent`). Once set, `(>= (- cur-chars @last-pruned-chars) hysteresis-gap)` blocks every later prune for the rest of the turn — fat tool results never get condensed. |
| 4 | `tool_heal_test` `heal-is-driven-by-the-declared-schema...` | **TEST STALE** | `write_file` deliberately gained `:verify_cmd` (batched edit/verify contract, advertised at `core.clj:80`). Test asserts the old 4-key set. |
| 5 | `robustness_wave2_test` `top-level-reasoning-effort...forwarded-by-core` | **TEST FIXTURE** | Fixture prompt is `"hi"`. `adaptive-reasoning-effort` (`core.clj:518-536`) documents trivial-short-check → `"low"`, so the heuristic legitimately downgrades before forwarding. The assertion is about plumbing, not about the heuristic: use a non-trivial prompt. |
| 6 | `v174_multi_edit_and_search_context_test` `tools-schema-exposes-multi-edit...` | **TEST STALE** | `edit_file` now accepts batched `:files`/`:edits` (props include `files`, `edits`, `verify_cmd`), so `path` is no longer unconditionally required: `required=[]`. Verified live: 16 of 46 tools declare empty required; `write_file` still requires `path`+`content`. |

## Open levers, ranked by measured gain

1. **Name the missing dependency in the harness** (kills the 26/18 phantom class). Blast radius:
   one tool-resolution helper shared by lint + graph_changes + repo-map.
2. **Suite green** (the 8 above). Precondition for any before/after measurement.
3. **bk-27cd dead rot gauges** — `:duplicate-reads` / `:error-turns` have no production producer.
4. **Ralph `:verification` commands** — every plan task logs UNCERTAIN, so "Verified" is unearnable.

## v2.128.0 window re-measurement (2026-12-29 EAT)

All four levers are closed: `bb-agent.kondo` owns clj-kondo resolution, the
full suite is green from a worktree with `.tools` off PATH, rot-health-score
only scores wired inputs, and project-local `ralph_loop.toml` makes plan gates
log `verified`. `bb scripts/turns_fitness.bb /tmp/allversions-v2128.txt 12`
(579 turns, 231 step stamps, 12 windows):

| version | turns | calls | calls/turn | verified% | steps | turns/step | halted |
|---|---:|---:|---:|---:|---:|---:|---:|
| v2.126.0 | 30 | 181 | 6.0 | 96.7 | 8 | 3.8 | 1 |
| v2.127.1 | 11 | 92 | 8.4 | 90.9 | 6 | 1.8 | 1 |
| **v2.128.0** | **18** | **86** | **4.8** | **94.4** | **6** | **3.0** | **1** |

v2.128.0 is the lowest calls/turn in the whole 12-window table (4.8, down from
6.0 at v2.126.0 — the previous best-known point was recorded as 7.0 and the
live ledger now reads 6.0), and turns/step dropped 3.8 → 3.0 while verified%
held at 94.4 (18-turn sample, so treat the 2.3pp dip vs 96.7 as noise). The
hill is still descending; the next climb should attack the remaining 125
guard-halted turns and 1706 `run_workflow` calls (vs 108 `spawn_subagent`).


## v2.129.0 lever — make `run_workflow` rejections self-healing (2026-12-29 23:54 EAT)

Selected from measurement, not taste: the halted-turn error histogram
(`bb scripts/…`-style scan over `state/sessions/*.edn`, 151 halted turns) shows
**710 tool errors, of which 351 are `run_workflow` and 147 of those are
`check-delimiters` rejections** — the single largest avoidable error class, and
every one of them costs at least one extra turn (the rejected script is never
returned to the model, so it cannot patch what it cannot see).

| class | count | cause | fix |
|---|---:|---|---|
| `Mismatched delimiter ']'` / `')'` | 52 | character literals (`\)`, `\]`, `\}`) parsed as structure | backslash makes the next char data |
| `Unclosed '(' …col 1` | 40 | unterminated string swallowed every later delimiter; blame landed on the list opener | report the string at its own line/col |
| `Unexpected closing delimiter ')'` | 15 | same literal class | same |
| remainder | 40 | genuine authoring bugs | now quoted with the offending line |

Before/after proof on the char-literal class (same input, old vs new
`check-delimiters`):

```
"(str \\) )"     BEFORE Unexpected closing delimiter ')' at col 9   AFTER nil
"(println \\] )" BEFORE Mismatched delimiter ']' … col 11          AFTER nil
"(map char [\\{ \\})"  BEFORE == AFTER Mismatched ')' (real bug, now with `near:` excerpt)
```

**Before (v2.128.0 window, published 2026-12-29T19:07:23Z):** 18 turns, 86 calls,
4.8 calls/turn, 94.4% verified, 6 steps, 3.0 turns/step, 1 halted turn
(best calls/turn in the 12-window table).
**After (v2.129.0 window, published 2026-12-29T20:54:49Z, epoch 1798577689):**
*0 turns as of 23:58 EAT* — `turns_fitness.bb` over the exact release epochs shows
no turn stamped after 2026-12-29T20:35:37Z, so the v2.129.0 window is empty and
**the objective has not yet been measured on the new build**. Install + boot did
land: `~/.local/bin/theseus --version` reports `theseus v2.129.0`, launchd pid
74161, `state/telegram-poll.log` line `theseus v2.129.0 booting` at 20:58Z.
Re-measure once real turns land:

```sh
cp /tmp/allversions.txt /tmp/allversions-v2129.txt
printf 'v2.128.0|1798571243\nv2.129.0|1798577689\n' >> /tmp/allversions-v2129.txt
cd ~/theseus && bb scripts/turns_fitness.bb /tmp/allversions-v2129.txt 12
```

(use the exact release-published epochs — a hand-estimated v2.128.0 epoch of
1798571049 = 19:04:09Z was 194s early, close enough to give the same 18 turns,
but `date -u -j -f` on macOS shifts by local tz when fed a literal `Z`; prefer
`java.time.Instant/parse` via `bb` for epoch conversion.)

and the lever's own direct metric: delimiter rejections per 100 `run_workflow`
calls over the window (baseline 147/351 = 41.9%).

## Stop reason (2026-12-29 23:58 EAT)

Context budget ends this session before v2.129.0 has accumulated a measured
turn window — an explicit stop condition of this plan, not a silent end.
Shipped in this loop: v2.128.0 (phantom-red kondo resolver, dead rot gauges,
project-local Ralph verification gate) and v2.129.0 (self-healing delimiter
pre-check). Next lever is already filed as `bk-0b90`: `script/build-binary.sh:113`
resolves the sqlite pod at `$ROOT/../.pods`, which from a `.worktree/<name>`
checkout points at the nonexistent `.worktree/.pods`, so `bb release-assets`
required `BABASHKA_PODS_DIR=/Users/moe/theseus/.pods` this release — the same
worktree-relative lookup failure class that v2.128.0 fixed for clj-kondo.
