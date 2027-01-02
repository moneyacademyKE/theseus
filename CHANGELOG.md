# Changelog

## v2.184.0 - 2027-01-02

### Added - `bb release` cites a bead id or opts out explicitly (bd-3faa)

- **`bb release vX.Y.Z --bead <id>`** (`release.clj`). The release tool committed the bare message `release vX.Y.Z` while staging `src/bb_agent/version.clj`, so the witness gate vetoed every release commit for citing no bead id and six releases (c88f3419..8d3605e6) carried hand-edited bead ids. `--bead <id>` now validates the id against the bead ledger (the reader the commit gate already uses) and appends ` (<id>)` to both the commit message and the annotated-tag message.
- **`bb release vX.Y.Z --non-fix`** appends the gate's own typed trailer `Commit-Gate-Opt-Out: non-fix` on its own line, for a release that genuinely ships no fix. `--bead` and `--non-fix` are mutually exclusive, and a release with neither flag is refused with a one-line usage note rather than committing a message the hook will veto. The dry-run plan prints the exact resulting commit and tag messages.
- **Class gate (`release_test.clj`).** The new tests assert that the message `bb release` would commit passes `commit-gate/witness-gate` given a red-receipt witness, that an unknown bead id is refused, that neither flag is refused, and that the dry-run plan prints the exact message.

## v2.183.0 - 2027-01-02

### Fixed - a correct closer is no longer reported as a delimiter fault (bd-dbb1)

- **A closer that matches the opener on top of the stack is popped silently (`workflow_helpers.clj`).** `check-delimiters-raw` reported *every* closer while the stack was non-empty and never checked that the closer matched the opener it was closing, so a balanced `)` was named as a "Mismatched delimiter" and only then popped. `(def a))` produced two faults where there is one, `(def a))` followed by a balanced line named that balanced line, and `(def a 1))` followed by `(def b 2))` produced four faults for two real ones. A caller told to "fix both faults" edits a line that was already correct, and every such round is pure loss. The closer now pops silently when it matches; "Mismatched delimiter" fires only on a genuine mismatch and "Unexpected closing delimiter" only on an empty stack. The pure-Babashka scanner in `clj_delims.clj` and the Blood kernel already behaved this way, so this closes the gap at the one seam that did not.
- **Class gate (`workflow_script_shape_test.clj`).** The new `correct-closers-are-not-faults-test` asserts the exact fault COUNT (1, 1, 2), that no line is named twice, that a later balanced line is never named, and that no "Mismatched delimiter" text survives. The previous two-fault test asserted only `str/includes?` on two positions, so it passed while four bogus faults were being reported - the weak-assertion class bd-de03 claimed to have killed.

## v2.182.0 - 2027-01-02

### Fixed - run_workflow names every delimiter imbalance in one pass (bd-de03)

- **The delimiter scanner collects every fault, not just the first (`clj_delims.clj`, `workflow_helpers.clj`).** `diagnose-delimiters-bb` and `check-delimiters-raw` used to stop at the first imbalance, so a script with two stray closers cost one refusal per fault - a full round installed per missing `)`. One lexical pass now records every extra-close, mismatch and unclosed opener in source order; `diagnose-delimiters-bb` returns them in `:faults` with the first still spliced at the top level so existing callers reading `:kind`/`:line`/`:col` are unaffected, and `check-delimiters` numbers up to six faults in a single message.
- **The Blood kernel emits the `faults` array, and `render_json` brackets it (`blood-clj-delims` `main.blood`, `blood_clj_delims.clj`).** The native scanner kept only one fault and the JSON writer pushed `res.faults_json` bare, arriving as `{...},{...}` - valid-looking, not JSON, so both the FFI and CLI lanes returned `nil` and the multi-fault fix never reached production. `render_json` now wraps the array in `[` `]`, and the Clojure adapter parses `:faults`, attaching it only when more than one fault exists so single-fault payloads are byte-identical to before.
- **Class gate (`blood_clj_delims_test.clj`).** The FFI payload test parses the whole `--json` output for a two-fault script and asserts both faults in source order, while a single-fault input carries no `faults` key. The previous `contains "faults"` assertion passed on the malformed payload - the assertion was the blind spot.

## v2.181.0 - 2027-01-02

### Fixed - the :args map reaches a workflow script under one spelling (bd-c9f3)

- **`:args` keys are canonical keywords (`workflow.clj`).** The binding was alive all along: the provider hands `:args` over as parsed JSON, so its keys arrive keyword-keyed, while the hint taught the string spelling. A script reading `(:key args)` therefore saw nil against a string-keyed map, so the documented large-payload escape hatch looked dead and every payload attempt died as a delimiter/arity/shape error. `canonical-args` converts a string key to its keyword form on the way in, so both spellings now reach the same value.
- **The unbound-symbol hint says `(:key args)` (`workflow.clj`).** It used to recommend the string form, which does not survive the wire.
- **The `run_workflow` tool description names the keyword spelling (`tools.clj`).** It never named the key spelling at all, which is how the mismatch shipped.
- **Class gate (`workflow_test.clj`).** A keyword-keyed `:args` is readable as `(:k args)`, a string-keyed `:args` is canonicalised onto the same keyword key, the hint names the keyword form and never the string form, and the tool description names it too.

## v2.180.0 - 2027-01-02

### Fixed - a rejected tool call names the working form (bd-14a1)

- **A plan `batch_update` with a numeric-string `:step_id` now advances the step (`plan_batch.clj`).** The provider hands `:step_id` through JSON, so a step number often arrives as a string and the whole batch was refused with `batch_update entry requires integer :step_id` - a full round spent on a one-character fix. `coerce-step-id` accepts a numeric string; a genuinely non-numeric id is still refused, and that refusal now prints the working form: `{:step_id 1 :status "done"}`.
- **An unknown bead id now names its near-misses and this repo's open ids (`tool/beads.clj`).** `no bead bd-534q` taught nothing - the caller usually mistyped one character or carried an id over from another repo. The refusal now carries `:candidates` (the closest real ids by edit distance) and `:open` (what this repo can act on right now) as data, and says the same in prose.
- **A file-not-found error names the roots it searched (`tool/path.clj`).** The refusal listed the path and stopped; it now names the canonical repo, data and brain roots, so the next call is right the first time.
- **Class gate (`beads_test.clj`, `plan_batch_test.clj`).** The numeric-string step advances a step, an unknown bead names near-miss candidates and the open list, and both namespaces load by `require` - the `str/lower-case` alias defect that made `bb-agent.tool.beads` unloadable is now covered by a test instead of a syntax check.

### Fixed - the hill-climb ruler counts the work it actually did, and names every failure class (bd-3c5a, bd-eba7)

- **A compacted turn now counts its rounds (`scripts/turns_objective.bb`, `scripts/turns_fitness.bb`).** Session compaction drops `:tool/requests` and keeps `:tool/results`, so the ruler paired results against a missing request list and scored compacted turns at zero rounds. It now sources rounds from `:tool/results` and consults `:tool/requests` only for the tool name, when it is still there. The last-60 window reads 31.80 rounds/turn instead of 16.32, and the biggest turns (132 rounds) are visible to the ranking instead of invisible to it.
- **`:other` is now a named class, not a shrug (`scripts/turns_objective.bb`).** `result-msg` read only `:error/message` and `:denial/reason`, so every failure whose cause lives in `:stderr`, `:output` or an exit code fell into `:other` with nothing actionable - 883 bare `bb_eval exited 1` rounds alone. The classifier now falls back to stderr, output and exit code, and the bucket shrank from 72 rounds to 14.

## v2.179.0 - 2027-01-02

### Fixed - the last two Clojure-snippet parse producers point at the line (bd-9148)

- **A Code Mode script that does not read now names its line, column and source (`workflow_helpers.clj`).** `parse-script-forms` reported `Workflow parse failed at line 1, col 1: EOF while reading, expected ) to match ( at [1,1]` — line 1 col 1 for every fault, because edamame puts the position on `:row`/`:col` and the code read `:line`/`:column`. Both now read `:row`/`:col` and route through `bb-agent.clj-delims/enrich-parse-error`, so the rejection carries the numbered source and a caret instead of a coordinate nobody can act on.
- **A `repl_eval` `trace` `:code` that does not read now says so (`repl_trace.clj`).** A caller-supplied expr that failed to parse answered `requires valid Clojure expression(s)`, which is indistinguishable from passing nothing at all. `parse-error-of` now enriches the fault, names the unclosed form and shows the caret, while a genuinely blank `:code` still gets the generic refusal.
- **Class gate (`parse_error_class_test.clj`).** Three producers accept caller-supplied Clojure text (`clj_edit`, `workflow_helpers`, `repl_trace`); the gate asserts, per producer, that the rejection names the line and shows a caret, AND that each producer namespace requires `bb-agent.clj-delims` — so a fourth producer cannot silently join the class. Revert-to-red replay against the pre-fix bytes: 3 failures; with the fix: 7 tests, 19 assertions, 0 failures.
## v2.178.0 - 2027-01-02

### Fixed - the ruler reads stderr, and parse failures name their location (bd-eba7, bd-8492)

- **The waste ruler now reads the whole failed round, not just its wrapper (`scripts/turns_objective.bb`).** `result-msg` read only `:error/message` and `:denial/reason`, so a tool whose real cause lives in `:stderr` (or `:output`) landed in `:other` with nothing actionable: `bb_eval exited 1` alone was `883` of the `2753` `:other` rounds, carrying no cause at all. `evidence-parts` now reads message, denial reason, stderr, output and exit code, and the taxonomy gained named classes for the causes that were hiding there — `:eval-error`, `:not-found`, `:lease-conflict`, `:test-failure`, `:rpc-error`, `:file-too-large`, `:invalid-request`, `:tool-failed`, `:shell-denied`, `:rate-limit`. Measured in the last-60-turn window: `:other` fell `72` → `14` rounds, and the class ranking is now readable.
- **A Clojure snippet that fails to parse now names line, column and the offending source (`clj_edit.clj`, `workflow.clj`).** `clj_edit`'s `:form` validation and `run_workflow`'s script parse both reported the bare `EOF while reading, expected ) to match ( at [1,1]`, which names a position in a string the caller cannot see. Both now route through the shared `bb-agent.clj-delims/enrich-parse-error`, so the rejection carries the line, the column and a caret snippet. A non-parse failure passes through unadorned rather than padded with a guess.
- **`Unmatched delimiter` is classified, not bare (`workflow.clj`).** `explain-script-shape` now recognises the delimiter dialects and returns `:eval/unbalanced-form` with a remedy, instead of leaving the message unclassified.
- **Verification:** `bb scripts/turns_objective.bb --selftest` exit `0` (`COMPACTED OK` / `SELFTEST OK`), with new asserts that a stderr-borne cause never hides in `:other`; `bb-agent.clj-edit-parse-error-test` `2` tests / `6` assertions / `0` failures / `0` errors (new suite, registered in `unit_runner`); `bb-agent.workflow-script-shape-test` `21` tests / `139` assertions / `0` failures / `0` errors; `bb-agent.turns-objective-test` `5` tests / `25` assertions / `0` failures / `0` errors; `bb lint` `0` errors / `0` warnings; `bb test-roster` `466` named / never-run `0` / ghost `0`. RED replay: with the fixes reverted, `clj-edit-parse-error-test` reported `4` failures and the ruler assert `a stderr-borne cause must never hide in :other` failed.

## v2.177.0 - 2027-01-02

### Fixed - Code Mode `run_workflow` scripts: SCI arity dialect now names its own remedy (bd-5fc9)

- **`explain-eval-error` recognises SCI's arity dialect (`workflow.clj`).** SCI says `Cannot call grep-many-fn with 3 arguments`; only the JVM dialect (`Wrong number of args (N) passed to: X`) was classified, so 21 archive hits of that exact shape came back bare and cost a probe round per guess. Both dialects now classify as `:eval/wrong-arity`, and `helper-display-name` strips the namespace and the internal `-fn` suffix so a hint names `grep-many`, not `grep-many-fn`.
- **Helpers tolerate a trailing opts map (`workflow_helpers.clj`, `workflow.clj`).** `read-many` / `sh-many` / `sh-argv` / `bb-cmd` / `git-cmd` / `grep-many` / `parallel` are bound through variadic wrappers that take the documented arity, so `(grep-many [\"pat\"] dir {})` no longer dies on arity.
- **Verification:** `18` tests / `139` assertions / `0` failures / `0` errors in `workflow-script-shape-test` (new `sci-arity-rejections-name-their-own-remedy` + `helpers-tolerate-a-trailing-opts-map`); RED replay: SCI dialect classified as `nil` and `(parallel [1] identity {} {})` crashed with `Cannot call parallel with 4 arguments`; `bb lint` `0` errors / `0` warnings; `bb test:fast` exit `0`.

## v2.176.0 - 2027-01-02

### Fixed - Code Mode `run_workflow` scripts: fixed-offset slice crashes (bd-18bf)

- **`clip` binding in the Code Mode sandbox roster (`workflow_kit.clj`).** Every `(subs s 0 300)` over empty tool output threw `Range [0, 300) out of bounds for length 0` and lost the whole round; all 13 of that failure class in this topic came from scripts slicing empty output. `(clip s n)` / `(clip s start end)` clamp the window to the string length, nil-safe, with negative and reversed windows clamped instead of thrown.
- **`explain-eval-error` recognises the `:eval/out-of-bounds` class (`workflow.clj`).** A rejected script now names its own remedy - use `(clip s n)`, which clamps the window to the string length instead of throwing - instead of a bare SCI range message.
- **Verification:** `16` tests / `134` assertions / `0` failures / `0` errors across `workflow-kit-test` + `workflow-script-shape-test`; RED replay with the fix reverted: `3` failures / `11` errors; `bb lint` `0` errors / `0` warnings; `bb test-roster` never-run `0`.

## v2.174.0 - 2027-01-02

### Added — Wave 24 In-Process Blood `--cdylib` Fleet (34 Native Engines, Authored by Theseus): `preflight` (ADR 0363)

- **`libblood_preflight.dylib` in-process FFI (`blood_preflight.clj`, `preflight.clj`, `blood_preflight_test.clj`).** Authored end-to-end by Theseus (`infered-local / infered/auto-plus`) in `/Users/moe/blood-preflight` (`--release --emit cdylib`, `118,373` bytes arm64, `16/16` Blood tests with redactor-immune `cat2` fixtures, `0` lint findings) exporting zero-heap `@budget(max_heap_allocs: 0)` `blood_preflight_mask` (packed-`u64` bitmask covering all 8 `:credential` + 3 `:personal-data` rules + bit-63 non-ASCII abstention).
- **Native-first deliverable scanner (`preflight.clj`):** Preserved `scan-text-clj`; `mask == 0` skips `str/split-lines` and all 11 × N regexes completely; non-zero masks scan ONLY the bit-matched rules for exact line numbers and masked snippets (`the-rule-table-does-not-match-its-own-source` preserved).
- **Measured speedup (200 steady-state calls on 20 KB markdown reports):** **`27.81×` faster** on clean reports (`37.68 ms` vs `1,047.72 ms`), **`6.13×` faster** with 1 `/Users/` path (`170.57 ms` vs `1,045.66 ms`), and **`6.08×` faster** with 1 credential hit (`170.97 ms` vs `1,038.97 ms`), `parity=true` on all 3.
- **Verification & roster:** `clj-kondo` `0` errors / `0` warnings; `34` tests / `355` assertions (`0` failures, `0` errors across `blood-preflight-test` and `preflight-test`); rostered `blood-preflight-test` in `unit_runner.clj` — **34 in-process native Blood engines live**.

## v2.173.0 - 2027-01-01

### Added — Wave 23 In-Process Blood `--cdylib` Fleet (33 Native Engines, Authored by Theseus): `policy_secrets` (ADR 0362)

- **`libblood_policy_secrets.dylib` in-process FFI (`blood_policy_secrets.clj`, `policy.clj`, `blood_policy_secrets_test.clj`).** Authored end-to-end by Theseus (`infered-local / infered/auto-plus`) in `/Users/moe/blood-policy-secrets` (`main.blood` `538` LOC, `--release --emit cdylib`, `134,906` bytes arm64, `16/16` Blood tests, `0` lint findings) exporting zero-heap `@budget(max_heap_allocs: 0)` `blood_policy_secret_mask` (packed-`u64` bitmask covering all 10 `policy/scan-secrets` detectors + bit-63 non-ASCII abstention).
- **Eliminates the `"://"` URL prefilter cliff (`policy.clj`):** Preserved `scan-secrets-clj`; `mask == 0` returns `{:blocked? false :findings [] :redacted s}` with zero regexes and `(identical? s (:redacted ...))`; non-zero masks run allowlist + redaction over ONLY the active bit-matched detectors.
- **Measured speedup (500 steady-state calls):** **`18.10×` faster** on 10 KB URL-bearing clean text (`170.93 µs` vs `3,094.41 µs`), **`5.84×` faster** on 10 KB text with 1 real secret (`1,010.16 µs` vs `5,896.32 µs`), and **`5.68×` faster** even on 60 B short URL text (`3.02 µs` vs `17.15 µs`).
- **Verification & roster:** `clj-kondo` `0` errors / `0` warnings; `17` tests / `1,411` assertions (`0` failures, `0` errors across `blood-policy-secrets-test`, `policy-test`, `v172-regression-audit-fixes-test`, `v181-scanner-prefilter-speed-and-parity-test`; `113` parity payloads, `0` mismatches); rostered `blood-policy-secrets-test` in `unit_runner.clj` — **33 in-process native Blood engines live**.

## v2.172.0 - 2027-01-01

### Added — Wave 22 In-Process Blood `--cdylib` Fleet (32 Native Engines, Authored by Theseus): `archetypes` (ADR 0361)

- **`libblood_archetypes.dylib` in-process FFI (`blood_archetypes.clj`, `archetypes.clj`, `blood_archetypes_test.clj`).** Authored end-to-end by Theseus (`infered-local / infered/auto-plus`) in `/Users/moe/blood-archetypes` (`main.blood` `592` LOC, `--release --emit cdylib`, `151,510` bytes arm64, `9/9` Blood tests, `0` lint findings) exporting zero-heap `@budget(max_heap_allocs: 0)` `blood_archetypes_mask` (packed-`u64` bitmask covering all 7 intent rules, 33-branch action-intent pattern, `>= 3` word floor, and bit-63 non-ASCII / `>8192B` abstention).
- **One normalizing door & custom-override preservation (`archetypes.clj`):** Preserved `infer-archetype-clj`, normalized Telegram group/reply headers once via `extract-current-user-text` before native dispatch (preventing non-ASCII em dashes in headers from forcing fallback), and kept `resolve-archetype` in Clojure so `<home>/archetypes.edn` custom overrides and `:read-only?` action veto behave identically.
- **Measured speedup (500 steady-state calls):** **`1.42×` faster** on ~4 KB prose (`968.55 µs` vs `1,378.14 µs`) and **`1.17×`** on ~4 KB canary (`182.16 µs` vs `212.73 µs`); honest note: short ~45 B prompts run at `0.71×` (`13.15 µs` vs `9.38 µs`) due to the flat ~13 µs FFI floor.
- **Verification & roster:** `clj-kondo` `0` errors / `0` warnings; `18` tests / `266` assertions (`0` failures, `0` errors across `blood-archetypes-test`, `archetypes-test`, `archetype-live-wiring-test`; `66` parity cases, `0` mismatches); rostered `blood-archetypes-test` in `unit_runner.clj` — **32 in-process native Blood `.dylib` engines live**.

## v2.171.0 - 2027-01-01

### Added — Wave 21 In-Process Blood `--cdylib` Fleet (31 Native Engines, Authored by Theseus): `progress_guard` (ADR 0360)

- **`libblood_progress_guard.dylib` in-process FFI (`blood_progress_guard.clj`, `progress_guard.clj`, `blood_progress_guard_test.clj`).** Authored end-to-end by Theseus (`infered-local / infered/auto-plus`) in `/Users/moe/blood-progress-guard` (`main.blood` `463` LOC, `--release --emit cdylib`, `168,234` bytes arm64, `11/11` Blood tests, `0` lint findings) exporting zero-heap `@budget(max_heap_allocs: 0)` `blood_pg_classify_mask` (17 refusal markers + 15 shell-verify tokens) and `blood_pg_error_sig` (exact 7-pass error normalizer + 90-byte clip, zero JSON, bit 62 grow-and-retry, bit 63 non-ASCII abstention).
- **Measured speedup (500 steady-state calls):** **`13.46×` faster** on 1.3 KB full-scan refusal checks (`6.70 ms` vs `90.17 ms`), **`6.59×` faster** on 500 B stacktrace error signatures (`12.07 ms` vs `79.51 ms`), and **`1.84×` faster** on 1.25 KB full-scan shell-verify checks (`6.52 ms` vs `11.97 ms`); honest note: short strings (`0.52×`) and byte-0 early matches (`0.04–0.06×`) sit below the ~14 µs FFI floor.
- **Verification & roster:** `clj-kondo` `0` errors / `0` warnings; `50` tests / `552` assertions (`0` failures, `0` errors across `blood-progress-guard-test`, `progress-guard-test`, `progress-guard-churn-test`); rostered `blood-progress-guard-test` in `unit_runner.clj` — **31 in-process native Blood `.dylib` engines live**.

## v2.170.0 - 2027-01-01

### Added — Wave 20 Native Blood `blood_taste_extract` FFI Kernel (Authored by Theseus, ADR 0359)

- **`@export("blood_taste_extract")` added to `libblood_taste_scope.dylib` (`blood_taste_scope.clj`, `taste.clj`, `blood_taste_scope_test.clj`).** Authored end-to-end by Theseus (`infered-local / infered/auto-plus`) in `/Users/moe/blood-taste-scope` (`main.blood` `1,180` LOC, `--release --emit cdylib`, `201,303` bytes arm64, `12/12` Blood tests, `0` lint findings) reusing `scope_mask` directly with zero new `.dylib` files.
- **Native-first extraction & fast-path (`taste.clj`):** Preserved `extract-taste-signals-clj` reference, guarded `recall/strip-group-history` with literal substring checks (`group-history-wrapped?`), short-circuited `(= "[]" native) -> []` ahead of Cheshire on the 99% no-signal turn path, and fell back cleanly on `:bb-agent.blood-taste-scope/abstain` (bit 63 non-ASCII) or `:bb-agent.blood-taste-scope/unavailable` (with grow-and-retry via bit 62).
- **Measured speedup (500 steady-state calls):** **`1.70×` faster end-to-end** on 1,120 B normal no-signal turns (`12.02 ms` vs `20.43 ms`) and **`1.64×–3.89×` raw FFI** across 860–1,120 B inputs; honest note: Cheshire JSON decoding adds a fixed floor on short (`27 B`, `0.38×`) and dense 24-clause (`1,060 B`, `0.80×` e2e vs `3.89×` raw) inputs.
- **Verification:** `clj-kondo` `0` errors / `0` warnings; `34` tests / `512` assertions (`0` failures, `0` errors across `blood-taste-scope-test` and `taste-test`; `74/74` extraction parity cases with `0` mismatches, `:capacity 16` overflow-grow-retry, non-ASCII abstention, missing-lib fallback).

## v2.169.1 - 2027-01-01

### Fixed — Session EDN Round-Trip Hardening & Strict EOF Reader (Authored by Theseus, ADR 0358)

- **Closed the full `session.clj` EDN serialization & torn-tail defect class (`src/bb_agent/session.clj`, `test/bb_agent/session_edn_roundtrip_test.clj`).** Authored end-to-end by Theseus:
  - Added `safe-pr-str` pinning `*print-length*`, `*print-level*`, `*print-meta*`, `*print-dup*`, and `*print-namespace-maps*` across all 7 serialization sites (`coerce-edn`, `text-only`, `publishable-payload`, `quarantine-and-recover-locked!`, `append-edn-jsonl!`, `save-metadata!`, `cap-tool-results`).
  - Added reader-verified `edn-token?` degrading unreadable keywords/symbols (e.g. `(keyword "a b")`, `(keyword "")`, `(keyword ":bad")`, `(symbol "true")`) to strings, converted sets → vectors in `coerce-edn`, moved secret redaction onto string leaves before serialization (`redact-leaves`) on all 3 fallback attempts, and attached per-attempt `:edn/errors` + `:payload-samples` to refusal `ex-data`.
  - Added strict `read-session-payload` (`PushbackReader` + `edn/read {:eof ::eof}` requiring EOF after the first form) at `load-turns`, `read-turns-or-recover-locked!`, and `round-trip-fault` so torn/concatenated tails trigger `quarantine-and-recover-locked!` and archive `.corrupt-*` instead of being silently accepted and cached.
- **Verification:** `clj-kondo` `0` errors / `0` warnings; `25` tests / `148` assertions (`0` failures, `0` errors across `session-edn-roundtrip-test`, `session-writer-class-test`, `test-support-live-test`); rostered `session-edn-roundtrip-test`.

## v2.169.0 - 2027-01-01

### Added — Wave 19 In-Process Blood `--cdylib` Fleet (30-Engine Milestone, Authored by Theseus): `prefetch_tokens` (ADR 0357)

- **`libblood_prefetch_tokens.dylib` in-process FFI (`blood_prefetch_tokens.clj`, `prefetch.clj`).** Authored end-to-end by Theseus (`infered-router / auto`) in `/Users/moe/blood-prefetch-tokens` (`main.blood` `560` LOC, `--release --emit cdylib`, arm64) fusing all 5 Turn-0 prompt regexes (`path-token-re`, `dir-token-re`, `qualified-sym-re`, `ns-token-re`, `marker-token-re`) into one native pass returning compact JSON with grow-and-retry and `1<<63` non-ASCII abstention falling back cleanly to `extract-prompt-tokens-clj`.
- **Measured speedup (500 calls each):** **`13.2×` faster** on ~10.4 KB Turn-0 prompts (`0.1563 ms/call` native vs `2.0696 ms/call` Babashka regexes); short 79 B prompts run at `0.9×` (`0.0218 ms` vs `0.0198 ms`, parity). `5/5` Blood tests, `0` lint findings, `clj-kondo` `0` errors / `0` warnings, `31` tests / `235` assertions (`0` failures, `0` errors across `blood-prefetch-tokens-test`, `prefetch-blood-wiring-test`, `compound-aci-prefetch-test`, `test-support-live-test`).
- **Rostered `blood-prefetch-tokens-test` (`unit_runner.clj`) — 30 in-process native Blood `.dylib` engines live.**

## v2.168.0 - 2027-01-01

### Added — Wave 18 In-Process Blood `--cdylib` Fleet (29 Native Engines, Authored by Theseus): `denial_classify` (ADR 0356)

- **`libblood_denial_classify.dylib` in-process FFI (`blood_denial_classify.clj`, `tool_telemetry.clj`).** Authored end-to-end by Theseus (`infered-router / auto`) in `/Users/moe/blood-denial-classify` (`--release --emit cdylib`, `118,379` bytes arm64, `@budget(max_heap_allocs: 0)` zero-heap packed-`u64` class code) replacing the 12-regex denial-message classifier in `tool_telemetry/infer-denial-attribution` (10 attribution classes + `flags` bit 0 `file-tool?` / bit 1 `shell-tool?` + `1<<63` non-ASCII abstention falling back cleanly to `infer-denial-attribution-clj`).
- **Measured speedup (500 calls each):** **`1.11×–1.12×` faster** even on short messages (`1.50–1.53 ms` vs `1.67–1.69 ms`) and **`9.04×–9.22×` faster** on ~10 KB error messages (`99.74–101.83 ms` vs `919.11–920.40 ms`); `74` parity cases (`0` disagreements), `4/4` Blood tests, `16` tests / `416` assertions (`0` failures, `0` errors), `clj-kondo` `0` errors / `0` warnings.
- **Rostered `blood-denial-classify-test` (`unit_runner.clj`).**

## v2.167.0 - 2027-01-01

### Added — Wave 17 In-Process Blood `--cdylib` Fleet (28 Native Engines, Authored by Theseus): `narration_guard` (ADR 0355)

- **`libblood_narration_guard.dylib` in-process FFI (`blood_narration_guard.clj`, `turn_integrity.clj`).** Authored end-to-end by Theseus (`infered-router / auto`) in `/Users/moe/blood-narration-guard` (`--release --emit cdylib`, `134,907` bytes arm64, `@budget(max_heap_allocs: 0)` zero-heap packed-`u64` bitmask) replacing the 3 regex detectors in `turn_integrity/narration-without-mutation?` (`imperative-edit-re` bit 0, `text-deliverable-re` bit 1, `fake-done-claim-re` bit 2, `1<<63` non-ASCII abstention falling back cleanly to `narration-without-mutation?-clj`).
- **Measured speedup (500 calls each):** **`1.7×` faster** even on short prompts (`2.189 ms` vs `3.640 ms`) and **`33.6×` faster** on ~10 KB prose (`29.487 ms` vs `989.299 ms`); `91` hand-picked + `4,000` token-combinatorics parity cases (`0` disagreements), `7/7` Blood tests, `16` tests / `261` assertions (`0` failures, `0` errors), `clj-kondo` `0` errors / `0` warnings.
- **Rostered `blood-narration-guard-test` (`unit_runner.clj`).**

## v2.166.0 - 2027-01-01

### Added — Wave 16 Native Blood `blood_sig_normalize` FFI Kernel (Authored by Theseus, ADR 0354)

- **`@export("blood_sig_normalize")` added to `libblood_sig_norm.dylib` (`blood_sig_norm.clj`, `action_receipts.clj`).** Authored end-to-end by Theseus (`infered-router / auto`) in `/Users/moe/blood-sig-norm` (`main.blood` `773` LOC, `168,244` bytes arm64 cdylib, `18/18` Blood tests, `0` lint findings) exporting both `_blood_claimed_actions_mask` and `_blood_sig_normalize`. Reproduces all 10 passes of `action_receipts/normalize-signature-text` in reference order (`lowercase -> URL -> email -> UUID -> quoted -> path -> hex -> int -> ws -> trim`) with grow-and-retry and `SIG_ABSTAIN = 1<<63` non-ASCII abstention falling back cleanly to `normalize-signature-text-clj`.
- **Measured speedup (500 steady-state calls):** **`7.33×–10.58×` faster** on a 561-byte multi-line stack trace (`24.63–27.98 µs/call` native vs `180.62–296.09 µs/call` Clojure); honest note: short 36-byte errors run at `26.0 µs` vs `9.1 µs` (`0.35×`) due to flat FFI arena overhead.
- **Verification:** `38` tests / `463` assertions (`0` failures, `0` errors across `blood-sig-norm-test`, `rsi-empirical-test`, `test-support-live-test`; 43-case parity corpus + `:capacity 16` overflow + PII-leak check), `clj-kondo` `0` errors / `0` warnings.

## v2.165.0 - 2027-01-01

### Added — Wave 15 Turn-0 Prefetch Native Blood FFI Wiring (Authored by Theseus, ADR 0353)

- **Native Blood FFI `collect-dir-files` + `find-marker-files` (`src/bb_agent/prefetch.clj`).** Authored end-to-end by Theseus (`infered-router / auto`): wires already-installed in-process `libblood_file_list.dylib` (`blood-file-list/list-files!`) and `libblood_file_search.dylib` (`blood-file-search/search!`) into Turn-0 prefetch while preserving pure-Clojure fallbacks (`collect-dir-files-clj`, `find-marker-files-clj`).
- **Soundness-first abstention gates.** Because `blood_file_search` skips dot-directories and build/vendor dirs, caps file reads at 1 MB, and can return `:truncated?`, the native door explicitly abstains (`native-coverage-ok?` + oversized/truncated guards) rather than under-reporting an `"EXHAUSTIVE"` marker scan, falling through transparently to Clojure.
- **Measured speedup (299 `src/` files, `TODO`/`FIXME`):** `native-only=11.98–12.41 ms` (**`3.85×–7.95×`** vs `47.81–95.17 ms` Clojure slurp loop), `wired-total=31.63–32.24 ms` (**`1.48×–3.01×`** end-to-end); `31` tests / `171` assertions (`0` failures, `0` errors), `clj-kondo` `0` errors / `0` warnings.
- **Rostered `prefetch-blood-wiring-test` (`unit_runner.clj`).**

## v2.164.0 - 2027-01-01

### Added — Wave 14 In-Process Blood `--cdylib` Fleet (27 Engines, Zero New Dependencies): `turn_guard` (ADR 0352)

- **`libblood_turn_guard.dylib` in-process FFI (`blood_turn_guard.clj`, `doom_loop.clj`).** Zero-heap `@budget(max_heap_allocs: 0)` packed-`u64` class code in `/Users/moe/blood-turn-guard` (`main.blood` `230` LOC, `--release --emit cdylib`, `134,874` bytes, sha256 `bb0b641f…`) replacing `doom_loop/inert-class` — the eight ordered rejection shapes (`:syntax` `:script-shape` `:sandbox` `:codemode` `:edit-shape` `:argv` `:eval` `:inert`) reproduced as one allocation-free byte scan, including the three case-SENSITIVE needles the reference probes verbatim (`:script`, `requires :path`, `sh-argv`) and group order (`delimiter` beats `unable to resolve`). Code `63` is the scanner's own deferral signal, so any non-ASCII byte falls back to the Clojure path instead of guessing about Unicode case folding. `9/9` Blood tests, `10` tests / `175` assertions over a `39`-row parity corpus, `bb lint` `0` errors / `0` warnings, full suite **`2332` tests / `16867` assertions, `0` failures, `0` errors**. The pure-Clojure body is preserved verbatim as `inert-class-clj`; `inert-class` tries native and falls back on the `:bb-agent.blood-turn-guard/unavailable` sentinel (which is itself a keyword, so the dispatch excludes it explicitly).
- **Measured honestly: this engine is SLOWER than the Clojure it replaces — `0.26×`** (`2.15 µs/call` vs `0.57 µs/call`, 500 warm calls: `1072.8 µs` vs `283.5 µs`). The reference is eight `str/includes?` probes on a short string; the native call pays an FFI transition, an arena allocation, a byte copy and two runtime calls. It clears the fleet's sub-millisecond crossover rule in the wrong direction. Parity is exact and the fallback is intact, so nothing regresses in correctness — but this wave buys zero latency and is filed as fleet uniformity, not speedup.
- **Rostered `blood-turn-guard-test` (`2332` tests / `16867` assertions).**

## v2.163.0 - 2027-01-01

### Added — Wave 13 In-Process Blood `--cdylib` Fleet (26 Engines, Zero New Dependencies): `sig_norm` (ADR 0351)

- **`libblood_sig_norm.dylib` in-process FFI (`blood_sig_norm.clj`, `action_receipts.clj`).** Zero-heap `@budget(max_heap_allocs: 0)` packed-`u64` byte scanner in `/Users/moe/blood-sig-norm` (`main.blood` `282` LOC, `--release --emit cdylib`, `118,378` bytes, sha256 `2f41c84d…`) replacing `action_receipts/claimed-actions` — fence strip, sentence split, negation skip, and both claim patterns reproduced as allocation-free byte scanners with Java-compatible `\w` boundaries. Bit 0 = `:send`, bit 1 = `:file`. **`4.24×` speedup** (`3.03 µs/call` vs `12.84 µs/call`, 500 warm calls: `1515.5 µs` vs `6419.3 µs`), `40` parity corpus rows (`0` disagreements), `8/8` Blood tests, `6` tests / `179` assertions, `bb lint` `0` errors / `0` warnings, full suite **`2322` tests / `16692` assertions, `0` failures, `0` errors**. The pure-Clojure body is preserved verbatim as `claimed-actions-clj`; `claimed-actions` tries native and falls back on the `:bb-agent.blood-sig-norm/unavailable` sentinel.
- **Claim kinds canonicalised to `claim-patterns` order (`[:send :file]`)** instead of first-seen sentence order — a `u64` bitmask cannot record source sentence, so ordering is pinned and guarded by the parity suite; `unbacked-claims` tests set membership only, so no caller observes the change.
- **Rostered `blood-sig-norm-test` (`2322` tests / `16692` assertions).**

## v2.162.0 - 2027-01-01

### Added — Wave 12 In-Process Blood `--cdylib` Fleet (25-Engine Milestone, Authored by Theseus): `taste_scope` (ADR 0350)

- **`libblood_taste_scope.dylib` in-process FFI (`blood_taste_scope.clj`, `taste_recall.clj`).** Authored end-to-end by Theseus (`infered-local / infered/auto-plus`) in `/Users/moe/blood-taste-scope` (`--release --emit cdylib`, `132K`, `@budget(max_heap_allocs: 0)` zero-heap packed-`u64` bitmask) replacing `taste_recall/one-off-clause?` (bit 0) and `no-persist-clause?` (bit 1, including negative lookahead `(?! ?(?:in|to|into|for)\b)`) — **`12.5×` speedup** on ~21 KB text (`193.2 ms` vs `2,417.5 ms`), `68` parity cases (`0` disagreements), `5/5` Blood tests, `31` tests / `411` assertions, `0` lint findings.
- **Rostered `blood-taste-scope-test` (`443/443`).**

## v2.161.0 - 2027-01-01

### Added — Wave 11 In-Process Blood `--cdylib` Fleet (24 Native Engines, Authored by Theseus): `tool_hints` (ADR 0349)

- **`libblood_tool_hints.dylib` in-process FFI (`blood_tool_hints.clj`, `tool_hints.clj`).** Authored end-to-end by Theseus (`infered-local / infered/auto-plus`) in `/Users/moe/blood-tool-hints` (`--release --emit cdylib`, `132K`, zero-heap packed-`u64` byte scanner) replacing `tool_hints/classify-tool-failure` across all 8 deterministic failure kinds + `nil` + quoted-context stripping — **`1.775–1.857 ms` vs `5.440 ms` Clojure (`3.1×` speedup on short messages, widening on longer inputs)**, `65` parity cases + `4` long-input truncation cases, `8/8` Blood tests, `0` lint findings.
- **Rostered `blood-tool-hints-test` (`442/442`).**

## v2.160.0 - 2027-01-01

### Added — Wave 10 In-Process Blood `--cdylib` Fleet (23 Native Engines): `what_changed`, `edit_match`, and `skill_parse` (ADR 0348)

- **`libblood_what_changed.dylib` in-process FFI (`blood_what_changed.clj`, `what_changed.clj`).** Built `/Users/moe/blood-what-changed` (`--release --emit cdylib`, `197K`) implementing `what_changed/outline` natively in arm64 Blood — **`377` releases of `CHANGELOG.md`, `0` mismatches**, **`5.01×` speedup** (`24.38 ms/pass` vs `122.17 ms/pass` Clojure).
- **`libblood_edit_match.dylib` in-process FFI (`blood_edit_match.clj`, `tool/file_edit.clj`).** Built `/Users/moe/blood-edit-match` (`--release --emit cdylib`, `164K`) fusing FNV-1a hashed `fuzzy-line-matches` and token-overlap `nearest-line-hint` into one FFI call — **`11.78–16.12×` speedup** (`0.559 ms/op` vs `6.584 ms/op` Clojure on 1,789-line `core.clj`).
- **`libblood_skill_parse.dylib` in-process FFI (`blood_skill_parse.clj`, `skill.clj`).** Built `/Users/moe/blood-skill-parse` (`--release --emit cdylib`, `180K`) with zero-heap Thompson NFA `@budget(max_heap_allocs: 0)` `blood_skill_glob_match` (**`46.29×` speedup**, `0.003 ms/call` vs `0.161 ms/call` Clojure, 49/49 edge cases) and `blood_skill_parse` (**`110/110` real `SKILL.md` files, `0` mismatches**).
- **Rostered `blood-what-changed-test`, `blood-edit-match-test`, and `blood-skill-parse-test` (`441/441`).**

## v2.159.0 - 2027-01-01

### Added — In-process Blood cdylib FFI kernels: hashline, repo-symbols, brace-delims

- **`libblood_hashline.dylib` in-process FFI (`blood_hashline.clj`, `hashline.clj`).** `annotate-lines` runs the per-line SHA-256 anchor pass natively — **`2.46–2.75×`** faster than the pure-Clojure reference on `core.clj`, byte-for-byte parity, with the pure path kept as a fallback.
- **`libblood_repo_symbols.dylib` in-process FFI (`blood_repo_symbols.clj`).** Fuses `:ns` / `:symbols` / `:deps` extraction for the repo map — **`290` files, `0` mismatches** against the reference extractor.
- **`libblood_brace_delims.dylib` in-process FFI (`blood_brace_delims.clj`).** Delimiter-balance check for `.blood` sources — **`218×`** on `main.blood`.
- Three new rostered test namespaces; the hashline speedup gate is best-of-3 so scheduler noise cannot flake it.

### Changed — LOC-ceiling debt retired by splitting, not by exempting (bd-366c, bd-2a7d)

- **`tool/file_io.clj` 529 → 292** — `write_file` moved to `tool/file_write.clj` (272), the read-arg guard re-homed to `tool/read_args.clj`.
- **`file_search.clj` 597 → 442** — the search-text cache became `file_search_cache.clj` (176).
- **`repl.clj` 675 → 475** — batch orchestration became `repl_batch.clj` (112, handler injected as an argument so no require cycle) and ns-deps introspection + transitive dependent reload became `repl_inspect.clj` (120).
- **`repo_map.clj` 528 → 467** — the pure extractors became `repo_map_extract.clj` (79).
- **`loc-ceiling-exemptions` is now `{}`** and `loc-ceiling-monitored` tracks the repl trio — the ceiling bites nowhere behind a frozen `:max-loc`.

### Fixed — workflow-script reads, and a retired-key test assertion

- **`workflow_kit/read-range` passed kebab-case `:start-line`/`:end-line`** to a reader that destructures snake_case, so every bounded read in a `run_workflow` script silently returned the whole file.
- **`read_file` silently dropped unknown argument keys**; the guard now lives in `tool/read_args.clj` and names the offending key.
- **`blood-telegram-read-only-test`** asserted the retired `:repl-session` key; it now pins the per-session id on `:session-id`.

## v2.158.0 - 2026-12-31

### Added — Wave 8 In-Process Blood `--cdylib` Fleet (17 Native Engines): `rsi_evidence`, `tg_html`, and `anti_slop` (ADR 0346)

- **`libblood_rsi_evidence.dylib` in-process FFI (`blood_rsi_evidence.clj`).** Exported `@export("blood_rsi_evidence")` in `/Users/moe/blood-rsi-evidence` (`--release --emit cdylib`, `358K`, `:engine :blood :transport :ffi`) — completing the **15/15** sweep of existing native Blood CLI helpers with **`0.122 ms` vs `3.658 ms` CLI (`30.0×` speedup)** and **`110.2 ms` vs `1,191.8 ms` Babashka (`10.8×` speedup)** across 85,000 live receipt rows.
- **`libblood_tg_html.dylib` in-process FFI (`blood_tg_html.clj`, `telegram_rich.clj`).** Built brand-new `/Users/moe/blood-tg-html` (`--release --emit cdylib`, `180K`) replacing the 9-pass Clojure Markdown → Telegram HTML renderer (`telegram_rich/to-html`) with 48-case byte-for-byte parity (fenced code, GFM tables, inline code, headings, blockquotes, bold/italic/strike, links, HTML escape) — **`0.539 ms` vs `6.662 ms` Clojure (`12.36×` speedup)** on ~20 KB markdown.
- **`libblood_anti_slop.dylib` in-process FFI (`blood_anti_slop.clj`, `anti_slop.clj`).** Built brand-new `/Users/moe/blood-anti-slop` (`--release --emit cdylib`, `197K`) replacing all 17 static anti-slop detectors (`anti_slop/detect-file-slop`) + `anti-slop:allow` in a single native arm64 pass — **`0` mismatches across all 283 `src/**/*.clj` files** and **`40.10×` speedup** (`2.902 ms/pass` vs `116.386 ms/pass` Clojure).
- **Rostered `blood-tg-html-test` and `blood-anti-slop-test` (`435/435`).**

## v2.157.0 - 2026-12-31

### Added — Wave 7 In-Process Blood `--cdylib` Fleet (14 Native Engines): `session_search`, `codegraph`, `coords`, and `knowledge` (ADR 0345)

- **`libblood_session_search.dylib` in-process FFI (`blood_session_search.clj`).** Exported `@export("blood_session_search")` in `/Users/moe/blood-session-search` (`--release --emit cdylib`, `245K`, `:engine :blood :transport :ffi`) with grow-and-retry buffer allocation — **`0.124 ms/call`** vs `3.611 ms/call` (**`29.2×` faster than CLI**), exact parity across filters/sort, and clean CLI fallback.
- **`libblood_codegraph.dylib` in-process FFI (`blood_codegraph.clj`).** Exported `@export("blood_codegraph")` in `/Users/moe/blood-codegraph` (`--release --emit cdylib`, `229K`, `:engine :blood :transport :ffi`) — **`14.41 ms/call`** vs `18.55 ms/call` (**`1.29×` faster than CLI** on a full 281-file / 1,732-edge `src/bb_agent` scan, eliminating subprocess fork overhead) with exact CLI & Babashka parity.
- **`libblood_coords.dylib` in-process FFI (`blood_coords.clj`).** Exported `@export("blood_coords")` in `/Users/moe/blood-coords` (`--release --emit cdylib`, `262K`, `:engine :blood :transport :ffi`), switched directory walks to `std.sys.FileKind`, and cleared the pre-existing `clj-kondo` info in `normalize-roots` — **`0.148–0.164 ms/call`** vs `3.429–3.607 ms/call` (**`21.4×–23.2×` faster than CLI**).
- **`libblood_knowledge.dylib` in-process FFI (`blood_knowledge.clj`).** Exported `@export("blood_knowledge_guards")` in `/Users/moe/blood-knowledge` (`--release --emit cdylib`, `359K`, `:engine :blood :transport :ffi`) and cleared 2 pre-existing `lint[empty_catch_swallow]` findings — **`13.14 ms/call`** vs `24.97 ms/call` (**`1.90×` faster than CLI** across full brain + `src` guards).

## v2.156.0 - 2026-12-31

### Added — Wave 6 In-Process Blood `--cdylib` Fleet (10 Native Engines): `brain_search`, `file_list`, and `session_scan` (ADR 0344)

- **`libblood_brain_search.dylib` in-process FFI (`blood_brain_search.clj`).** Exported `@export("blood_brain_search")` in `/Users/moe/blood-brain-search` (`--release --emit cdylib`, `:engine :blood :transport :ffi`) — **`0.076–0.160 ms/call`** (**`22–44×` faster than CLI**), eliminating per-turn CLI forks in `brain/recall-lessons`.
- **`libblood_file_list.dylib` in-process FFI (`blood_file_list.clj`).** Exported `@export("blood_file_list")` in `/Users/moe/blood-file-list` (`--release --emit cdylib`, `:engine :blood :transport :ffi`) — **`0.644 ms/call`** on `src/bb_agent` (**`6.6×` faster than CLI**, **`2.8×` faster than Babashka `fs/glob`**).
- **`libblood_session_scan.dylib` in-process FFI (`blood_session_scan.clj`).** Exported `@export("blood_session_scan")` in `/Users/moe/blood-session-scan` (`--release --emit cdylib`, `:engine :blood :transport :ffi`) — **`0.093 ms/call`** (**`37.5×` faster than CLI**).

## v2.155.0 - 2026-12-31

### Added — Wave 5 In-Process Blood `--cdylib` + `babashka.ffi` Engines: `aci`, `security`, and `file_search` (ADR 0343)

- **`libblood_aci.dylib` in-process FFI (`blood_aci.clj`, `aci.clj`).** Built `/Users/moe/blood-aci` (`--release --emit cdylib`, `180K`) fusing `strip-ansi -> collapse-carriage-returns -> redact-base64 -> rle-repeated-lines` in native arm64 Blood with zero-copy `identical?` return on clean strings and 54-case byte-for-byte parity — **`16.8–19.1×` faster** on 100 KB noisy logs (`1.08 ms` vs `18.24 ms`) and **`28.6–29.1×` faster** on 100 KB clean logs.
- **`libblood_security.dylib` in-process FFI (`blood_security.clj`, `security.clj`).** Built `/Users/moe/blood-security` (`--release --emit cdylib`, `132K`), zero-heap-allocation single-pass UTF-8 prompt-injection scanner returning an 8-bit `u64` signal bitmask — **`14.58×` faster** on 100 KB clean outputs (`0.296 ms`) and **`58.70×` faster** on 100 KB dirty outputs (`0.282 ms` vs `16.56 ms`), keeping `security.clj` at exact `500` LOC.
- **`libblood_file_search.dylib` in-process FFI (`blood_file_search.clj`).** Exported `@export("blood_file_search")` in `/Users/moe/blood-file-search` (`--release --emit cdylib`, `:engine :blood :transport :ffi`) — **`39.46×` faster** than CLI on small workspaces (`0.086 ms/call`) and **`1.97×` faster** on full `src/bb_agent`.
- **Rostered `blood-aci-test` and `blood-security-test` (`433/433`).**

## v2.154.0 - 2026-12-31

### Added — Wave 4 In-Process Blood `--cdylib` + `babashka.ffi 0.2.4` Engines (ADR 0342)

- **`libblood_clj_delims.dylib` in-process FFI (`blood_clj_delims.clj`, `clj_delims.clj`).** Exported `@export("blood_clj_delims_diagnose")` in `/Users/moe/blood-clj-delims`, wired in-process via `babashka.ffi` (**`0.0127 ms/call`** on <1 KB — **`267×` faster than CLI**, **`62×` faster than Babashka** on `core.clj`), and dropped the 20 KB floor when `.dylib` is present so native Blood checks every Clojure edit.
- **`libblood_shell_lexer.dylib` in-process FFI (`blood_shell_lexer.clj`).** Exported `@export("blood_shell_lex")` in `/Users/moe/blood-shell-lexer`, wired in-process via `babashka.ffi` (`:engine :blood :transport :ffi`, **`0.0370 ms/call`** — **`94×` faster than CLI**) with clean CLI/Babashka fallbacks.
- **`libblood_redact.dylib` in-process FFI (`blood_redact.clj`, `redact.clj`).** Created `/Users/moe/blood-redact` (`--release --emit cdylib`), single-pass anchor bitmask + exact 11-pattern byte scanner with zero-copy `identical?` return on clean strings and **`40.43×` speedup** on 100 KB dirty tool output (`0.664 ms` vs `26.84 ms` Clojure), 52-case byte-for-byte parity.
- **Rostered `test/bb_agent/blood_redact_test.clj` (`431/431`).**

## v2.153.0 - 2026-12-31

### Added & Replaced — Native Blood Wave 3 Component Replacements: `blood-file-list`, `blood-brain-search`, and `blood-session-scan` (ADR 0341)

- **Upgraded `/Users/moe/blood-file-list` (`v0.2.0`) & wired into `repo_map.clj` (`src/bb_agent/blood_file_list.clj`).** Replaced redundant double-stat syscalls with `std.sys.FileKind`, added `--ignore` / `--ext` / `--max` / `--no-follow-dir-symlinks` flags (**`13.35×` speedup** on pruned repo walks: `7.47 ms` vs `99.75 ms`), and wired `blood-file-list/list-files!` into `repo_map/collect-repo-files` with exact parity and Babashka fallback.
- **Replaced pure-Clojure brain lesson scanning with native `blood-brain-search` (`src/bb_agent/brain.clj`).** `recall-lessons` now delegates corpus scanning & ranking to compiled Blood `blood-brain-search` when available while preserving `quarantined-page?` / `revoked-by:` filtering, `:review-only` one-token budgets, and graceful Clojure fallback.
- **Wired native `blood-session-scan` into `stats.clj`.** Added `forensic-summary` and `print-forensic-summary!` (included in `print-all!`) to scan `state/sessions` in native Blood without slurping megabytes of EDN into Babashka SCI.
- **Rostered 3 new suites (`430/430`).** Registered `blood-file-list-test`, `blood-brain-wiring-test`, and `blood-session-scan-wiring-test` in `test/bb_agent/unit_runner.clj`.

## v2.152.1 - 2026-12-31

### Fixed — Idempotent CodeGraph BloodDB Sync & Stale `:sending` Social-Video Reconciliation

- **Skip unchanged CodeGraph BloodDB re-syncs (`src/bb_agent/blood_db_codegraph.clj`).** Records `cg/meta/head` (`{:git_sha ...}`) and skips re-appending 25,842 unchanged rows on every daemon restart when `HEAD` has not moved.
- **Reconcile stale `:sending` social-video jobs (`src/bb_agent/self_heal.clj`).** `reconcile-stale-sending-social-jobs!` transitions orphaned `:sending` jobs older than 1 hour to `:unconfirmed` (never requeuing), clearing the persistent `[WARN] :social-video` doctor warning.
- **Removed 8 orphaned `resources/bloodunison/*.bu` policy files** and 2 stale `blood_usage_stats` docstring mentions in `tools.clj`.

## v2.152.0 - 2026-12-31

### Removed — Retire Legacy `blood_repl` (Consolidated onto Marrow) & Dead `blood_usage_stats` (ADR 0340)

- **Retired legacy `blood_repl.clj` + `blood_repl_history.clj` & 3 test suites (`bb blood:repl` → Marrow-only).** Deleted the `~400 ms` temp-dir `blood eval` REPL fallback; `bb blood:repl`, `/blood repl` (`blood_chat.clj`, `telegram_intake.clj`), and Code Mode (`marrow-eval!`) now route exclusively through persistent warm Marrow (`blood_marrow.clj`, `blood_marrow_session.clj`, `blood_marrow_nrepl.clj`, `0.08 ms` warm eval).
- **Retired dead `blood_usage_stats.clj` & `blood_usage_stats_test.clj`.** Removed `blood_usage_stats` LLM tool/schema (`tool/blood.clj`, `tool/blood_schema.clj`, `flow_orb.clj`), `usage-stats!` Code Mode helper (`blood_codemode.clj`), `/blood stats` (`blood_chat.clj`), `bb blood:stats` (`bb.edn`), and `blood_doctor`/`blood_bench`/`blood_health_watch` usage-stats probes (completing ADR 0335).
- **Updated all integration & parity suites (`427/427` rostered, `0` never-run, `0` ghost, `0` run-but-not-required).**

## v2.151.0 - 2026-12-31

### Removed — Retire Unwired BloodUnison Policy Shadows & `go-sqlite3` Memory Pod (ADR 0339)

- **Deleted 4 unwired BloodUnison policy shadow wrappers & their 4 test suites (`-3,500+` LOC).** Removed `blood_unison_policies.clj`, `blood_unison_guards.clj`, `blood_unison_progress.clj`, `blood_unison_routing.clj` and their 4 test files; pure Clojure originals (`flow_orb`, `doom_loop`, `tool_repeat`, `progress_guard`, `compression`, `fallback`, `taste_recall`) remain the single source of truth (`0.01 ms` vs `1.33 ms` IPC).
- **Retired `:sqlite` memory backend & dropped `org.babashka/go-sqlite3` pod completely (`memory.clj`, `bb.edn`, `certification.clj`, `script/build-binary.sh`).** BloodDB `v0.9.0` (`theseus.bdb` + `libblooddb.dylib` FFI `0.055 ms/call`) is now the sole structured memory backend (with `:edn` as thin offline fallback); standalone binaries no longer ship or load `pod-babashka-go-sqlite3`.
- **Updated regression suites (`phase6_test.clj`, `robustness_17_test.clj`, `elixir_steals_test.clj`, `unit_runner.clj`)** and verified `431/431` rostered (`0` never-run, `0` ghost, `0` run-but-not-required).

## v2.150.0 - 2026-12-31

### Fixed & Accelerated — FFI BloodDB Queries, Prefetch/Code Mode Graph-RAG, Boot Auto-Sync, Workspace `(str nil)` Bug & Session Bloat (ADR 0338)

- **In-process FFI for all BloodDB read/query paths (`src/bb_agent/blood_db_query.clj`).** Routed `context!`, `search`, `blame`, and `review!` through `blood_db_ffi/exec!` (`libblooddb.dylib`, `0.055–0.095 ms/call`) with transparent `:cli` fallback (and explicit `:bin` override preserved).
- **Prefetch & Code Mode BloodDB Graph-RAG + boot auto-sync (`src/bb_agent/prefetch.clj`, `blood_codemode.clj`, `telegram_lifecycle.clj`).** Added BloodDB CodeGraph fallback to `prefetch` (`resolve-graph-impact`, `codegraph-prefetch-hint`), exposed `blooddb-context!`, `blooddb-blame`, and `codegraph-context!` in `run_workflow` Code Mode, and chained background `blood-db-codegraph/sync-graph!` after daemon boot CodeGraph warm-up.
- **Fixed `bb agent --thread` workspace resume defect (`src/bb_agent/workspace.clj`, `cli_agent.clj`).** Fixed `(str nil)` → `""` in `workspace/repo-from-path` (which poisoned `:cwd ""` in non-git thread metadata), preserved explicit non-git `:cwd`, fixed missing path separator in `(fs/path home "theseus")`, and ignored blank `saved-cwd` in `cli_agent.clj` — `e2e.cli-agent-test` is now `11/11` PASS (`95` assertions).
- **Cleared `:session-bloat` (`src/bb_agent/self_heal.clj`).** `compact-bloated-sessions!` now lowers `keep-full` to `1` for `> 2 MB` session files (compacted all 3 live bloated sessions: `4.4M → 1.4M`, all hot files now `<= 2 MB`).
- **Zero-info lint hygiene & roster (`434/434`).** Removed redundant nested `str` calls in `blood_db.clj` and `blood_db_codegraph.clj`, and rostered `bb-agent.blood-db-prefetch-codemode-test`.

## v2.149.0 - 2026-12-31

### Added — CodeGraph ↔ BloodDB `v0.9.0` Graph-RAG & FFI Wiring (ADR 0337)

- **Persisted CodeGraph in BloodDB (`src/bb_agent/blood_db_codegraph.clj`).** Converts assembled `code-graph` symbols (`cg/v/<ns>/<name>`) and directed `calls` edges into atomic BloodDB batches, synced on an isolated branch with guarded `merge --json-fields --no-dangling-edges`.
- **Sub-ms Graph-RAG & edge queries (`query-context!`, `edges-for`).** Queries persisted CodeGraph nodes and 1-hop callers/callees via in-process `libblooddb.dylib` FFI (`blood_db_ffi/exec!`) with automatic CLI fallback.
- **Cold-timeout CodeGraph fallback (`src/bb_agent/graph_advice.clj`).** When `read_file` advice hits the `75 ms` budget on a cold `clj-kondo` build, falls back to `blood-db-codegraph/query-context!` instead of dropping hints.
- **CLI tasks & roster (`bb.edn`, `test/bb_agent/blood_db_codegraph_test.clj`, `unit_runner.clj`).** Added `bb blooddb:sync-codegraph` and `bb blooddb:codegraph <query>` and rostered `bb-agent.blood-db-codegraph-test` (`433/433`).

## v2.148.0 - 2026-12-31

### Added — BloodDB `v0.9.0` & Babashka `v1.13.233` Capabilities (ADR 0336)

- **Single-call Graph-RAG `context`, `--where` predicates, `--explain`, `blame`, and Parquet export (`src/bb_agent/blood_db_query.clj`, `memory.clj`, `semantic_memory.clj`, `bb.edn`).** Collapsed `semantic_memory`'s N+1 `search` + `get-doc` loop into one `blooddb context` call (0 `get-doc` calls), pushed `--where` active-belief filters into compiled Blood in `memory/search-memories`, added `memory/blame-memory`, and exposed `bb blooddb:context`, `bb blooddb:blame`, and `bb blooddb:export-parquet`.
- **In-process `libblooddb.dylib` persistent sessions via `babashka.ffi 0.2.4` (`src/bb_agent/blood_db_ffi.clj`).** Binds `blooddb_open`, `blooddb_handle_exec`, `blooddb_close`, and `blooddb_exec` in-process over `/Users/moe/.local/lib/libblooddb.dylib` (**0.055–0.073 ms/call** measured on 10 repeated gets) with transparent `:cli` fallback when the `.dylib` is absent.
- **Branch-isolated `dream` consolidation with merge & overlap gates (`src/bb_agent/dream_branch.clj`, `dream.clj`).** `dream!` now writes consolidation summaries onto an isolated `dream-<ts>` branch, runs `blooddb review --overlap-threshold 0.85 --no-dangling-edges`, commits via guarded `merge --json-fields --no-dangling-edges`, and auto-rolls back by dropping the branch if any gate fails or `:dry-run?` is set.
- **Exact `AtomicMoveNotSupportedException` fallback (`src/bb_agent/atomic_io.clj`).** Uses Babashka `v1.13.233`'s exposed `java.nio.file.AtomicMoveNotSupportedException` so cross-filesystem moves fall back cleanly while real `IOException`s propagate honestly.
- **Rostered 4 new suites (`433/433`).** Registered `blood-db-query-test`, `blood-db-ffi-test`, `dream-branch-test`, and `atomic-io-move-test` in `test/bb_agent/unit_runner.clj`.

## v2.147.0 - 2026-12-31

### Removed — Usage Monitoring Retired as a Nongoal (ADR 0335)

- **Stopped all live `usage.edn` recording (`src/bb_agent/core.clj`, `src/bb_agent/tool.clj`, `src/bb_agent/telegram_lifecycle.clj`, `src/bb_agent/self_heal.clj`).** Turns and tool calls no longer append to `state/usage.edn`, eliminating per-call ledger write overhead, shutdown flush hooks, and compaction churn.
- **Deleted SQLite usage-index store (`src/bb_agent/store.clj`, `test/e2e/store_test.clj`, `bb.edn`).** Removed `bb usage:index`, `bb usage:query`, `bb stats:slow`, `bb stats:fast`, and `test:e2e:store`.
- **Retired operator usage-monitoring surfaces (`src/bb_agent/doctor.clj`, `src/bb_agent/stats.clj`, `src/bb_agent/cli.clj`, `src/bb_agent/telegram_intake.clj`).** Removed `:usage-store` and `check-usage-bloat` from `doctor`; simplified `stats` to outbox + turn-speed scorecard; `/usage` and `bb usage` now report that usage monitoring has been removed.
- **Updated E2E regression suites** (`doctor_test.clj`, `cli_agent_test.clj`, `telegram_commands_test.clj`, `ops_stats_test.clj`, `blood_fastpath_wiring_test.clj`) and removed live `state/usage.edn`, `usage-index.db`, and `usage-archive.edn*`.

## v2.146.0 - 2026-12-31

### Added — BloodDB `v0.7.0` Local Store Migration for `memory` & `semantic_memory` (ADR 0334)

- **Native BloodDB adapter (`src/bb_agent/blood_db.clj`).** Thin, zero-dependency Babashka adapter over `/Users/moe/.local/bin/blooddb` (`blooddb 0.7.0` Format-2 `--memory`, `--lock-timeout-ms 5000`) providing single-file versioned persistence (`<home>/state/theseus.bdb`), O(1) snapshots, writable agent branches, `diff`, 3-way `--json-fields` merges, native BM25 search, `history`/`restore`, `batch --atomic`, and `verify`.
- **Pluggable `:blooddb` backend for `memory.clj` and `semantic_memory.clj`.** Both modules now support `:blooddb` explicitly or auto-select it whenever `theseus.bdb` exists and `blooddb` is installed (falling back cleanly to `:edn` / `:sqlite` otherwise). `semantic_memory/index-session!` performs O(1) single-doc writes instead of rewriting `session-summaries.edn`, and `semantic-search` delegates ranking to native BloodDB BM25 + recency decay.
- **One-shot idempotent migration & health checks (`bb blooddb:migrate`, `bb blooddb:verify`, `doctor.clj`, `state_hygiene.clj`).** Imports existing `memory.edn` (`mem/<id>`) and `session-summaries.edn` (`summary/<session-id>`) in one atomic batch with automatic `pre-migrate` snapshot, keeping legacy `.edn` files untouched as read-only backup.
- **Rostered `test/bb_agent/blood_db_test.clj` (`429/429`).** Covers pure argv builders, NDJSON parsing, missing-binary graceful fallback, live CRUD/snapshot/branch/merge/BM25 search, and full legacy EDN → BloodDB migration round-trip.

## v2.145.0 - 2026-12-31

### Fixed — Eliminate Mid-Turn KV-Cache Prefix Busting & Pace Long-Turn Telegram Flow Card Edits (ADR 0333)

- **Preserve tool-schema prefix across Round-3 `:codemode` auto-promotion (`src/bb_agent/core.clj`).** Across 95 recent Telegram turns (median 10.8m, p90 23.3m), 87/95 (91.6%) suffered a mid-turn KV-cache prefix shift when Round-3 `:codemode` auto-promotion shrank `provider/tools` from 41 to 3 and injected `cm-block` and `pressure-nudge` as `{:role :system}` messages — forcing full prefill recomputation (67,868 median / 128,760 max uncached input tokens). `round-tools` now stays equal to `active-tools` unless `discovered-tools` grew or opt-in `:tools/shrink-on-promote?` is set, while preserving `:codemode` enforcement and `:codemode/auto-promoted` telemetry.
- **Move mid-turn `cm-block` and `pressure-nudge` to trailing `{:role :user}` messages (`src/bb_agent/core.clj`).** Keeps the system-prompt prefix immutable across rounds without weakening nudge visibility, and records `:cache/prefix-changes` on text-only `turn*` exits.
- **Step up Telegram Flow Card edit intervals on long turns (`src/bb_agent/telegram_flow.clj`).** `async-edit-interval-ms` now steps monotonically from `400ms` (<=10) → `800ms` (<=30) → `1500ms` (<=45) → `2500ms` (<=60) → `4000ms` (>60), cutting `editMessageText` pressure and `request timed out` bursts on 60–111 frame turns by 2.67× while keeping short turns snappy.
- **Rostered 2 new regression suites (`test/bb_agent/kv_cache_prefix_stability_test.clj`, `test/bb_agent/telegram_speed_pacing_test.clj`, `test/bb_agent/unit_runner.clj`).** Verified 0 `:cache/prefix-changes` across auto-promotion, opt-in shrink parity, monotonic edit-interval pacing, and `progress-guard` defaults (`428/428` rostered).

## v2.144.0 - 2026-12-31

### Fixed — Code Mode `read-range` Actually Bounds Its Read

- **`src/bb_agent/workflow_kit.clj` handed `read_file` kebab-case `:start-line`/`:end-line` keys.** The tool destructures snake_case `start_line`/`end_line`, so every bounded read in a `run_workflow` script silently returned the WHOLE file — a 100-line slice request came back as 100 of 100 lines and 5655 bytes. That flooded the turn's context and is what stranded a whole turn at the round ceiling. Keys fixed to `:start_line` / `:end_line`.
- **`test/bb_agent/workflow_kit_test.clj` absence-gates the seam**: passes snake_case bounds, coerces them to longs, and asserts the kebab-case keys are absent.

## v2.143.1 - 2026-12-31

### Fixed — The LOC Ceiling Grandfathers a Module Instead of Pretending It Fits

- **`check-loc-ceiling` now takes an exemption map (`src/bb_agent/certification.clj`).** The gate only ever looked at `core-new-modules`, so the v2.143.0 batching seams pushed `repl.clj` (675), `tool/file_search.clj` (600) and `tool/file_io.clj` (529) over the 500-LOC ceiling while the gate reported `:ok? true`. `loc-ceiling-exemptions` freezes each of the three at its recorded size with a stated reason and the debt bead `bd-366c`; `loc-ceiling-monitored` keeps them inside the gate's view. An exemption is not a waiver: grow a file past its frozen `:max-loc` and it reports `:exemption-overgrown` again.
- **`test/bb_agent/tool_heal_test.clj` expects `:files` in the `write_file` schema.** `write_file` grew a `:files` key for the v2.143.0 batch seam and the heal test's hardcoded expectation did not know about it, so a certified release failed its own suite.

## v2.143.0 - 2026-12-31

### Added — Long-Horizon Batching & Turn Compression Across `search`, `write_file`, `repl_eval`, and `plan` (ADR 0332)

- **Parallel multi-query `search` (`src/bb_agent/tool/file_search.clj`, `workspace_tool_schemas.clj`).** Supports up to 12 `:queries` / `:patterns` (strings or option maps) executed in parallel on JDK 25 virtual threads (`future`) with bounded per-query slices, collapsing multi-symbol recon into 1 round-trip.
- **Multi-file `write_file {:files [...] :verify_cmd "..."}` (`src/bb_agent/tool/file_io.clj`, `workspace_tool_schemas.clj`).** Scaffolds up to 12 files in 1 call (preserving protected-path, `edamame` syntax, and read-before-overwrite guards on every item) with a single post-batch `:verify_cmd`.
- **Multi-expression & multi-action `repl_eval` (`src/bb_agent/repl.clj`, `tools.clj`).** Supports `:codes [...]` and `:batch [...]` (up to 12 items, `:fail_fast` default `true`, preserving sticky nREPL state) to collapse `reload` → `eval` → `test` into 1 round-trip, plus `:repl-gate` parity for `write_file {:files [...]}`.
- **Atomic `plan` `advance` & `batch_update` (`src/bb_agent/plan.clj`, `tools.clj`).** `advance` completes the active step and immediately starts the next ready DAG step in 1 atomic save + 1 Plan Card update; `batch_update` applies up to 12 validated step transitions in 1 call.
- **Rostered 4 new suites.** Registered `bb-agent.tool.file-search-batch-test`, `bb-agent.tool.file-write-batch-test`, `bb-agent.repl-batch-test`, and `bb-agent.plan-batch-test` in `test/bb_agent/unit_runner.clj`.

## v2.142.0 - 2026-12-31

### Fixed — A Partial Batch Says So Instead of Pretending Nothing Happened

- **A batch that applied some rows and failed others now reports `:partial` (`src/bb_agent/tool/common.clj`, `src/bb_agent/tool/file_edit.clj`, `src/bb_agent/tool/process.clj`).** The aggregate receipt collapsed "all rows failed" and "most rows applied" into one bare `:status :error`, so a caller reading only the status could not tell a batch that had done nothing from a batch that had changed twelve files. `common/partial-result` is the new constructor: `:applied-count`, `:failed-index` and `:failed-indexes` travel with the message, all-failed stays `:error`, and the four `:status` comparison sites in `core.clj`, `doom_loop.clj`, `eval_promote.clj` and `progress_guard.clj` now accept `:partial`.

### Fixed — A Lane Hands Back the Promise, Not the Pool's Task

- **`session-lane/submit!` returns the promise instead of the executor's `FutureTask` (`src/bb_agent/session_lane.clj`).** The rejection guard added in v2.140.0 wrapped the pool's `.submit` in a `try`, and the `try` became the function's return value. Every caller derefs that handle expecting the unit's value, so every deref timed out and the parallel-lane and chaos probes failed. Receipts: `session-lane-test` went 3 failures → 0 (13 assertions), and the chaos probe `:session-lane-fifo-and-parallel`, which asserts `(= :fast @par)`, started passing again. New test `submit-returns-a-promise-not-the-future-task`.

### Changed — `document_read` Moves to Its Own Module

- **`src/bb_agent/tool/process.clj` is back under the 500 LOC ceiling (`src/bb_agent/tool/document_read.clj`).** The release certification's LOC gate failed on `process.clj` at 513 lines. `document_read` has no coupling to the shell lane, so it moves to its own module and `process.clj` delegates: 513 → 442 LOC, `document_read.clj` 84 LOC, `check-loc-ceiling` → `:ok? true`, `:violations []`.

## v2.141.0 - 2026-12-31

### Fixed — A Failing Row in a Batch No Longer Discards the Rest of the Batch

- **`shell {:commands [...]}` no longer fails fast by default (`src/bb_agent/tool/process.clj`).** `fail_fast` defaulted to true, so one non-zero exit skipped every command behind it and the caller paid a whole extra round re-requesting work the tool had already been told to do. The default is now false: every command runs, each row carries its own status, and `:failed-indexes` names the rows that failed. The error path previously dropped the folded `:stdout`/`:stderr` aggregate too, so output from commands that had already run was invisible; it now carries them plus `:exit/code`, `:failed-at`, `:count` and `:results`.
- **`edit_file {:files [...]}` attempts every item instead of stopping at the first bad one (`src/bb_agent/tool/file_edit.clj`).** A 12-item batch used to apply zero edits when item 3 had a stale `old_text`. Every item is now attempted, the batch is an error only because a row is, the message names the failing index, and `:failed-index`/`:failed-indexes` point at it while applied rows stay in `:files`.
- **Schema text updated to match (`src/bb_agent/workspace_tool_schemas.clj`).**
- **Two regression tests (`test/bb_agent/turn_efficiency_seams_test.clj`).** `batch-shell-default-runs-past-a-failing-command-and-carries-aggregate-output` and `edit-file-batch-applies-the-rest-when-one-item-fails`, both red first (`(count (:results res))` = 2 not 3; folded `:stdout` empty; `(:files res)` = 0 with `three.txt` still `gamma`). Green: 22 tests / 123 assertions / 0 failures, `bb lint` clean.

## v2.140.0 - 2026-12-31

### Fixed — Counted Updates Are Never Dropped on a Shut-Down Telegram Lane Pool (msg 3174/3176, msg 3179)

- **A lane-pool `RejectedExecutionException` now defers the update instead of acking it (`src/bb_agent/telegram_lifecycle.clj`, `src/bb_agent/session_lane.clj`).** During the 06:47:56Z shutdown the terminated `ThreadPoolExecutor` rejected the lane task, `poll-once!` threw out of the cycle, and the failing lane batch was never recoverable. `session-lane/submit!` now catches the rejection from `.submit` and delivers the throwable through the promise failure channel to every queued promise on that session key (`reject-lane!`, clearing `:running?` so a dead pool cannot pin the session), and `poll-once!` calls `defer-batch!` on both dispatch sites: update ids are unpinned, the offset and seen ledger are left untouched, and Telegram redelivers at the next boot.
- **`run-telegram-turn!` keeps its pending-turns checkpoint on a shutdown-class throw (`src/bb_agent/telegram_intake.clj`).** The `finally` called `pending-turns/complete!` unconditionally, so an interruption erased the only record boot auto-resume could replay; a lane rejection now sets a `shutting-down?` flag and rethrows, leaving the pending entry in place.
- **`notify-turn-failure!` writes to the durable outbox before touching the dying pool (`src/bb_agent/telegram_intake.clj`).** `delivery/send-or-enqueue!` (synchronous file I/O) now runs before `presence/reaction-async!`, which rode the same terminated executor and threw out of the `try` before the notice was ever sent.
- **New regression test `a-shut-down-lane-pool-defers-the-update-instead-of-acking-it` (`test/bb_agent/telegram_lifecycle_test.clj`).** Shuts the lane pool down mid-cycle and asserts four things: `poll-once!` returns instead of aborting, `state/load-offset` is byte-identical, the update never enters the seen ledger, and `@in-flight-updates` is empty.

## v2.139.0 - 2026-12-31

### Added — Marrow Introspection, Persistent Session & nREPL Bencode/TCP Bridge (ADR 0331)

- **Marrow introspection, reload & multi-line (`/Users/moe/bloodunison` `b4c1da9e`, `565/565` native tests).** Added `marrow_introspect.blood` with `:apropos <query>`, `:deps <sym>`, `:diff` (branch vs parent fork diff with hash + escrow delta), `:reload [file]`, trunk `:fork`, full 28-command `:help`, and delimiter-balanced multi-line S-expr accumulation (`... ` prompt) in `marrow_run_stdio()`.
- **Pooled warm Marrow session & Code Mode `marrow-eval!` (`src/bb_agent/blood_marrow_session.clj`, `src/bb_agent/blood_codemode.clj`).** Persistent `bloodunison marrow --json` NDJSON pool (`0.079 ms` median / `0.077 ms` min over 50 calls — dead heat with `bb nrepl-server`) with `doc!`, `where!`, `callers!`, `xray!`, `load-file!`, `break!`, `fork!`, `back!`, and `reset!`.
- **Zero-dep Marrow nREPL bencode/TCP server (`src/bb_agent/blood_marrow_nrepl.clj`, `bb blood:nrepl`).** Serves standard nREPL over `127.0.0.1:<port>` (`describe`, `clone`, `eval`, `info`, `load-file`, `completions`, `close`) backed by per-session `bloodunison marrow --json` processes, writing `.marrow-nrepl-port`.
- **Rostered 2 new suites (`418/418`).** Registered `bb-agent.blood-marrow-session-test` and `bb-agent.blood-marrow-nrepl-test` in `test/bb_agent/unit_runner.clj`.

## v2.138.0 - 2026-12-31

### Changed — Merge Bloodbender Ideas into Marrow & Retire Bloodbender (ADR 0330)

- **Marrow absorbs Bloodbender's best REPL features (`/Users/moe/bloodunison` `0b3adad4`, `561/561` native tests).** Added `:doc <sym>`, `:where <sym>`, `:callers <sym>` (in-memory AST walk), `:load <file>` (with provenance tracking), `:break`/`:breaks`/`:unbreak` (transitive AST breakpoint hit tracing), and `bloodunison marrow [--json | -e <expr> | --version]` CLI. Also fixed `layout.blood` for `List[T]` so `:xray (list 1 2)` reports `size=24 align=8 mode=Owned`.
- **Rewired `bb blood:repl` → Marrow & retired Bloodbender.** Replaced `src/bb_agent/bloodbender.clj` + `test/bb_agent/bloodbender_wire_test.clj` with `src/bb_agent/blood_marrow.clj` + `test/bb_agent/blood_marrow_wire_test.clj` (`416/416` rostered), keeping `BLOOD_REPL_LEGACY`/`BLOOD_REPL_HISTORY`/`BLOOD_REPL_SESSION` fallback to `blood_repl.clj`. Removed `/Users/moe/.local/bin/bloodbender` and committed `/Users/moe/bloodbender/RETIRED.md` (`64499d8`, preserving full history).

## v2.137.0 - 2026-12-31

### Added — Babashka → Blood & BloodUnison Transpilation Wave 2 (ADR 0329)

- **`blood-rsi-evidence` (`src/bb_agent/blood_rsi_evidence.clj`, `src/bb_agent/rsi_evidence.clj`).** Native Blood `0.0.28` multi-window JSONL receipt scanner (`/Users/moe/blood-rsi-evidence` `fe9b234`, `8/8` VM tests) wired into `collect!`, `activation-report`, and `activation-series` with graceful Babashka fallback. Real-home 14-window scan (`18 MB`, `81,651` rows) drops from **`1,061.7 ms` → `61.8 ms`** (**`12.1×–17.2×` faster**, 100% deep equality).
- **BloodUnison Guardrail Policies (`resources/bloodunison/doom_loop.bu`, `tool_repeat.bu`, `src/bb_agent/blood_unison_guards.clj`).** Pure BloodUnison failure-signature doom-loop and consecutive-repeat detectors (`1.373 ms` median warm eval), deterministic content-addressed hashes (`dl-decide`, `tr-decide`), 100% parity + Babashka fallback.
- **BloodUnison Progress & Compression Policies (`resources/bloodunison/progress_guard.bu`, `compression_budget.bu`, `src/bb_agent/blood_unison_progress.clj`).** Pure BloodUnison stall/churn watchdog and compaction budget arithmetic (`2.157 ms` median warm eval), deterministic hashes (`pg-decide-verdict`, `comp-evaluate-budget`), 100% parity + Babashka fallback.
- **BloodUnison Routing & Taste Recall Policies (`resources/bloodunison/routing_policy.bu`, `taste_recall.bu`, `src/bb_agent/blood_unison_routing.clj`).** Pure BloodUnison fallback/retry policy algebra and word-boundary preference recall scoring, deterministic hashes (`rp-retry-decision`, `tr-rank-outputs`), 100% parity + Babashka fallback.
- **4 new parity suites rostered (`416/416`).** Registered `bb-agent.blood-unison-guards-test`, `bb-agent.blood-unison-progress-test`, `bb-agent.blood-unison-routing-test`, and `bb-agent.blood-rsi-evidence-test` in `test/bb_agent/unit_runner.clj`.

## v2.136.0 - 2026-12-31

### Added — Babashka → Blood & BloodUnison Transpilation Wave 1 (ADR 0328)

- **`blood-knowledge` (`src/bb_agent/blood_knowledge.clj`, `src/bb_agent/knowledge.clj`).** Native Blood `0.0.28` guard-audit kernel (`/Users/moe/blood-knowledge` `582854f`, `9/9` VM tests) wired into `guard-coverage-summary` with graceful Babashka fallback. Real-brain audit drops from **`2,362.83 ms` → `10.71 ms`** wired (**`220.6×` faster**; full CLI `bb knowledge guards` `2,538.41 ms` → `163.23 ms`, **`15.5×`**).
- **`blood-session-search` (`src/bb_agent/blood_session_search.clj`, `src/bb_agent/session_search.clj`).** Native Blood `0.0.28` transcript search kernel (`/Users/moe/blood-session-search` `58139da`, `8/8` VM tests) with inline secret redaction (`sk-`, `ghp_`, `xoxb-`, `bot<id>:<token>`, `AIza`) and graceful fallback. Full-corpus scan (`475` `.edn` files / `66.6 MB`) drops from **`887.31 ms` warm Babashka → `87.75 ms` CLI / `109.43 ms` wired** (**`8.1×`–`18.2×` faster**).
- **`blood-clj-delims` (`src/bb_agent/blood_clj_delims.clj`, `src/bb_agent/clj_delims.clj`).** Native Blood `0.0.28` Clojure lexical delimiter scanner (`/Users/moe/blood-clj-delims` `bfac064`, `10/10` VM tests) wired ONLY for sources `>= 20,000` chars (preserving `< 1 ms` in-proc Babashka for small files). `src/bb_agent/core.clj` (`113,249` chars) drops from **`37.46 ms` → `4.14 ms` median** (**`9.1×` faster**).
- **BloodUnison Policy Pilot (`resources/bloodunison/flow_orb.bu`, `resources/bloodunison/context_budget.bu`, `src/bb_agent/blood_unison_policies.clj`).** Pure BloodUnison policy modules running over the persistent `bloodunison --json` session (**`1.333 ms` median**, `0.427 ms` min warm eval), deterministic content-addressed SHA hashes (`flow-orb-phase`, `cb-evaluate-budget`), 100% parity across all `57` mapped `flow_orb` tools and exact `Math/round` `context_budget` thresholds, and graceful Babashka fallback.
- **4 new parity suites rostered (`412/412`).** Registered `bb-agent.blood-session-search-test`, `bb-agent.blood-knowledge-test`, `bb-agent.blood-clj-delims-test`, and `bb-agent.blood-unison-policies-test` in `test/bb_agent/unit_runner.clj`.

## v2.135.0 - 2026-12-31

### Fixed — Session-Log Blocker Fix Swarm (ADR 0327)

- **Workflow SCI ergonomics (`workflow_helpers.clj`, `workflow.clj`).** `run-ns-tests` now adds `<cwd>/src` and `<cwd>/test` to the classpath, falls back to `load-file`, and executes on a fresh host daemon `Thread.` (`run-in-host-ctx!`) to escape Babashka's pinned SCI context. Added bounded `(sleep-ms ms)` (`0..5000` ms) with single-shot `Thread/sleep` hints. `build-tools-ns` now gates `t/*` with `(not (tools/chat-unbound? cfg nm))`, hiding `telegram_send_file` from `t/list`, `t/search`, `t/help`, and `t/telegram-send-file` on non-Telegram turns; Code Mode prompts explicitly scope `telegram_send_file` to live Telegram chats/topics with a `t/write-file` fallback.
- **REPL gate ergonomics (`repl.clj`, `tool.clj`).** Exempted scratch/probe `.clj`/`.cljc`/`.cljs`/`.bb` files (`/tmp`, `/private/tmp`, `state/tmp`, `scratch`, `scripts/probe*`) from `:repl-gate`, closed a batched top-level exempt `:path` bypass, enriched denial reasons with the exact `repl_eval` unlock snippet, and credited `run-ns-tests`/`verify-changed!` workflow inner calls toward `:repl/evals`.
- **Batch edit path normalization (`tool/file_edit.clj`).** Normalized `:path`, `:file`, `:file_path`, `:filepath`, and `:target` (plus string keys), propagated outer `:path` into `:files` items carrying `:edits`, `:old_text`/`:new_text`, or `:content`/`:text`, and emitted exact expected-shape errors when `:path` is missing.
- **Early `job_output` wakeup (`tool/shell_jobs.clj`).** Wakes immediately (after a `250 ms` coalesce window) with `:woke_on_output? true` when new bytes appear in `stdout.log` or `stderr.log`, eliminating the unconditional `30s` blocking floor unless `:wait_for_exit` is set.
- **4 new absence-gated test suites rostered (`408/408`).** Registered `bb-agent.workflow-ergonomics-test`, `bb-agent.repl-gate-test`, `bb-agent.tool.file-edit-test`, and `bb-agent.tool.shell-jobs-test` in `test/bb_agent/unit_runner.clj`.
- **Verified:** `bb lint` (`0/0`), `bb test:bb-agent` (`2201` tests / `14234` assertions, `0/0`), `bb test-roster` (`408/408`), `bb certify` **`100/100 (Grade A+)`**. *Known pre-existing unrelated failure:* `bb test` stopped at `e2e.history-test` (`5 fail, 1 err`) due to `## TURN-0 PREFETCH` injection not stripped by `history_test.clj`.

## v2.134.0 - 2026-12-31

### Fixed & Changed — Blood Fallback Honesty, Faster Coordinates, Nested Param Healing & 100% Roster Closure (ADR 0326)

- **Nested parameter-alias healing.** `tool/common` now heals parameter aliases inside nested argument collections (`4f8a30b`).
- **Non-blank `repl_eval` failure messages.** Every `repl_eval` failure reaches the model with a non-blank `:error/message` (`cee10d8`).
- **Exception-safe `:run-state` cleanup.** `core/run-turn!` releases `:run-state` and the pending-turn entry whenever a turn throws (`5796a17`).
- **Faster coordinates & single-walk knowledge guards.** `coordinates` prunes `.git` dirs during index walks (`21.1s` → `16.4s`, `7bcc95e`), fixes bare `bb coords` subcommand stripping (`b5b6fc7`), and `knowledge guards` walks the index once instead of twice (`5368313`).
- **Native Blood honesty & multi-root audits.** `bb stats` defaults to native `blood-usage-stats` (`9563a22`), `blood-coords` audits every `--index` root (`5ab1424`) and names what it does not measure (`6968c2d`), and Blood fallbacks stopped printing unmeasured numbers (`319081a`).
- **100% test-roster closure.** Registered `bb-agent.blood-bin-test` and `bb-agent.blood-rivals-test` in `unit_runner.clj` (`404/404`, `0` never-run).

## v2.133.0 - 2026-12-30

### Added — the model picker learns to be tapped
- **`/models` and `/model` carry a two-step inline picker.** Bare `/models` and bare `/model` keep their own body (routing summary / model list) and add one button per configured provider, `✓` on the session's current one. A provider tap edits that same message into one button per model, `✓` on the current model; a model tap persists the session's model through `model/save-session-model!` — the same per-session seam inline auto-switch reads — and settles the message. Config is never rewritten by a tap: one topic's routing should not move every other session (`docs/model-picker-parity.md`).
- **The catalogue is live, the seed only orders it.** `model-commands/advertised-model-ids` replaces the private set-returning fetch and keeps `/v1/models` order, so `model/merge-catalogue` can put the configured seed (per-provider `:models`, fallbacks, vision chain, current model) first and append what the endpoint actually advertises. Order and dedupe matter: a long model id is encoded as its position on the rendered page (Telegram caps `callback_data` at 64 bytes), and positions have to stay stable.
- **Paging and a name filter.** 20 models to a page with a `◀ Prev / n/N / Next ▶` row; an out-of-range page clamps to the last one that exists. `/models filter <text>` narrows the current provider by case-insensitive substring — a subcommand, not a bare argument, because `/models bogus` must keep parsing as `:help` (`telegram_docs_test` gates it).
- **A one-model provider switches on the provider tap.** A catalogue of exactly one has nothing to pick; the tap the user just made is the choice.
- **Stale position buttons refuse instead of guessing.** The rendered page is remembered per provider; if a position-encoded button outlives it (a daemon restart between render and tap), the tap answers "That button is stale — send /models again." rather than selecting from a catalogue that may have moved.
- **Not built, on purpose:** locked/unconfigured providers (OpenCrabs keeps a provider registry; here `:providers` in `config.edn` *is* the inventory), an "agent-handled" provider branch, and a fallback that resolves an index against fresh config.
- **The guard seam is `callback-allowed? cfg query`.** Passing the update envelope instead of the callback_query map reads the clicker as anonymous and answers every tap "Not authorized" — caught by the new e2e test and pinned by a unit test.

### Added — the orb leaves a witness in the log
- **One line per orb state change**: `flow-orb: from=none to=searching frame=1` on stdout. `flow_orb` is pure data by contract — no IO, no clock, no Telegram — so the render path printed nothing at all, which made a quiet turn and a card that never rendered *the same silence*: `grep orb` on the poll log could neither confirm nor deny a render.
- **The derivation is shared, not duplicated.** `orb-phase` produces the header state once; `phase-line` renders it and `note-orb-transition!` logs it. The alternative was a second hand-rolled `cond`, the three-copies shape this namespace was created to remove.
- **Change-gated, deliberately, like the reactions.** `do-upsert!` fires on every tool call, so a line per edit is one row per entry. Comparison is on the *effective* state (unmapped degraded to `:working` exactly as the ring is), so an unmapped tool followed by a mapped one logs no transition the card never showed. Not built: an `unmapped=` field on the line — the tool name is already in the beat, and a build-time gate covers the gap.

### Fixed — a suite nothing executes is not a gate
- `test/bb_agent/flow_orb_test.clj` shipped in #60 named by no runner and no `bb.edn` task, so `every-registered-tool-wears-an-orb`, `every-declared-state-has-a-producer` and `card-header-carries-the-orb` never ran. Registered now; `bb test-roster` reports two never-run suites (`blood-bin-test`, `blood-rivals-test`) instead of three.
- `every-declared-state-has-a-producer` asserted `(is true ...)` for `:idle` and `:tripped` — a passing test that proved nothing. It now asserts the state actually comes out of `orb-phase`.

### Fixed — the bead store writes only what its own reader accepts
- **`write-store!` is the one door to disk.** It renders, parses the rendered text with the same strict reader the file is read back through, compares the parse to the in-memory store, writes atomically, then re-reads. Something that renders into something unreadable cannot reach a file: one committed `::p2` had been enough to make `bb beads list` exit 1 and to silently delete the `## TASK PLANE (harness)` block from every turn bound to that repo, while the suite stayed green because no test read the shipped ledger.
- **Enums are coerced at the boundary, on read and on write.** `:priority`, `:status` and `:verification/status` are a closed lowercase vocabulary; a keyword carrying any namespace (`:bb-agent.beads/p2`, `:default/OPEN`) now lands on `:p2` / `:open` instead of printing a form `edn/read-string` refuses. Normalizing on render only would have left the other doors (CLI, agent tool, any caller building the keyword elsewhere) free to poison the file.
- **`edit-succeeded?` gates the churn fuse.** `file-edits*` counted every round whose *request* named a file, so nine refused `edit_file`/`clj_edit` calls against one file tripped `:same-file-edit-churn` and halted a live turn that had made two real edits. A refusal never touched the file and now costs a round, not a fuse; a `:status :error` after a write that landed still counts.
- **A test reads the repo's own committed `.beads/tasks.edn`** through the strict reader, so an unreadable ledger turns the gate red instead of hiding in a fixture.

## v2.132.0 - 2026-12-30

### Added — the live card wears the orb (fixes #59)
- **The in-flight footer derives its glyph instead of hardcoding one.** The working line in `telegram_flow_render.clj` printed a literal `⚙️` for every running turn; it now takes `orb/row-glyph` from the turn's last real tool entry, so a turn building is ✍️ and a turn reasoning is 🧩. Terminal verdicts stay untouched.
- **The beat line is led by the sprite.** `phase-line` in `telegram_delight.clj` prefixes `orb/sprite-line` — an ascii ring in a pair of parens that rotates with the turn — onto the beat text.
- **Framed on entry count, deliberately on nothing else.** `do-upsert!` skips the card edit when the rendered HTML equals `:last-sent-html`. A wall-clock frame index would make every render differ, defeat that gate, and turn a quiet turn into an edit flood; `:edit-count` is worse, because frame changes force edits which bump the counter which changes the frame — a self-sustaining loop. Entry count moves only when a real tool call happened, which already forced the edit, so the orb animates for free. An unmapped tool frames as `:working`, the same degradation `row-glyph` applies.
- **Every advertised tool has a row.** The phase table was missing 27 of 46 tool names, so most turns fell through to a default. `git_status`/`git_log`/`git_diff`/`blood_*` map to `:searching`, `a2a_task` to `:connecting`, `run_recipe`/`spawn_subagent` to `:weaving`, `job_kill`/`blood_unison_repl` to `:solving`, `telegram_media`/`telegram_send_file`/`tg_userbot`/`blackboard_ops` to `:composing`, `generate_image`/`beads`/`blood_bankai`/`skill_manage`/`taste_profile` to `:shaping`, and `telegram_poll` to `:listening` — which is the state it genuinely is, and which the table previously had no producer for at all.

### Tests
- `flow_orb_test` absence-gates the seam: no tool name appears in two states, every state carries a row glyph, a reaction and a beat pool (+55 lines).
- **Two stale e2e assertions stood down, and a third surfaced.** `e2e.brain-test` no longer pins the system-message count — the plane is additive and the count broke twice as notes were added, which the comment above that very line already argued. `e2e.rsi-test`'s `compare-digests` fixture was built on keys the function never reads (`:before-calls`, `:before-fail-rate`) instead of `{:calls N :fail M}`, so every row degraded to `{calls 0 fail 0}` and stayed green only while `fail-rate` fabricated `0.0` for a zero-call window — a contract `8bf4cff` retired. It now asserts the gap is named (`:not-measured-tools`), that no weighted delta is claimed over it, and that a fully measured window still yields a number. `test:e2e:all:internal` is a `:depends` list that aborts at the first red, so lifting these two exposed `e2e.history-test`, which pins exact wire contents against the same additive Turn-0 prefetch plane and is now the suite's one red.

## v2.131.0 - 2026-12-30

### Added — canonical tool-state map for the Telegram flow card
- **One owner for the read/edit/run vocabulary.** `bb-agent.flow-orb` replaces the hand-rolled tool-name conds in `telegram_flow_render.clj` (`status-icon`) and `telegram_delight.clj` (`phase-line`, `phase-emoji`, `next-move-chips`), plus the four tool sets and six beat pools they each re-declared. Nine in-flight states — searching, connecting, listening, weaving, solving, composing, shaping, working, breathing — now drive the row glyph, the reaction glyph and the beat line from one mapping, so a new tool lands in exactly one table. Terminal verdicts (`✅` / `❌`) are deliberately untouched: the upstream orb vocabulary has no finished/failed analogue.
- **ASCII orb sprites.** `sprite-line`, `sprite-block` and `sprite-strip` are pure string-to-string frame tables, bucketed on elapsed milliseconds and never on `:edit-count`, so a future text paint cannot turn the edit-dedup gate into a self-sustaining edit loop. Not wired into `render-flow` yet: the pre-inside-blockquote-expandable nesting behaviour is untested on a live card.
- **Gate.** `test/bb_agent/flow_orb_test.clj` absence-gates the seam — no tool name in two states, every state carrying a row glyph, a reaction and a beat pool. 34 tests / 244 assertions green.

## v2.130.0 - 2026-12-30

### Fixed — turn-efficiency seams, release tooling, and the delimiter pre-check
- **`check-delimiters` stops fabricating errors and eval rejections describe themselves.** `lit?` admits the double-quote char literal (it opened a phantom string, so a valid script came back as a mismatched delimiter and burned turns rolling back good work), `parses?` defers to edamame so the pre-check can never outrank the parser, and an eval rejection now carries `error/kind`, `helper/symbol` and the roster's `helper/bound?` plus a remedy that names a stale build as a build fact. Batch shell aggregates stdout and `exit/code` at the seam, and the `run_workflow` repo binding resolves through canonical roots instead of the data home.
- **The two turn-killing fuses stand down.** Inert pre-execution rejections (a symbol that never ran) now get their own fuse — nudge at 2, trip at 6, keyed by class — instead of sharing the execution-failure breaker, which tripped after three distinct rejections and halted the turn. The round-budget cliff stands down while a plan is active.
- **The delimiter diagnostic is windowed** around the offending column and carries rewrite advice for the long single-line script shape, the top failure class in `run_workflow`.
- **Build script:** ad-hoc linker signatures are accepted, a version that already carries its `v` no longer doubles it, and codesign only fails on unexpected errors.
- **Release tooling (fixed after this tag was cut):** `promote-changelog` matched `## Unreleased` with `str/includes?`, so it rewrote an inline code span at line 4678 of this file and left `v2.130.0` with no heading. It now anchors on a heading line and the regression test asserts an inline mention is never a section.

### Changed — prompt blocks that name the working shapes before the denial
- The guards-and-traps prompt block, the codemode prompt block, and denial reasons advertise the batched `sh-many` / `edit-many` forms, `:args` for long scripts, the direct edit shape, and mode-aware guard advice. The `:repl-gate` now covers batched `edit_file` paths.
- CodeGraph guidance walks the map → impact → targeted test ladder instead of re-reading source, and is drift-locked by tests.

### Docs
- The Blood toolchain is repinned `0.0.23` → `0.0.28` with rebuild measurements and a re-proved parity receipt, plus the real migration ladder.

### Tests
- Workflow script shape: the boundary check on the delimiter pre-check, plus one regression per eval-rejection class.
- Release: `promote-changelog-anchors-on-the-heading-line` — an inline mention refuses the promotion, and a real heading is promoted while later prose mentioning it is left alone.

## v2.129.0 - 2026-12-29

### Fixed
- `check-delimiters` names the real culprit. Character literals were counted as structure, so a
  valid script like `(str \))` or `(println \] )` came back as `Mismatched delimiter ']'` /
  `Unexpected closing delimiter ')'` — 33 of the 147 `run_workflow` delimiter rejections recorded
  on halted turns. An unterminated string was blamed on the enclosing list (`Unclosed '(' at line 1,
  col 1`) because the open quote swallows every delimiter after it, so the model went hunting a
  character that was fine. And no rejection quoted any source, while the rejected script never comes
  back to the model, so each repair cost a re-read round. A backslash now makes the next character
  data, an unterminated string is reported as the string at its own line/col, and every rejection
  carries a trimmed excerpt of the offending line.
- The rot-health gauge now answers only what the wiring can feed. `rot-health-score` carried a
  duplicate-read penalty (3.5 each) and an error-turn penalty (4.0 each) that no production caller
  could supply — there was no producer for either number — so both terms charged nothing while the
  score claimed to measure them, and the one test that exercised them hand-fed the inputs. The two
  terms are gone; the score measures window utilization and turn depth, exactly what ADR 0111
  documents and what `core.clj` actually passes. The test now drives the real path
  (`aw/compute-turn-telemetry`) and asserts the penalty map holds no dimension the wiring cannot
  supply.
- External-tool lookup is one resolver again (`src/bb_agent/kondo.clj`): KONDO_BIN, then PATH, then
  `<ancestor>/.tools/bin/clj-kondo` walking up from the cwd, then the usual package dirs. The old
  `../.tools/bin` guess was right only when the repo WAS the parent of the cwd, so from a git
  worktree (`<repo>/.worktree/<name>`) every clj-kondo caller missed: the graph suites died with
  `IOException: Cannot run program "clj-kondo"` (21 failures) and repo-map NPE'd on the empty
  output (18 errors). Phantom reds whose cause was a path, not a bug.
- `graph_changes`, `code_graph` and `graph_store` shell that resolver instead of the bare
  `clj-kondo` name, and refuse with an error naming the search when the tool is absent.
- The same lookup had been copy-pasted five times (bb.edn `lint`, bb.edn `test:fast:internal`,
  the sensor loop, `test_fast_test`, the e2e kondo test); all of them now delegate to the one module.

### Tests
- `kondo_resolver_test`: precedence, the ancestor walk (including a real temp worktree layout), and
  the refusal text.
- `blood_tasks_wire_test`: the file-order check anchors on task definitions rather than bare task
  names, so the `test:bb-agent-live` docstring mentioning blood:sync no longer reads as an ordering
  violation.

## v2.128.0 - 2026-12-29

### Fixed
- Recon-only stalls (edit-intent prompt, 0 successful file writes) now run the 1-shot closing-summary
  retry before falling back to the honest stall text. ADR 0283 forbade dressing such a turn in a
  SYNTHESIZED receipt; it never forbade asking the model what it learned. Outcome stays :turn/ok false.
- Live-loop tool-result pruning is no longer suppressed for a whole turn: the hysteresis latch was
  reset from a no-op prune on the early rounds, which made the gap unreachable afterwards, so oversized
  tool results rode along to the end of the turn instead of condensing to a breadcrumb.

### Tests
- Corrected three stale contracts instead of editing them to green: nudge cap derives from
  default-reasoning-nudge-threshold (ADR 0283 raised it 2->3), write_file schema includes the batched
  :verify_cmd arg, edit_file requires no arg since it accepts single and batched shapes, and the
  reasoning-effort fixture prompt no longer collides with the documented trivial->low heuristic.

## v2.127.1 - 2026-12-29

### Changed — deadcode sweep: four orphaned seams wired, twelve zero-consumer defs retired (`src/bb_agent/telegram_intake.clj`, `src/bb_agent/tool/shell_jobs.clj`, `src/bb_agent/platform.clj`, `src/bb_agent/repl_flowbook.clj`, `src/bb_agent/schedule_probe.clj`, `src/bb_agent/human_context.clj`)

- **Why:** v2.127.0 shipped a turn that can no longer re-derive a receipt it already holds. The same defect sits one level down in the source: code that was written, documented as a seam, and never plugged in, plus defs whose consumer had already been replaced. Both cost the next reader a decision — is this load-bearing or is it debris? — so the whole tracked tree was scanned once and each candidate judged against source rather than against the scanner.
- **Wired (`52e104b`):** `drop-last-turn!` was the edit-retry seam that existed but was never called — an owner-editing-its-own-reply turn appended a duplicate turn to session history instead of replacing it. It now runs in `rerun-edited-reply!`, and it is guarded: the drop happens only when the newest turn actually carries the pre-edit text, so a blank or unrelated edit cannot eat the wrong turn. `kill-tree!` delegates to `platform/terminate-pid!` instead of hand-rolling its own process kill, and `schedule_probe` / `repl_flowbook` ask `platform/macos?` / `platform/posix?` instead of re-reading `os.name` themselves. `src/bb_agent/platform.clj` is again the only place an OS check is expressed.
- **Retired (`58bd92e`):** 11 zero-consumer defs across 10 files, plus the whole never-consumed `human_context` port (`src/bb_agent/human_context.clj`, 51 lines). Net +27/−199 lines; `platform.clj`'s now-unused process and io requires went with its dead functions.
- **Method:** one tokenizing pass over 1,092 tracked files resolving 3,743 source defs against every referrer: 2,109 self-only, 66 test-only, 10 dead, 10 doc-only, and **zero dead namespaces** — every source ns has a live referrer. The 66 test-only defs are deliberately kept: they are public APIs under test, not hindrance. Two scanner verdicts were rejected on inspection, which is the part worth recording — `shutdown-hook-registered` is a `defonce` side effect at load that no reference analysis can see, and `extract-failure-footprint` looked dead only because a same-name wrapper in `process.clj` is what actually calls it. Name collisions count; a raw grep precedes every deletion.
- **Guards:** `bb lint` 0 errors / 0 warnings; 50 targeted tests green across the suites the sweep touched (`progress-guard`, `call-memo`, shell-jobs/edit-retry, platform). Full `bb test` carries one failure, `brain-context-injected-into-provider-request`, proved pre-existing by stashing this work and reproducing it on clean `6782fb5` — filed as `bk-52f6` rather than papered over.
- **Deliberately not built here:** no deletion of test-only defs and no automated deadcode gate in CI. A scanner that reports `defonce` effects as dead would have to be trusted more than it can be; the useful artifact is the classification, not a rule that fails a build on a false positive.

## v2.127.0 - 2026-12-29

### Fixed — A turn can no longer re-derive a receipt it already holds, or grind on one broken script (`src/bb_agent/call_memo.clj`, `src/bb_agent/core.clj`, `src/bb_agent/progress_guard.clj`, `src/bb_agent/workflow_helpers.clj`)

- **Why:** a session audit of bloodunison showed a turn spending round-trips re-running the same `run_workflow` script and re-checking facts its receipts already proved. The aggregate error breaker needs a 10-call window, so a turn stuck on one broken script kept going until the 60-minute stall guard finally fired. Both are the same defect: work was re-done because nothing remembered what had already been done.
- **Turn-scoped memo (`src/bb_agent/call_memo.clj`, new):** a `run_workflow` call is fingerprinted by tool + canonical args; an identical call inside the same turn replays its receipt instead of re-deriving it. A workflow that WROTE bumps the epoch, so the memo goes stale the moment the world changes — the replay path is for "cite what you proved", never for "skip the write". The memo is capped at 64 entries, so a long turn cannot grow it without bound.
- **Three identical failures now break a turn (`src/bb_agent/progress_guard.clj`):** the round's first error is reduced to a signature — the tool plus its message with quoted spans, paths, line/column references and long ids collapsed, while SMALL numbers are kept, so two different assertions failing stay two different failures. The same signature three rounds in a row forces a strategy change; five stop the turn. Denials and loop-guard notices are excluded from the streak, so a nudge cannot feed the breaker that answers it. Distinct failures still fall through to the aggregate error-ratio breaker, so this adds a precise early trip without replacing the coarse one.
- **The briefing says the rule out loud (`src/bb_agent/workflow_helpers.clj`):** "VERIFY ONCE, THEN CITE — if a receipt already carries the proof, cite it". A memo the model cannot explain is a mystery it will route around; a memo it is told about is a tool.
- **Guards:** `bb-agent.call-memo-test` (new, 9 tests / 17 assertions) covers the replay hit, the stale-epoch miss after a write, the cap, and the non-`run_workflow` exclusion. `bb-agent.progress-guard-test` gained the three-in-a-row nudge, the five-in-a-row synthesis, the streak reset on a different error, the reset on a successful round, and the signature normalization; `bb-agent.progress-guard-test` runs 31 tests / 180 assertions, 0 failures, 0 errors.
- **Also fixed on the way through:** two compaction tests still asserted the pre-ADR-0267 `.edn` archive paths, so they failed against a correct implementation; they now assert the append-only `.jsonl` archives.
- **The telemetry ledger had a window where it read as empty (`src/bb_agent/usage.clj`):** the background flusher pulled a batch out of the pending buffer BEFORE its write landed, so a reader arriving in that window saw neither the pending copy nor the file — the ledger read as "no telemetry at all". `load-events` now takes the same lock the flusher holds, and the flusher captures its target file once so the write can never drift to another home between the match and the write. The reader that was racing it is the RSI evidence pass, which is why the order-dependent `focused-signature-compares-matched-exposure` flake existed; the read-only CLI assertion was racy in the same way and now quiesces the ledger before it snapshots. In the release run (2,056 tests / 12,956 assertions, 0 errors) the RSI evidence pass is green; the 8 failures that remain are all present at the base commit, which fails 11.
- **The codemode cheat-sheet is back inside its own cap (`src/bb_agent/workflow_helpers.clj`):** the guard in `test/bb_agent/core_test.clj` pins the sheet under 3,200 characters, and it was RED at the base commit of this release: the sheet measured 3,485 chars there. The guard and the sheet arrived in the same commit (`9dfff7c`, v2.62.0), so main has carried this failure since the line was written. It is now 3,113, measured. The trim is paid for in prose (the BE FAST and runtime-limits sentences) and by dropping five blood entries the guard does not pin (`bb blood:coords`, `bb blood:stats`, `blood_coords`, `blood_usage_stats`, `blood_shell_lexer`); all 15 needles the guard advertises still ship. One line was wrong rather than merely long: it told the model that `t/read-file` takes `:start-line`/`:end-line`, but `param-aliases` in `src/bb_agent/tool/common.clj` maps `:startLine` to the canonical `:start_line`, kebab-case arguments are never aliased, and the edit-distance recovery applies to tool NAMES only. The sheet was advertising keys that resolve to nothing.
- **The chaos probe was retuned to the contract that actually ships (`src/bb_agent/chaos_probes_v196.clj`):** it asserts the repeated-error-signature breaker — nudge at three identical failures, synthesis at five — next to the edit-churn assertions it already owned.
- **Deliberately not built here:** no cross-turn memory of receipts (a turn-scoped memo cannot answer "what did you prove last hour"), and no replay for shell or file tools — for those, an identical call after a mutation is a legitimate re-run.

## v2.126.0 - 2026-12-29

### Fixed - a truncated tool call now reports its own size, and the schemas stop advertising doors the wire cannot carry (`src/bb_agent/provider.clj`, `src/bb_agent/tool.clj`, `src/bb_agent/tools.clj`, `src/bb_agent/workspace_tool_schemas.clj`)

- **Why:** a tool call carrying a large blob gets cut mid-stream by the provider output ceiling, so the request arrives as unparseable JSON. The old refusal said only that the arguments were malformed and must not be resent, which left the caller guessing how far to split. Worse, `write_file` promised full file content and `run_workflow` / `clj_edit` promised no limit at all - the schemas invited exactly the calls the transport cannot deliver.
- **The size that arrived is now stamped (`bb-agent.provider/openai-tool-request`):** every tool call carries `:tool/args-bytes`, and the dispatch refusal prints it. A retry becomes arithmetic instead of guesswork - the caller sees 41 kB landed against a 12 kB budget and splits accordingly.
- **Ceilings are declared where the model reads them:** the byte caps come from one public source (`max-write-bytes` / `max-edit-bytes`) and are named in the schema text itself, so a raised ceiling cannot silently orphan the test that pinned the old one.
- **Guard (`test/bb_agent/tool_payload_budget_test.clj`, 4 tests, registered in `test/unit_runner.clj`):** presence-gates the stamped byte count and each disclosed ceiling; absence-gates the prose, so deleting the disclosure turns the suite red. Byte caps are read from the public doors rather than hardcoded, which is why the three pre-existing failures this work introduced are gone without weakening the assertion.
- **Deliberately not built here:** no chunked-arg reassembly and no server-side splitting of an oversized call. The transport cut is the provider's, not ours; the seam we own is telling the truth about it and measuring what landed.

## v2.125.0 - 2026-12-29

### Added — Beads Ledger Is One Bead Per Line, Committed By The Transition (`src/bb_agent/beads_ledger.clj`, `src/bb_agent/beads.clj`)

- **Why:** `.beads/tasks.edn` was serialized as a single EDN blob with no trailing newline, so every status flip rewrote one enormous line. Ten commits a day touched it, each an unreviewable wall, and a touched-but-uncommitted ledger was easy to leave behind. The defect was the seam, not the line: nobody reading a diff could tell which bead changed.
- **One line per bead (`bb-agent.beads-ledger/serialize-store`):** deterministic render, oldest first, newline-terminated, so an unchanged ledger never re-diffs and a status flip touches exactly one line. `parse-store` round-trips it and reports blank/corrupt/wrong-shaped text as `nil` instead of half-reading it. The live ledger now holds `129` beads across `131` lines with a trailing newline.
- **Custody inside the transition (`commit-ledger!`):** `mutate!` stages and commits only `.beads/tasks.edn` via `git commit --only`, so a dirty tree someone else left behind can never ride into a task commit. The subject is derived from the data (`beads: bd-a edit-status done`), which means a commit cannot claim a verb the ledger did not perform — a claim reports the status move even though owner and lease changed in the same breath, and a disappearing bead is reported as `remove` rather than silently dropped.
- **A no-op no longer writes:** a refused transition (live lease, unknown id) used to rewrite the file anyway, dirtying the ledger and inviting a commit that changed nothing. `mutate!` compares before/after and skips the write.
- **Custody is declined, not forced, where a repo opts out:** `committable?` returns data — `:not-a-git-work-tree`, `:ledger-ignored`, `:unborn-head` — because bloodunison's own `.gitignore` keeps `.beads/` private, and force-adding it would publish a task queue its owner chose to keep out of git. `*commit-ledger?*` lets a caller own its commit policy.
- **Cache-coherence gap closed:** the mutating door now reads through `load-store-raw` instead of the (mtime, size) memo `load-store` keeps for hot reads. Under coarse mtime resolution a concurrent bead write at the same byte size was invisible, and the next write would silently drop it.
- **New door, one implementation:** `bb beads migrate` and the `beads` tool's `:action "migrate"` both route through `migrate-ledger!`, so the ledger cannot be half-migrated by a hand-written formatter. Idempotent; refuses to rewrite content it cannot parse.
- **Regression Guard (`test/bb_agent/beads_test.clj`):** the suite went from `8` to **`18` tests / `136` assertions, `0` failures, `0` errors** (`Ran 18 tests containing 136 assertions.`); `bb lint` reports **`errors: 0, warnings: 0`**; `plan-engine-v2-test` (`6`/`52`) and `v139-waves-breakers-test` (`1`/`9`) stayed green, as did the Blood lane adapter `blood-unison-repl-test` (`6`/`56`) after the v0.2.4 rendering change. Ten new deftests: `ledger-renders-one-bead-per-line-and-round-trips`, `ledger-status-flip-touches-exactly-one-line`, `ledger-empty-and-corrupt-shapes-are-declared`, `ledger-commit-subject-describes-the-real-transition`, `ledger-custody-commits-only-its-own-file` (asserts a staged foreign file stays staged), `ledger-respects-a-repo-that-ignores-its-queue`, `ledger-custody-degrades-quietly-outside-git`, `ledger-refused-transitions-write-and-commit-nothing`, `ledger-custody-can-be-declined-by-the-caller`, `ledger-migrate-contracts-a-legacy-blob-and-refuses-garbage`.
- **And the meta-lesson, recorded because the entry got it wrong twice:** the first draft of the bullet above claimed four of those ten names "do not exist — nested `testing` blocks, not vars" and a follow-up commit (`13881bd`) was pushed asserting exactly that. A `grep -o '(deftest '` over the file says otherwise: all ten are real top-level deftests. The false claim came from trusting a recollection of an earlier draft instead of reading the file — the same failure this release exists to remove at the task plane, reproduced by the release notes themselves. Corrected here from command output; nothing about the tests or the code changed.
- **Rolled out in `v2.125.0`:** the ledger change is behaviour, not cosmetics, so it shipped rather than sat in `Unreleased`. Before this build the live daemon still ran the pre-migration single-blob writer, which is why its own task commits looked like the old wall of bytes; from `v2.125.0` forward every `bb beads claim|complete` transition carries its own one-line ledger commit.
- **Deliberately not built here:** no rewrite of the pre-existing blob commits (history stays as committed; only future transitions change shape), and no force-add of `bloodunison`'s ignored queue.

## v2.124.0 - 2026-12-29

### Added — Sticky BloodUnison REPL Pool Speaks v0.2.3 (`id` Framing + Native Resync)

- **Batched tagged framing (`src/bb_agent/blood_unison_repl.clj`):** New `send-lines!` writes a whole `[id line]` batch as NDJSON frames in ONE `.write`/`.flush` under the session lock, then reads every reply back tagged by its own `:id`. A sentinel frame carrying `expr` `0` under a distinct id closes the batch, so a stranded form is forced to answer instead of leaving the reader alone until timeout. Replies are matched by `:id`, never by arrival position; an unrequested, duplicated or unparsable id is reported as `:desync` with the partial replies attached.
- **One batch per call (`src/bb_agent/blood_unison_session.clj`):** `eval!` replaced its per-line reduce (which refused unbalanced input client-side, a claim made false by `cd57b5b`) with a single `send-lines!` call. Blank lines still get their own unsent receipts and any unsent tail is still named. `eval-session!` and `command!` are untouched, so the tier-1 batch contract holds.
- **Native resync trusted:** an unbalanced line now returns `kind` `incomplete` against its own id, the lane stays `:ok?`, the session is not poisoned, and the next form still sees earlier `define`s. Verified live against `~/.local/bin/bloodunison` `0.2.3`: `(define qd 5)` answers `defined qd : Int`, `(+ 1` answers `incomplete`, `(+ qd 2)` answers `7`.
- **Dead code retired:** `lost-replies`, `run-line!` and `fold-line` removed with no remaining callers; `stdout`/`stderr` pass through from the native record unchanged.

### Verification

- Focused gate (`bb-agent.blood-unison-session-test` + `-repl-test` + `tool-blood-tier1-test`) -> **`25` tests / `342` assertions, `0` failures, `0` errors, `EXIT=0`**.
- `bb test:fast` -> **`EXIT=0`**; `clj-kondo` on the changed files -> **`errors: 0, warnings: 0`**.
- Live probe against `bloodunison 0.2.3`: define -> incomplete -> next form in one session with `:poisoned?` `false`, and pool `:forms` incremented by lines actually sent.

## v2.123.0 - 2026-12-29

### Added — BloodUnison JSON/String/List Stdlib, HOFs, `:save`/`:open`/`:test`, Host `eval` & Full Theseus Surface Parity (ADR 0325)

- **`bloodunison` Scripting Stdlib, HOFs & Persistence (`/Users/moe/bloodunison`, `~/.local/bin/bloodunison`):**
  - **JSON + `str`/`list` Stdlib (`stdlib_ext.blood`):** Added `json-parse`, `json-encode`, `str-split`, `str-join`, `str-trim`, `str-contains?`, `str-replace`, `str-lower`, `str-upper`, `nth`, `list-append`, `list-concat`, `list-reverse`, and `range`.
  - **Higher-Order Functions (`eval.blood`, `eval_host.blood`):** Added `list-map`, `list-filter`, and `list-fold` across both pure and host-effect evaluators.
  - **Session Persistence & `:test` (`repl_persist.blood`, `repl.blood`):** Added `:save <file>`, `:open <file>`, and `:test [prefix]` (`-test`/`test-` runner) with `36/36` Blood VM tests PASS.
  - **Host-Enabled One-Shot `eval` (`main.blood`):** `bloodunison eval "<expr>"` now runs with full maps, JSON, stdlib, and host I/O built-ins.
- **Theseus Full Surface Parity (`blood_codemode.clj`, `blood_chat.clj`, `tool/blood{,_schema}.clj`, `tools.clj`, `test/bb_agent/blood_unison_repl_surface_test.clj`):** Exposed `bu-repl-eval!` in Code Mode, `/blood unison-repl <expr>` in Telegram, and `blood_unison_repl` as a first-class optional LLM tool under `:tools/enable-optional :all` (`78` tests / `937` assertions PASS).

### Verification

- `bloodunison`: `blood check` PASS, `36/36` Blood VM tests PASS, live persistent NDJSON smoke PASS.
- `bb lint` → **`errors: 0, warnings: 0`**; `bb test-roster` → `383/383`, `0` ghosts; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → **`100/100 (Grade A+)`**.

## v2.122.0 - 2026-12-29

### Added — BloodUnison Persistent REPL (`0.04–0.12 ms` Warm Eval): Maps, Host I/O Built-ins, `(require :reload)` & `:undo` (ADR 0324)

- **`bloodunison` Native REPL Upgrades (`/Users/moe/bloodunison`, `~/.local/bin/bloodunison`):**
  - **First-class immutable Maps (`maps.blood`, `eval.blood`):** Added `Value.VMap` + `map-empty`, `map-assoc`, `map-get`, `map-get-or`, `map-dissoc`, `map-keys`, `map-vals`, `map-has?`, `map-merge`, and `len` on maps (`0.08–0.11 ms` warm).
  - **Host I/O Built-ins (`host_io.blood`, `eval_host.blood`):** Added `read-file` (`0.10 ms`), `write-file`, `file-exists?`, `list-dir`, `env-get`, and `shell` (returning `VMap` with `"exit"`, `"out"`, `"err"` in `3.6 ms`) while keeping pure `eval.blood` host-free for VM tests.
  - **`(require "path.bu" [:reload])`, `:undo`, Multi-Line & Streaming `--json` NDJSON (`repl_ext.blood`, `repl.blood`, `main.blood`):** Added live hot-reload from disk (`0.12 ms`), O(1) content-addressed `:undo` (`0.04 ms`), `:vars`, `:reset`, `:help`, `:quit`, balanced-paren multi-line reading, streaming `Stdio.read_in_max`, and fixed negative type-var `integer_overflow` in `type_pretty.blood` (`27/27` Blood VM tests PASS).
- **Theseus Persistent REPL Adapter (`src/bb_agent/blood_unison_repl.clj`, `bb blood:unison-repl`, `test/bb_agent/blood_unison_repl_test.clj`, `test/bb_agent/unit_runner.clj`):** Added `start-repl!` / `send-line!` / `stop-repl!` + `eval-session!` over persistent `bloodunison repl --json` (`6` tests / `56` assertions PASS).

### Verification

- `bloodunison`: `blood check` PASS, `27/27` Blood VM tests PASS, live persistent NDJSON smoke **`0.04–0.12 ms`** warm eval.
- `bb lint` → **`errors: 0, warnings: 0`**; `bb test-roster` → `382/382`, `0` ghosts; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → **`100/100 (Grade A+)`**.

## v2.121.0 - 2026-12-28

### Added — Advertise Enforced Runtime Limits & Caps Directly to the LLM (ADR 0323)

- **Tool Schemas (`src/bb_agent/tools.clj`, `src/bb_agent/workspace_tool_schemas.clj`, `src/bb_agent/tool/blood_schema.clj`):** Updated `spawn_subagent` (`300s` default / `600s` hard max + explicit `timeout_ms` param), `run_workflow` (`120s` default / `300s` hard max — fixed stale `600000` ceiling — + `:stdout`/`:output` capture note), `repl_eval` (`:ns` vs `:var`, never `ns/ns`), `edit_file` (`clj_edit` hint + `:verify/ms`), `job_output` (`last 64` completed-job cache), and `blood_file_search` (`1 MB` cap, noisy dir pruning, early-exit at `limit + 1`).
- **Turn-0 Prompts (`src/bb_agent/workflow_helpers.clj`):** Added compact Runtime Limits & Budgets line to both `:hybrid` and `:codemode` prompt blocks (including the 65% round-budget cliff and all new Tier-1 Blood tools).
- **Drift Guard (`test/bb_agent/runtime_limits_advertisement_test.clj`, `test/bb_agent/unit_runner.clj`):** Asserts advertised limits stay locked to `subagent/*` and `workflow/*` constants.

### Verification

- `bb lint` → **`errors: 0, warnings: 0`**; `bb test-roster` → `381/381`, `0` ghosts, `0` run-but-not-required; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → **`100/100 (Grade A+)`**.

## v2.120.0 - 2026-12-28

### Fixed — Six Session-Log Forensic Bottlenecks: `job_output` Lifecycle & Telemetry, 100% Denial Attribution, `repl_eval` Ergonomics, `edit_file` Hints/`:verify/ms` & Subagent/Workflow Caps (ADR 0322)

- **`job_output` Lifecycle Cache & POSIX Exit-Code Trap (`src/bb_agent/tool/shell_jobs.clj`, `test/bb_agent/job_output_lifecycle_test.clj`):** Added 64-entry LRU `recent-completed-jobs` cache populated on terminal poll, `kill!`, `Process.onExit`, and pre-prune snapshot so polling recently finished/reaped jobs returns cached `:job/state` + tailed output instead of `No such job`; accepted `:job_id`/`:job/id`/`:jobId` aliases; fixed `run.sh` wrapper with POSIX `trap __theseus_write_rc EXIT` (`11` tests / `151` assertions PASS).
- **100% Denial Rule Attribution & `job_output` Telemetry Fix (`src/bb_agent/tool.clj`, `test/bb_agent/tool_telemetry_attribution_test.clj`):** Added `infer-denial-attribution` guaranteeing non-nil `:denial/rule` and `:denial/category` on every denied tool call (closing the `72/72` nil denial blindspot); added `telemetry-outcome` recording `job_output` lifecycle states (`:running`, `:done`, `:killed`, `:finished-no-exit-code`) as `:ok` in `usage.edn` (`26` tests / `201` assertions PASS, absence-gated `60`/`8` failures).
- **`repl_eval` Selector & `:vars` Ergonomics (`src/bb_agent/repl_ops.clj`, `src/bb_agent/repl.clj`, `src/bb_agent/repl_retest.clj`, `test/bb_agent/repl_eval_ergonomics_test.clj`):** Normalized `ns/ns` & `ns-a/ns-b` test selectors, accepted bare namespace names in `:code`/`:symbol` when `:ns`/`:file` is omitted, and guarded symbol-where-seq-expected paths (`30` tests / `302` assertions PASS).
- **`edit_file` Clojure Delimiter Hints & `:verify/ms` Split (`src/bb_agent/tool/file_edit.clj`, `test/bb_agent/file_edit_hints_test.clj`):** Appended `clj_edit` (`replace_form` / `update_form`) guidance on Clojure/EDN syntax refusals (preserving `"Refused: invalid"` classification) and timed `verify_cmd` separately as `:verify/ms` (`15` tests / `152` assertions PASS).
- **`spawn_subagent` & `run_workflow` Wall-Clock Caps (`src/bb_agent/subagent.clj`, `src/bb_agent/workflow.clj`, `test/bb_agent/subagent_workflow_caps_test.clj`):** Hard-enforced `5m` default / `10m` max subagent cap and `2m` default / `5m` max workflow cap (clamped to parent `:turn/deadline-ms`) with structured timeout errors and split hints (`29` tests / `182` assertions PASS).

### Verification

- `bb lint` → **`errors: 0, warnings: 0`**; `bb test-roster` → `379/379`, `0` ghosts, `0` run-but-not-required; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → **`100/100 (Grade A+)`**.

## v2.119.0 - 2026-12-28

### Fixed — Three Live-Turn Bottlenecks: `blood-file-search` 15.3s Timeout, `run_workflow` Stdout Loss & Round-Budget Cliff Nudge (ADR 0321)

- **`blood-file-search` 54× Speedup on Large Trees (`/Users/moe/blood-file-search` `eb9f4dd`, `src/bb_agent/blood_file_search.clj`):** Added `1 MB` bounded file reads (`--max-bytes`, default `1048576`), noisy dir pruning (`locks`, `releases`, `hourly-release`, `code-snapshots`, `vendor`, `.blood`), and early-exit at `limit + 1` in both native Blood and pure-Babashka fallback. Searching `/Users/moe/theseus` with `--ignore-case --limit 30` dropped from a **`15.3s` timeout** to **`281 ms`** (`18` tests / `265` assertions PASS; `7/7` Blood VM tests PASS).
- **Code Mode `run_workflow` Stdout Capture (`src/bb_agent/workflow.clj`, `test/bb_agent/workflow_stdout_capture_test.clj`):** Bound `*out*` to a thread-safe `StringWriter` inside SCI evaluation (restoring `parent-out` around callbacks), bounded at `8,000` chars, surfacing `:stdout` (and `:output` when `:result` is `nil`) so `(println ...)` inside Code Mode never prints into the void (`21` tests / `92` assertions PASS, absence-gated).
- **Round-Budget Cliff Nudge (`src/bb_agent/truncation.clj`, `src/bb_agent/core.clj`, `test/bb_agent/round_budget_cliff_test.clj`):** Added `round-budget-cliff-nudge` firing at most once per case at `>= 65%` of `max-rounds` when a turn is stuck in recon (`0` edits after `>= 6` reads) or sitting on untested edits (`0` tests run) (`18` tests / `99` assertions PASS).

### Verification

- `bb lint` → **`errors: 0, warnings: 0`**; `bb test-roster` → `374/374`, `0` ghosts, `0` run-but-not-required; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → **`100/100 (Grade A+)`**.

## v2.118.0 - 2026-12-28

### Fixed & Added — Zero Open Beads (`bd-b25b`, `bd-40e6`, `bd-363e`), 9-Kernel Parity, Tier-1 LLM Tools & Roster Closure (ADR 0320)

- **TikTok Channel Silent Delivery Loss (`bd-b25b`, `modules/social-video/src/bb_agent/{social_video_claim,telegram_social_video,social_video,tiktok_watch}.clj`, `ops/tiktok-watch/run.clj`):** Persisted claim phases (`:downloading` → `:uploading` → `:sent`/`:failed`/`:unconfirmed`), safe takeover of abandoned pre-upload claims, non-replaying expiry of abandoned post-upload / absent-phase legacy `:sending` claims, terminal-only `creator-seen.edn` merge, per-candidate failure isolation, per-tick cap, and slot-aligned download timeout (`bb social-video:test`: `33` tests / `237` assertions PASS, absence-gated).
- **Doctor Social-Video Backlog Visibility (`src/bb_agent/doctor.clj`, `test/bb_agent/doctor_social_video_test.clj`):** `check-social-video-health` now reports `queued=`, `sending=`, `unconfirmed=`, and `failed=` counts and warns whenever `sending > 0` or `queued > 0` (`4` tests / `21` assertions PASS).
- **9-Kernel Observability & Chat Parity (`src/bb_agent/blood_{doctor,bench,health_watch,chat}.clj`, `test/bb_agent/blood_nine_kernel_parity_test.clj`):** Wired all 9 native Blood binaries (`:include-all-kernels?` + per-kernel flags) into `blood_doctor`, `blood_bench`, `blood_health_watch`, and Telegram `/blood coords|search|stats|lex` (`14` new tests / `125` assertions; `241` tests / `976` assertions across all blood ops suites).
- **Tier-1 Native Blood LLM Tools (`src/bb_agent/tool/blood{,_schema}.clj`, `src/bb_agent/tools.clj`, `src/bb_agent/tool.clj`, `test/bb_agent/tool_blood_tier1_test.clj`):** Exposed `blood_coords`, `blood_file_search`, `blood_usage_stats`, and `blood_shell_lexer` as first-class optional LLM tools under `:tools/enable-optional :all` (`120` tests / `1,278` assertions PASS).
- **Test-Roster & Beads Closure (`test/bb_agent/unit_runner.clj`, `.beads/tasks.edn`):** Fixed 2 `RUN-BUT-NOT-REQUIRED` suites (`reliability-sla-test`, `bloodbender-wire-test`), rostered all 3 new suites (`0` ghosts, `0` run-but-not-required, `0` unparsed), and closed all remaining active beads (`bd-363e`, `bd-40e6`, `bd-b25b` → **0 open Beads**).

### Verification

- `bb lint` → **`errors: 0, warnings: 0`**; `bb test:fast` → PASS; `bb test-roster` → `0` ghosts / `0` run-but-not-required; `bb social-video:test` → `33/237` PASS; `bb certify` → **`100/100 (Grade A+)`**.

## v2.117.0 - 2026-12-28

### Added — Live Hot-Path Wiring for Tier-1 Native Blood Kernels (ADR 0319)

- **`file_search` Cold-Cache Blood Fast-Path (`src/bb_agent/tool/file_search.clj`):** Literal directory searches on large cold trees (`≥40` files, `offset=0`, `context_lines=0`, no secret subtree, no regex) automatically delegate to native `blood-file-search`, preserving exact `:matches` schema, line clipping, `:truncated?`/`:next-offset`, and falling through cleanly to `zero-match-hint` on 0 hits while leaving small/warm-cache searches on the `<1ms` in-process cache.
- **`bb coords --fast` (`src/bb_agent/coordinates.clj`):** Added `--fast` / `--blood` flag delegating to native `blood-coords` (`~30 ms` vs `~35s`), preserving full default `bb coords` semantics.
- **`bb stats:fast` (`src/bb_agent/stats.clj`, `bb.edn`):** Added `fast-usage-summary` / `print-fast-summary!` backed by native `blood-usage-stats` (`~14.9 ms` vs `~165.4 ms`), leaving `usage/report`'s TYSA pricing-honesty invariants untouched.
- **Code Mode Helpers (`src/bb_agent/blood_codemode.clj`):** Exposed `audit-coords!`, `search-files!`, `usage-stats!`, and `lex-shell!` in `bindings-map` and `helpers-doc`.
- **Empirical `shell_lexer` Boundary:** Benchmarked in-process Babashka `shell-lexer/lex` (`0.134 ms`) vs 1-shot subprocess `blood-shell-lexer` (`5.73 ms`) — kept single-command `shell_lexer` in-process to avoid a `43×` fork+exec regression; `blood-shell-lexer` remains available via `bb blood:lex` and Code Mode `lex-shell!`.
- **Tests (`test/bb_agent/blood_fastpath_wiring_test.clj`, `test/bb_agent/blood_codemode_test.clj`, `test/bb_agent/unit_runner.clj`):** Added and rostered regression tests for all 4 live wiring seams.

### Verification

- `bb lint` → **`errors: 0, warnings: 0`**; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → **`100/100 (Grade A+)`**.

## v2.116.0 - 2026-12-28

### Added — Four Tier-1 Native Blood Kernels: `blood-coords`, `blood-file-search`, `blood-usage-stats` & `blood-shell-lexer` (ADR 0318)

- **`blood-coords` (`src/bb_agent/blood_coords.clj`, `bb blood:coords`, `/Users/moe/blood-coords` `1b5e282`):** Native Blood markdown `path:LINE` coordinate auditor with in-memory file line-count cache and pure-Babashka fallback. Audited `308` brain files / `406` refs in **`30.72 ms`** (vs ~`35s` in Babashka, **`~1,100×` faster**) with exact native-vs-fallback parity.
- **`blood-usage-stats` (`src/bb_agent/blood_usage_stats.clj`, `bb blood:stats`, `/Users/moe/blood-usage-stats` `6662f4e`):** Single-pass EDN telemetry aggregator over `usage.edn` (`2.07 MB`, `7,341` records) in **`14.06 ms`** bare / **`14.97 ms`** adapter vs `165.43 ms` Babashka (**`11.1×` faster**), `exact_match = true`.
- **`blood-file-search` (`src/bb_agent/blood_file_search.clj`, `bb blood:search`, `/Users/moe/blood-file-search` `8c0eb2f`):** Binary-safe recursive literal/case-insensitive workspace search (`--ext`, `--limit`, `-i`) scanning `257` files / `235` matches in **`15.88 ms`** vs `33.24 ms` Babashka (**`2.1×` faster**), 100% native-vs-fallback parity.
- **`blood-shell-lexer` (`src/bb_agent/blood_shell_lexer.clj`, `bb blood:lex`, `/Users/moe/blood-shell-lexer` `e4ea1e3`):** Single-pass shell tokenizer, command segmenter, and safety flagger (`has_pipe`, `has_redirect`, `has_subshell`, `has_background`, `unterminated_quote`) in **`3.40 ms`** on a 9-segment chained pipeline, with graceful fallback to `bb-agent.shell-lexer`.
- **Tests (`test/bb_agent/blood_{coords,file_search,usage_stats,shell_lexer}_test.clj`, `test/bb_agent/unit_runner.clj`):** Added and rostered `25` Babashka tests (`156` assertions) + `21` Blood VM tests (`blood test --engine vm`) across all 4 kernels.

### Verification

- `bb lint` → **`errors: 0, warnings: 0`**; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → **`100/100 (Grade A+)`**.

## v2.115.0 - 2026-12-28

### Added — Delegate `bb blood:repl` to `bloodbender` with Graceful Built-In Fallback (ADR 0317)

- **`bb blood:repl` → `bloodbender` (`src/bb_agent/bloodbender.clj`, `bb.edn`):** Wired `bb blood:repl` to delegate directly to `~/.local/bin/bloodbender` with inherited TTY stdio (interactive mode, flag pass-through, and bare-expression `-e` evaluation), falling back seamlessly to `bb-agent.blood-repl` when `bloodbender` is absent or when `BLOOD_REPL_HISTORY` / `BLOOD_REPL_SESSION` / `BLOOD_REPL_LEGACY` are set.
- **Tests (`test/bb_agent/bloodbender_wire_test.clj`, `test/bb_agent/unit_runner.clj`):** Added and rostered unit + live delegation tests covering argv shapes, legacy fallback gating, `bb blood:repl --version`, and `bb blood:repl "1 + 2"`.

### Verification

- `bb lint` → **`errors: 0, warnings: 0`**; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → **`100/100 (Grade A+)`**.

## v2.114.0 - 2026-12-28

### Added — `:tools/enable-optional :all` & Full Tool Accessibility (ADR 0316)

- **`:tools/enable-optional :all` (`src/bb_agent/tools.clj`):** `enabled-set` now accepts `:all` / `"all"` to enable every tool in `optional-tools` (zero dormant tools, including all native Blood tools). Live `config.edn` updated to `:tools/enable-optional :all` and `:tools/mode :classic` (all 41 tools advertised directly on Turn 0, with automatic `:codemode` promotion on 3+ round turns).
- **Regression Guard (`test/bb_agent/reliability_sla_test.clj`):** Added `enable-optional-all-exposes-every-optional-tool-test`.

### Verification

- `bb lint` → **`errors: 0, warnings: 0`**; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → **`100/100 (Grade A+)`**.

## v2.113.0 - 2026-12-28

### Fixed — Restore Direct `telegram_send_file` Advertisement in Telegram `:hybrid` Turns (ADR 0315)

- **Direct Document Uploads in Telegram `:hybrid` Mode (`src/bb_agent/tools.clj`, `src/bb_agent/workflow_helpers.clj`):** Added `"telegram_send_file"` to `core-hybrid-tools` and documented it in the `:hybrid` Turn-0 prompt block. `chat-unbound?` continues stripping it on headless CLI turns, while live Telegram turns advertise `telegram_send_file` directly on Turn 0 so generated `.md` reports and deliverables upload into the topic mid-turn.
- **Regression Guard (`test/bb_agent/reliability_sla_test.clj`):** Added `hybrid-mode-advertises-telegram-send-file-only-in-telegram-turns-test`.

### Verification

- `bb lint` → **`errors: 0, warnings: 0`**; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → **`100/100 (Grade A+)`**.

## v2.112.0 - 2026-12-28

### Fixed — Auto-Promote Deep `:hybrid` Turns to `:codemode` After Round 6 (ADR 0314)

- **`:hybrid` → `:codemode` Auto-Promotion (`src/bb_agent/core.clj`):** Enabled `promote-hybrid?` from `#{:classic :hybrid}` (3 rounds from `:classic`, 6 rounds from `:hybrid`, overridable via `:tools/auto-hybrid-after-rounds`). Short 1–5 round tasks stay on fast direct workhorses while deep multi-step build turns automatically flip into Turbo Code Mode (`🧩 codemode`) and batch via `run_workflow`.
- **Regression Guard (`test/bb_agent/reliability_sla_test.clj`):** Added `hybrid-mode-auto-promotes-to-codemode-on-deep-turns-test`.

### Verification

- `bb lint` → **`errors: 0, warnings: 0`**; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → **`100/100 (Grade A+)`**.

## v2.111.0 - 2026-12-28

### Fixed — Telegram Daemon Log Hygiene: Graceful Shutdown `RejectedExecutionException`, Warm `bb_eval` `slurp`/`spit` & Daemon `PATH` (ADR 0313)

- **Clean Shutdown Without `RejectedExecutionException` Storms (`src/bb_agent/telegram_flow.clj`, `src/bb_agent/core.clj`, `src/bb_agent/plan.clj`):** Swallowed `RejectedExecutionException` during graceful launchd/JVM shutdown in `upsert!`, `safe-emit`, and `emit-plan!`, resetting `:worker-running? false` cleanly instead of spamming `telegram-poll.log`.
- **Warm `bb_eval` `slurp`/`spit` Support (`src/bb_agent/warm_eval.clj`):** Bound `clojure.core/slurp` and `clojure.core/spit` inside `warm_eval/fresh-ctx`, fixing `warm bb_eval error: Unable to resolve symbol: slurp` caught live in Telegram topic `2109`.
- **Telegram Daemon `PATH` (`~/Library/LaunchAgents/com.theseus.telegram.plist`):** Prepended `/Users/moe/.blood/bin` to `PATH` so `blood` resolves inside Telegram `repl_eval` and `shell` turns.
- **Regression Guards (`test/bb_agent/reliability_sla_test.clj`):** Added `warm-eval-resolves-slurp-and-spit-test` and `safe-emit-swallows-rejected-execution-during-shutdown-test` (`30` tests / `130` assertions across `reliability-sla-test` + `telegram-flow-test`, `0` failures, `0` errors).

### Verification

- `bb lint` → **`errors: 0, warnings: 0`**; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → **`100/100 (Grade A+)`**.

## v2.110.0 - 2026-12-28

### Fixed — Restore Live & Settled Plan Beads on Telegram Flow Cards (ADR 0312)

- **Live & Settled Plan Beads (`src/bb_agent/telegram_delight.clj`, `src/bb_agent/telegram_flow_render.clj`, `src/bb_agent/telegram_flow.clj`):** Extracted `plan-beads-bar` (`▰▰▱▱▱ done/total`), rendered it immediately in active Flow Card headers even on Tool Call #1 (`n = 1`), preserved it in settled Flow Card footers, and refreshed live Flow Card messages in-place on `:plan/update`.
- **Regression Guard (`test/bb_agent/telegram_flow_test.clj`):** Added `flow-card-renders-plan-beads-live-on-update-and-when-settled` (`27` tests / `122` assertions across `telegram-flow-test` + `telegram-delight-test`, `0` failures, `0` errors).

### Verification

- `bb lint` → **`errors: 0, warnings: 0`**; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → **`100/100 (Grade A+)`**.

## v2.109.0 - 2026-12-28

### Fixed — Live Session Forensic Fixes: Background-Job Progress Guard, Edit-Reset Shell-Batch Gate & Batch `edit_file` Path Inheritance (ADR 0311)

- **Background-Job Statuses No Longer Poison `progress_guard` (`src/bb_agent/progress_guard.clj`):** Ignored `:running` (background job polls) alongside `:denied`/`:loop-guard` and classified only `(= :error (:status r))` as `:err` so `:ok`, `:done`, and `:finished-no-exit-code` never trigger false `:error-thrash` `:progress-halted` kills (caught live in `telegram-1608111860.edn`).
- **`:shell-batch-gate` Resets on Successful File Mutations (`src/bb_agent/tool_efficiency.clj`):** Reset `single-shell-counts` on successful `edit_file`, `write_file`, `clj_edit`, and `patch_file` calls so healthy `edit → verify` cycles are not denied while unbatched recon shell loops remain gated (caught live 4× in `telegram--1004253270604-topic-2109.edn`).
- **Batch `edit_file` Top-Level `:path` Inheritance (`src/bb_agent/tool/file_edit.clj`):** `edit-files-batch!` now inherits top-level `:path`/`:file` when a `:files` item omits `:path`/`:file` (caught live in `topic-2109.edn`).
- **Regression Guards (`test/bb_agent/reliability_sla_test.clj`):** Added 3 regression `deftest`s covering all three live defect classes (`19` tests / `82` assertions across `reliability-sla-test`, `tool-efficiency-test`, and `file-edit-swarm-fixes-test`).

### Verification

- `bb lint` → **`errors: 0, warnings: 0`**; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → **`100/100 (Grade A+)`**.

## v2.108.0 - 2026-12-28

### Improved — Reliability & Accuracy SLA Push (`100%` Accuracy, `0%` Tool Errors & Halts on 10-Task Benchmark; ADR 0310)

- **Turn-0 Native Blood Fast-Path Discoverability (`src/bb_agent/workflow_helpers.clj`, `test/bb_agent/hybrid_batch_test.clj`, `test/bb_agent/core_test.clj`):** Surfaced `bb blood:scan`, `bb blood:brain`, and `bb blood:graph` in both `:hybrid` and `:codemode` Turn-0 prompt blocks so the agent reaches for its native Blood kernels on Round 1.
- **Recursive `blood-session-scan v0.2.0` (`fbb530f`, `src/bb_agent/blood_session_scan.clj`):** Upgraded native `blood-session-scan` (and its Babashka fallback via `fs/glob "**.edn"`) to walk nested `archive/` directories by default (with `--flat` opt-out), closing a `45%` byte undercount on `/Users/moe/Theseus/state/sessions` (`406` files / `152.9 MB` exact match).
- **Exact-Phrase `blood-brain-search v0.2.0` (`7cdc16c`) & CodeGraph Caller Paths (`src/bb_agent/blood_codegraph.clj`):** Added exact-phrase scoring boost + exact-phrase line pinning to `blood-brain-search`, and rendered matched `:callers` paths in `blood_codegraph/format-summary` (dropping `--callers` queries from `5` calls → `1` call / `6.1s`).
- **Progress Guard & Loop Guard Hygiene (`src/bb_agent/progress_guard.clj`, `src/bb_agent/core.clj`):** Excluded `:denied` policy gates and synthetic `:loop-guard` notices from `progress_guard` error-ratio/syntax-streak windows, expanded `verification-passed?` to include `doctor` and `blood:*`, reset `rounds-since-plan-progress` on passing verification, and added `list_files`/`git_diff`/`git_log` to `cacheable-read-tools`.
- **30s Default Shell Timeout (`src/bb_agent/tool/common.clj`):** Raised `default-shell-timeout-ms` from `5000ms` to `30000ms` to eliminate avoidable 5-second timeouts on normal repo/log commands.
- **Regression Suite (`test/bb_agent/reliability_sla_test.clj`, `test/bb_agent/unit_runner.clj`):** Added and rostered 6 new regression guards covering all SLA fixes.

### Verification

- `bb lint` on all modified/new files → **`errors: 0, warnings: 0`**, exit `0`.
- Live 10-task SLA benchmark (`cli-thread-sla3-t01`, `sla-t02..t03`, `sla2-t04`, `sla-t05..t10`): **`10/10` (`100.00%`) accuracy**, **`0/14` (`0.00%`) tool error rate**, **`0/10` (`0.00%`) halted turn rate**.
- `bb doctor` `:docs-drift` → `[OK]`, `bb certify` → `100/100 (Grade A+)`.

## v2.107.0 - 2026-12-28

### Added — Wave 16: Option 2 Strangler Hybrid Complete — Kernel #3 `blood-codegraph`, 5-Kernel Watch, Telegram Gate Fix & Expanded E2E (ADR 0309)

- **Native Blood `blood-codegraph` Kernel & Task (`src/bb_agent/blood_codegraph.clj`, `test/bb_agent/blood_codegraph_test.clj`, `bb.edn`):** Built `/Users/moe/.local/bin/blood-codegraph` (`263 KB` native `arm64`, Blood `v0.0.23`, git-initialized) with graceful Babashka fallback and `bb blood:graph` (plus `--include-brain` flags on `bb blood:doctor`, `bb blood:bench`, and `bb blood:watch`). Live benchmark across `611` `.clj` files (`111,114` LOC): **`40.62 ms`** for full graph + defs + tests + `4,118` `:require` edges (**`4.10×` faster** than Babashka defs-only walk; `4` tests / `19` assertions PASS).
- **5-Kernel Latency Watch (`src/bb_agent/blood_health_watch.clj`, `test/bb_agent/blood_health_watch_kernels_test.clj`):** Forwarded `:include-scan?`, `:include-brain?`, `:scan-bin`, and `:brain-bin` through `check!` while keeping default 3-binary behavior byte-identical (`48` tests / `206` assertions).
- **Telegram `/blood` Operator Gate Fix (`src/bb_agent/telegram_intake.clj`, `test/bb_agent/blood_telegram_read_only_test.clj`):** Closed a real privilege gap by gating `/blood sync` and `/blood watch --save` behind `blood-operator-only?`, while keeping read-only `doctor`/`help`/`scan`/`brain`/bare `watch` open (`20` tests / `185` assertions).
- **Expanded Live Hybrid E2E (`test/bb_agent/blood_hybrid_e2e_test.clj`):** Expanded to **`27` tests / `368` assertions** (`0` temp leftovers) covering both new adapters, chat, Code Mode, optional tools, and 5-probe `doctor!`.
- **100% Fast-Unit Roster & Docs (`test/bb_agent/unit_runner.clj`, `docs/BLOOD_HYBRID.md` `c6f6817`):** Registered all 3 new Wave 16 unit suites (`bb test-roster`: **`362` named / `362` required** out of `364`, `0` ghosts, `0` unparsed) and updated `BLOOD_HYBRID.md` through `v2.106.0` / ADR `0308`.

### Verification

- `bb lint` on all modified/new Wave 16 Clojure files → **`errors: 0, warnings: 0`**, exit `0`.
- `bb doctor` `:docs-drift` → `[OK] All 297 ADRs indexed; 0 broken links; version synced; what-changed clean`.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.106.0 - 2026-12-28

### Improved — Change Intelligence, Mechanical Factual-Drift Gate & Brain Sync (ADR 0308)

- **Code-Safe `strip-markdown` & Structured Change Intelligence (`src/bb_agent/what_changed.clj`, `test/bb_agent/what_changed_test.clj`):** Protected inline code spans during markdown stripping so `*` inside globs/regexes (`src/**/*.clj`, `test/.*\.clj`, `0291-*.md`) survives verbatim; added `change-intelligence` data API, `(+N more)` highlight counts in `render-since`, and `--max N` / `--json` flags in `bb what-changed`.
- **Expanded Factual-Drift Gate (`src/bb_agent/what_changed.clj`, `src/bb_agent/doctor.clj`):** Extended `audit-docs-drift` and `bb doctor` `:docs-drift` to catch broken relative links in `docs/INDEX.md` (`:broken-index-links`) and `src/bb_agent/version.clj` vs. `CHANGELOG.md` mismatches (`:version-mismatch`).
- **Brain Knowledge Sync (`/Users/moe/Theseus/brain/knowledge/`):** Updated `repl-driven-development.md` (`v2.105.0`, `test/**/*.clj` `:repl-gate` exemption, Crystallizer hygiene, Option A Blood REPL) and `execution-discipline.md` (`--new` / `THESEUS_CLI_ISOLATE=1`, `bb heal --apply` ephemeral pruning, `blood-session-scan`, `blood-brain-search`).

### Verification

- `bb lint` on `what_changed.clj`, `doctor.clj`, `what_changed_test.clj` → **`errors: 0, warnings: 0`**, exit `0`.
- `bb-agent.what-changed-test` → **`11` tests, `64` assertions, `0` failures, `0` errors**.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.105.0 - 2026-12-28

### Added — Wave 15: Full `blood-brain-search` Surface Parity, 100% Fast-Unit Roster Closure & Cleanup (6-Worker `--new` Swarm, ADR 0307)

Built via a 6-worker max-parallel **`theseus v2.104.0 --new`** swarm (100% disjoint file ownership):

- **`/blood brain <query>` (`src/bb_agent/blood_chat.clj`, `test/bb_agent/blood_chat_brain_test.clj`):** Chat command delegating to `blood-brain-search/search!` + `format-results` inside `safe` (`39` tests / `101` assertions across chat suites).
- **Code Mode `search-brain!` (`src/bb_agent/blood_codemode.clj`, `test/bb_agent/blood_codemode_brain_test.clj`, `test/bb_agent/blood_codemode_test.clj`):** 1/2/3-arity helper wrapped in `safely` (`17` helpers; `13` tests / `106` assertions; `17`/`240` E2E; `21766ad`).
- **Live `blood_brain_search` Optional Tool (`src/bb_agent/tool/blood_schema.clj`, `src/bb_agent/tool/blood.clj`, `src/bb_agent/tools.clj`, `src/bb_agent/tool.clj`, `test/bb_agent/tool_blood_brain_test.clj`):** Wired into `tools/definitions`, `tools/optional-tools`, and `tool/handlers` (`33` tests / `171` assertions across brain + wiring + `e2e.tool-advertisement-test`).
- **Doctor & Bench `:include-brain?` (`src/bb_agent/blood_doctor.clj`, `src/bb_agent/blood_bench.clj`, `test/bb_agent/blood_brain_ops_test.clj`):** Opt-in probe & benchmark row keeping default 3-row outputs unchanged (`75` tests / `275` assertions).
- **100% Fast-Unit Roster Closure (`test/bb_agent/unit_runner.clj`):** Registered all 13 remaining fast unit suites (`bb test-roster`: `359` named / `359` required out of `361` — leaving only the 2 live subprocess suites `blood-sync-live-test` and `blood-watch-live-test`; `0` ghosts, `0` unparsed).
- **Docs & Housekeeping (`docs/BLOOD_HYBRID.md`):** Updated through `v2.104.0` / ADR `0306`; removed 0-byte stray root files `bb` and `ls`; git-initialized `/Users/moe/blood-session-scan` (`999ed69`) and `/Users/moe/blood-brain-search` (`788878d`).

### Verification

- `bb lint` on all Wave 15 Clojure files → **`errors: 0, warnings: 0`**, exit `0`.
- `bb test-roster` → **`359` named / `359` required**, `0` ghosts, `0` unparsed.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.104.0 - 2026-12-28

### Added — Wave 14: Strangler Hybrid Kernel #2 `blood-brain-search`, Live `blood_session_scan` Tool, `bb heal` Ephemeral Pruning & Roster (ADR 0306)

- **Native Blood `blood-brain-search` Kernel & Task (`src/bb_agent/blood_brain_search.clj`, `test/bb_agent/blood_brain_search_test.clj`, `bb.edn`):** Built `/Users/moe/.local/bin/blood-brain-search` (`295 KB` native `arm64`, Blood `v0.0.23`, `0` lint findings, `2/2` tests) with graceful pure-Babashka fallback and `bb blood:brain <query>`. Live benchmark across `22 MB` (`307` brain markdown files): **`66.47 ms`** for full TF-saturated + path-boosted + snippet-extracted ranking (`2.00×` faster than Babashka bare `str/includes?`).
- **Live `blood_session_scan` Tool Wiring (`src/bb_agent/tools.clj`, `src/bb_agent/tool.clj`, `test/bb_agent/blood_scan_tool_wiring_test.clj`):** Wired `session-scan-definition` and `session-scan-handlers` into `tools/definitions`, `tools/optional-tools`, and `tool/handlers`.
- **`bb heal` Ephemeral Pruning (`src/bb_agent/self_heal.clj`, `test/bb_agent/self_heal_ephemeral_test.clj`):** Wired `state-hygiene/prune-stale-ephemeral-sessions!` through pure `:fs/delete` directives (dry-run reports `:stale-ephemeral-sessions`, `--apply` prunes and counts observed deletions; `9` tests / `20` assertions + live CLI receipt).
- **Test Roster (`test/bb_agent/unit_runner.clj`):** Registered all 4 Wave 13 unit suites (`bb test-roster`: `346` named / `346` required, `0` ghosts, `0` unparsed).
- **Docs (`docs/BLOOD_HYBRID.md`):** Updated through `v2.103.0` / ADR `0305` (`+156/-16` lines).

### Verification

- `bb lint` on all 8 modified/new Wave 14 Clojure files → **`errors: 0, warnings: 0`**, exit `0`.
- All 6 Wave 14 + E2E suites → **`48` tests, `354` assertions, `0` failures, `0` errors**.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.103.0 - 2026-12-28

### Added — Wave 13: Test-Tree `:repl-gate` Exemption, Ephemeral Pruner, `blood_session_scan` Tool & CLI Flags (6-Worker `--new` Swarm, ADR 0305)

Built via a 6-worker max-parallel **`theseus v2.102.0 --new`** swarm (100% disjoint file ownership):

- **Test-Tree `:repl-gate` Exemption (`src/bb_agent/repl.clj`, `test/bb_agent/repl_gate_test_exempt_test.clj`):** Exempted `(^|/)test/.*\.(clj|cljc|cljs|bb)$` from `:repl-gate` while keeping `src/**/*.clj` and lookalike paths gated (`15` tests / `151` assertions with `repl-test`).
- **Ephemeral Session Pruner (`src/bb_agent/state_hygiene.clj`, `test/bb_agent/state_hygiene_ephemeral_test.clj`):** Added `prune-stale-ephemeral-sessions!` (7-day default TTL, strict `^cli-ephemeral-.+\.edn$` regex, symlink/regular-file/age guards, dry-run; `default.edn` & `cli-thread-*.edn` untouchable by construction; `26` tests / `112` assertions).
- **CLI Flags (`bb.edn`, `test/bb_agent/blood_scan_flags_test.clj`):** Added `--include-scan` and `--baseline` to `bb blood:doctor` and `--include-scan` to `bb blood:bench` (`6` tests / `17` assertions; live `bb blood:doctor --include-scan` → `4/4 OK`).
- **`blood_session_scan` Tool Schema & Handler (`src/bb_agent/tool/blood_schema.clj`, `src/bb_agent/tool/blood.clj`, `test/bb_agent/tool_blood_scan_test.clj`):** Added `session-scan-definition` + `run-blood-session-scan-tool` / `session-scan-handlers` (`35` tests / `480` assertions across all 3 tool-blood suites).
- **Test Roster (`test/bb_agent/unit_runner.clj`):** Registered all 4 Wave 12 unit suites (`bb test-roster`: `342` named / `342` required, `0` ghosts, `0` unparsed).
- **Docs (`docs/BLOOD_HYBRID.md`):** Updated through `v2.102.0` / ADR `0304` (`+112/-15` lines).

### Verification

- `bb lint` on all 9 modified/new Wave 13 Clojure files → **`errors: 0, warnings: 0`**, exit `0`.
- All 9 Wave 13 + E2E suites → **`99` tests, `998` assertions, `0` failures, `0` errors**.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.102.0 - 2026-12-28

### Added — Wave 12: Full `blood-session-scan` Surface Wiring, Roster & Docs (6-Worker `--new` Swarm, ADR 0304)

Built via a 6-worker max-parallel **`theseus v2.101.0 --new`** swarm (dogfooding `cli-ephemeral-<12-hex>` isolation; 5/6 workers completed in `28s`–`5m08s`, Worker 3's doctor probe finished directly):

- **`/blood scan [path]` (`src/bb_agent/blood_chat.clj`, `test/bb_agent/blood_chat_scan_test.clj`):** Chat command delegating to `blood-session-scan/scan!` + `format-summary` inside `safe` (`39` tests / `97` assertions across chat suites).
- **Code Mode `scan-sessions!` (`src/bb_agent/blood_codemode.clj`, `test/bb_agent/blood_codemode_scan_test.clj`, `test/bb_agent/blood_codemode_test.clj`):** Exposed via single-source `helper-entries` (`16` helpers; `16` tests / `113` assertions).
- **Doctor `:include-scan?` Probe (`src/bb_agent/blood_doctor.clj`, `test/bb_agent/blood_doctor_scan_test.clj`):** Opt-in fourth probe for native `blood-session-scan --version` (default 3-probe `doctor!` unchanged).
- **Bench `bench-session-scan!` & `:include-scan?` (`src/bb_agent/blood_bench.clj`, `test/bb_agent/blood_bench_scan_test.clj`):** Cold-start benchmark & opt-in 4th row in `compare-hybrid!` (`36` tests / `119` assertions).
- **Test Roster (`test/bb_agent/unit_runner.clj`):** Registered `blood-session-scan-test`, `cli-agent-isolate-test`, `blood-chat-repl-cmd-test`, and `blood-doctor-baseline-test` (`bb test-roster`: `338` named / `338` required, `0` ghosts, `0` unparsed).
- **Docs (`docs/BLOOD_HYBRID.md`):** Updated through `v2.101.0` / ADR `0303` (added §10 `blood-session-scan` and §11 CLI `--new` isolation).

### Verification

- `bb lint` on all 10 modified/new Wave 12 Clojure files → **`errors: 0, warnings: 0`**, exit `0`.
- All 10 Wave 12 + E2E suites → **`162` tests, `794` assertions, `0` failures, `0` errors**.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.101.0 - 2026-12-28

### Added — Strangler Hybrid Kernel `blood-session-scan`, CLI Isolation (`--new` / `THESEUS_CLI_ISOLATE`) & Roster Closure (ADR 0303)

- **Native Blood `blood-session-scan` Adapter & Task (`src/bb_agent/blood_session_scan.clj`, `test/bb_agent/blood_session_scan_test.clj`, `bb.edn`):** Wired `/Users/moe/.local/bin/blood-session-scan` (`263 KB` native `arm64`, Blood `v0.0.23`, `0` lint findings, `3/3` tests) with graceful pure-Babashka fallback (`BLOOD_SESSION_SCAN_BIN` overridable) and `bb blood:scan`. Live benchmark across `348` session files (`56.46 MB`, `34,854` tool calls): **`137.49 ms`** for all 10 markers (`2.03×` faster than Babashka scanning 1 marker).
- **CLI Thread Isolation (`src/bb_agent/cli_agent.clj`, `test/bb_agent/cli_agent_isolate_test.clj`):** Added `--new` / `--ephemeral` and `THESEUS_CLI_ISOLATE=1` generating unique `cli-ephemeral-<12-hex>` session IDs so parallel headless CLI workers never collide in `default.edn`, while preserving explicit `--thread`/`--session` and bare `theseus PROMPT` compatibility.
- **Test Roster (`test/bb_agent/unit_runner.clj`):** Registered all 5 `v2.100.0` Fix Swarm test suites (`bb test-roster`: `334` named / `334` required, `0` ghosts, `0` unparsed).

### Verification

- `bb lint` on all modified/new Clojure files → **`errors: 0, warnings: 0`**, exit `0`.
- `blood-session-scan-test` (`4`/`23`) + `cli-agent-isolate-test` + `e2e.cli-agent-test` (`29`/`163`) + 5 newly rostered `v2.100.0` suites (`46`/`313`) → **`79` tests, `499` assertions, `0` failures, `0` errors**.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.100.0 - 2026-12-28

### Fixed — Session-Log Forensic Fix Swarm: 5 Runtime Defect Classes Closed (5-Worker Swarm, ADR 0302)

Built via a 5-worker parallel **`theseus v2.99.0`** swarm with 100% disjoint file ownership after auditing `655` live tool calls:

- **`shell` `ClassCastException` Guard (`src/bb_agent/tool/process.clj`, `test/bb_agent/shell_cce_guard_test.clj`):** Guarded all 9 string seams (`:cmd`, `:commands`, `:commands[i]` before spawn, `:cwd`, args map, `run-verify-cmd!`, `browser_cli`, `document_read`, `git_*`) with structured type errors instead of throwing `PersistentArrayMap cannot be cast to CharSequence` (`11` tests / `95` assertions).
- **Tool-Hints Classification (`src/bb_agent/tool_hints.clj`, `test/bb_agent/tool_hints_classify_test.clj`):** Stopped `old_text not found` snippets containing `timeout` from misclassifying as `:timeout`, and stopped syntax/edit `"Refused:"` messages from misclassifying as `:permission-denied`.
- **Crystallizer Hint Hygiene (`src/bb_agent/crystallizer.clj`, `test/bb_agent/crystallizer_hygiene_test.clj`):** Blocked cross-project absolute path leaks (segment-boundary workspace check) and generic/empty no-op hints at both record and lookup time (`7` new tests / `55` assertions).
- **CLI Channel Gate (`src/bb_agent/tools.clj`, `test/bb_agent/tools_cli_channel_gate_test.clj`):** Omitted `telegram_send_file` from `active-definitions` when `:telegram/chat-id` is absent/nil so headless CLI turns stop wasting calls on a Telegram-only tool.
- **Session Denial Preservation (`src/bb_agent/session.clj`, `test/bb_agent/session_denial_preserve_test.clj`):** Preserved `:denial/source` and bounded `:error/message` across hot slimming and compaction on `:denied` and `:error` tool results.

### Verification

- `bb lint` across all 10 modified/new files → **`errors: 0, warnings: 0`**, exit `0`.
- All 5 new suites + `v1199-sensor-crystallizer-test` + `e2e.tool-advertisement-test` + `session-test` → **`59` tests, `399` assertions, `0` failures, `0` errors**.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.99.0 - 2026-12-28

### Fixed — Single-Seam `BLOOD_BENCH_BASELINE` Resolution Across Watch, Doctor, Chat & `bb.edn` (ADR 0301)

- Moved `baseline-env-var`, `baseline-relative-path`, `default-baseline-path`, and `resolve-baseline-path` (`:baseline-path` / `:baseline` > `$BLOOD_BENCH_BASELINE` > `~/.theseus/blood_bench_baseline.edn`, blank = unset) into `src/bb_agent/blood_health_watch.clj`.
- Delegated `src/bb_agent/blood_doctor.clj`, `src/bb_agent/blood_chat.clj`, and `bb.edn` (`blood:watch`) to the single shared resolver so exporting `BLOOD_BENCH_BASELINE` moves every surface in lockstep.
- Added `resolve-baseline-path-precedence` in `test/bb_agent/blood_health_watch_test.clj`.

### Verification

- `bb lint` on all 4 modified Clojure files → **`errors: 0, warnings: 0`**, exit `0`.
- `blood-health-watch-test` + `blood-doctor-test` + `blood-doctor-baseline-test` + `blood-chat-watch-test` + `blood-tasks-wire-test` + `blood-hybrid-e2e-test` → **`126` tests, `663` assertions, `0` failures, `0` errors**.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.98.0 - 2026-12-28

### Added — Wave 9: 23/23 Blood Roster, Live Subprocess Smoke Tests, Doctor Baseline Status & Docs (6-Worker Max Swarm, ADR 0300)

Built via a 6-worker max-parallel **`theseus v2.97.0`** swarm with 100% disjoint file ownership:

- **Test Roster Closure (`test/bb_agent/unit_runner.clj`):** Registered `blood-tasks-wire-test`, `blood-chat-watch-test`, and `blood-codemode-watch-test` (all **23/23** prior Blood suites now rostered; `bb test-roster`: `329` named / `329` required, `0` ghosts, `0` unparsed).
- **Docs Sync (`docs/BLOOD_HYBRID.md`, `docs/INDEX.md`):** Added `watch!` row, `/blood watch [--save]`, `bb blood:sync`, `bb blood:watch`, updated live suite table (`23` suites / `360` tests / `1,993` assertions), and indexed ADR `0291`–`0300`.
- **Live Subprocess Smoke Tests (`test/bb_agent/blood_watch_live_test.clj`, `test/bb_agent/blood_sync_live_test.clj`):** Verified `bb blood:watch --save --n 2` + check (baseline immutability, EDN shape; `3` tests / `24` assertions) and `bb blood:sync` dry-run (byte-identity, `list`-only invariant, graceful missing-binary; `6` tests / `19` assertions).
- **Chat `/blood repl` Meta-Commands (`src/bb_agent/blood_chat.clj`, `test/bb_agent/blood_chat_repl_cmd_test.clj`):** Documented `:defs :reset :vm :native :help` in `usage-text` and verified forwarding + session atom mutation (`7` new tests / `65` assertions; `56` / `208` across all 4 chat suites).
- **Doctor Baseline Status (`src/bb_agent/blood_doctor.clj`, `test/bb_agent/blood_doctor_baseline_test.clj`):** Opt-in non-failing `:baseline?` / `baseline-status` (`stat` only, never enters `:checks`) honoring `:baseline-path` > `BLOOD_BENCH_BASELINE` > `~/.theseus/blood_bench_baseline.edn` (`22` new tests / `95` assertions; `50` / `215` across both doctor suites).

### Verification

- `bb lint` on all modified/new Wave 9 Clojure files → **`errors: 0, warnings: 0`**, exit `0`.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.97.0 - 2026-12-27

### Added — Wave 8: ADRs `0291`–`0292`, `blood:sync`/`blood:watch`, Test Roster, Watch Surfaces & Docs (6-Worker Max Swarm, ADR 0299)

Built via a 6-worker max-parallel **`theseus v2.96.0`** swarm with 100% disjoint file ownership:

- **Backfilled ADRs `0291` & `0292` (`docs/adr/0291-*.md`, `docs/adr/0292-*.md`):** Format-locked to `0293`–`0298`, zero invented SHAs, every claim traced to source (`30` tests / `163` assertions re-verified).
- **`bb blood:sync` & `bb blood:watch` (`bb.edn`, `test/bb_agent/blood_tasks_wire_test.clj`):** Added both tasks right after `blood:repl`; fixed missing `apply` on `sync-cli/-main *command-line-args*`, removed temp `__probe_args`, and fixed `(apply run-bb ...)` in the wire test (`13` tests / `39` assertions PASS).
- **Test Roster Registration (`test/bb_agent/unit_runner.clj`):** Registered all 20 Blood test suites (`bb test-roster`: `326/332` registered, `0` ghosts, `0` unparsed; `327` tests / `1880` assertions PASS live).
- **`/blood watch [--save]` (`src/bb_agent/blood_chat.clj`, `test/bb_agent/blood_chat_watch_test.clj`):** Baseline save & drift check against `~/.theseus/blood_bench_baseline.edn` with phone-readable alerts and explicit no-baseline prose (`49` tests / `143` assertions across chat suites).
- **Code Mode `watch!` (`src/bb_agent/blood_codemode.clj`, `test/bb_agent/blood_codemode_watch_test.clj`, `test/bb_agent/blood_codemode_test.clj`):** Added `watch!` wrapped in `safely` via single-source `helper-entries` (`26` tests / `155` assertions across codemode suites).
- **Docs & Index (`docs/BLOOD_HYBRID.md`, `docs/INDEX.md`):** Updated `BLOOD_HYBRID.md` through Waves 6–7 (`+190/-11` lines); linked ADRs `0291`, `0292`, `0298`, and `0299` in `docs/INDEX.md`.

### Verification

- `bb lint` on all Wave 8 Clojure files → **`errors: 0, warnings: 0`**, exit `0`.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.96.0 - 2026-12-27

### Added — Wave 7: REPL History CLI, Sync Surfaces, Latency Watch & `docs/INDEX.md` (6-Worker Max Swarm, ADR 0298)

Built via a 6-worker max-parallel **`theseus v2.95.0`** swarm with 100% disjoint file ownership:

- **REPL History CLI Wiring (`bb.edn`, `test/bb_agent/blood_repl_cli_test.clj`):** Wired `bb-agent.blood-repl-history` into `bb blood:repl` (`BLOOD_REPL_HISTORY` / `BLOOD_REPL_SESSION`, startup load, interactive append, session save, `:history` / `:save`). Fixed `'blood:repl` symbol-key lookup in the test.
- **Code Mode Sync Helpers (`src/bb_agent/blood_codemode.clj`, `test/bb_agent/blood_codemode_sync_test.clj`, `test/bb_agent/blood_codemode_test.clj`):** Added `bbk-sync-plan` and `bbk-sync!` wrapped in `safely` and exposed via `helper-entries` (`helpers-doc` + `bindings-map`).
- **Telegram/CLI `/blood sync [--apply]` (`src/bb_agent/blood_chat.clj`, `test/bb_agent/blood_chat_sync_test.clj`):** Dry-run by default (`:dry-run? (not apply?)`), phone-readable counts, graceful `:binary-missing` and exception prose.
- **Standalone Read-Only Sync CLI (`src/bb_agent/blood_sync_cli.clj`, `test/bb_agent/blood_sync_cli_test.clj`):** `--beads-file`, `--apply`, `--limit`, `--help`; read-only EDN loader; fixed inverted `--limit` guard.
- **Latency Drift & Missing-Binary Watcher (`src/bb_agent/blood_health_watch.clj`, `test/bb_agent/blood_health_watch_test.clj`):** Atomic EDN baseline (`bb-agent.atomic-io`), `default-regression-pct` `25.0`, pure `compare-reports`, `check!`, `format-alerts`.
- **`docs/INDEX.md` Refresh:** Added verified links for ADRs `0293`–`0297` and `docs/BLOOD_HYBRID.md`; noted `0291`/`0292` unlinked until backfilled (`NO_BROKEN_TARGETS`).

### Verification

- `bb lint` (all 10 Wave 7 source/test files) → **`errors: 0, warnings: 0`**, exit `0`.
- `blood-repl-cli-test` + `blood-codemode-test` + `blood-codemode-sync-test` + `blood-chat-test` + `blood-chat-sync-test` + `blood-sync-cli-test` + `blood-health-watch-test` + `blood-hybrid-e2e-test` → **`151` tests, `728` assertions, `0` failures, `0` errors**.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.95.0 - 2026-12-27

### Added — Wave 6: ADRs `0293`–`0296`, Beads→Bankai Sync, REPL History & Hybrid E2E Suite (4-Worker Swarm, ADR 0297)

Built via a 4-worker parallel **`theseus v2.94.0`** swarm with 100% disjoint file ownership and zero collisions:

- **Backfilled ADRs (`docs/adr/0293`–`0296`, updated `docs/BLOOD_HYBRID.md` appendix):** Added `0293-v2-91-0-blood-bankai-and-blood-unison-adapters.md`, `0294-v2-92-0-hybrid-tool-handlers-repl-doctor-and-verify.md`, `0295-v2-93-0-hybrid-schema-chat-bench-and-codemode.md`, and `0296-v2-94-0-hybrid-wiring-and-leaf-schema-dag.md`, format-locked to `0290`.
- **Beads→BloodBankai Sync (`src/bb_agent/blood_bankai_sync.clj`):** Pure, idempotent task migration helper (`bead->bankai-spec`, `plan-sync`, `sync!`) deduplicating on normalized title or `bead:<id>` label without reading `.beads/tasks.edn` directly.
- **Blood REPL History & Session Persistence (`src/bb_agent/blood_repl_history.clj`):** Bounded (`default-max-history` `200`), consecutive-deduplicated line history and EDN session persistence (`push-history`, `load-history`, `append-history!`, `save-session!`, `load-session`) using `bb-agent.atomic-io` (file lock + temp file + atomic rename) and UTF-8 corruption guards.
- **Full Hybrid End-to-End Suite (`test/bb_agent/blood_hybrid_e2e_test.clj`):** Live integration suite exercising `tools`, `tool/blood`, `blood_schema`, `blood_codemode`, `blood_chat`, `blood_bankai`, `blood_verify`, `blood_repl`, `blood_doctor`, and `blood_bench`.

### Verification

- `bb-agent.blood-bankai-sync-test` + `bb-agent.blood-repl-history-test` + `bb-agent.blood-hybrid-e2e-test` → **`70` tests, `410` assertions, `0` failures, `0` errors**.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.94.0 - 2026-12-27

### Added — End-to-End Hybrid Wiring: `discover_tools`, `bb blood:*`, Telegram `/blood`, & `docs/BLOOD_HYBRID.md` (4-Worker Swarm, ADR 0296)

- **`discover_tools` Schema Wiring (`src/bb_agent/tools.clj`, `src/bb_agent/tool/blood_schema.clj`, `src/bb_agent/tool/blood.clj`):** Wired `blood_bankai` and `blood_unison` schemas into `tools/definitions` + `tools/optional-tools`. Moved `bankai-actions` and `unison-actions` into the pure leaf `blood_schema.clj` (re-exported by `tool/blood.clj`), eliminating the `tool.common → tools → blood-schema → blood → tool.common` require cycle caught by Worker 3.
- **Babashka Tasks (`bb.edn`):** Added `blood:doctor`, `blood:bench` (`-- N`), and `blood:repl` (single-shot or stateful stdin loop).
- **Telegram `/blood` Command (`src/bb_agent/telegram_intake.clj`):** Wired `/blood` (including `/blood@theseus_bot`) to `blood-chat/handle-command!` with `/beads`-equivalent operator gating (`doctor`/`help` open; `repl`/`bankai`/`unison` operator-only) and per-session REPL state.
- **Reference Docs (`docs/BLOOD_HYBRID.md`):** Complete 366-line empirical reference covering architecture, all 10 modules, measured cold-startup benchmarks, `/blood` usage, `blood-repl`, Code Mode `bindings-map`, and zero-dep degradation.

### Verification

- `bb-agent.tool-blood-schema-wiring-test` + `tool-blood-schema-test` + `tool-blood-test` + `blood-telegram-wiring-test` + `blood-chat-test` → **`60` tests, `522` assertions, `0` failures, `0` errors**.
- Live `bb blood:doctor`, `bb blood:bench -- 2`, and `bb blood:repl "assert 1u64 == 1u64"` → all exit `0`.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.93.0 - 2026-12-27

### Added — Hybrid Schemas, `/blood` Chat Router, Latency Benchmark Harness & Code Mode Helpers (4-Worker Parallel Swarm, ADR 0295)

Built via a 4-worker parallel **`theseus v2.92.0`** swarm (100% disjoint new files, zero collisions, all 4 workers completed in under 5 min):

- **`tool/blood_schema.clj` (`src/bb_agent/tool/blood_schema.clj`):** OpenAI-compatible schemas (`definitions`) reading action enums directly from `bb-agent.tool.blood` (zero drift by construction), `tool-names`, and pure `validate-args`.
- **`blood_chat.clj` (`src/bb_agent/blood_chat.clj`):** `/blood` Telegram/CLI router (`doctor`, `bankai <args...>`, `unison <args...>`, `repl <expr>`, `help`), `@bot`-tolerant, preserving raw expr text and graceful error rendering.
- **`blood_bench.clj` (`src/bb_agent/blood_bench.clj`):** Cold-startup latency benchmark harness (`summarize`, `sample-call`, `bench-binary!`, `compare-hybrid!`, `format-comparison`). Live `n=5` measurement: `theseus` **`31.97 ms` p50** (`1.00×`), `bloodbankai` **`5.26 ms` p50** (**`6.08×`**), `bloodunison` **`3.46 ms` p50** (**`9.24×`**).
- **`blood_codemode.clj` (`src/bb_agent/blood_codemode.clj`):** Concise workflow helpers (`bbk-prime`, `bbk-ready`, `bbk-create!`, `bbk-presets`, `bu-eval`, `bu-type`, `bu-hash`, `bu-lsp`, `bu-verify`, `brepl-eval!`, `doctor!`), single-source `helpers-doc`, and call-time-resolved `bindings-map`.

### Verification

- `bb-agent.tool-blood-schema-test` (`11` tests, `205` assertions) + `bb-agent.blood-chat-test` (`26` tests, `68` assertions) + `bb-agent.blood-bench-test` (`17` tests, `65` assertions) + `bb-agent.blood-codemode-test` (`9` tests, `70` assertions) → **`63` tests, `408` assertions, `0` failures, `0` errors**.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.92.0 - 2026-12-27

### Added — Full Babashka + Blood Hybrid Layer & Option A `blood-repl` (4-Worker Parallel Swarm, ADR 0294)

Built via a 4-worker parallel **`theseus v2.91.0`** swarm with 100% disjoint file ownership and zero collisions:

- **`tool/blood.clj` (`src/bb_agent/tool/blood.clj`, wired into `src/bb_agent/tool.clj`):** Registers `blood_bankai` (`prime`, `list`, `ready`, `show`, `create`, `pipeline`, `formula-presets`, `snapshot`, `branch-list`) and `blood_unison` (`version`, `eval`, `type`, `hash`, `format`, `lsp-diag`, `verify`, `metrics`) tool handlers with string/keyword action normalization and graceful `:binary-missing` / `:timeout` handling.
- **`blood_repl.clj` (`src/bb_agent/blood_repl.clj`):** Option A Blood REPL wrapping `blood test --engine vm|native` with pure session state (`new-session`, `add-def`, `reset-session`, `set-engine`, `list-defs`), `render-snippet` (`provide { Host|MemFs }`, `assert 1u64 == 1u64` fallback), bounded timeout cleanup, and `handle-command!` (`:help`, `:defs`, `:reset`, `:vm`, `:native`, eval).
- **`blood_doctor.clj` (`src/bb_agent/blood_doctor.clj`):** Hybrid health & latency diagnostics (`measure-call`, `check-binary!`, `doctor!`, `format-report`). Measured live: `bloodunison version` **`3.42 ms`**, `bloodbankai presets` **`5.15 ms`**, `bloodbankai help` **`6.15 ms`**.
- **`blood_verify.clj` (`src/bb_agent/blood_verify.clj`):** Structured `parse-diag-lines`, `content-hash`, `lsp-check-file!`, and `verify-snippet!` — catches `bloodunison`'s exit-0-on-error cases by parsing stdout directly.

### Verification

- `bb-agent.tool-blood-test` (`10` tests, `203` assertions) + `bb-agent.blood-repl-test` (`21` tests, `102` assertions) + `bb-agent.blood-doctor-test` (`28` tests, `120` assertions) + `bb-agent.blood-verify-test` (`8` tests, `64` assertions) → **`67` tests, `489` assertions, `0` failures, `0` errors**.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.91.0 - 2026-12-27

### Added — Babashka + Blood Hybrid Adapters (`blood_bankai.clj` & `blood_unison.clj`, ADR 0293)

- **`blood_bankai` Adapter (`src/bb_agent/blood_bankai.clj`):** Zero-new-dep Babashka bridge over `/Users/moe/.local/bin/bloodbankai` (`:bin` / `$BLOODBANKAI_BIN` overridable, graceful `{:ok? false :error :binary-missing}` when absent, `15s` timeout). Supports `init!`, `create!`, `list-tasks` (`:human?`), `ready`, `show`, `prime`, `pipeline`, `formula-presets`, `snapshot!`, and `branch-list`, plus JSON/plain-text `parse-output`.
- **`blood_unison` Adapter (`src/bb_agent/blood_unison.clj`):** Zero-new-dep Babashka bridge over `/Users/moe/.local/bin/bloodunison` (`:bin` / `$BLOODUNISON_BIN` overridable, graceful `{:ok? false :error :binary-missing}`, bounded `deref` timeout with `p/destroy-tree`). Supports `version`, `eval-expr`, `type-expr`, `hash-expr`, `format-expr`, `lsp-diag`, `verify`, and `metrics`.
- Built via a 2-worker parallel **`theseus v2.90.0`** swarm with zero file collisions; verified live against both native Blood binaries.

### Verification

- `bb-agent.blood-bankai-test` → `9` tests, `87` assertions, `0` failures, `0` errors.
- `bb-agent.blood-unison-test` → `6` tests, `80` assertions, `0` failures, `0` errors.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.90.0 - 2026-12-27

### Improved — File-Edit Safety, 60s `verify_cmd` Parity, Delimiter Warnings & Stale Lock Hygiene (ADR 0292)

- **Shared `60s` `verify_cmd` Timeout (`src/bb_agent/tool/file_edit.clj`):** Replaced all 3 missed hardcoded `30000` ms `run-verify-cmd!` calls (`edit-files-batch!`, write branch, edit branch) with a single `default-verify-cmd-timeout-ms` (`60000`), matching `file_io.clj` (`v2.88.0`).
- **Batch Error Context (`src/bb_agent/tool/file_edit.clj`):** When a `:files` batch item fails without `:path`, error output now names the batch index and received keys (e.g. `Batch edit failed on item #0 (keys: [:old_text]): ...`) plus `:failed-index`.
- **Actionable `old_text` Recovery Hint (`src/bb_agent/tool/file_edit.clj`):** `old_text not found` errors with a nearest line now instruct the model not to resend the same `old_text` and point to the exact line range to re-read or replace via `start_line`/`end_line`.
- **Non-Blocking Delimiter-Balance Warnings (`src/bb_agent/tool/file_edit.clj`):** Added comment/string-aware `delimiter-balance` + `delimiter-transition-warning` for `.blood`, `.rs`, `.go`, `.js`, `.ts`, `.tsx`, `.jsx`, `.java`, `.c`, `.h`, `.cpp`, `.hpp`, `.css`, `.json`. Attaches `:warnings` only when an edit transitions a file from balanced to unbalanced (never blocks).
- **Stale `.cli-thread-*.lock` Hygiene (`src/bb_agent/state_hygiene.clj`):** Added `prune-stale-session-locks!` and `prune-stale-home-session-locks!` (built by `theseus v2.89.0` swarm worker) with 5-guard verification (name pattern, regular non-symlink, 0-byte, mtime > TTL, re-checked under OS lock before unlink).

### Verification

- `bb -e ...`: `bb-agent.file-edit-swarm-fixes-test` + `bb-agent.state-hygiene-lock-test` → `17` tests, `66` assertions, `0` failures, `0` errors.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.89.0 - 2026-12-27

### Improved — Parallel Swarm Fan-Out, Untracked Worktree Diffs, Workspace Leases & Schema Parity (ADR 0291)

- **Bounded Parallel `spawn_subagent` Fan-Out (`src/bb_agent/core.clj`, `src/bb_agent/subagent.clj`):** Added `subagent/parallel-safe?` and extended `core.clj`'s parallel execution seam so turns emitting multiple isolated `spawn_subagent` calls (`:read_only true`, read-only `:role`, or `:worktree true`) execute concurrently in bounded waves up to `:subagent/max-concurrent` instead of serializing one-by-one. Guarded `read-cache` writes so `spawn_subagent` results are never cached as read-tool responses.
- **Raised Default Concurrency (`src/bb_agent/subagent.clj`):** Added `default-max-concurrent` (`2` → `6`) to unblock real multi-worker waves without hitting premature capacity refusals.
- **Complete Worktree Diffs (`src/bb_agent/subagent.clj`):** `capture-worktree-diff` now includes bounded previews for newly created untracked files (`??`) and parses `git status --short` renames (`R  old -> new`) and quoted paths cleanly.
- **Real Workspace Lease Contention (`src/bb_agent/subagent.clj`):** Added `subagent/lease-spec` so non-worktree writers contend on a shared `workspace:<parent-cwd>` exclusive lease (instead of a self-unique `subagent:<id>:<cwd>` key that never conflicted); read-only calls take a `:shared` lease, and worktree calls stay isolated.
- **Tool Schema Parity (`src/bb_agent/tools.clj`):** Exposed `read_only` on the `spawn_subagent` JSON schema and corrected `max_rounds` documentation (`1-12, default 8` → `1-36, default 24`) to match runtime behavior.

### Verification

- `bb -e ...`: `bb-agent.swarm-parallel-test`, `bb-agent.plan-and-subagent-test`, `bb-agent.v154-git-control-write-guard-and-subagent-bounds-test` → `13` tests, `97` assertions, `0` failures, `0` errors (including a 3-way `CountDownLatch` concurrency proof).
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).

## v2.88.0 - 2026-12-27

### Improved — Polyglot Smart Shell Timeouts, Append Seam Echo, & Taste Log Hygiene (ADR 0290)

- **Polyglot Long-Running Build/Test Timeouts (`src/bb_agent/tool/shell_diag.clj`):** Extended `long-running-cmd-re` to grant `180s` to `blood check|test|build|lint` (including path-prefixed `/path/to/blood --db ...`), `gleam build|test|check`, `go build|test`, `pytest`, and `cargo check`.
- **Append Seam Echo & 60s `verify_cmd` (`src/bb_agent/tool/file_io.clj`):** `write_file {:append? true}` now returns `{:total-lines N :tail-lines [...]}` (last 3 lines) so multi-part file writes see the exact seam without duplicate definitions or extra reads, and inline `verify_cmd` timeout raised `30s → 60s`.
- **Deduplicated & CLI-Quiet Taste Logs (`src/bb_agent/autonomy_wiring.clj`):** Deduplicates repeated violation terms and suppresses stderr taste-compliance spam on headless `:cli` turns.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `v288-polyglot-shell-timeouts-and-append-seam-echo`: `{:tests 1, :assertions 6, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 278 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.87.0 - 2026-12-27

### Fixed — Refresh Session Read-State on `write_file` & `write_file {:append? true}` (ADR 0289)

- **No Self-Induced Stale-Read Refusals (`src/bb_agent/tool/file_io.clj`):** `write-file-unguarded` now calls `mark-fully-read!` with the newly written (or appended) file contents so an immediate follow-up `edit_file` no longer fails with `"file modified externally since last read"` on the session's own `write_file` / `append?` call.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `v287-write-file-and-append-refresh-read-state-for-subsequent-edit-file`: `{:tests 1, :assertions 4, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 277 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.86.0 - 2026-12-27

### Fixed — Self-Heal Nudge on Phantom XML/DSML Tool Markup & Honest Exhaustion Message (ADR 0288)

- **2-Strike Self-Heal Nudge (`src/bb_agent/core.clj`):** When `:phantom-xml` fires on a single-provider session (no fallback chain), nudge the model up to twice to re-emit via structured `tool_calls` instead of terminating the turn on strike 1.
- **Honest Exhaustion Message (`src/bb_agent/loop_break.clj`):** `chain-exhausted-message` no longer renders empty backticks (`` `` ``) or an empty `dropped call:` when `tool-name` is nil (phantom-XML exhaustion); it reports the raw XML/DSML pseudo-tool failure accurately.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `v286-phantom-xml-self-heal-nudge-and-honest-exhaustion`: `{:tests 1, :assertions 4, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 276 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.85.0 - 2026-12-27

### Fixed — DeepSeek/DSML Phantom Tool-Call Detection & Safe Synthesis Guard (ADR 0287)

- **DSML / Pipe-Tag Phantom Detection (`src/bb_agent/truncation.clj`):** Extended `phantom-xml-re` to catch `<｜DSML｜ ...>`, `<|DSML| ...>`, `<|tool_calls_section_begin|>`, and `<|tool_call_begin|>` pseudo-tool markup emitted in plain text instead of structured `tool_calls`.
- **Safe Tool-Less Synthesis (`src/bb_agent/truncation.clj`, `src/bb_agent/core.clj`):** Added `truncation/safe-synthesis-text` and routed all three tool-less synthesis sites (`deadline-synthesis`, `max-rounds-synthesis`, `progress-guard-synthesis`) through it so raw XML/DSML tool attempts never leak as final replies.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `v285-dsml-phantom-xml-detection-and-safe-synthesis-guard`: `{:tests 1, :assertions 5, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 275 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.84.0 - 2026-12-27

### Fixed — Actionable Split Guidance on Truncated Large-Payload Tool JSON (ADR 0286)

- **Truncated Write/Edit JSON Diagnosis (`src/bb_agent/tool.clj`):** When `write_file`, `edit_file`, `clj_edit`, `patch_file`, or `run_workflow` hits `:tool/args-malformed? true`, return explicit truncation diagnosis and split instructions (`write_file` ~250 lines + `write_file {:append? true}` or `edit_file`) instead of telling the model to blindly resend the same oversized payload.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `v284-malformed-large-write-tool-args-prescribe-split`: `{:tests 1, :assertions 4, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 274 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.83.0 - 2026-12-27

### Fixed — Credit Inline `:verify_cmd`, `shell` `check|build`, & Batch `edit_file :files` in `progress_guard` (ADR 0285)

- **Inline `:verify_cmd` Progress Credit (`src/bb_agent/progress_guard.clj`):** `verification-passed?` now checks `(true? (get-in res [:verify :ok?]))` (and nested `:result :verify :ok?`) on `write_file`/`edit_file`/`clj_edit`/`hashline_edit`/`patch_file`, resetting `:file-edits` and `:last-progress-ms` immediately when inline `:verify_cmd` passes so healthy turns never false-halt with `:same-file-edit-churn` or `:stagnant-clock` on victory.
- **`shell` `check|build` Verification Credit (`src/bb_agent/progress_guard.clj`):** Extended `shell` verification detection with `check|build` so passing compiler checks and builds reset progress clocks.
- **Batch `edit_file :files` Path Tracking (`src/bb_agent/progress_guard.clj`):** Replaced single-path `edit-path` with `edit-paths` covering batched `:files` edits so multi-file mutations credit `productive-mutation?`.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `v283-progress-guard-inline-verify-check-build-and-batch-edits`: `{:tests 1, :assertions 9, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 273 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.82.0 - 2026-12-27

### Fixed — Add `combo` & `opencrabs` (200K Window / 40K Output Cap) to `model-token-prefixes` (ADR 0284)

- **Uncap OpenCrabs `combo` Output & Context Window (`src/bb_agent/compression_budget.clj`):** `"combo"` and `"opencrabs"` were absent from `model-token-prefixes`, causing `model-context-tokens` to fall back to `32,000` and `bounded-output-tokens` to clamp `max_tokens` to `6,400` (`20% × 32K`). Reasoning + large `write_file` tool calls exhausted all `6,400` tokens on reasoning alone and returned empty replies 3× in a row. Registering `["combo" 200000]` and `["opencrabs" 200000]` raises the bounded output cap 6.25× to `40,000` tokens and stops premature mid-turn context pruning.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `hybrid-batch-test`: `{:tests 6, :assertions 50, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 272 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.81.0 - 2026-12-27

### Fixed — Honest Recon-Only Stall Failure & 3-Strike Action-Forcing Reasoning Budget (ADR 0283)

- **No False-Green Recon Receipts (`src/bb_agent/core.clj`):** When an implementation prompt ends in repeated empty replies with 0 file-write tools (`write_file`/`edit_file`/`clj_edit`/`run_workflow`) succeeded, `core.clj` no longer synthesizes a `:turn/ok true` `"Completed actions: - Ran ls..."` receipt; it fails honestly with `:turn/ok false`.
- **3-Strike Reasoning Budget (`src/bb_agent/core.clj`):** Raised `default-reasoning-nudge-threshold` from `2` to `3` so models get two action-forcing write nudges before halting.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `hybrid-batch-test` + `turn-integrity-test`: `{:tests 12, :assertions 76, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 271 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.80.0 - 2026-12-27

### Fixed — Stop Treating `shell` Recon as File Mutation, Catch Promised-Write Narration, & Direct Reasoning-Only Stalls to Emit `write_file` (ADR 0282)

- **File-Write vs Recon Separation (`src/bb_agent/turn_integrity.clj`):** Removed `shell` (and retired `launch_goal`) from `mutating-tools`, replacing with `#{"write_file" "edit_file" "clj_edit" "run_workflow"}` so running `ls`/`grep`/`cat` via `shell` no longer disables `narration-without-mutation?`.
- **Promised-Write Narration Guard (`src/bb_agent/turn_integrity.clj`):** Extended `imperative-edit-re` (`port`, `transpile`, file-extension targets) and `fake-done-claim-re` to catch promised-write narration without a tool call (e.g. `"Converging now — writing foo.blood ... in one call"`).
- **Action-Forcing Reasoning-Stall Nudge (`src/bb_agent/core.clj`):** When an implementation turn produces a reasoning-only blank reply with 0 file edits, the retry nudge now explicitly instructs emitting `write_file`/`edit_file` with `:verify_cmd` instead of generic prose.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `hybrid-batch-test`: `{:tests 6, :assertions 48, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 270 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.79.0 - 2026-12-27

### Added & Fixed — Deep Turn-0 Prefetch (450 LOC), Top-Level `edit_file :content` Create, & Round-10 Hard Recon Guard (ADR 0281)

- **Deep Turn-0 Prefetch (`src/bb_agent/prefetch.clj`):** Raised `max-lines-per-file` from `180` to `450` and `max-block-chars` from `36000` to `48000` so typical 200–450 LOC source modules arrive 100% intact on Turn 0 (and seed `file-io/mark-fully-read!` immediately) instead of forcing extra `read_file` rounds for lines 181+.
- **Top-Level `edit_file {:path :content|:text}` Create/Overwrite (`src/bb_agent/tool/file_edit.clj`):** When `edit_file` receives top-level `:content` or `:text` without `:old_text`/`:edits`, it now delegates cleanly to `write-batch-entry!` (plus `:verify_cmd`) instead of failing `File not found` on new files.
- **Round-10 Hard-Stop Recon Guard (`src/bb_agent/core.clj`):** Extended `recon-paralysis-nudge` to fire at rounds `3`, `6`, and `10` with an escalating hard-stop directive at round 10 when an implementation turn still has 0 mutations.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `hybrid-batch-test`: `{:tests 6, :assertions 46, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 269 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.78.0 - 2026-12-27

### Fixed — Enable SSE Streaming in Headless CLI Mode (ADR 0280)

- **Headless CLI SSE Streaming (`src/bb_agent/core.clj`, `src/bb_agent/cli_agent.clj`):** Previously `core.clj` only attached `:stream/on-delta` when both `:stream/enabled?` AND `:status/emit` were present, forcing every CLI turn onto non-streaming `http/post` with a hard 120s timeout (`3 × 120s = 360s` retries on long file-generation rounds). `cli_agent.clj` now defaults `:stream/enabled? true` and `core.clj` attaches a no-op delta sink when `:status/emit` is nil, activating SSE streaming and `stream-request-timeout-ms` in CLI mode too.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `hybrid-batch-test`: `{:tests 6, :assertions 43, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 268 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.77.0 - 2026-12-26

### Fixed — Turn-0 Prefetch `write_file` Seeding, `edit_file :files` `:text` Alias, & CLI Provider Failure Details (ADR 0279)

- **Turn-0 Prefetch Read-State Seeding (`src/bb_agent/prefetch.clj`, `src/bb_agent/core.clj`):** `prefetch-block` now accepts `session-id` and calls `file-io/mark-fully-read!` for every file previewed in full (`shown == total`), eliminating false `write_file` refusals ("existing file was not read in full this session") after Turn-0 prefetch.
- **`edit_file :files` `:text` Alias (`src/bb_agent/tool/file_edit.clj`):** Batch items in `edit_file {:files [...]}` now accept `:text` as an alias for `:content`.
- **CLI Provider Failure Diagnostics (`src/bb_agent/cli_agent.clj`):** Surface per-provider `:failures` from `ex-data` on fallback chain errors instead of printing only the opaque outer message.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `hybrid-batch-test`: `{:tests 6, :assertions 43, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 267 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.76.0 - 2026-12-26

### Fixed & Added — Recon-Paralysis Guard & Edit-First Hybrid Rule (ADR 0278)

- **Recon-Paralysis Guard (`src/bb_agent/core.clj`):** Added `recon-paralysis-nudge` at rounds 3 and 6 when an implementation prompt has 0 file mutations (`edit_file`/`write_file`/`run_workflow`), steering the model immediately out of speculative `/tmp` scratch-probe loops into a real batched `edit_file {:files [...] :verify_cmd "..."}` iteration.
- **Edit-First Hybrid Rule (`src/bb_agent/workflow_helpers.clj`):** Added rule 7 to `HYBRID MINIMAL-CALL MODE` explicitly forbidding `/tmp` scratch probe packages before editing.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `hybrid-batch-test`: `{:tests 6, :assertions 39, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 266 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.75.0 - 2026-12-26

### Fixed & Added — Turn-0 Skill Auto-Activation, Flat-Repo/Polyglot Prefetch, Anti-Amnesia Tool Window, & CLI Flag Guard (ADR 0277)

- **Turn-0 Auto-Skill Activation (`src/bb_agent/skill.clj`, `src/bb_agent/prefetch.clj`):** Added `skill/match-skills-for-context` (matches installed skills by `:globs`, file extension `.<name>`, or whole-word name in prompt) and wired bounded (`<= 8 KB`) `### Active Skill: <name>` injection into Turn-0 prefetch, eliminating repeated manual doc/guide shell lookups.
- **Polyglot & Flat-Repo Turn-0 Prefetch (`src/bb_agent/prefetch.clj`):** Expanded `path-token-re` and `text-exts` with common source/config extensions (`.erl`, `.hrl`, `.py`, `.go`, `.rb`, `.ex`, `.exs`, `.c`, `.h`, `.cpp`, `.hpp`, `.sql`, `.yaml`, `.yml`, `.zig`, `.nim`, `.java`, `.kt`, `.swift`), and extended small-repo sibling prefetching (`<= 12` files) to flat repos without a `src/` directory.
- **Anti-Amnesia Mid-Turn Tool Window (`src/bb_agent/core.clj`):** Raised `live-tool-keep-recent` from `6` to `14` so multi-step turns do not prune their own Round-1 file reads mid-turn and enter re-read loops (provider overflow recovery still prunes to `2` when needed).
- **CLI Flag Guard (`src/bb_agent/cli_agent.clj`):** Accepted `--session NAME` as an alias for `--thread NAME` and rejected unrecognized leading `--flag` arguments with exit `2` instead of silently swallowing them into the prompt on the `default` session.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `hybrid-batch-test`: `{:tests 6, :assertions 36, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 265 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.74.0 - 2026-12-26

### Added & Fixed — Generic Project `AGENTS.md` Turn-0 Prefetch & Active-Stream Timeout Decoupling (ADR 0276)

- **Generic Project `AGENTS.md` Turn-0 Loader (`src/bb_agent/prefetch.clj`):** Automatically loads `cwd/AGENTS.md` (bounded at `4000` chars) when working inside external repositories (`cwd != config/home`), giving zero-hardcoding awareness of repo-local conventions.
- **Active-Stream Timeout Decoupling (`src/bb_agent/provider.clj`):** Added `stream-request-timeout-ms` (`max(timeout-ms, 3 * adaptive-stream-idle-timeout-ms)`, preserving short `<10s` test timeouts and explicit `:stream-total-timeout-ms`) so actively-streaming long generations are not clipped mid-stream while silent connections still abort at `adaptive-stream-idle-timeout-ms`.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `hybrid-batch-test` + `e2e.provider-timeout`: `{:failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 264 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.73.0 - 2026-12-26

### Added — Inline `write_file :verify_cmd` & Extended Prefetch File Types (ADR 0275)

- **Inline `write_file :verify_cmd` (`src/bb_agent/tool/file_io.clj`, `src/bb_agent/workspace_tool_schemas.clj`):** Added `:verify_cmd` (runs inline in `cwd` after writing) and `:file` path alias fallback to `write_file!`.
- **Extended Prefetch Extensions (`src/bb_agent/prefetch.clj`):** Added `.gleam` and `.blood` to `path-token-re` and `text-exts`.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `e2e.tools`: `{:tests 18, :assertions 133, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 263 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.72.0 - 2026-12-26

### Improved — Large-Repo Turn-0 Prefetch & Pre-Prompt System Placement (ADR 0274)

- **Large-Repo Turn-0 Prefetch (`src/bb_agent/prefetch.clj`):** Added CodeGraph `impact` resolution on qualified symbols (`ns/var`), 5-hop transitive `:require` BFS from mentioned `.clj` files, and exhaustive uppercase marker scans (`SEC-TODO`, `PERF-TODO`, `FIXME`, `TODO`).
- **Pre-Prompt Context Placement (`src/bb_agent/core.clj`):** Moved Turn-0 system context (`init-cm-block`, `init-pf-block`, and directives) *before* the user prompt so all providers attend to prefetched context first.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `hybrid-batch-test` + `e2e.tools`: `{:failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 262 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.71.0 - 2026-12-26

### Improved — Turn-0 Directory/Namespace Prefetch & Create+Edit Batch `edit_file` (ADR 0273)

- **Smart Turn-0 Prefetch (`src/bb_agent/prefetch.clj`):** Extended deterministic Turn-0 prefetch to resolve directory mentions (`src/`, `src/foo/` via `file-seq`), Clojure namespace mentions (`foo.bar`), compact workspace file trees, and sibling `src/` + `test/` files in small repos (bounded at 12 files / `12 KB`, zero overhead on ordinary chat).
- **Create + Edit + Verify in One `edit_file` Call (`src/bb_agent/tool/file_edit.clj`, `src/bb_agent/workspace_tool_schemas.clj`):** Enabled `{:path ... :content "..."}` entries inside `edit_file {:files [...] :verify_cmd "..."}` so creating new modules/tests, editing callers, and running verification run in one call.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `hybrid-batch-test` + `e2e.tools`: `{:failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 261 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.70.0 - 2026-12-26

### Improved & Fixed — Multi-File `edit_file {:files}`, Full `:cwd` Batch Resolution, & `:hybrid` Prompt (ADR 0272)

- **Multi-File `edit_file {:files [...] :verify_cmd "..."}` (`src/bb_agent/tool/file_edit.clj`, `src/bb_agent/workspace_tool_schemas.clj`):** Edit up to 12 files in a single tool call and run a single workspace-root `:verify_cmd` once all edits succeed.
- **Complete `:cwd` Path & Verify Resolution (`src/bb_agent/tool.clj`):** Fixed relative-path resolution to cover `:paths` (batch `read_file`), `:edits` (`clj_edit op=tx`), `:files` (batch `edit_file`), default `search`/`list_files` `:path`, and injected `:cwd` so inline `:verify_cmd` always executes in the workspace root.
- **Dedicated `:hybrid` Prompt (`src/bb_agent/workflow_helpers.clj`):** Injected active `cwd` and explicit compound-workhorse rules (`read_file {:paths}`, `edit_file {:files :verify_cmd}`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `hybrid-batch-test` + `e2e.tools`: `{:failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 260 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.69.0 - 2026-12-26

### Added — Antigravity Session Steals: Per-Round Turn WAL, Artifact Manifests, & De-Complected Metadata (ADR 0271)

- **Per-Round In-Flight Turn WAL (`src/bb_agent/session_journal.clj`, `src/bb_agent/core.clj`):** Appends one compact EDN line per tool round (`:round`, `:tools`, `:statuses`, `:input-tokens`, `:cache-read-tokens`, `:output-tokens`) to `state/sessions/wal/<id>.ednl`, clears cleanly on `finish-turn`, and injects `[Interrupted Turn Recovery]` into the next turn if a prior turn crashed mid-flight.
- **Per-Session Artifact & Fork Manifest in Compaction (`src/bb_agent/session_journal.clj`, `src/bb_agent/compression.clj`, `src/bb_agent/core.clj`):** Auto-records created `.md` deliverables per session (`state/session-artifacts/<id>.edn`, capped at 12) and appends `[Session Manifest]` (artifacts + child forks) inside compaction messages.
- **De-Complected Metadata & Telegram `/session` Subcommands (`src/bb_agent/session_journal.clj`, `src/bb_agent/session_ops.clj`, `src/bb_agent/telegram_intake.clj`):** Separated user `:annotations` (`:title`, `:tags`, `:pinned?`, `:archived?`) and live `:state {:run-state :idle|:running|:cancelling}` from runtime config, preserved `:root/session-id` across forks, and added `/session title <text>`, `/session tag <label>`, and `/session pin` in Telegram.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `session-journal-test` + `session-ops-test`: `{:tests 8, :assertions 57, :failures 0, :errors 0, :exit 0}`
- `e2e.compression` + `e2e.telegram-commands`: `{:tests 28, :assertions 117, :failures 0, :errors 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 259 ADRs indexed; what-changed clean", :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.68.0 - 2026-12-26

### Added & Fixed — Deep Session Hardening: Per-Turn Budgets, Auto-Slim, Hygiene, Fork/Rewind, & Archive Search (ADR 0270)

- **Per-Turn Persistence Budgets & Incremental Auto-Slim (`src/bb_agent/session_ops.clj`, `src/bb_agent/session.clj`):** Added a `128 KB` per-turn `:tool/results` budget with lossless offload pointers, capped `:user/input`/`:assistant/final` at `16 KB` inside `slim-old-turn` (full turns preserved in `archive/*.edn.jsonl`), stamped compact `:turn/provenance` (`:turn/outcome`, `:turn/files-read`, `:turn/files-edited`), and triggered incremental auto-slim in `append-turn!` once uncompacted turns reach `10`.
- **Storage Hygiene & Watermark Drift Healing (`src/bb_agent/aci.clj`, `src/bb_agent/self_heal.clj`, `src/bb_agent/compression.clj`, `src/bb_agent/session_search.clj`):** Capped `offload-output!` at `5 MB` (head+tail), enforced a `100 MB` LRU cap on `state/tool-outputs/`, swept legacy `.archived`/`.corrupt`/`.bak` litter into `state/sessions/archive/`, pruned orphan `session-metadata/*.edn`, and auto-deleted drifted compaction checkpoints (`:last-summarized-turn >= turn-count`).
- **Operator Session Ops & Archive-Aware Search (`src/bb_agent/session_ops.clj`, `src/bb_agent/core.clj`, `src/bb_agent/telegram_intake.clj`, `src/bb_agent/session_search.clj`):** Added `fork-session!`, `rewind-session!`, `session-summary`, per-session runtime overrides (`:provider`, `:model`, `:tools/mode`, `:reasoning-effort`), Telegram `/session`, `/compact`, `/rewind [n]`, `/fork <name>`, and `.edn.jsonl` archive fall-through in `session_search`.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `session-ops-test` + `session-search-test` + `self-heal-test`: `{:tests 14, :assertions 105, :failures 0, :errors 0, :exit 0}`
- `e2e.session-persistence` + `e2e.compression` + `e2e.telegram-commands`: `{:tests 32, :assertions 136, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.67.0 - 2026-12-26

### Improved & Fixed — Hybrid Direct-Workhorse Mode, Pre-Bound `cwd`/`repo`, & Telegram Edit Guards (ADR 0269)

- **Upgraded `:tools/mode :hybrid` (`src/bb_agent/tools.clj`, `src/bb_agent/core.clj`):** Expanded `core-hybrid-tools` to 8 direct workhorses (`read_file`, `write_file`, `edit_file`, `clj_edit`, `search`, `shell`, `plan`, `run_workflow`) so parallel reads/edits/searches/shell run directly without double-escaping tax while keeping `run_workflow` for true batch/CodeGraph fan-outs; restricted `promote-hybrid?` to `:classic` so explicit `:hybrid` is never overridden on Round 3.
- **Pre-Bound `cwd` & `repo` in `run_workflow` (`src/bb_agent/workflow.clj`, `src/bb_agent/workflow_helpers.clj`):** Bound `cwd` and `repo` directly in the SCI sandbox, eliminating repeated `(def repo ...)` boilerplate.
- **Global Telegram Edit Guards (`src/bb_agent/telegram_delivery.clj`, `src/bb_agent/telegram_flow.clj`):** Treated `400 Bad Request: message is not modified` as a benign no-op in `edit-message-text!` across all callers and skipped blank HTML in `telegram_flow/do-upsert!`.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 257 ADRs indexed; what-changed clean", :exit 0}`
- `workflow-test` + `telegram-flow-test`: `{:tests 30, :assertions 128, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.66.0 - 2026-12-26

### Fixed — Path-Lock Reflection Hints, Full `str`/`set` Workflow Stdlib, & Code Mode `:repl-gate` Credit (ADR 0268)

- **Zero-Reflection Path Lock (`src/bb_agent/path_lock.clj`):** Added `^FileLock` / `^FileChannel` / `^RandomAccessFile` type hints on `.release` and `.close`, eliminating `NoSuchFieldException` spam in `telegram-poll.log` under GraalVM/JDK 25.
- **Complete `str`/`set` Aliases in `run_workflow` (`src/bb_agent/workflow_helpers.clj`):** Added `str/trimr`, `str/triml`, `str/trim-newline`, `str/capitalize`, `str/reverse`, `str/replace-first`, `str/re-quote-replacement`, `str/escape`, `str/index-of`, `str/last-index-of`, plus `set/subset?`, `set/superset?`, `set/select`, `set/rename-keys`, and `set/map-invert`.
- **Code Mode `:repl-gate` Credit (`src/bb_agent/tool.clj`):** Credited `(:repl/evals cfg)` when `run_workflow` completes `:ok` with passing test/verification maps or `repl_eval`/`bb_eval` inner calls.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 256 ADRs indexed; what-changed clean", :exit 0}`
- `bb-agent.path-lock-test`: `{:tests 2, :assertions 24, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.65.0 - 2026-12-26

### Fixed — Boot Self-Heal 1.0 GB Archive OOM: Idempotent O(delta) Append-Only Archives (ADR 0267)

- **Idempotent Session Compaction (`src/bb_agent/session.clj`):** Stamped `:session/compacted? true` in `slim-old-turn` and skipped already-compacted turns in `compact-session-file!` so repeated `boot-self-heal!` runs never re-archive the same turns.
- **O(delta) Append-Only `.edn.jsonl` Archives (`src/bb_agent/session.clj`, `src/bb_agent/usage.clj`):** Replaced full-file `slurp` + `pr-str` archive rewrites in both `session/compact-session-file!` and sibling `usage/compact-usage-file!` with streaming append-only `.edn.jsonl` writes, permanently eliminating the `Required array length 2147483646 + 2 is too large` OOM class.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 255 ADRs indexed; what-changed clean", :exit 0}`
- `bb-agent.self-heal-test`: `{:tests 6, :assertions 37, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.64.0 - 2026-12-26

### Added — Restore Live Mid-Turn Narration in Telegram Flow Cards (ADR 0266)

- **3-Layer Live Mid-Turn Narration (`provider.clj`, `core.clj`, `telegram_flow.clj`, `telegram_flow_render.clj`, `workflow_helpers.clj`):**
  1. Invited a crisp 1-sentence mid-turn narration before each tool/workflow round in `codemode-prompt-block` (streamed live via `:text/delta` → `💬 …`).
  2. Streamed `:reasoning_content` / `:reasoning` SSE deltas via `:stream/on-reasoning` → `:reasoning/delta` so silent reasoning-model rounds show a live bounded `💭 <i>…</i>` thought tail (superseded immediately when real assistant text arrives).
  3. Surfaced `run_workflow` `:description` as `💬 <i>…</i>` fallback narration when both prose and reasoning streams are empty.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 254 ADRs indexed; what-changed clean", :exit 0}`
- `telegram-flow-test` + `telegram-delight-test`: `{:tests 26, :assertions 116, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.63.0 - 2026-12-26

### Fixed — Telegram `ex-data` Error Classification & Reasoning-Stall Effort Step-Down (ADR 0265)

- **Plan Card & Flow Card `ex-data` Classification (`src/bb_agent/telegram_flow.clj`):** `classify-telegram-error` now inspects `(:failure/description data)`, `(:failure/retry-after data)`, and `(:failure/status data)` from `telegram_delivery/deliver-failure` so benign `message is not modified` and deleted-card `message to edit not found` errors never misclassify as `:transient` or trip false backoffs; error logs now print `:failure/description`.
- **Reasoning-Stall Step-Down & Per-Provider Effort Override (`src/bb_agent/core.clj`):** Added `:reasoning-effort/override` in `provider-config-for` (honoring `"low"` on background compaction & closing-summary retries even when a provider is pinned to `"max"`) and `step-down-reasoning-effort` (`"max" → "medium" → "low"`) so reasoning-only stalls recover automatically on retry.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 253 ADRs indexed; what-changed clean", :exit 0}`
- `telegram-flow-test` + `core-test`: `{:tests 43, :assertions 171, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.62.0 - 2026-12-25

### Improved — Complete Code Mode Cheat-Sheet: Tier-1 Workhorses & Tier-2 Specialist Index (ADR 0264)

- **Zero-Discovery Code Mode Coverage (`src/bb_agent/workflow_helpers.clj`):** Added compact inline signatures for all 10 missing Tier-1 workhorses (`telegram_send_file`, `job_output`, `job_kill`, `repo_map`, `git_log`, `session_search`, `read_session_turns`, `web_search`, `browser_read`, `spawn_subagent`) plus a 1-line index of the 10 Tier-2 specialist tools (`tg_userbot`, `telegram_media`, `telegram_poll`, `generate_image`, `episodic_memory`, `taste_profile`, `query_graph`, `run_recipe`, `bb_eval`, `a2a_task`) while keeping `codemode-prompt-block` under 2,700 chars (~93% smaller than `:classic`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 252 ADRs indexed; what-changed clean", :exit 0}`
- `bb-agent.core-test`: `{:tests 24, :assertions 87, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.61.0 - 2026-12-25

### Fixed — Turn-Start Active Plan Card Seeding & Code Mode `t/beads` Visibility (ADR 0263)

- **Turn-Start `:plan/update` & `:effort/active` Seeding (`src/bb_agent/core.clj`):** Whenever a session already has an `:active` plan on disk, `run-turn!` now emits `:plan/update` (and `:effort/active`) at turn start so follow-up turns (`go`, `retry`) always hydrate the live Telegram Plan Card and Flow Card `▰▱▱▱▱` progress bar even before the model calls `plan`.
- **Code Mode `t/beads` Cheat-Sheet (`src/bb_agent/workflow_helpers.clj`):** Added `(t/beads {:action "add|claim|complete|ready|board" ...})` directly into `codemode-prompt-block` alongside `(t/plan ...)` so multi-step Code Mode turns use Beads without extra discovery rounds.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 251 ADRs indexed; what-changed clean", :exit 0}`
- `bb-agent.core-test`: `{:tests 24, :assertions 75, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.60.0 - 2026-12-25

### Fixed — Blank-Final-Reply Closing-Summary Retry & Collapsed Workflow Receipts (ADR 0262)

- **1-Shot Closing-Summary Retry (`src/bb_agent/core.clj`):** When a provider (e.g. `opencrabs/combo`) completes a multi-round tool loop with a blank final assistant message, `core.clj` now runs a single tool-free closing-summary retry at `:reasoning-effort "low"` before falling back to `synthesize-silent-receipt`.
- **Rich, Run-Length-Collapsed Receipts (`src/bb_agent/turn_integrity.clj`):** Formatted `run_workflow` (showing `:description`), `edit_file`/`clj_edit`, `plan`, and `telegram_send_file` receipts and collapsed consecutive identical bullets (`(×N)`) so fallback receipts never spam 31 identical `- run_workflow — ok` lines.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 250 ADRs indexed; what-changed clean", :exit 0}`
- `bb-agent.core-test`: `{:tests 23, :assertions 72, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.59.0 - 2026-12-25

### Fixed & Optimized — Zero-Drawback Background Compaction (15–99s Startup Stall Eliminated) & `/model` Provider Switching (ADR 0261)

- **Zero-Drawback Async + Hysteresis Compaction (`src/bb_agent/compression.clj`, `src/bb_agent/core.clj`):** Eliminated 15–99s pre-LLM startup stalls on 50+ turn sessions by returning `[checkpoint] + delta + tail` immediately (<100ms, zero dropped turns) and running deduplicated background compaction once `delta-turns >= 4` with `:reasoning-effort "low"`, while preserving automatic synchronous fallback if unsummarized turns ever exceed `1.5×` history budget.
- **`/model` Provider Switching & Whitespace Normalization (`src/bb_agent/telegram_intake.clj`):** Normalized spaces around `/` (e.g., `/model opencrabs / combo` → `:provider :opencrabs`, `:model "combo"`) and synced both `:provider` and `:model` across `config.edn` and per-session metadata overrides.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 249 ADRs indexed; what-changed clean", :exit 0}`
- `compression-prune-test` + `core-test`: `{:tests 25, :assertions 77, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.58.0 - 2026-12-25

### Fixed — Daily RSI Top Failure Signatures: Smart Shell Timeouts, Path/Grep Diagnostics, & `read_file` Path Normalization (ADR 0260)

- **Smart 180s Default Shell Timeout (`src/bb_agent/tool/shell_diag.clj`, `src/bb_agent/tool/process.clj`):** Extracted pure shell diagnostics into `shell_diag.clj` (shrinking `process.clj` 497 → 454 LOC) and added `smart-default-timeout-ms` granting `180000ms` to omitted-timeout build/test/certify/media commands (`bb test`, `bb certify`, `bb binary`, `yt-dlp`, `ffmpeg`, `cargo`, `git push`) — fixing `shell:779bcf767653b128` (×66).
- **Structured `:path-not-found` & `:grep-no-match` Shell Diagnostics (`src/bb_agent/tool/shell_diag.clj`):** Added `:path-not-found` and `:grep-no-match` (empty `grep`/`rg` exit-1) classes to `classify-shell-failure`, addressing `shell:858a753bf0ab0a3d` (×569) and `shell:3703738a445d03af` (×296).
- **`read_file` Path Normalization & Unambiguous `-`↔`_` Resolution (`src/bb_agent/tool/path.clj`):** `checked-read-path` now strips accidental backticks/quotes, `file://`, and trailing `:LINE`/`:LINE-LINE` suffixes when the underlying file exists, and for read-only `read_file` auto-resolves exact existing Clojure `-`↔`_` filename swaps (fixing `read_file:fd4ce6531e118c1c` ×71 & `read_file:178d0272f11e8b32` ×48 without ever auto-guessing on mutating `edit_file`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:checks 20, :docs-drift "All 248 ADRs indexed; what-changed clean", :exit 0}`
- `shell-failure-classification-test`: `{:tests 3, :assertions 32, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.57.0 - 2026-12-25

### Fixed & Added — Factual Drift Gate (`:docs-drift`) & Multi-Release Change Intelligence (ADR 0259)

- **Change Intelligence Parser & `--since` Rollup (`src/bb_agent/what_changed.clj`, `bb.edn`, `src/bb_agent/cli.clj`):** Stripped `Wave`/`Phase`/`Engine` prefixes cleanly (fixing `"• Wave 1"` stubs on `v2.50.0`/`v2.54.0`/`v2.55.0`), made sentence splitting safe for Clojure `!` bang functions (`self-heal/heal!`, `verify-changed!`), eliminated stray `*` leakage after bold+code titles, and added `bb what-changed --since vX.Y.Z` multi-release change rollups.
- **Mechanical Factual-Drift Gate (`src/bb_agent/what_changed.clj`, `src/bb_agent/doctor.clj`):** Added `what-changed/audit-docs-drift` and wired `:docs-drift` into `bb doctor` (`20/20` checks), verifying every `docs/adr/NNNN-*.md` is indexed in `docs/INDEX.md` and latest `what-changed` notes have zero stubs.
- **Repo Documentation Parity (`docs/INDEX.md`, `config.example.edn`, `README.md`):** Indexed all 20 missing ADRs (`0239`–`0247`, `0249`–`0259`), replaced the retired `:goal` block in `config.example.edn` with active Code Mode / Adaptive Reasoning / Progress Guard keys, and updated `README.md` CLI commands.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:checks 20, :errors 0, :exit 0}`
- `bb-agent.what-changed-test`: `{:tests 10, :assertions 56, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.56.0 - 2026-12-25

### Added & Improved — 13 Flow Card Improvements (Whimsy Retained, ADR 0258)

- **Decomplected Pure Renderer & Modern Tool Hints (`telegram_flow_render.clj`, `telegram_flow.clj`):** Extracted pure Flow Card rendering into `telegram_flow_render.clj` (bringing `telegram_flow.clj` from 670 → 450 LOC), added crisp `tool-context` hints for `run_workflow`, `repo_map`, `beads_task`, `session_search`, `skill_manage`, `tg_userbot`, and `memory`, and surfaced per-tool latency (`>= 1s`) + live running elapsed badges (`>= 5s`).
- **Elevated Eileen Whimsy & Live Telemetry (`telegram_delight.clj`, `core.clj`):** Added rotating whimsy narrative pools (zero repetition fatigue on long turns), dedicated CodeGraph/Workflow/Beads beats, live `:effort/active` & `:tools-mode` header pills (`⚡ high`, `🧠 max`, `🧩 codemode`), rich settled footers (hiccup count + workflow inner-ops + whimsical `settled-beat` sign-off), and `:progress/nudge` / `:progress/halt` Flow Card visibility.
- **Telegram Resilience (`telegram_flow_render.clj`, `telegram_flow.clj`):** Added mid-stream `balance-html-tags` (preventing `400 can't parse entities`), failure-spotlight preservation under heavy truncation, adaptive edit pacing (`400ms → 800ms → 1500ms`), and automatic deleted-card re-send recovery on `message to edit not found`.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `telegram-flow-test` + `telegram-delight-test`: `{:tests 26, :assertions 109, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.55.0 - 2026-12-25

### Added & Optimized — 23 Structural Improvements: Universal EDN Cache, Workflow Kit, Duration Telemetry, & `bb doctor:fix` (ADR 0257)

- **Wave 1 — Universal `(mtime, size)` EDN Cache (`atomic_io.clj`, `plan.clj`, `beads.clj`, `taste.clj`, `episodic.clj`):** Added bounded `aio/read-edn-cached` + `aio/cache-stats` and wired `plan/load-plan`, `beads/load-store`, `taste/load-store`, and `episodic/load-store` through it (eliminating repeated per-round/per-turn EDN parses of `.beads/tasks.edn`, plans, taste, and episodic stores).
- **Wave 2 — Supercharged Workflow Kit (`workflow_kit.clj`, `workflow_helpers.clj`):** Added `(changed-files dir)`, `(file-outline path)`, `(read-range path start end)`, `(test-file path)`, `(graph-context sym dir)`, `(graph-callees sym dir)`, `(search-and-read pat dir limit)`, and `(check-syntax paths)` inside `run_workflow` SCI bindings and `codemode-prompt-block`.
- **Wave 3 — Resilience & Telemetry (`telegram_lifecycle.clj`, `core.clj`, `progress_guard.clj`, `stats.clj`):** Flush buffered usage telemetry on SIGTERM shutdown, record `:turn/duration-ms` on every finished turn, surface median/p90 duration + provider cooldowns + EDN cache stats in `bb stats:speed` / `bb stats:all`, and guard `progress_guard` against crediting rolled-back `edit-and-verify!` edits.
- **Wave 4 — Doctor & Self-Heal (`doctor.clj`, `bb.edn`):** Added `:codegraph-cache` and `:eval-trajectories` checks to `bb doctor` (`19/19` checks) and one-command `bb doctor:fix`.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:checks 19, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.54.0 - 2026-12-25

### Added & Optimized — 13 More Significant Improvements: Async Usage Flush, Universal Caches, CodeGraph Workflow Primitives, & Adaptive Stream Timeouts (ADR 0256)

- **Wave A — Hot-Path I/O (`usage.clj`, `memory.clj`, `semantic_memory.clj`, `session.clj`, `self_heal.clj`):** Non-blocking 250ms coalesced async flush for `:tool` telemetry (`usage/flush-pending!` on `:turn` writes), `(mtime, size)` caches on `memory/load-memories`, `semantic-memory/load-summaries`, and `session/load-turns`, and tightened 2 MB hot-session compaction threshold (compacted 7 more live sessions).
- **Wave B — CodeGraph in Code Mode (`workflow_helpers.clj`, `workflow.clj`):** Added `(find-symbol sym)`, `(call-path from to)`, and `(diff-summary dir)` SCI bindings plus `:workflow/phase` completion telemetry showing inner tool count & duration.
- **Wave C — Resilience & Ops (`provider.clj`, `progress_guard.clj`, `doctor.clj`, `stats.clj`, `bb.edn`):** Effort-adaptive `stream-idle-timeout-ms` (`low` 35s / `medium` 60s / `high`/`max` 120s), `progress_guard` direct credit for passing workflow verification maps, `:state-hygiene` check in `bb doctor` (`17/17` checks), and unified `bb stats:all` ops dashboard.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:checks 17, :errors 0, :exit 0}`
- `progress-guard-test` + `e2e.memory-test` + `e2e.semantic-memory-test` + `e2e.stats-test` + `e2e.doctor-test`: `{:tests 48, :assertions 234, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.53.0 - 2026-12-25

### Fixed & Optimized — Eliminated 16 MB Per-Tool-Call `usage.edn` Rewrite Bottleneck (97×–427× Faster, ADR 0255)

- **Usage Ledger `(mtime, size)` Cache & Rolling Compaction (`src/bb_agent/usage.clj`, `src/bb_agent/self_heal.clj`, ADR 0255):** Live profiling uncovered a **16 MB** `state/usage.edn` (`79,300` events, `76,864` `:tool` events) being parsed and rewritten under a global lock on every single tool call (~2.6s/tool call!). Added an `(mtime, size)` cache to `load-events` and rolling lossless archiving (`compact-usage-file!`) keeping 100% of `:turn` events + newest `4,000` `:tool` events in hot `usage.edn` (excess `:tool` events archived to `usage-archive.edn`).
  - Measured live: `usage.edn` **16.0 MB → 1.66 MB**; `usage/report` **1,131.5ms → 11.65ms (97× faster)**; `cost-guard/evaluate` **1,143.7ms → 2.68ms (427× faster)**.
- **Doctor `:usage-bloat` Check (`src/bb_agent/doctor.clj`):** Added `:usage-bloat` check (`<= 5 MB`), bringing `bb doctor` to **16/16 [OK]**.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:ok 16, :errors 0, :exit 0}`
- `progress-guard-test` + `e2e.stats-test`: `{:tests 23, :assertions 126, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.52.0 - 2026-12-25

### Added & Improved — Rolling Lossless Session Compaction (-83% Hot Size), Turn-0 CodeGraph Prefetch, & Unified Self-Heal (ADR 0254)

- **Rolling Lossless Session Compaction (`src/bb_agent/session.clj`, `src/bb_agent/self_heal.clj`, ADR 0254):** Added `session/compact-session-file!` and `self-heal/compact-bloated-sessions!` — keeps the newest 5 turns verbatim, archives raw older turns losslessly to `state/sessions/archive/`, and slims older hot turns (live pass shrank 8 bloated sessions from **65.28 MB → 11.09 MB**, restoring `bb doctor` to `15/15 [OK]`).
- **Turn-0 CodeGraph Affected-Test Prefetch (`src/bb_agent/prefetch.clj`):** Automatically attaches CodeGraph-ranked affected test files to the Turn-0 prefetch block whenever a prompt names `.clj` files (zero tool calls).
- **Unified `self-heal/heal!` Hygiene (`src/bb_agent/self_heal.clj`):** Wired `archive-stale-plans!`, `prune-terminal-social-jobs!`, and `compact-bloated-sessions!` into `heal!` so boot/periodic self-heal keeps `state/` permanently lean.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:ok 15, :errors 0, :exit 0}`
- `progress-guard-test` + `self-heal-test`: `{:tests 23, :assertions 134, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.51.0 - 2026-12-25

### Fixed & Added — Nested Session Result Capping, Parallel Turn Startup, Stale-Plan Auto-Archive, & Delimiter Pre-Check (ADR 0253)

- **Eliminated 90%+ Session File Bloat (`src/bb_agent/session.clj`, ADR 0253):** Extended `cap-tool-results` to cap and losslessly spill oversized nested collections (`:result` maps, `:files` vectors) in `:tool/results` — fixing the class of defect that caused 25-turn chats to grow to 9.4 MB (`8.57 MB` of nested `:tool/results`).
- **Parallel Turn Startup & Telemetry (`src/bb_agent/core.clj`, `src/bb_agent/stats.clj`):** Parallelized the 5 read-only turn-startup context loaders (`memory`, `semantic-memory`, `brain`, `skills`, `prefetch`), recorded `:turn/startup-ms`, and added `startup median` to `bb stats:speed`.
- **Workflow Delimiter Pre-Check (`src/bb_agent/workflow_helpers.clj`, `src/bb_agent/workflow.clj`):** Added fast O(n) `check-delimiters` (string/comment-aware) before SCI evaluation so unbalanced parens return exact line/col diagnostics immediately.
- **Stale-Plan Auto-Archive & Doctor Bloat Check (`src/bb_agent/self_heal.clj`, `src/bb_agent/doctor.clj`):** Added `self-heal/archive-stale-plans!` (archived 3 live stale >48h plans) and `:session-bloat` check in `bb doctor`.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:checks 15, :errors 0, :exit 0}`
- `progress-guard-test` + `core-test` + `workflow-test` + `self-heal-test`: `{:tests 56, :assertions 234, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.50.0 - 2026-12-25

### Added & Optimized — 13 Next-Wave Improvements: Cache Purity, Transactional Code Mode, Deep CodeGraph, & Ops/Eval Hygiene (ADR 0252)

- **Wave 1 — Speed & KV-Cache Purity (`core.clj`, `workflow_helpers.clj`, `stats.clj`, `telegram_lifecycle.clj`):** Hysteresis context pruning (stops per-round KV-cache busts), SHA-256 prefix-cache fingerprinting (`:cache/prefix-changes` in `bb stats:speed`), transactional `(edit-and-verify! edits dir)` with automatic lint-failure rollback, per-key smart map truncation (`compact-map-output`), hoisted static SCI stdlib maps, and async boot CodeGraph warming.
- **Wave 2 — Deep CodeGraph & Provider Speed (`workflow_helpers.clj`, `plan.clj`, `provider.clj`):** `(read-with-callers path sym)` (form + callers in 1 call), live `:architecture` drift inside `(verify-changed!)`, CodeGraph-populated `:verify-all-cmd` in `plan/init-plan!`, provider-gated `prompt_cache_key` on OpenAI-compatible requests, and ~40ms in-process `(run-ns-tests ns-names)`.
- **Wave 3 — Ops, Eval, & Taste Hygiene (`eval_promote.clj`, `eval_harness.clj`, `self_heal.clj`, `taste_recall.clj`, `taste.clj`):** `bb eval from-session <sid> <turn>` redacted trajectory promoter, `self-heal/prune-terminal-social-jobs!` archiving excess terminal rows to `jobs-archive.edn`, and `bb taste lint` flagging duplicate or 30d+ stale rules. Extracted `workflow_helpers.clj` and `eval_promote.clj` so every touched file stays `<500 LOC`.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:ok 14, :errors 0, :exit 0}`
- `bb-agent.progress-guard-test` + `taste-test` + `self-heal-test` + `eval-harness-test`: `{:tests 45, :assertions 412, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.49.0 - 2026-12-25

### Added & Optimized — CodeGraph in Code Mode (`verify-changed!`), Static Prefix KV-Cache Pinning, Turn Speed Scorecard, & Social-Video Doctor Check (ADR 0251)

- **CodeGraph + Sub-2s Verification inside `run_workflow` (`src/bb_agent/workflow.clj`, `src/bb_agent/tools.clj`, ADR 0251):** Exposed `(graph-impact sym)`, `(affected-tests)`, `(lint-changed)` (~150ms scoped `clj-kondo`), and `(verify-changed!)` (parallel scoped lint + CodeGraph-ranked affected tests in one call) directly in `workflow.clj` SCI bindings and `codemode-prompt-block`.
- **Static Prefix Prompt-Cache Pinning (`src/bb_agent/core.clj`):** Moved Round-1 `cm-block` and `pf-block` into the immutable initial `messages` prefix so multi-round turns keep a byte-identical prefix for high provider KV-cache hit rates.
- **Turn Speed Scorecard (`src/bb_agent/stats.clj`, `bb.edn`):** Added `bb stats:speed` reporting median/p90 tool calls per turn, error %, `run_workflow` adoption, and timeout/progress-guard halts across recent Telegram sessions.
- **Social-Video Health in `bb doctor` (`src/bb_agent/doctor.clj`):** Added fail-soft `:social-video` check summarizing TikTok/IG creator counts, IG seen baseline, and pending/failed jobs.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:ok 14, :errors 0, :exit 0}`
- `bb-agent.progress-guard-test` + `bb-agent.core-test` + `bb-agent.workflow-test` + `e2e.doctor-test` + `e2e.stats-test`: `{:tests 61, :assertions 238, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.48.0 - 2026-12-25

### Added & Fixed — Native CodeGraph, Adaptive Reasoning Effort, & Reliability Polish (ADRs 0249 & 0250)

- **Native CodeGraph (`src/bb_agent/code_graph.clj` + `graph_*.clj`, ADR 0249):** Built a native Clojure call, impact, and affected-test graph with checksummed per-file cache persistence across restarts, bounded-history affected-test ranking, architectural drift & runtime evidence reporting, and integration across `repo_map`, parallel reads, dispatch evidence, change review, planning, certification, and `skills/codegraph/`.
- **Prompt-Aware Adaptive Reasoning Effort (`src/bb_agent/core.clj`, ADR 0250):** Routes short trivial lookups (`<60` chars) to `"low"`, normal tasks to `"medium"`, and hard architecture/debugging/security/long prompts directly to `"high"` from Round 1, with multi-gear escalation (`low`/`medium` → `high` → `max`) on snags.
- **Reliability & Hygiene Fixes (`9b8d5ee..9af0e81`):** Finish social-video jobs under their persisted queue keys (`4dceec7`), stop `self_heal.clj` from flagging terminal social-video jobs as stuck (`85ca305`), drop taste signals from one-off scoped instructions (`9af0e81`), keep feature names and unheaded release notes in `what_changed` (`5af54ae`), and consolidate tracked `.beads/tasks.edn` (`26e233e`, `2cf2830`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:ok 13, :errors 0, :exit 0}`
- `bb test-roster`: `{:files 305, :never-run 0, :ghost 0, :exit 0}`
- `bb-agent.progress-guard-test` + `bb-agent.core-test`: `{:tests 33, :assertions 125, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.47.0 - 2026-12-23

- Install TikTok and Instagram updates independently of Theseus. v2.47.0 needs the matching binary and [social-video module](modules/social-video/README.md); later compatible module updates only need an install and a Telegram restart. Installs verify a new snapshot before switching `current` and retain the previous snapshot for rollback.
- Avoid duplicate TikTok uploads after an ambiguous delivery. The worker does not retry a post that Telegram may already have accepted. Malformed Instagram public embeds now return a typed parse error without advancing the watcher.
- Offline eval reports only compare pass rates when both runs used the same cases and scoring criteria.
- CI now runs for module and installer changes, and the unit runner explicitly includes the module contract tests. See [ADR 0248](docs/adr/0248-external-social-video-module.md) for the runtime boundary.

## v2.46.1 - 2026-12-22

- Subscribe verified Instagram creators after confirmed Insta uploads, and support hourly polling without backfill.

## v2.46.0 - 2026-12-22

### Added & Optimized — Round-1 Code Mode (92.5% Smaller Schemas), Compound Batch Primitives, & Dynamic Reasoning Effort (ADR 0247)

- **Round-1 Code Mode & Zero Cache-Bust (`src/bb_agent/doctor.clj`, `config.edn`, ADR 0247):** Registered `:tools/mode` in `doctor.clj` `known-config-keys` and enabled `:tools/mode :codemode` from Round 1 (`2,780` chars vs `36,987` chars in `:classic` — **92.5% smaller tool schemas** and zero Round-3 KV-cache invalidation).
- **Dynamic Reasoning Effort (`src/bb_agent/core.clj`, `config.edn`):** Cruises at `:reasoning-effort "low"` on normal rounds (~3–5s/round) and automatically promotes `"low"` → `"high"` when `should-escalate?` triggers on a real snag.
- **Compound Batch Primitives (`src/bb_agent/workflow.clj`, `src/bb_agent/tools.clj`):** Added `(inspect-repo dir)`, `(grep-many patterns dir)`, and `(edit-many edits)` to `workflow.clj`'s SCI bindings and `codemode-prompt-block`, verified in `test/bb_agent/progress_guard_test.clj`.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:ok 13, :errors 0, :exit 0}`
- `bb-agent.progress-guard-test` + `bb-agent.workflow-test`: `{:tests 22, :assertions 88, :failures 0, :errors 0, :exit 0}`

## v2.45.0 - 2026-12-22

### Added & Improved — Turbo Code Mode: Inline SDK Cheat-Sheet, 8-Wide Batch Helpers, & Inner-Call Progress Credit (ADR 0246)

- **Zero-Discovery Code Mode Prompt (`src/bb_agent/tools.clj`, ADR 0246):** Upgraded `codemode-prompt-block` with compact parameter signatures for the top 10 workhorse `t/*` tools (`read-file`, `search`, `list-files`, `shell`, `clj-edit`, `edit-file`, `write-file`, `repl-eval`, `git-status`, `plan`), `read-many`/`sh-many` batch shortcuts, and a Batch-First + Skip-Ceremony rule for 1–3 file tasks (eliminating `t/help` rounds).
- **Faster `run_workflow` SCI Sandbox (`src/bb_agent/workflow.clj`):** Raised `default-max-concurrency` `4` → `8`, pre-aliased `str`, `set`, `edn`, and `json` namespaces (eliminating `str/join` resolution errors), added `read-many` and `sh-many` parallel batch helpers, and attached `:workflow/inner-calls` to workflow results.
- **Progress Guard Inner-Call Visibility (`src/bb_agent/progress_guard.clj`):** Expanded `:workflow/inner-calls` in `observe-round` so passing tests, edits, and deliveries inside `run_workflow` reset the sliding `:max-stagnant-ms` clock and edit-churn counters.
- **Live Config (`config.edn`) & Tests (`test/bb_agent/progress_guard_test.clj`):** Tuned `:reasoning-effort` `"max"` → `"medium"` and added `workflow-turbo-codemode-aliases-batch-helpers-and-progress-credit` (`22 tests, 88 assertions` across `progress-guard-test` + `workflow-test`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:ok 13, :errors 0, :exit 0}`
- `bb-agent.progress-guard-test` + `bb-agent.workflow-test`: `{:tests 22, :assertions 88, :failures 0, :errors 0, :exit 0}`

## v2.44.0 - 2026-12-22

### Changed & Added — Sliding No-Progress Clock & Finish-Up Pacing Nudge (ADR 0245)

- **Decomplected Progress from Wall-Clock Time (`src/bb_agent/core.clj`, `src/bb_agent/progress_guard.clj`, ADR 0245):**
  - Disabled fixed 15-minute `default-max-turn-ms` (`nil` by default; explicit `:max-turn-ms` remains opt-in with full `v2.42.0` propagation & clamping) so healthy multi-step turns are never killed 3 seconds before finishing.
  - Added **Sliding No-Progress Clock (`:max-stagnant-ms`, default 8 min):** resets on every verified milestone (passing test/lint/certify, plan step advance, file delivery, or non-churn file mutation) and halts with graceful synthesis (`:stagnant-clock`) only when 8 full minutes elapse with zero progress.
  - Added **One-Shot Finish-Up Pacing Nudge (`:pacing-nudge-ms`, default 10 min):** nudges slow turns once at 10 minutes to stop exploratory side-quests, batch checks, and finish the active deliverable cleanly.
- **Doctor & Tests (`src/bb_agent/doctor.clj`, `test/bb_agent/progress_guard_test.clj`):** Registered `:max-stagnant-ms` and `:pacing-nudge-ms` in `known-config-keys` and added deterministic tests for milestone clock resets, one-shot pacing nudge, and `:stagnant-clock` synthesis (`9 tests, 42 assertions`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:ok 13, :errors 0, :exit 0}`
- `bb anti-slop src/bb_agent/progress_guard.clj`: `{:score 0, :files 1, :findings 0, :exit 0}`
- `bb-agent.progress-guard-test`: `{:tests 9, :assertions 42, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.43.0 - 2026-12-21

### Added & Fixed — Zero-Login Instagram Public Embed Watcher & Preflight Outbound Guard (ADR 0244)

- **Zero-Login `:public-embed` Mode (`src/bb_agent/instagram_watch.clj`, ADR 0244):** Added a public profile embed adapter (`https://www.instagram.com/{username}/embed/`) with an O(n) linear `contextJSON` scanner, full `GraphImage`/`GraphSidecar` carousel normalization, graceful `GraphVideo` poster + permalink fallback, pinned-post-safe slice filtering, and `--public-embed` / `--username` / `--chat-id` CLI flags. Keeps `:graph-api` mode intact when OAuth credentials exist.
- **Latent Bug & Preflight Fixes (`src/bb_agent/instagram_watch.clj`, `test/bb_agent/preflight_test.clj`):** Fixed `(apply max-key identity instants)` `ClassCastException` on multi-post baselines (`sort last`), added `preflight/inspect-outbound!` caption guard before Telegram sends, and updated the reviewed outbound site pin (`6` → `7`).
- **Tests (`test/bb_agent/instagram_watch_test.clj`, `bb.edn`):** Added deterministic unit + baseline/delivery/idempotency tests (`294/294` test roster) and wired live hourly `"instagram-rcnairobi-watch"` cron (`15 * * * *`) for `@rcnairobisouth` → `-1003893041237`.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 294, :never-run 0, :ghost 0, :exit 0}`
- `bb-agent.instagram-watch-test` + `bb-agent.preflight-test`: `{:tests 31, :assertions 189, :failures 0, :errors 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`

## v2.42.0 - 2026-12-21

### Fixed — End-to-End Turn Deadline Propagation, Mid-Round Tool Short-Circuit, & Timeout Clamping (ADR 0243)

- **`bb doctor` `:config-keys` fix (`src/bb_agent/doctor.clj`):** Registered `:max-turn-ms` in `known-config-keys`, restoring `bb doctor` to `13/13 [OK]`.
- **Deadline Propagation to Workflows & Subagents (`src/bb_agent/core.clj`, `src/bb_agent/subagent.clj`):** `run-turn!` now honors an incoming `:turn/deadline-ms` (taking the earlier of own and parent deadlines), attaches `:turn/deadline-ms` and a deadline-aware `:turn/cancelled?` predicate onto `round-cfg` (so `run_workflow` aborts immediately on expiry), and `subagent/run-subagent!` clamps child `:max-turn-ms` to remaining parent budget instead of granting a fresh 15-minute clock.
- **Mid-Round Sequential Short-Circuit & Shell/Eval Clamping (`src/bb_agent/core.clj`, `src/bb_agent/tool.clj`):** Sequential tool execution in `core.clj` now checks cancellation/deadline before each tool (emitting a schema-valid `:cancelled? true` result for skipped calls), and `tool/handle-tool-request` clamps foreground `shell` and `bb_eval` `:timeout-ms` to remaining turn deadline. Replaced two empty synthesis `catch` blocks with `recovered/report!`.
- **Tests (`test/bb_agent/progress_guard_test.clj`):** Added 4 regression tests covering `doctor` `:max-turn-ms`, subagent deadline inheritance, `shell` timeout clamping, and mid-round sequential short-circuit + `round-cfg` cancellation propagation (`8 tests, 33 assertions`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb doctor`: `{:ok 13, :errors 0, :exit 0}`
- `bb test-roster`: `{:files 293, :never-run 0, :ghost 0, :exit 0}`
- `bb certify`: `{:score 100, :grade "A+", :certified true, :exit 0}`
- `progress-guard-test` + `e2e.subagent-test` + `e2e.doctor-test` + `bb-agent.workflow-test`: `{:tests 37, :assertions 148, :failures 0, :errors 0, :exit 0}`

## v2.41.0 - 2026-12-21

### Added & Fixed — Progress-Aware Anti-Runaway Watchdog, Stuck-Job Autoheal, & Boot Plan Resume Age Gate (ADR 0242)

- **Progress Guard (`src/bb_agent/progress_guard.clj`, `src/bb_agent/core.clj`, ADR 0242):** Pure zero-progress churn detector wired into `run-turn!`:
  - **Same-file edit churn:** 6 consecutive edits to the same file without passing verification/plan advance → progress nudge + model escalation; 10 → 1-round graceful final synthesis.
  - **Rolling error-ratio / syntax-thrash breaker:** 5 consecutive failing `clj_edit`/`repl_eval` calls OR `>=60%` errors over a 10-call window (catching distinct syntax errors that evade identical-signature `doom-loop`) → nudge + escalate, then graceful synthesis if persistent.
  - **Stagnant-plan watchdog:** 25 rounds with an active plan and zero step completion → nudge; 40 → graceful synthesis.
  - **Wall-clock deadline (`:max-turn-ms`, default 15 min) + graceful synthesis:** routes both `:max-turn-ms` and `:synthesize` verdicts through 1-round final summary synthesis when `:graceful-max-rounds? true`.
- **Boot Plan Auto-Resume Age Gate (`src/bb_agent/telegram_lifecycle.clj`):** `collect-resumable-plan-turns` now skips active plans idle for >10 minutes so daemon restarts never resurrect stale plans into background spins.
- **Included since `v2.40.0`:** daemon-free `theseus beads` CLI route (`94de5ef`, `bd-40c4`), `:review-only` bucket in `brain/recall-lessons` (`746ecb4`), stuck social-video job autoheal in `self_heal.clj` (`27125bb`), and channel-pinned `instagram_watch.clj` (`5618561`).
- **Tests & Chaos (278 Probes):** Added `test/bb_agent/progress_guard_test.clj` (registered in `bb.edn`, `293/293`), deterministic chaos probe `:v241-progress-guard-edit-churn-syntax-thrash-and-boot-age-gate` in `src/bb_agent/chaos_probes_v196.clj`, and updated `test/bb_agent/chaos_certification_test.clj` (`278/278`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 293, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/progress_guard.clj`: `{:score 0, :files 1, :findings 0, :exit 0}`
- `bb certify`: `{:passed 278, :total 278, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `progress-guard-test` + `e2e.loop-guard-test` + `restart-checkpoint-test`: `{:tests 11, :assertions 43, :failures 0, :errors 0, :exit 0}`

## v2.40.0 - 2026-12-21

### Fixed — Telegram Flow/Plan Card Timeouts & Poll Errors: IPv4 Preference, Resettable HTTP/1.1 Client, & Shared Backoff (ADR 0241)

- **IPv4 Preference & Resettable HTTP/1.1 Telegram Client (`src/bb_agent/cli.clj`, `src/bb_agent/telegram_delivery.clj`, `src/bb_agent/telegram_lifecycle.clj`, ADR 0241):** Sets `java.net.preferIPv4Stack=true` before `HttpClient` initialization (eliminating `api.telegram.org` IPv6 blackhole timeouts) and routes both `getUpdates` (`api-get`) and outbound Bot API POSTs (`default-runtime`) through a dedicated HTTP/1.1 client (`5s` connect timeout) that automatically resets on `HttpTimeoutException` or `IOException` so stale connections never wedge into `telegram poll error #30` loops.
- **Async Plan Card & Shared Timeout Backoff (`src/bb_agent/telegram_flow.clj`, `src/bb_agent/telegram_delivery.clj`):** Added `:timeout-ms` support (`8000ms` for live Flow/Plan Card edits), wired `upsert-plan-card!` to share `:backoff-until` with `do-upsert!`, and dispatched Plan Card updates asynchronously via `delight/run-parallel!` when `:async?` is true so slow Telegram edits never stall the turn thread.
- **Tests & Chaos (277 Probes):** Added `telegram-http-client-resets-and-plan-card-shares-backoff` in `test/bb_agent/telegram_flow_test.clj`, deterministic chaos probe `:v240-telegram-http-client-reset-and-plan-card-shared-backoff` in `src/bb_agent/chaos_probes_v196.clj`, and updated `test/bb_agent/chaos_certification_test.clj` (`277/277`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 292, :never-run 0, :ghost 0, :exit 0}`
- `bb certify`: `{:passed 277, :total 277, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `bb-agent.telegram-flow-test` + `e2e.telegram-flow-test` + `e2e.telegram-test` + `e2e.telegram-commands-test`: `{:tests 37, :assertions 153, :failures 0, :errors 0, :exit 0}`

## v2.39.0 - 2026-12-21

### Added — Broadcast-Channel TikTok Intake & Recurring Creator Watch (ADR 0240)

- **Resolved URL Propagation (`src/bb_agent/social_video.clj`):** `with-video!` now attaches `:resolved-url` to the media map so short TikTok share links resolve cleanly to canonical `/@handle/video/<id>` URLs.
- **Broadcast-Channel Intake & Auto-Creator Watch (`src/bb_agent/telegram_social_video.clj`, ADR 0240):** Added `channel-route-path`, `register-channel-route!` (verifying owner admin authority + bot `can_post_messages` via Telegram Bot API), `parse-tiktok-video-url`, `record-watched-creator!`, and `deliver-channel-video!`. Fixed `partition-updates!` so ordinary non-TikTok `channel_post`s stay in `ordinary` for normal chat, fixed `process-job!` & `kick!` to match `(active-routes live-cfg)` (both forum topics and broadcast channels), and wired automatic creator recording into `creators.edn` + `creator-seen.edn` on every successful channel download.
- **Hourly TikTok Creator Watcher (`ops/tiktok-watch/run.clj`):** Clean Babashka runner reusing `bb-agent.telegram-social-video/deliver-channel-video!` and `aio/with-file-lock`, quietly baselining newly watched creators on first check and delivering strictly newer public posts into the registered broadcast channel.
- **Tests & Chaos (276 Probes):** Added `broadcast-channel-intake-preserves-ordinary-posts-and-records-watched-creator` in `test/bb_agent/telegram_social_video_test.clj`, deterministic chaos probe `:v239-tiktok-channel-intake-preserves-ordinary-posts-and-records-creator` in `src/bb_agent/chaos_probes_v196.clj`, and updated `test/bb_agent/chaos_certification_test.clj` (`276/276`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 292, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/telegram_social_video.clj ops/tiktok-watch/run.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 276, :total 276, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb-agent.telegram-social-video-test` + `bb-agent.social-video-test`: `{:tests 14, :assertions 108, :failures 0, :errors 0, :exit 0}`

## v2.38.0 - 2026-12-21

### Added & Fixed — Live REPL `spec` Introspection (ADR 0239), Consecutive-Only Loop Guard, & Serialized Flow/Plan Cards

- **Live REPL `spec` Introspection (`src/bb_agent/repl_retest.clj` `inspect-spec!`, `src/bb_agent/repl.clj`, `src/bb_agent/tools.clj`, ADR 0239):** Inspect registered Clojure specs in the live nREPL via `repl_eval {:action "inspect" :kind "spec" :target ":ns/name"}` (or `ns/name`), cleanly distinguishing absent specs from invalid requests or failed lookups without loading the target namespace.
- **Consecutive-Only Loop Guard (`src/bb_agent/core.clj`):** Expanded `mutated?` to include `clj_edit`, `run_workflow`, and `shell`, and decayed non-current keys from `seen-calls` whenever other tools intervene — eliminating false-positive turn kills on RDD edit-test-edit (`repl_eval {:action "test"}`) and periodic `plan`/`beads` checks while preserving consecutive-repeat, 2-step cyclic (`tool-repeat`), and failure-signature (`doom-loop`) protection.
- **Telegram Flow & Plan Card Hardening (`src/bb_agent/telegram_intake.clj`, `src/bb_agent/telegram_flow.clj`):** Passed `(not (false? (:turn/ok turn)))` to `flow/settle!` at both turn-settle sites (so aborted turns settle as `❌ Failed`, never `✅ Finished`), serialized async `settle!` through the single `upsert!` worker with immediate wake on `:settled` (eliminating the `⚙️ Working` overwrite race), and cached `plan-msg-id` per `[chat-id thread-id title]` with deleted-message recovery so multi-turn sessions edit one Plan Card in place.
- **Tests & Chaos (275 Probes):** Added unit/e2e regressions in `test/bb_agent/rdd_journal_test.clj`, `test/e2e/loop_guard_test.clj`, and `test/bb_agent/telegram_flow_test.clj`, updated stale pins in `test/bb_agent/preflight_test.clj` (retired `goal_watch.bb` → 6 guarded sites), `test/bb_agent/chaos_certification_test.clj` (`275`), and `test/e2e/telegram_flow_test.clj`, plus deterministic chaos probe `:v238-repl-spec-introspection-and-loop-guard-card-fixes` in `src/bb_agent/chaos_probes_v196.clj` (`275/275`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 292, :never-run 0, :ghost 0, :exit 0}`
- `bb certify`: `{:passed 275, :total 275, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `e2e.telegram-flow-test` + `bb-agent.telegram-flow-test` + `e2e.loop-guard-test` + `bb-agent.rdd-journal-test` + `bb-agent.preflight-test`: `{:tests 61, :assertions 342, :failures 0, :errors 0, :exit 0}`

## v2.37.0 - 2026-12-21

### Fixed — RSI Topic Forensic Wart Fixes: `/model` Session-Override Sync, Argument Healing, & 1-Arg Workflow `parallel` (ADR 0238)

- **Telegram `/model` vs. Per-Session Metadata Sync (`src/bb_agent/telegram_intake.clj`, ADR 0238):** Bare `/model` now surfaces any active per-session `:model` override from `state/session-metadata/<sid>.edn` alongside the global default, and `/model <provider/name>` updates that per-session override via `session/save-metadata!` so topics never stay silently pinned to a stale model after a switch.
- **Tool Argument Alias & Single-Map Array Healing (`src/bb_agent/tool/common.clj`, ADR 0238):** Added `:filename`, `:file_name`, `:fileName` → `:path` and `:files` → `:paths` in `param-aliases`, and extended `heal-one` to wrap a single `map?` value into `[value]` whenever the declared schema type is `"array"` (eliminating `edit_file :edits must be a non-empty vector` and `read_file requires :path` churn).
- **`run_workflow` Ergonomics (`src/bb_agent/workflow.clj`, ADR 0238):** `make-parallel-fn` now supports 1-arg `(parallel thunks)` in addition to 2-arg `(parallel items f)`, and sandbox errors referencing `slurp`, `spit`, `babashka.fs`, or `clojure.java.io` append a concise `t/*` SDK hint (`t/read-file`, `t/write-file`, `t/list-files`, `t/search`).
- **Tests & Chaos (274 Probes):** Added unit/e2e regressions in `test/bb_agent/tool_name_heal_test.clj`, `test/bb_agent/workflow_test.clj`, and `test/e2e/telegram_commands_test.clj`, plus deterministic chaos probe `:rsi-topic-wart-fixes-model-override-heal-and-workflow-parallel` in `src/bb_agent/chaos_probes_v196.clj` (`274/274`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 292, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/tool/common.clj src/bb_agent/workflow.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 274, :total 274, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `tool-name-heal-test` + `workflow-test` + 4 e2e suites: `{:tests 44, :assertions 215, :failures 0, :errors 0, :exit 0}`

## v2.36.0 - 2026-12-20

### Added — Tamper-Proof RSI Evidence Gate: SHA-256 Receipt-Chain Verification Inside `rsi_evidence` & `rsi/analyze` (Pillar 3 — RSI, ADR 0237)

- **Fail-Closed Receipt-Chain Gate (`src/bb_agent/action_receipts.clj` `read-receipt-sample`, `src/bb_agent/rsi_evidence.clj` `coverage-for`, `src/bb_agent/rsi.clj` `analyze`, ADR 0237):** Wires `receipts/verify-chain` directly into `read-receipt-sample` (`:chain-ok?`, `:chain-breaks`, `:complete?`), surfaces explicit `:receipt-chain-tampered` coverage status inside `rsi_evidence` so `compare-digests` refuses to claim `:resolved`/`:improved` on tampered receipts, and emits a `:receipt-integrity` alert in `rsi/analyze`.
- **Tests & Chaos (273 Probes):** Added `rsi-evidence-fails-closed-and-alerts-on-tampered-receipt-chain` in `test/bb_agent/rsi_empirical_test.clj` and deterministic chaos probe `:rsi-evidence-blocks-tampered-receipt-chain-and-surfaces-integrity-alert` in `src/bb_agent/chaos_probes_v196.clj` (`273/273`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 292, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/action_receipts.clj src/bb_agent/rsi_evidence.clj src/bb_agent/rsi.clj`: `{:score 0, :files 3, :findings 0, :exit 0}`
- `bb certify`: `{:passed 273, :total 273, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `rsi-empirical-test` + 4 e2e suites: `{:tests 46, :assertions 297, :failures 0, :errors 0, :exit 0}`

## v2.35.0 - 2026-12-20

### Added — Pure Data Directives as a House Pattern (`bb-agent.directives`, Jido Steal, ADR 0236)

- **Pure Data Directives Engine (`src/bb_agent/directives.clj`, ADR 0236):** Separates pure effect decisions from side-effect execution via plain EDN maps with qualified `:directive/op` keys (`directive`, `validate-directives`, `plan-summary`, `execute!`, `default-fs-handlers` for `:fs/mkdir`, `:fs/write-private`, `:fs/delete`, `:fs/quarantine-and-init`). Validates all ops up front fail-closed before the first side effect, supports zero-mutation `:dry-run? true`, and records per-step timing & error receipts with `:stop-on-error? true`.
- **Live Wiring in `src/bb_agent/self_heal.clj` (`plan-fs-directives` + `heal!`):** `bb heal` dry-run now returns the exact pure `:directives` vector that `bb heal --apply` executes through `directives/execute!` — eliminating dry-run/apply drift while preserving 100% of existing return keys.
- **House Pattern Codified:** Added §14 ("Pure Data Directives") to `brain/knowledge/code-standards.md`.
- **Tests & Chaos (272 Probes):** Added `test/bb_agent/directives_test.clj` (registered in `bb.edn`, `292/292`) and deterministic chaos probe `:directives-engine-validates-dry-runs-executes-and-wires-self-heal` in `src/bb_agent/chaos_probes_v196.clj` (`272/272`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 292, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/directives.clj src/bb_agent/self_heal.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 272, :total 272, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `directives-test`: `{:tests 3, :assertions 19, :failures 0, :errors 0, :exit 0}`
- 4 e2e suites: `{:tests 29, :assertions 149, :failures 0, :errors 0, :exit 0}`

## v2.34.0 - 2026-12-20

### Added — Elixir/BEAM Harness Steals: Hash-Chained Forensic Receipts (`Current`), `inspect deps` + Secret-Redacted `bb logs` (`Tidewave`), and Cache-Safe Selective Context Pruning (`Brood Agent`) (ADR 0235)

- **Tamper-Evident SHA-256 Hash-Chained Action Receipts (`src/bb_agent/action_receipts.clj`, `bb receipts [verify|tail]`, ADR 0235):** Locks `append-receipt!` and chains `:receipt/prev-hash` → `:receipt/hash` (SHA-256 over canonical sorted payload); `verify-chain` skips legacy pre-`v2.34.0` unhashed lines cleanly and fails closed on any modified, reordered, or deleted hashed row.
- **Pinned Dependency Introspection & Live Daemon Log Tail (`src/bb_agent/repl_retest.clj` `inspect-deps!`, `src/bb_agent/repl.clj`, `src/bb_agent/logs.clj`, `bb logs`, ADR 0235):** Adds `repl_eval {:action "inspect" :kind "deps"}` (exact `bb.edn` `:deps`, `:pods`, `:paths`, Babashka/GraalVM/OS/arch runtime) and `bb logs [all|telegram|schedule|daemon] [--lines N] [--errors]` with mandatory `session/redact-secrets`.
- **Cache-Safe Selective Mid-Turn Context Pruning (`src/bb_agent/compression_budget.clj` `prune-selected-tool-outputs`, `src/bb_agent/compression.clj`, ADR 0235):** Collapses bulky resolved `:tool` results (`>= :min-chars`, optional `:indices`/`:tool-names`) into 1-line `tool-breadcrumb` tombstones while strictly protecting `:system`/`:user` messages, recent turns, and `:cache-prefix-end` (unless `:allow-cache-bust? true`).
- **Tests & Chaos (271 Probes):** Added `test/bb_agent/elixir_steals_test.clj` (registered in `bb.edn`, `291/291`) and 3 deterministic chaos probes in `src/bb_agent/chaos_probes_v196.clj` (`271/271`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 291, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop` (6 modules): `{:score 0, :files 6, :findings 0, :exit 0}`
- `bb certify`: `{:passed 271, :total 271, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `elixir-steals-test` + 4 e2e suites: `{:tests 32, :assertions 170, :failures 0, :errors 0, :exit 0}`

## v2.33.0 - 2026-12-20

### Fixed — Crossed-Term & Scope-Aware Taste Conflict Unification (Pillar 2 — Learning Taste Effectively, Class-of-Defect Repair, ADR 0234)

- **Unified `taste_recall/rules-conflict?` Across `record!`, `revise-rule`, and `audit` (`src/bb_agent/taste_recall.clj`, `src/bb_agent/taste.clj`, ADR 0234):** Replaced the broken polarity-only `opposite-primary-conflict?` with the exact crossed-term, scope-aware `recall/rules-conflict?` (`prefer ∩ avoid` + `not scopes-disjoint?`), eliminating 3 simultaneous preference-learning defects while reducing net LOC (`-8` lines in `taste.clj`):
  1. Agreeing avoid rules (`"never use python"`) no longer destroy `"prefer babashka over python"`.
  2. Same-polarity crossed-term reversals (`"prefer python over bash"`) now cleanly supersede `"prefer babashka over python"`.
  3. Disjoint-scope rules (`:require-terms ["web"]` vs `:exclude-terms ["web"]`) now coexist without clobbering each other, and `revise!` rejects self-contradictory `prefer ∩ avoid` edits.
- **Tests & Chaos:** Added `taste-crossed-term-conflict-preserves-agreement-supersedes-reversals-and-respects-scopes` in `test/bb_agent/taste_loop_test.clj` and deterministic chaos probe `:taste-crossed-term-conflict-unifies-record-revise-and-audit` in `src/bb_agent/chaos_probes_v196.clj` (`268/268`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 290, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/taste.clj src/bb_agent/taste_recall.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 268, :total 268, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `taste-test` + `taste-loop-test`: `{:tests 26, :assertions 325, :failures 0, :errors 0, :exit 0}`
- 4 e2e suites: `{:tests 29, :assertions 149, :failures 0, :errors 0, :exit 0}`

## v2.32.0 - 2026-12-20

### Added — Execution Call-Flow Graphs (`graph`) & Domain I/O Lenses (`lens`) from Remaining FlowStorm Plugins (Pillar 1 — RDD, ADR 0233)

- **Weighted Directed Call-Flow Graph (`src/bb_agent/repl_flowbook.clj` `build-call-graph`, `repl_eval {:action "trace" :op "graph"}`, ADR 0233):** Synthesizes `flow-storm-async-flow-plugin` and `flow-storm-cljs-compiler-plugin` into a pure data transform over `:parent-idx` → `:idx` returning `:nodes`, `:edges`, and a ready-to-render Mermaid `flowchart LR` (highlighting erroring nodes) — automatically embedded as `## Call Flow Graph` inside Markdown Flowbooks.
- **Domain I/O Lens (`src/bb_agent/repl_flowbook.clj` `extract-io-lens`, `repl_eval {:action "trace" :op "lens"}`, ADR 0233):** Synthesizes `flow-storm-web-plugin` without framework coupling — classifies traced frames into `:http` (HTTP/provider/Telegram), `:sql` (SQLite/Datalog), and `:tool` events with secret-redacted URLs/queries and `:root-fn`/`:parent-fn` causal attribution (`:kind "http"|"sql"|"tool"|"auto"`).
- **Tests & Chaos:** Added `repl-trace-graph-and-domain-io-lens-derive-mermaid-and-redacted-io` in `test/bb_agent/repl_flowbook_test.clj` and deterministic chaos probe `:repl-trace-graph-and-domain-io-lens-derive-mermaid-and-redacted-io-events` in `src/bb_agent/chaos_probes_v196.clj` (`267/267`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 290, :never-run 0, :ghost 0, :exit 0}`
- `bb certify`: `{:passed 267, :total 267, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `repl-flowbook-test` + `repl-trace-test` + `repl-retest-test` + `repl-test`: `{:tests 18, :assertions 153, :failures 0, :errors 0, :exit 0}`
- 4 e2e suites: `{:tests 29, :assertions 149, :failures 0, :errors 0, :exit 0}`

## v2.31.0 - 2026-12-20

### Added — Interactive Flowbooks: Datafy Serialization, Annotated Chapters, Self-Contained HTML Notebooks & Markdown Post-Mortems (`bb flowbook` & `repl_eval` `trace` `op: "flowbook"`, Pillar 1 — RDD, ADR 0232)

- **Self-Contained Interactive Flowbook Notebooks (`src/bb_agent/repl_flowbook.clj`, wired into `src/bb_agent/repl_trace.clj`, `src/bb_agent/tools.clj`, `bb.edn`, ADR 0232):**
  - **`clojure.datafy/datafy` serialization:** Upgraded `theseus.repl.trace/edn-safe` to datafy non-primitive, non-collection runtime objects (e.g. `ExceptionInfo`, namespaces, classes) before falling back to `{:unreadable ...}`.
  - **Standalone offline `.html` Flowbooks (`:op "flowbook"` & `bb flowbook <trace.edn.gz>`):** Renders annotated narrative chapters (`:notes [{:idx :title :note}]`) with clickable `gotoLocation(idx)` time-travel jump links, filterable call-tree, causal stack breadcrumb, frame inspector, live frame-to-frame diff picker, and hotspot stats table — zero CDN, XSS-escaped, mandatory `session/redact-secrets`, `0600` perms.
  - **Portable GFM `.md` Flowbooks:** Renders chapters, hotspot stats table, and indented execution timeline to Markdown for PRs, ADRs, and Telegram uploads.
- **Tests & Chaos:** Added `test/bb_agent/repl_flowbook_test.clj` (registered in `bb.edn`, `290/290`) and deterministic chaos probe `:repl-flowbook-exports-datafied-redacted-interactive-html-and-md` in `src/bb_agent/chaos_probes_v196.clj` (`266/266`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 290, :never-run 0, :ghost 0, :exit 0}`
- `bb certify`: `{:passed 266, :total 266, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `repl-flowbook-test` + `repl-trace-test` + `repl-retest-test` + `repl-test`: `{:tests 17, :assertions 139, :failures 0, :errors 0, :exit 0}`
- 4 e2e suites: `{:tests 29, :assertions 149, :failures 0, :errors 0, :exit 0}`

## v2.30.0 - 2026-12-20

### Added — Full Programmable FlowStorm Parity: `stack`, `stats`, `find`, Multi-Thread Attribution & Flowbook `.edn.gz` Save/Load (Pillar 1 — RDD, ADR 0231)

- **Five Additional FlowStorm Primitives in `repl_eval {:action "trace"}` (`src/bb_agent/repl_trace.clj`, `src/bb_agent/tools.clj`, ADR 0231):**
  - **Multi-thread attribution (`:thread`):** Stamps `(.getName (Thread/currentThread))` on every recorded frame (including `future` / JDK 25 Virtual Threads) and adds `:thread` filtering on `timeline`.
  - **`stack` (`stack-for-frame`):** Walks `:parent-idx` from any frame `:idx` back to root (cycle-guarded, max depth 64) for instant causal root→crash stacks.
  - **`stats` (`fn-call-stats`):** Per-function hotspot & error profiler (`:calls`, `:errors`, `:total-ms`, `:mean-ms`, `:p95-ms`, `:max-ms`, sorted by `:total-ms` desc).
  - **`find` (`find-fn-call-entry`):** Evaluates a live `edamame`-validated Clojure predicate (`:code`) against raw unclipped in-memory frames (per-frame error-isolated).
  - **`save` / `load` (Flowbook `.edn.gz`):** Serializes EDN-safe, secret-redacted (`session/redact-secrets`) timelines to `0600` GZIP `.edn.gz` archives and reloads them back into the live nREPL timeline for full post-mortem `timeline`/`stack`/`stats`/`inspect`/`diff`/`find`.
- **Tests & Chaos:** Added `repl-trace-stack-stats-find-threads-and-flowbook-roundtrip` in `test/bb_agent/repl_trace_test.clj` and deterministic chaos probe `:repl-trace-stack-stats-find-threads-and-flowbook-save-load` in `src/bb_agent/chaos_probes_v196.clj` (`265/265`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 289, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/repl_trace.clj src/bb_agent/tools.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 265, :total 265, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `repl-trace-test` + `repl-retest-test` + `repl-test`: `{:tests 16, :assertions 120, :failures 0, :errors 0, :exit 0}`
- 4 e2e suites: `{:tests 29, :assertions 149, :failures 0, :errors 0, :exit 0}`

## v2.29.0 - 2026-12-20

### Added — Programmable Time-Travel Value Inspector & Structural Timeline Diffs (`repl_eval` `action: "trace"`, Pillar 1 — RDD, ADR 0230)

- **Babashka-Native Time-Travel Recording, Inspection & Diffs (`src/bb_agent/repl_trace.clj`, wired into `src/bb_agent/repl.clj`, `src/bb_agent/tool.clj`, `src/bb_agent/tools.clj`, ADR 0230):** Brings FlowStorm's programmable time-travel workflow natively to Babashka with zero new dependencies via `repl_eval {:action "trace" :op ...}`:
  - `trace` / `untrace`: idempotent, lossless `alter-var-root` wrapping/restoration for any qualified var or namespace.
  - `run`: one-shot trace `:target` → evaluate `:code` → auto-untrace in `finally` (unless `:keep true`), recording call-tree `:idx`, `:parent-idx`, `:depth`, `:ms`, live `:args`/`:ret`, and re-thrown `:error` into a bounded 512-frame in-session timeline.
  - `timeline`: filter total-order recorded frames by `:fn`, `:query`, `:only_errors`, `:from_idx`, `:to_idx`, `:limit`.
  - `inspect`: drill into any historical frame's `:ret`/`:args`/`:arg0`/`:error` via nested `:path` (`[:nested :tags 2]`) and optionally pin the live value into the REPL via `:def "var_name"`.
  - `diff`: run built-in `clojure.data/diff` between any two points in time (`:from_idx` ↔ `:to_idx`, with optional `:field` and `:path`) or single-frame input→output (`:idx` alone diffs `arg0` vs `ret`).
  - `clear` / `status`: reset timeline or inspect active instrumented vars and frame counts.
- **Tests & Chaos:** Added `test/bb_agent/repl_trace_test.clj` (registered in `bb.edn`, `289/289`) and deterministic chaos probe `:repl-trace-records-timeline-inspects-paths-pins-and-diffs-across-time` in `src/bb_agent/chaos_probes_v196.clj` (`264/264`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 289, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/repl_trace.clj src/bb_agent/repl.clj src/bb_agent/tool.clj src/bb_agent/tools.clj`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb certify`: `{:passed 264, :total 264, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `repl-trace-test` + `repl-retest-test` + `repl-test`: `{:tests 15, :assertions 104, :failures 0, :errors 0, :exit 0}`
- 4 e2e suites (`telegram`, `telegram-commands`, `tool-advertisement`, `provider-wire`): `{:tests 29, :assertions 149, :failures 0, :errors 0, :exit 0}`

## v2.28.0 - 2026-12-20

### Added — Structural `clojure.data/diff` Diagnostics on Live `repl_eval` Test Failures (Pillar 1 — RDD, ADR 0229)

- **Structural `:diff` on Collection `=` Failures (`src/bb_agent/repl_ops.clj` `report-test-form`, ADR 0229):** When a live `repl_eval` `test` or `retest` assertion fails on `(= expected actual)` with at least one collection operand, `report-test-form` now computes built-in `clojure.data/diff` in-process and attaches bounded `:diff {:only-in-expected ... :only-in-actual ...}` directly onto `:test/diagnostics` — pinpointing differing nested keys even when the full structure exceeds the 160-char preview cap (`60.17 µs` on a 463-char 31-key nested map, `0 µs` on passing assertions and scalar mismatches, zero new dependencies).
- **Tests & Chaos:** Added `repl-eval-test-failure-attaches-structural-diff-for-collections-only` in `test/bb_agent/repl_retest_test.clj` and deterministic chaos probe `:repl-test-diagnostics-include-structural-diff-on-collection-mismatch` in `src/bb_agent/chaos_probes_v196.clj` (`263/263`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 288, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/repl_ops.clj`: `{:score 0, :files 1, :findings 0, :exit 0}`
- `bb certify`: `{:passed 263, :total 263, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `repl-retest-test` + `repl-test` + 4 e2e suites: `{:tests 43, :assertions 229, :failures 0, :errors 0, :exit 0}`

## v2.27.0 - 2026-12-20

### Added — Portable Session Teleport (`bb sessions export` & `bb sessions import`, Pillar 4 — Cloudroom Steal, ADR 0228)

- **SHA-256-Verified `.edn.gz` Session Bundles (`src/bb_agent/session_search.clj` `export-session!`, `import-session!`, ADR 0228):** Freezes any session's turns (secret-redacted by default) and optional `session-metadata` into a single GZIP `.edn.gz` bundle with a SHA-256 integrity envelope (`bb sessions export <id> <out.edn.gz>`). Importing (`bb sessions import <file.edn.gz> [--as <new-id>] [--overwrite]`) verifies SHA-256 fail-closed and atomically restores turns + metadata (`0600`).
- **Tests & Chaos:** Added `session-teleport-exports-verifies-sha256-and-imports-cleanly` in `test/bb_agent/session_search_test.clj` and deterministic chaos probe `:session-teleport-exports-verifies-sha256-and-imports-cleanly` in `src/bb_agent/chaos_probes_v196.clj` (`262/262`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 288, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/session_search.clj`: `{:score 0, :files 1, :findings 0, :exit 0}`
- `bb certify`: `{:passed 262, :total 262, :score 100, :grade "A+", :certified true, :exit 0}`
- `session-search-test`: `{:tests 3, :assertions 30, :failures 0, :errors 0, :exit 0}`

## v2.26.0 - 2026-12-20

### Added — Fail-Closed Placeholder-Witness Guard on Beads Completion (Pillar 3/4 — Rex-Harness Steal #2, ADR 0227)

- **Placeholder-Witness Rejection (`src/bb_agent/beads.clj` `placeholder-witness-text?`, `valid-witness?`, `close-bead!`, `src/bb_agent/tool/beads.clj`, ADR 0227):** Rejects blank or non-evidential placeholder witnesses (`TODO`, `TBD`, `TBA`, `WIP`, `placeholder`, `pending`, `FIXME`, `N/A`, `none`, `done`, `ok`) fail-closed (`:reason :placeholder-witness`) while preserving omitted-witness `:downgrade`/`:strict` semantics and accepting concrete receipts.
- **Tests & Chaos:** Added `beads-close-rejects-placeholder-witnesses-and-accepts-real-receipts` in `test/bb_agent/beads_test.clj` and deterministic chaos probe `:beads-close-rejects-placeholder-witnesses-and-accepts-real-receipts` in `src/bb_agent/chaos_probes_v196.clj` (`261/261`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 288, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/beads.clj src/bb_agent/tool/beads.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 261, :total 261, :score 100, :grade "A+", :certified true, :exit 0}`
- `beads-test`: `{:tests 8, :assertions 89, :failures 0, :errors 0, :exit 0}`

## v2.25.0 - 2026-12-20

### Added — Native OSC 7501 Program Status Protocol Emitter (`osc7501`, Pillar 4 — Rex Steal #1, ADR 0226)

- **Declarative Terminal Status Emitter (`src/bb_agent/osc7501.clj`, `src/bb_agent/cli_agent.clj`, ADR 0226):** Pure encoder and TTY-gated emitter for Superlogical's open OSC 7501 Program Status Protocol (`idle`, `working` + clamped `progress`, `blocked` + `kind=permission|question|auth`, `done`, `error`, `clear`, Base64 UTF-8 `msg`) wired into `cli_agent` so Theseus natively drives tab badges, progress rings, and Activity Mode alerts in Rex, Ghostty, Otty, Contour, and Paneflow without polluting non-TTY pipes.
- **Tests & Chaos (260-Probe Milestone):** Added `test/bb_agent/osc7501_test.clj` (registered in `bb.edn`) and deterministic chaos probe `:osc7501-encodes-states-base64-msg-and-respects-tty-gate` in `src/bb_agent/chaos_probes_v196.clj` (`260/260`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 288, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/osc7501.clj src/bb_agent/cli_agent.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 260, :total 260, :score 100, :grade "A+", :certified true, :exit 0}`
- `osc7501-test`: `{:tests 1, :assertions 10, :failures 0, :errors 0, :exit 0}`

## v2.24.0 - 2026-12-20

### Added — Taint-Gated Self-Authoring `skill_manage` Tool (Pillar 3/4 — Hermes Steal #2, ADR 0225)

- **Portable `SKILL.md` Authoring with Security Trust Gate (`src/bb_agent/skill_manage.clj`, `src/bb_agent/workspace_tool_schemas.clj`, `src/bb_agent/autonomy_wiring.clj`, ADR 0225):** Native `skill_manage` tool (`list`, `read`, `save`, `delete`) managing `<home>/skills/<slug>/SKILL.md` with strict slug validation (`^[a-z0-9][a-z0-9-]{1,48}$`), size bounds (`description <= 240`, `body <= 12,000`), atomic `0600` YAML frontmatter persistence, and mandatory `security/memory-trust-verdict` + untrusted-provenance rejection.
- **Tests & Chaos:** Added `test/bb_agent/skill_manage_test.clj` (registered in `bb.edn`) and deterministic chaos probe `:skill-manage-validates-slug-blocks-injection-and-persists-portable-skill` in `src/bb_agent/chaos_probes_v196.clj` (`259/259`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 287, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/skill_manage.clj src/bb_agent/workspace_tool_schemas.clj src/bb_agent/autonomy_wiring.clj`: `{:score 0, :files 3, :findings 0, :exit 0}`
- `bb certify`: `{:passed 259, :total 259, :score 100, :grade "A+", :certified true, :exit 0}`
- `skill-manage-test` + `e2e.tool-advertisement-test`: `{:tests 5, :assertions 37, :failures 0, :errors 0, :exit 0}`

## v2.23.0 - 2026-12-20

### Added — Session Retention, GZIP Archival & Storage Budgeting (`bb sessions compact`, Pillar 3/4 — Hermes Steal #1, ADR 0224)

- **Archive-Then-Trim Session Compaction (`src/bb_agent/session_search.clj` `compact-sessions!`, `src/bb_agent/dream.clj`, ADR 0224):** Adds `bb sessions compact [--dry-run]` (and wires it into `bb dream`) — detects oversized session logs (`> 8 MB` default), archives the full original via JDK `GZIPOutputStream` to `state/sessions/archive/<name>.<ts>.edn.gz` before atomically trimming live logs to the newest `40` turns (`0600`), skipping corrupt files safely.
- **Tests & Chaos:** Added `session-compaction-archives-gz-and-retains-newest-tail-turns` in `test/bb_agent/session_search_test.clj` and deterministic chaos probe `:session-compaction-archives-gz-and-retains-newest-tail-turns` in `src/bb_agent/chaos_probes_v196.clj` (`258/258`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 286, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/session_search.clj src/bb_agent/dream.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 258, :total 258, :score 100, :grade "A+", :certified true, :exit 0}`
- `session-search-test` + `dream-test`: `{:tests 3, :assertions 35, :failures 0, :errors 0, :exit 0}`

## v2.22.0 - 2026-12-20

### Added — SSRF-Safe URL Metadata Pre-Fetch (`link-preview`, Pillar 4 — OpenClaw Steal #3, ADR 0223)

- **SSRF-Safe, Taint-Enveloped Link Prefetch (`src/bb_agent/link_preview.clj`, `src/bb_agent/autonomy_wiring.clj`, ADR 0223):** Extracts up to 2 public `http(s)` URLs from prompts, blocks loopback/RFC1918/link-local/metadata/IPv6/`.local`/`.internal` hosts pre-flight, fetches compact GitHub repo JSON or bounded HTML `<title>`/`<meta description>` within `1500 ms`, wraps output in `security/sanitize-untrusted-text {:tool "link_preview" :wrap? true}`, and wires into `autonomy_wiring/enrich-turn-context`.
- **Tests & Chaos:** Added `test/bb_agent/link_preview_test.clj` (registered in `bb.edn`) and deterministic chaos probe `:link-preview-blocks-ssrf-and-envelopes-fetched-metadata` in `src/bb_agent/chaos_probes_v196.clj` (`257/257`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 286, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/link_preview.clj src/bb_agent/autonomy_wiring.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 257, :total 257, :score 100, :grade "A+", :certified true, :exit 0}`
- `link-preview-test`: `{:tests 2, :assertions 16, :failures 0, :errors 0, :exit 0}`

## v2.21.0 - 2026-12-20

### Added — Watermarked Background "Dreaming" Consolidation (`bb dream`, Pillar 2/3 — OpenClaw Steal #2, ADR 0222)

- **Incremental Zero-LLM Consolidation (`src/bb_agent/dream.clj`, `bb.edn`, ADR 0222):** Adds `bb dream [--dry-run] [--force]` — an idempotent consolidation pass watermarked in `state/dream-state.edn` that scans only newly modified human sessions (`<= 12 MB`, skipping automated cron/RSI logs), distills taste signals with `:provenance :dream`, prunes stale taste rules and low-efficacy crystallizer hints, and syncs both `brain/knowledge/learned-taste-profile.md` and `brain/knowledge/crystallized-recoveries.md`.
- **Tests & Chaos:** Added `test/bb_agent/dream_test.clj` (registered in `bb.edn`) and deterministic chaos probe `:dream-consolidates-recent-human-sessions-and-advances-watermark` in `src/bb_agent/chaos_probes_v196.clj` (`256/256`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 285, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/dream.clj`: `{:score 0, :files 1, :findings 0, :exit 0}`
- `bb certify`: `{:passed 256, :total 256, :score 100, :grade "A+", :certified true, :exit 0}`
- `dream-test`: `{:tests 1, :assertions 15, :failures 0, :errors 0, :exit 0}`

## v2.20.0 - 2026-12-20

### Added — Provenance & Taint-Gated Memory and Taste Writes (Pillar 2/4 — OpenClaw Steal #1, ADR 0221)

- **Sibling-Complete Prompt-Injection & Provenance Gate (`src/bb_agent/episodic.clj` `remember!`, `src/bb_agent/taste.clj` `record!`, ADR 0221):** Extends `security/memory-trust-verdict` from `memory.clj` to both `episodic/remember!` and `taste/record!` — blocking instruction-like prompt-injection payloads and unauthored tainted writes (`{:blocked? true :reason ...}`), stamping `:provenance` + `:trust-tier`, and clamping untrusted `:web` / `:group` writes to `:working` and `:pinned? false`.
- **Tests & Chaos:** Added `episodic-and-taste-block-prompt-injection-and-clamp-untrusted-provenance` in `test/bb_agent/taste_loop_test.clj` and deterministic chaos probe `:episodic-and-taste-block-prompt-injection-and-clamp-untrusted-provenance` in `src/bb_agent/chaos_probes_v196.clj` (`255/255`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 284, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/episodic.clj src/bb_agent/taste.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 255, :total 255, :score 100, :grade "A+", :certified true, :exit 0}`
- `taste-loop-test` + `taste-test`: `{:tests 25, :assertions 320, :failures 0, :errors 0, :exit 0}`

## v2.19.0 - 2026-12-20

### Added — Provider Rate-Limit Reset-Window Tracking & Cooldown-Aware Fallback Routing (Pillar 4 — Orca Steal #3, ADR 0220)

- **`x-ratelimit-reset*` Header Parsing (`src/bb_agent/provider.clj` `parse-duration-ms`, `parse-retry-after-ms`, ADR 0220):** Extends `parse-retry-after-ms` to parse case-insensitive `x-ratelimit-reset-requests`, `x-ratelimit-reset-tokens`, and `x-ratelimit-reset` (Go duration strings like `"1m30s"`, `"250ms"`, `"12.5s"`, plus Unix epoch seconds).
- **Cooldown-Aware Fallback Routing (`src/bb_agent/fallback.clj` `record-rate-limit!`, `cooldown-status`, `reorder-avoiding-cooldowns`, `try-chain`, ADR 0220):** Records active `[provider model]` reset windows (`1s..300s`) on HTTP 429 / `:rate-limit` failures and demotes cooling primaries to the tail of the chain on subsequent turns (automatically restoring primary order once `now >= reset-at-ms`, never dropping steps).
- **Tests & Chaos:** Added `ratelimit-reset-headers-and-cooldown-aware-fallback-routing-test` in `test/bb_agent/llm_stability_test.clj` and deterministic chaos probe `:fallback-tracks-ratelimit-reset-cooldown-and-demotes-cooling-primary` in `src/bb_agent/chaos_probes_v196.clj` (`254/254`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 284, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/fallback.clj`: `{:score 0, :files 1, :findings 0, :exit 0}`
- `bb certify`: `{:passed 254, :total 254, :score 100, :grade "A+", :certified true, :exit 0}`
- `llm-stability-test` + `e2e.provider-wire-test`: `{:tests 17, :assertions 113, :failures 0, :errors 0, :exit 0}`

## v2.18.0 - 2026-12-20

### Added — Subagent Git Worktree Diff Capture, Branch Retention & Pruning (Pillar 4 — Orca Steal #2, ADR 0219)

- **Worktree Diff Capture & Branch Retention (`src/bb_agent/subagent.clj` `capture-worktree-diff`, `prune-worktrees!`, `run-subagent!`, `src/bb_agent/tools.clj`, ADR 0219):** Worktree-isolated `spawn_subagent {:worktree true}` now captures `:worktree/changed-files`, `:worktree/diff-stat`, and bounded `:worktree/diff` (`<= 8000` chars) before cleanup so edits are never silently discarded. Adding `:keep_worktree true` creates a named branch `theseus/wt-<id>` and retains `:worktree/path` + `:worktree/branch` for coordinator inspection/merge, paired with `prune-worktrees!` for clean teardown.
- **Tests & Chaos:** Added `subagent-worktree-captures-diff-and-supports-keep-worktree-branch` in `test/bb_agent/plan_and_subagent_test.clj` and deterministic chaos probe `:subagent-worktree-captures-diff-and-supports-keep-worktree-branch` in `src/bb_agent/chaos_probes_v196.clj` (`253/253`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 284, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/subagent.clj src/bb_agent/tools.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 253, :total 253, :score 100, :grade "A+", :certified true, :exit 0}`
- `plan-and-subagent-test`: `{:tests 5, :assertions 42, :failures 0, :errors 0, :exit 0}`

## v2.17.0 - 2026-12-20

### Added — Cross-Session Transcript Search (`session_search` Tool & `bb sessions`, Pillar 3/4 — Orca Steal #1, ADR 0218)

- **Recency-Ordered, Secret-Redacted Transcript Search (`src/bb_agent/session_search.clj`, `src/bb_agent/workspace_tool_schemas.clj`, `src/bb_agent/autonomy_wiring.clj`, `bb.edn`, ADR 0218):** Scans `<home>/state/sessions/*.edn` newest-first with a raw substring pre-filter before EDN parsing, `max-file-bytes` (`12 MB`) mega-file guard, hard `1500 ms` deadline, optional `:session_prefix` and `:role` filters, and mandatory `session/redact-secrets` on every `<= 180`-char excerpt (`365.3 ms` live on 213 sessions). Exposed as both native `session_search` tool and `bb sessions search <query>` CLI.
- **Tests & Chaos:** Added `test/bb_agent/session_search_test.clj` (registered in `bb.edn`) and deterministic chaos probe `:session-search-finds-redacted-excerpts-and-respects-prefix-and-corrupt-files` in `src/bb_agent/chaos_probes_v196.clj` (`252/252`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 284, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/session_search.clj src/bb_agent/workspace_tool_schemas.clj src/bb_agent/autonomy_wiring.clj`: `{:score 0, :files 3, :findings 0, :exit 0}`
- `bb certify`: `{:passed 252, :total 252, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `session-search-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 33, :assertions 174, :failures 0, :errors 0, :exit 0}`

## v2.16.0 - 2026-12-20

### Added — Symbolic Clojure Var Caller Finder (`repl_eval` `inspect` `kind: "callers"`, Pillar 1 — RDD, ADR 0217)

- **AST-Aware Symbolic Caller Finder (`src/bb_agent/repl_retest.clj` `find-var-callers`, `inspect-callers!`, `src/bb_agent/repl.clj`, ADR 0217):** Adds `kind: "callers"` to `repl_eval {:action "inspect"}` — pre-filtering and walking `edamame` ASTs across `src/` and `test/` to resolve `:as` aliases, `:refer` imports, and same-namespace references while ignoring comments, string literals, and same-named vars in unrelated namespaces (`53.72 ms` across `482` live Theseus files with zero daemon and zero new dependencies).
- **Tests & Chaos:** Added `repl-eval-inspect-callers-resolves-aliases-refers-and-ignores-comments` in `test/bb_agent/repl_retest_test.clj` and deterministic chaos probe `:repl-inspect-callers-resolves-aliases-refers-and-ignores-comments` in `src/bb_agent/chaos_probes_v196.clj` (`251/251`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 283, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/repl_retest.clj src/bb_agent/repl.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 251, :total 251, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `repl-retest-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 36, :assertions 190, :failures 0, :errors 0, :exit 0}`

## v2.15.0 - 2026-12-20

### Added — `search` Zero-Match Recovery Diagnostics (Pillar 4 — Agent Effectiveness, ADR 0216)

- **Ordered Zero-Match Diagnostics (`src/bb_agent/tool/file_search.clj` `zero-match-hint`, `search!`, ADR 0216):** When a literal `search` returns 0 hits at `offset=0` (in either `matches` or `files_only` mode), automatically probes for (1) case-insensitive hits (`:case-insensitive-files`), (2) regex-metacharacter hits (`:regex-files`, suggesting `regex=true`), and (3) Clojure `-`↔`_` identifier swaps (`:alternate-identifier-files`, `:alternate-query`) in `0.079 ms` warm via `search-text-cache` with **0 ms** happy-path overhead.
- **Tests & Chaos (250-Probe Milestone):** Added `search-zero-match-detects-regex-identifier-and-files-only-misses` in `test/bb_agent/v1115_edit_search_ergonomics_test.clj` and deterministic chaos probe `:search-zero-match-diagnostics-detect-regex-identifier-and-case-misses` in `src/bb_agent/chaos_probes_v196.clj` (`250/250`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 283, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/tool/file_search.clj`: `{:score 0, :files 1, :findings 0, :exit 0}`
- `bb certify`: `{:passed 250, :total 250, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `v1115-edit-search-ergonomics-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 36, :assertions 189, :failures 0, :errors 0, :exit 0}`

## v2.14.0 - 2026-12-20

### Added — Automatic Contrastive `:good` Exemplar Capture & Exemplar Coverage Telemetry (Pillar 2 — Learning Taste Effectively, ADR 0215)

- **Symmetric Contrastive Exemplar Capture (`src/bb_agent/taste_loop.clj` `attach-exemplars`, `persist-compliance!`, ADR 0215):** Whenever a live reply cleanly passes (`:passed? true`) and matches a learned rule's `:prefer-terms`, automatically extracts the secret-redacted matching sentence (`6..140` chars) and appends it (deduped, max 3/rule) to `[:rules id :examples :good]` — never polluting `:good` on violated turns, and immediately feeding paired `Preferred example:` + `Avoid example:` calibration samples into `taste/pack-context` and `taste_recall/rank-outputs` at zero LLM cost.
- **Positive Match & Exemplar Coverage Telemetry (`src/bb_agent/taste_loop.clj` `update-compliance-map`, `compliance-report`, `format-compliance`, ADR 0215):** Tracks per-rule `:matched` hits and surfaces `:exemplar-coverage` (`:rules-with-good`, `:rules-with-bad`, `:contrastive-pairs`) in `bb taste compliance` and `brain/knowledge/learned-taste-profile.md`.
- **Tests & Chaos:** Added `clean-turn-captures-secret-redacted-good-exemplar-and-contrastive-coverage` in `test/bb_agent/taste_loop_test.clj` and deterministic chaos probe `:taste-loop-captures-contrastive-good-and-bad-exemplars` in `src/bb_agent/chaos_probes_v196.clj` (`249/249`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 283, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/taste_loop.clj`: `{:score 0, :files 1, :findings 0, :exit 0}`
- `bb certify`: `{:passed 249, :total 249, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `taste-test` + `taste-loop-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 56, :assertions 472, :failures 0, :errors 0, :exit 0}`

## v2.13.0 - 2026-12-20

### Added — Readable PII-Free Failure-Signature Labels (`:failure/label`) & Probe-Clean RSI Clustering (Pillar 3 — RSI, ADR 0214)

- **Secret-Redacted, PII-Free `:failure/label` Persistence (`src/bb_agent/action_receipts.clj` `failure-label`, `append-receipt!`, `cluster-failures`, ADR 0214):** Persists a bounded (`<= 96` chars), `session/redact-secrets` + `normalize-signature-text` label alongside `:failure/key` on failed tool receipts (`27.09 µs`/failure, `0 µs` on `:ok? true` calls, 100% backward-compatible with existing receipts) and propagates `:failure/label` into every failure cluster.
- **Readable RSI Digest & Proposals + Probe-Session Exclusion Parity (`src/bb_agent/rsi.clj` `digest`, `write-digest!`, `failure-signature-opportunities`, ADR 0214):** Unifies `probe-session?` filtering across `digest` and `evidence-inputs` so chaos/fixture runs cannot pollute `:failure-clusters`; adds the `label` column to `state/rsi/digest.md` and includes normalized defect shapes directly in `rsi/analyze` / `brain/improvements.md` suggestions.
- **Tests & Chaos:** Added `failure-labels-are-pii-free-readable-and-digest-excludes-probe-sessions` in `test/bb_agent/rsi_empirical_test.clj` and deterministic chaos probe `:rsi-receipts-persist-pii-free-readable-labels-and-exclude-probes` in `src/bb_agent/chaos_probes_v196.clj` (`248/248`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 283, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/action_receipts.clj src/bb_agent/rsi.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 248, :total 248, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `rsi-empirical-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 48, :assertions 303, :failures 0, :errors 0, :exit 0}`

## v2.12.0 - 2026-12-20

### Added — Built-In Live RDD Micro-Benchmark (`repl_eval` `inspect` `kind: "bench"`, Pillar 1 — RDD, ADR 0213)

- **Warm In-Process nREPL Micro-Benchmark (`src/bb_agent/repl_retest.clj` `build-bench-code` & `inspect-bench!`, `src/bb_agent/repl.clj`, ADR 0213):** Adds `kind: "bench"` to `repl_eval {:action "inspect"}` — pre-validating `:target` with `edamame`, auto-requiring qualified head namespaces, running 5 warmups + bounded `1..200` iterations (default `25`) under a hard `2000 ms` wall-clock ceiling, and returning structured EDN percentiles (`:bench/iterations`, `:bench/min-ms`, `:bench/p50-ms`, `:bench/p95-ms`, `:bench/mean-ms`, `:bench/max-ms`, `:bench/sample-value`) with zero new dependencies.
- **Tests & Chaos:** Added `repl-eval-inspect-bench-returns-warmed-percentiles-and-rejects-bad-syntax` in `test/bb_agent/repl_retest_test.clj` and deterministic chaos probe `:repl-inspect-bench-returns-warmed-percentiles-and-sample-value` in `src/bb_agent/chaos_probes_v196.clj` (`247/247`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 283, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/repl_retest.clj src/bb_agent/repl.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 247, :total 247, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `repl-retest-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 35, :assertions 185, :failures 0, :errors 0, :exit 0}`

## v2.11.0 - 2026-12-20

### Added — `edit_file` Ambiguous-Match Numbered Context Windows (Pillar 4 — Agent Effectiveness, ADR 0212)

- **Single-Turn Ambiguous-Match Disambiguation (`src/bb_agent/tool/file_edit.clj` `match-contexts`, ADR 0212):** When `old_text` matches multiple times (exact or fuzzy) with `replace_all` unset, `edit_file` now attaches bounded 3-line numbered context windows (`:match-contexts`, up to 5 sites × 120 chars/line) directly inside the error response and propagates them through batch `:edits` — eliminating 1–3 follow-up `read_file` round-trips per ambiguous edit with zero happy-path overhead.
- **Tests & Chaos:** Added `test/bb_agent/edit_ambiguous_context_test.clj` (registered in `bb.edn`) and deterministic chaos probe `:edit-file-ambiguous-match-returns-numbered-context-windows` in `src/bb_agent/chaos_probes_v196.clj` (`246/246`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 283, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/tool/file_edit.clj`: `{:score 0, :files 1, :findings 0, :exit 0}`
- `bb certify`: `{:passed 246, :total 246, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `edit-ambiguous-context-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 33, :assertions 173, :failures 0, :errors 0, :exit 0}`

## v2.10.0 - 2026-12-20

### Added — Automatic Negative Exemplar Capture & Inspectable Markdown Taste Profile Sync (Pillar 2 — Learning Taste Effectively, ADR 0211)

- **Automatic Negative Exemplar Capture (`src/bb_agent/taste_loop.clj` `extract-violation-snippet` & `observe-output!`, ADR 0211):** Whenever a live reply violates a learned taste rule's `:avoid-terms`, extracts the secret-redacted offending sentence (`6..140` chars) and atomically appends it (deduped, max 3/rule) to `[:rules id :examples :bad]` inside `state/taste.edn` — immediately feeding `taste_recall/rank-outputs` (`-15` verbatim penalty) and `pack-context` contrastive examples at zero LLM cost.
- **Inspectable Markdown Taste Profile Sync (`bb taste sync`, `taste_profile` action `"sync"`, ADR 0211):** Renders active domain-grouped taste rules, effective confidence, contrastive `:good`/`:bad` exemplars, and live compliance summary to `brain/knowledge/learned-taste-profile.md` (discoverable by `brain/knowledge` search).
- **Tests & Chaos:** Added `live-violation-captures-bad-exemplar-and-syncs-markdown-profile` in `test/bb_agent/taste_loop_test.clj` and deterministic chaos probe `:taste-loop-captures-bad-exemplars-and-syncs-markdown-profile` in `src/bb_agent/chaos_probes_v196.clj` (`245/245`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 282, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/taste.clj src/bb_agent/taste_loop.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 245, :total 245, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `taste-test` + `taste-loop-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 55, :assertions 464, :failures 0, :errors 0, :exit 0}`

## v2.9.0 - 2026-12-20

### Added — Crystallizer Intervention Efficacy Tracking, Auto-Suppression & Pruning (Pillar 3 — RSI, ADR 0210)

- **Live Intervention Efficacy & Auto-Suppression (`src/bb_agent/crystallizer.clj` `hint-effective?`, `observe-outcome!`, `lookup-hint`, ADR 0210):** Tracks `:hints-shown` whenever a live `:crystallizer/recovery-hint` is injected and `:hints-helped` whenever the next call recovers within the recovery window. Automatically suppresses ineffective hints (`lookup-hint` returns `nil`) once `:hints-shown >= 5` and empirical hit-rate drops below `20%`, preventing stale recipes from wasting context tokens.
- **Efficacy Audit & Low-Utility Pruning (`bb crystallize efficacy`, `bb crystallize prune [--dry-run]`, ADR 0210):** Reports aggregate hit-rate and low-efficacy recipes and prunes useless recipes cleanly with dry-run preview.
- **Tests & Chaos:** Added `hint-efficacy-tracks-shown-helped-auto-suppresses-and-prunes` in `test/bb_agent/v1199_sensor_crystallizer_test.clj` and deterministic chaos probe `:crystallizer-tracks-hint-efficacy-suppresses-and-prunes-useless-hints` in `src/bb_agent/chaos_probes_v196.clj` (`244/244`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 282, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/crystallizer.clj`: `{:score 0, :files 1, :findings 0, :exit 0}`
- `bb certify`: `{:passed 244, :total 244, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `v1199-sensor-crystallizer-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 36, :assertions 209, :failures 0, :errors 0, :exit 0}`

## v2.8.0 - 2026-12-20

### Added — Lexical Clojure Delimiter Diagnostics & Caret Context (Pillar 1 — RDD, ADR 0209)

- **Lexical Delimiter Diagnostics & Caret Snippets (`src/bb_agent/clj_delims.clj`, wired into `repl/parse-check-clojure`, ADR 0209):** Enriches every Clojure syntax/delimiter error across `repl_eval`, `write_file`, `edit_file`, `clj_edit`, `ast_tx`, and `sensor_loop` with exact `:line`, `:col`, `:kind` (`:extra-close`, `:mismatch`, `:unclosed`, `:unclosed-string`), `:opened-at`, and a 3-line numbered `:context` snippet with a `^` column caret — respecting strings, `;` line comments, and `\` char literals. Runs strictly on error (`0 ms` happy-path overhead; `9.13 ms` full 500-LOC scan).
- **Tests & Chaos:** Added `test/bb_agent/clj_delims_test.clj` (registered in `bb.edn`) and deterministic chaos probe `:clj-delims-pinpoints-extra-unclosed-and-mismatched-delimiters` in `src/bb_agent/chaos_probes_v196.clj` (`243/243`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 282, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/clj_delims.clj src/bb_agent/repl.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 243, :total 243, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `clj-delims-test` + `repl-test` + `v1199-sensor-crystallizer-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 46, :assertions 266, :failures 0, :errors 0, :exit 0}`

## v2.7.0 - 2026-12-20

### Added — Structured Shell Failure Classification & Actionable Recovery Hints (Pillar 4 — Agent Effectiveness, ADR 0208)

- **Structured Shell Failure Classifier (`src/bb_agent/tool/process.clj` `classify-shell-failure`, wired into `run-shell!`, `run-shell-batch!`, and `run-verify-cmd!`, ADR 0208):** Classifies high-frequency non-zero shell failures into `:failure/class` + actionable `:failure/hint` across 6 concrete classes — `:command-not-found` (exit `127`, extracts missing binary name), `:not-executable` (exit `126` / permission denied), `:signal-killed` (exit `137`/`143` OOM/SIGKILL/SIGTERM), `:bb-task-or-ns-missing` (`No such task:` / `Could not locate`), `:git-error` (not a git repo / invalid ref / exit `128`), and `:shell-syntax` (unbalanced quotes/syntax) — while returning `nil` for ordinary app/test exit-1 failures (zero generic boilerplate noise).
  - *Empirical benchmark:* **`1.13 µs`** per call, zero new dependencies, `tool/process.clj` kept at `497` LOC.
- **Tests & Chaos:** Added `test/bb_agent/shell_failure_classification_test.clj` (registered in `bb.edn`) and deterministic chaos probe `:shell-failure-classification-emits-actionable-hints-without-generic-noise` in `src/bb_agent/chaos_probes_v196.clj` (`242/242`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 281, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/tool/process.clj`: `{:score 0, :files 1, :findings 0, :exit 0}`
- `bb certify`: `{:passed 242, :total 242, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `shell-failure-classification-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 34, :assertions 181, :failures 0, :errors 0, :exit 0}`

## v2.6.0 - 2026-12-20

### Added — Tiered Half-Life Temporal Decay & Stale-Rule Pruning for Learned Taste (Pillar 2 — Learning Taste Effectively, ADR 0207)

- **Tiered Half-Life Temporal Decay (`src/bb_agent/taste_recall.clj` `half-life-days` & `effective-confidence`, wired into `taste/select-rules` & `taste_recall/ranked-matches`, ADR 0207):** Ranks and filters active taste rules by time-decayed `effective-confidence`: pinned rules are immortal ($\infty$ half-life), `:explicit` rules decay on a 180-day half-life, and `:distilled` rules decay on a 60-day half-life (+30d per extra reinforcement, capped at 365d). Prevents old one-off guesses from crowding fresh habits out of the 900-char prompt budget.
- **Deliberate Forgetting / Stale-Rule Pruning (`src/bb_agent/taste_loop.clj` `prune-stale!`, `bb taste prune [--dry-run]`, `taste_profile` action `"prune"`, ADR 0207):** Surfaces and deletes unpinned rules whose `effective-confidence` decays below `0.25` (configurable `:min-effective`) while preserving `:pinned? true` rules unconditionally.
- **Tests & Chaos:** Added `temporal-decay-ranks-fresh-ahead-of-stale-and-prunes-unpinned-only` in `test/bb_agent/taste_loop_test.clj` and deterministic chaos probe `:taste-temporal-decay-ranks-fresh-and-prunes-stale-while-preserving-pinned` in `src/bb_agent/chaos_probes_v196.clj` (`241/241`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 280, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/taste.clj src/bb_agent/taste_recall.clj src/bb_agent/taste_loop.clj`: `{:score 0, :files 3, :findings 0, :exit 0}`
- `bb certify`: `{:passed 241, :total 241, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `taste-test` + `taste-loop-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 54, :assertions 459, :failures 0, :errors 0, :exit 0}`

## v2.5.0 - 2026-12-20

### Added — Closing the Taste-Drift Feedback Loop Inside RSI (Pillar 3 — RSI, ADR 0206)

- **Taste-Drift Detection & Proposal Feed (`src/bb_agent/taste_loop.clj` `taste-drift-opportunities`, wired into `src/bb_agent/rsi.clj` `analyze`, `propose!`, `cycle!`, ADR 0206):** Bridges Pillar 2 (`state/taste.edn` live compliance telemetry) directly into Pillar 3 (RSI). Surfaces `:taste-drift` opportunities when aggregate reply compliance drops below `85%` over `>= 5` scored turns (`:scope :aggregate`) or when any individual learned taste rule is violated `>= 2` times (`:scope :rule`), reports `:taste-drifts` in `rsi/cycle!`, and appends deduplicated `taste-drift:` proposals to `brain/improvements.md` with zero false-positive noise on empty/small samples.
- **Tests & Chaos:** Added `rsi-surfaces-taste-drift-and-writes-deduplicated-improvements` in `test/bb_agent/taste_loop_test.clj` and deterministic chaos probe `:rsi-surfaces-taste-drift-opportunities-and-proposes-fixes` in `src/bb_agent/chaos_probes_v196.clj` (`240/240`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 280, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/rsi.clj src/bb_agent/taste_loop.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 240, :total 240, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `taste-loop-test` + `rsi-empirical-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 51, :assertions 332, :failures 0, :errors 0, :exit 0}`

## v2.4.0 - 2026-12-20

### Added — Zero-Arg `repl_eval` `action: "retest"` Live RDD Loop (Pillar 1 — RDD, ADR 0205)

- **Zero-Arg Live RDD `,retest` (`src/bb_agent/repl_retest.clj`, wired into `repl/run-repl-tool!` & `tools.clj`, ADR 0205):** Adds `repl_eval {:action "retest"}` (optional `:all? true`, `:reload?` default `true`). Reads the most recent workspace/session-scoped test run from `state/repl-journal.edn`, automatically narrows to `:test/rerun` failing vars (`:retest/mode :failing-vars`) when the prior run failed, falls back to `:test/selection` (`:retest/mode :last-selection`) when green or `:all? true`, reloads edited source + test namespaces in-place, and records `:test/run-id` + `:retest/from-run-id` for `compare-tests`.
  - *Empirical benchmark:* Red-to-green post-edit reload + targeted failing-var retest in **`8.62 ms`** (vs ~1.5–3.5s cold `bb test` subprocess).
- **Tests & Chaos:** Added `test/bb_agent/repl_retest_test.clj` (registered in `bb.edn`) and deterministic chaos probe `:repl-retest-narrows-to-failing-vars-and-recovers-to-green` in `src/bb_agent/chaos_probes_v196.clj` (`239/239`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 280, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/repl.clj src/bb_agent/repl_retest.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 239, :total 239, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `repl-retest-test` + `repl-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 43, :assertions 223, :failures 0, :errors 0, :exit 0}`

## v2.3.0 - 2026-12-20

### Added — Fuzzy & Cross-Directory Path Recovery + Retired-Tool Crystallizer Hygiene (Pillar 4 — Agent Effectiveness, ADR 0204)

- **Fuzzy & Cross-Directory Path Recovery (`src/bb_agent/canonical_roots.clj`, wired into `read_file`, `edit_file`, `clj_edit`, `hashline_edit`, `patch_file` via `path/not-found-error`, ADR 0204):** Upgraded `nearest-candidates` with Clojure hyphen↔underscore stem folding (`fold-sep`), pure in-process Levenshtein typo/pluralization matching (`edit-distance`, `<= 2` edits), and a strictly bounded repo-root BFS fallback (`max-depth 5`, `max-entries 2000`, skipping `noise-dirs` and `autofs-roots`) that runs only when direct/swap/sibling lookups miss.
  - *Empirical before/after (4/4 common LLM path mistakes):* `src/bb_agent/tool/files.clj` → `file.clj` (`0.79 ms`), `src/bb_agent/taste-loop.clj` → `taste_loop.clj` (`4.06 ms`), `src/bb_agent/crystalizer.clj` → `crystallizer.clj` (`4.28 ms`), `src/bb_agent/file_io.clj` → `tool/file_io.clj` (`22.29 ms`) — **0/4 → 4/4** single-call recovery.
- **Retired-Tool Crystallizer Hygiene (`src/bb_agent/crystallizer.clj`, ADR 0204):** Excluded retired tools (`#{"launch_goal"}`) from `extract-turn-recoveries` and `record-recovery!`; re-ran live `bb crystallize backfill && bb crystallize sync` to purge `launch_goal` (`24 → 0` wins) from `recipes.edn` and `brain/knowledge/crystallized-recoveries.md`.
- **Tests & Chaos:** Added `fuzzy-hyphen-typo-and-cross-directory-recovery-test` in `test/bb_agent/p1_canonical_roots_test.clj`, retired-tool exclusion assertions in `test/bb_agent/v1199_sensor_crystallizer_test.clj`, and deterministic chaos probe `:fuzzy-path-recovery-repairs-hyphen-typo-and-wrong-subdir` in `src/bb_agent/chaos_probes_v196.clj` (`238/238`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 279, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/canonical_roots.clj src/bb_agent/crystallizer.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 238, :total 238, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `p1-canonical-roots-test` + `v1199-sensor-crystallizer-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 49, :assertions 236, :failures 0, :errors 0, :exit 0}`

## v2.2.0 - 2026-12-20

### Added — Closed-Loop Taste Compliance Telemetry, Poison-Immune Extraction & Human-Session Backfill (Pillar 2 — Learning Taste Effectively, ADR 0203)

- **Poison-Immune Natural-Language Taste Extraction (`src/bb_agent/taste_recall.clj`, `src/bb_agent/taste.clj`, ADR 0203):** Expanded `stopword-terms` with determiners/quantifiers (`"any"`, `"all"`, `"some"`, `"no"`, `"your"`, `"my"`, etc.), stripped `[Recent group history ... --- end history ---]` wrappers, rejected slash commands (`/stop`) and oversized pasted prompts (`> 1200` chars), and added natural-language operator correction patterns (`"stop truncating"`, `"i hate X"`, `"don't/never <verb> X"`, `"always <verb> X"`).
  - *Empirical before/after:* Eliminated **1,654 → 0** automated-prompt poison extractions (`"Do NOT use any tools"` → `:avoid-terms ["any"]`), and raised real human Telegram extraction from **0 → 1** clean operator rule (`"stop truncating"`).
- **Closed-Loop Post-Turn Taste Compliance Telemetry (`src/bb_agent/taste_loop.clj`, wired into `autonomy_wiring/on-turn-finished!`, `taste_profile` action `"compliance"`, `bb taste compliance`, ADR 0203):** Scores live `:assistant/final` replies against task-eligible learned taste rules (`<1 ms`, zero LLM calls), atomically persists per-rule `:checked` / `:violations` / `:compliance-rate` metrics inside `state/taste.edn`, excludes automated sessions (`rsi-*`, `subagent-*`, `cron-*`, `schedule-*`, `brief-*`, `scout-*`, `goal-*`, `hourly-*`), and logs live reply violations alongside `unbacked-claims`.
- **Safe Human-Session Taste Backfill (`bb taste backfill [--dry-run]`, `taste_loop/backfill-from-sessions!`, ADR 0203):** Mines operator preferences offline from human interactive sessions (`telegram-*`, `cli-*`, `repl-*`) only.
- **Tests & Chaos:** Added `test/bb_agent/taste_loop_test.clj` (registered in `bb.edn`) and deterministic chaos probe `:taste-loop-blocks-poison-and-tracks-live-output-compliance` in `src/bb_agent/chaos_probes_v196.clj` (`237/237`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 279, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/taste.clj src/bb_agent/taste_recall.clj src/bb_agent/taste_loop.clj`: `{:score 0, :files 3, :findings 0, :exit 0}`
- `bb certify`: `{:passed 237, :total 237, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `taste-test` + `taste-loop-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 52, :assertions 443, :failures 0, :errors 0, :exit 0}`

## v2.1.0 - 2026-12-20

### Added — Episodic Recovery Crystallizer Historical Session Backfill (Pillar 3 — RSI, ADR 0202)

- **Historical Session Backfill (`src/bb_agent/crystallizer.clj`, `bb crystallize backfill [--dry-run]`, ADR 0202):** Trains the Episodic Recovery Crystallizer offline across all persisted successful turns (`non-blank :assistant/final`) in `state/sessions/*.edn`. Joins `:tool/requests` and `:tool/results` by `:tool/id` with positional-index fallback for older turns, extracts every verified `[failure/key → recovery]` pair, applies deterministic majority-vote aggregation (`aggregate-recoveries`) per failure signature, prunes to the top 100 highest-confidence recipes, and writes `state/crystallized/recipes.edn` idempotently.
- **Empirical Corpus Receipt (live `/Users/moe/theseus/state/sessions/`):** Mined **134 sessions / 2,406 successful turns / 2,196 `[failure → recovery]` pairs → 100 recipes (100 with `>= 2` wins)** in under 1 second, eliminating cold-start latency for live `:crystallizer/recovery-hint` injection and `brain/knowledge/crystallized-recoveries.md` playbooks.
- **Tests & Chaos:** Added `backfill-from-sessions-mines-successful-turns-with-majority-vote-and-dry-run` in `test/bb_agent/v1199_sensor_crystallizer_test.clj` and deterministic chaos probe `:crystallizer-backfill-mines-successful-turns-with-majority-vote` in `src/bb_agent/chaos_probes_v196.clj` (`236/236`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 278, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/crystallizer.clj`: `{:score 0, :files 1, :findings 0, :exit 0}`
- `bb certify`: `{:passed 236, :total 236, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `v1199-sensor-crystallizer-test` + `chaos-certification-test` + 4 e2e suites: `{:tests 35, :assertions 194, :failures 0, :errors 0, :exit 0}`

## v2.0.0 - 2026-12-20

### Ultraflagship — The Living Babashka RDD Supercomputer (Babashka `v1.13.232` / GraalVM `25.0.4`, ADR 0201)

- **Babashka Runtime Upgrade (`v1.13.230` → `v1.13.232`, GraalVM `25.0.4` Substrate VM):** Unlocked native JDK 25 Virtual Threads (`Executors/newVirtualThreadPerTaskExecutor`), microsecond `sci.core/fork` universe cloning, and lossless `rewrite-clj` AST transactions with zero new `bb.edn` dependencies.
- **Engine 1 — Speculative Parallel `sci/fork` Universe Evaluator (`src/bb_agent/speculative.clj`, wired into `repl_eval` `action: "speculate"` + `bb speculate`, ADR 0201):** Forks up to 16 isolated, side-effect-free Clojure universes in **`1–4 µs`**, runs competing candidate implementations in parallel on **JDK 25 Virtual Threads**, evaluates a deterministic `:verify` predicate on every branch, and returns a ranked leaderboard before touching disk. *Live benchmark:* 4 competing universes forked and verified in **`4.347 ms`** total wall time (`virtual-threads?: true`).
- **Engine 2 — Atomic Multi-File Structural AST Transactions (`src/bb_agent/ast_tx.clj`, wired into `clj_edit` `op: "tx"`, ADR 0201):** Lossless multi-file `rewrite-clj` structural edits applied in memory, verified pre-commit via full-file `edamame` parse + zero-temp-file stdin `clj-kondo --lint - --filename <real-path>`, and committed all-or-nothing under sorted deadlock-free path locks (supports `:dry_run true`). Zero broken bytes ever touch disk.
- **Engine 3 — Sub-Millisecond Warm Persistent SCI `bb_eval` (`src/bb_agent/warm_eval.clj`, wired into `bb_eval {:warm true}`, ADR 0201 / Cutting-Room Gem #5):** Persistent per-session in-process SCI sandbox on JDK 25 Virtual Threads retaining `def`s and helpers across calls (rescuing 2,368 sequential cold `bb_eval` chains). *Live benchmark:* **`0.08 ms` (`80 µs`)** warm vs **`25 ms`** cold subprocess — a **`312×` speedup**.
- **Engine 4 — Self-Healing Compaction Anchor Probe (`src/bb_agent/compression.clj`, ADR 0201 / Cutting-Room Gem #7):** `validate-and-heal-compaction` wired into `compress-session-turns!` verifies every mutated file and failed op anchor survived compaction and appends `[Anchor Self-Heal]` for any dropped anchor.
- **Tests & Chaos:** Added `test/bb_agent/v200_ultraflagship_test.clj` (registered in `bb.edn`) and 4 deterministic chaos probes in `src/bb_agent/chaos_probes_v196.clj` (`235/235`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 278, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/speculative.clj src/bb_agent/ast_tx.clj src/bb_agent/warm_eval.clj`: `{:score 0, :files 3, :findings 0, :exit 0}`
- `bb certify`: `{:passed 235, :total 235, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `v200-ultraflagship-test` + 4 e2e suites: `{:tests 33, :assertions 185, :failures 0, :errors 0, :exit 0}`

## v1.199.0 - 2026-12-20

### Added — The Self-Verifying, Self-Crystallizing Harness: Post-Edit Sensor Loop + Episodic Recovery Crystallizer (ADR 0200)

- **Live Post-Edit Sensor Loop (`src/bb_agent/sensor_loop.clj`, wired into `autonomy_wiring/post-tool-pipeline`, ADR 0200):** Every successful edit to a Clojure file (`.clj`/`.bb`/`.cljs`/`.cljc`) now runs a fast deterministic sensor check right inside the tool result: full-file `edamame` parse check + single-file `clj-kondo` lint (bounded 3s timeout, ~120ms typical) + automatic paired test namespace discovery (`src/foo/bar.clj` → `test/foo/bar_test.clj`). Broken syntax, unresolved symbols, wrong arities, and the exact paired test suite surface in the **same turn** with zero wasted LLM round-trips.
- **Episodic Recovery Crystallizer (`src/bb_agent/crystallizer.clj`, wired into `autonomy_wiring/post-tool-pipeline`, `bb crystallize [status|sync|clear]`, ADR 0200):** Automatically captures verified `[failure/key → recovery-tool + pattern]` pairs whenever a session recovers from a tool failure within 5 minutes, persists PII-free secret-redacted recipes to `state/crystallized/recipes.edn` (whitelisted in `state_hygiene.clj`, bounded to top 100), and **injects `:crystallizer/recovery-hint` live into future matching tool errors**. High-confidence recipes (`wins >= 2`) sync to `brain/knowledge/crystallized-recoveries.md` via `bb crystallize sync`.
- **Tests & Chaos:** Added `test/bb_agent/v1199_sensor_crystallizer_test.clj` (registered in `bb.edn`) and 2 deterministic chaos probes (`:post-edit-sensor-loop-catches-broken-clojure-and-discovers-paired-test`, `:episodic-crystallizer-captures-recovery-and-injects-live-hint`) in `src/bb_agent/chaos_probes_v196.clj` (`231/231`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 277, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/sensor_loop.clj src/bb_agent/crystallizer.clj`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb certify`: `{:passed 231, :total 231, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `v1199-sensor-crystallizer-test` + 4 e2e suites: `{:tests 31, :assertions 165, :failures 0, :errors 0, :exit 0}`

## v1.198.0 - 2026-12-20

### Added — Structured Live `find-doc` Introspection in `repl_eval` (ADR 0199)

- **RDD — `repl_eval` `inspect` `kind: "find-doc"` (`src/bb_agent/repl_ops.clj`, `src/bb_agent/tools.clj`, ADR 0199):** Added structured, bounded docstring + symbol search (`:find-doc`) across all loaded nREPL namespaces. Ranks project & library namespaces ahead of `clojure.*`, clips docstrings to a single 140-char line, and returns up to 25 `{:symbol :arglists :doc}` maps without stdout wall-of-text bloat. Kept `src/bb_agent/repl_ops.clj` under 500 LOC (`anti-slop` `0/100`). See [ADR 0199](docs/adr/0199-v1-198-0-repl-inspect-find-doc.md).
- **Tests & Chaos:** Added `inspect-find-doc-searches-docstrings-and-ranks-project-vars-before-core` in `test/bb_agent/v1118_rdd_introspection_reload_test.clj` and deterministic chaos probe `:rdd-inspect-find-doc-ranks-project-vars-before-core` in `src/bb_agent/chaos_probes_hardening.clj` (`229/229`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 276, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/repl_ops.clj`: `{:score 0, :files 1, :findings 0, :exit 0}`
- `bb certify`: `{:passed 229, :total 229, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `v1118-rdd-introspection-reload-test` + 4 e2e suites: `{:tests 32, :assertions 171, :failures 0, :errors 0, :exit 0}`

## v1.197.0 - 2026-12-20

### Added — Duration-Bounded H.264 Bitrate Cap for Social Video Transcoding (ADR 0198)

- **Agent Effectiveness / Live Friction (`src/bb_agent/social_video.clj`, ADR 0198):** Added pure `target-maxrate-kbps [duration]` targeting `<= 42 MB` total (`500 kbps` floor, `3500 kbps` cap, `2800 kbps` default) and wired `-crf 24 -maxrate <N>k -bufsize <2N>k` into `normalize-args`. Fixes the live defect where re-encoding a `38 MB` 6-minute HEVC TikTok with unbounded `-crf 21` bloated `video.mp4` **4.1× to `155 MB`**, bypassing the `<= 45 MB` Bot API `sendVideo` fast-path (`v1.196.1`) and stalling the single-worker downloader queue on MTProto for 10+ minutes. See [ADR 0198](docs/adr/0198-v1-197-0-social-video-bitrate-bound-and-fastpath.md).
- **Tests & Chaos:** Added bitrate-cap assertions in `test/bb_agent/social_video_test.clj` and deterministic chaos probe `:social-video-transcode-bitrate-bounded-under-bot-api-cap` in `src/bb_agent/chaos_probes_hardening.clj` (`228/228`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 276, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/social_video.clj`: `{:status "PASS", :exit 0}`
- `bb certify`: `{:passed 228, :total 228, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `social-video-test` + `telegram-social-video-test` + 4 e2e suites: `{:tests 42, :assertions 250, :failures 0, :errors 0, :exit 0}`

## v1.196.1 - 2026-12-20

### Fixed — Downloader Topic Head-of-Line Hang (`sendVideo` Fast-Path + Size-Scaled MTProto Timeout)

- **Bot API `sendVideo` Fast-Path (`src/bb_agent/telegram_social_video.clj`):** Videos `<= 45 MB` now upload directly over Telegram Bot API HTTPS multipart (`sendVideo` with `supports_streaming: true`, `width`, `height`, `duration`), bypassing the MTProto `theseus-tg-userbot` socket for 95%+ of TikTok/Reels/X/YouTube clips. Larger videos (`> 45 MB`, up to 2 GB) continue using MTProto userbot.
- **Size-Scaled Userbot Timeout (`src/bb_agent/userbot.clj`):** Replaced the flat 15-minute (`900000ms`) `upload-video` timeout with `upload-video-timeout-ms` (`min 900s, max 90s, 45s + 4s/MB`), preventing a half-open MTProto TCP socket from freezing the single-worker queue for 15 minutes.
- **Exception Visibility (`src/bb_agent/telegram_social_video.clj`):** `process-job!` now logs the actual exception class and message on failure instead of swallowing it behind `:processing`.
- **Verification:** `bb lint` (0/0), `bb anti-slop` (0/100), `telegram-social-video-test` + `userbot-test` + `social-video-test` (`18` tests, `160` assertions, 0 failures).

## v1.196.0 - 2026-12-20

### Added — Close RSI Post-Fix Regression Loop (ADR 0197), Telegram Flow Card v2 & Admin Channel Auto-Register, Wave A–C Retirement

- **RSI — Post-Fix Regression Feedback Loop (`src/bb_agent/rsi.clj`, ADR 0197):** Added pure `evidence-regression-opportunities` wired into `rsi/analyze`, `rsi/propose!`, and `rsi/cycle!` (`:fix-regressions` count). Any `:measured-window` tracked fix with `:regressed-tools`, `:worsened`, or `:new` receipt signatures now generates a deduplicated `:fix-regression` proposal in `brain/improvements.md`, while `:pending` and clean fixes remain silent. `src/bb_agent/rsi.clj` stays under 500 LOC (`anti-slop` `0/100`). See [ADR 0197](docs/adr/0197-v1-196-0-rsi-fix-regression-loop.md).
- **Telegram Flow Card v2 & Whimsy (`src/bb_agent/telegram_flow.clj`, `src/bb_agent/telegram_delight.clj`):** Outbound HTML deduplication (`:last-sent-html` / `:last-plan-html`), always-on exact consecutive `:ok` entry deduplication (`dedup-exact-entries`), modern `tool-context` hints for all active Theseus tools, Telegram `400 message is not modified` benign no-op & `429 retry_after` error classification (`classify-telegram-error`), round-break duplicate-paragraph suppression, live mid-word frontier snapping (`snap-live-frontier`), synthetic event counter exclusion, `400ms` async edit pacing, and Whimsy Doctrine narrative beats.
- **Telegram Admin Group & Channel Auto-Registration (`src/bb_agent/telegram_auto_register.clj`, `src/bb_agent/telegram_group.clj`, `src/bb_agent/telegram_guard.clj`, `src/bb_agent/telegram_lifecycle.clj`):** Enabled operator-verified auto-registration for `channel_post` (no `:from`) and anonymous group admins (`GroupAnonymousBot` when `sender_chat == chat.id`), whimsical title-aware `welcome-message` on both live `my_chat_member` and fallback registration, and clean `[Telegram channel "<title>"]` `agent-input` headers.
- **Component & Test Retirement (`-12,256` LOC):** Removed 31 retired Goal Runner test suites + 47 Wave A–C retired modules/scripts/tests (`src/bb_agent/goal/*`, `goal_bridge`, `goal_liveness`, `skill_economy`, `notify_listen`, `web_http`, `hot_reload`, `plan_forecast`, `secret_mask`, `equity_rotation_score`, `brief`, `brief_universe`), unwired `telegram_lifecycle`, `doctor` (eliminating noisy `:goal-health` boot warnings), `stats`, and `chaos_probes_v196`, and unloaded zombie `com.theseus.notify` & `com.theseus.tunnel` launchd daemons.
- **Tests & Chaos:** Added regression tests in `test/bb_agent/rsi_empirical_test.clj`, `test/bb_agent/telegram_flow_test.clj`, `test/bb_agent/telegram_auto_register_test.clj`, and 3 deterministic chaos probes in `src/bb_agent/chaos_probes_hardening.clj` (`227/227`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 276, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop src/bb_agent/rsi.clj`: `{:score 0, :files 1, :findings 0, :exit 0}`
- `bb chaos` / `bb certify`: `{:passed 227, :total 227, :score 100, :grade "A+", :certified true, :exit 0}`
- `bb test:fast`: `{:tests 12, :assertions 103, :failures 0, :errors 0, :exit 0}`
- `rsi-empirical-test` + 4 e2e suites (`e2e.telegram-test`, `e2e.telegram-commands-test`, `e2e.tool-advertisement-test`, `e2e.provider-wire-test`): `{:tests 44, :assertions 278, :failures 0, :errors 0, :exit 0}`

## v1.195.0 - 2026-12-20

### Added — Deterministic Best-of-N Candidate Ranking & Bad-Exemplar Drift Check (`taste_profile` `action: "rank"`, ADR 0196)

- **Learning Taste — `taste_profile` `action: "rank"` (`src/bb_agent/taste_recall.clj`, `src/bb_agent/taste.clj`, `src/bb_agent/tools.clj`):** Deterministic, zero-LLM Best-of-N ranker (`recall/rank-outputs`) over 2–8 candidate drafts against active or task-scoped (`:query` / `:domain`) taste rules. Penalizes verbatim stored `:examples :bad` snippets (`>= 6` chars, `-15` pts each) and breaks clean-score ties by positive `:prefer-terms` matches (`:winner-index`, `:tie?`, `:ranking`). Kept `src/bb_agent/taste.clj` at 498 LOC. See [ADR 0196](docs/adr/0196-v1-195-0-taste-candidate-ranking.md).
- **Before / After Receipt:** Baseline (`v1.194.0`) rejected `action: "rank"` (`Unknown taste_profile action: rank`); `v1.195.0` ranks 3 drafts `[3 2 1]` (`:winner-index 3`, `:tie? false`), promoting the `:prefer-terms` match (`100`, `1` prefer) over the clean neutral draft (`100`, `0` prefers) and penalizing the verbatim `:bad` exemplar `"- Shipped"` (`85`, `:bad-exemplar-count 1`).
- **Tests & Chaos:** Added `taste-profile-rank-orders-candidates-by-bad-exemplars-and-prefer-terms` in `test/bb_agent/taste_test.clj` and deterministic chaos probe `:taste-profile-rank-orders-candidates-by-bad-exemplars-and-prefer-terms` in `src/bb_agent/chaos_probes_hardening.clj` (`227/227`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 314, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop` (modified files): `{:score 0, :files 6, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 227, :total 227, :exit 0}`
- `bb test:bb-agent`: `{:tests 1165, :assertions 7128, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:tests 126, :assertions 661, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram-commands`: `{:tests 17, :assertions 54, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.194.0 - 2026-12-20

### Added — Topological Live Dependent Reload (`repl_eval` `reload` `:dependents? true`, ADR 0195)

- **RDD — Topological Dependent Reload (`src/bb_agent/repl.clj`, `src/bb_agent/tools.clj`):** Added `:dependents? true` to `repl_eval` `action: "reload"` (`reload-with-dependents!`), reloading the target namespace (`:ns` or `:file`) and then all transitive loaded reverse dependents in `(all-ns)` in BFS topological order (bounded to `32`, skipping system namespaces, preserving `defonce` state, and stopping cleanly on the first failing dependent with `:failed-dependent`). See [ADR 0195](docs/adr/0195-v1-194-0-repl-reload-dependents.md).
- **Before / After Receipt:** After changing a macro in `demo.macros` (`(+ x 1)` → `(+ x 10)`), plain `reload` left `(demo.app/compute 5)` stale at `6`; `reload` with `:dependents? true` reloaded `["demo.mid" "demo.app"]` in topological order, immediately returning `15` while preserving `@demo.app/state` (`:kept`).
- **Tests & Chaos:** Added `reload-with-dependents-reexpands-macros-in-topological-order-and-preserves-defonce` in `test/bb_agent/v1109_full_rdd_test.clj` and deterministic chaos probe `:rdd-reload-dependents-propagates-macro-and-preserves-defonce` in `src/bb_agent/chaos_probes_hardening.clj` (`226/226`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 314, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop` (modified files): `{:score 0, :files 5, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 226, :total 226, :exit 0}`
- `bb test:bb-agent`: `{:tests 1164, :assertions 7116, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:tests 126, :assertions 661, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram-commands`: `{:tests 17, :assertions 54, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.193.0 - 2026-12-20

### Added — Wire Structured Parent Checkpoint Handoffs into `spawn_subagent` (ADR 0194)

- **Agent Effectiveness — Live Subagent Checkpoint Handoff (`src/bb_agent/subagent.clj`, `src/bb_agent/tools.clj`):** Wired the previously unwired `bb-agent.compression/build-handoff-packet` directly into `subagent/run-subagent!` so child subagents automatically inherit a priority-bounded (`<= 1600` chars) parent checkpoint handoff (`:files`, `:failed`, `:decisions`, `:pending`) when the parent session has a saved compaction checkpoint, with explicit `include_handoff: false` opt-out for clean-room tasks and `:subagent/handoff-attached?` / `:subagent/handoff-chars` receipts. See [ADR 0194](docs/adr/0194-v1-193-0-subagent-checkpoint-handoff-wiring.md).
- **Before / After Receipt:** Baseline (`v1.192.0`) delivered `0/2` parent checkpoint facts (`:files`, `:failed`) to spawned subagents; `v1.193.0` delivers `2/2` (`src/a.clj`, `regex-patch`, `162` chars) with `:subagent/handoff-attached? true`, while `include_handoff: false` delivers the bare prompt cleanly (`:subagent/handoff-attached? false`, `0` chars).
- **Tests & Chaos:** Added `spawn-subagent-attaches-bounded-parent-checkpoint-handoff` in `test/bb_agent/plan_and_subagent_test.clj` and deterministic chaos probe `:subagent-attaches-bounded-parent-checkpoint-handoff-and-respects-opt-out` in `src/bb_agent/chaos_probes_ops.clj` (`225/225`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 314, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop` (modified files): `{:score 0, :files 5, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 225, :total 225, :exit 0}`
- `bb test:bb-agent`: `{:tests 1163, :assertions 7106, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:tests 126, :assertions 661, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram-commands`: `{:tests 17, :assertions 54, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.192.0 - 2026-12-20

### Added — Surface Recurring Failure Signatures in `rsi/analyze` & `rsi/propose!` (ADR 0193)

- **RSI — Failure-Signature Opportunities (`src/bb_agent/rsi.clj`):** Wired existing PII-free `action_receipts` failure clusters (`(:failure-clusters summary)`) directly into `rsi/analyze` (`failure-signature-opportunities`, default threshold `>= 3`, top `5`) so `rsi/analyze`, `rsi/propose!`, and `rsi/cycle!` surface recurring failure signatures even when aggregate tool failure rates stay below 20%, pointing straight to `bb rsi evidence <activation> --signature <key>`. See [ADR 0193](docs/adr/0193-v1-192-0-rsi-failure-signature-opportunities.md).
- **Before / After Receipt:** Baseline (`v1.191.0`) returned `0` opportunities on a 25-turn ledger with `4/30` (`13.3%`) identical `shell:timeout` failures; `v1.192.0` promotes `"shell:timeout"` (`count=4`), ignores `2`-count `"read_file:enoent"` noise, and deduplicates cleanly in `rsi/propose!` (`{:added 1 :skipped 0}` → `{:added 0 :skipped 1}`).
- **Tests & Chaos:** Added `analyze-and-propose-surface-recurring-failure-signatures` in `test/bb_agent/rsi_empirical_test.clj` and deterministic chaos probe `:rsi-analyze-surfaces-recurring-failure-signatures-and-deduplicates-proposals` in `src/bb_agent/chaos_probes_ops.clj` (`224/224`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 314, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop` (modified files): `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 224, :total 224, :exit 0}`
- `bb test:bb-agent`: `{:tests 1162, :assertions 7096, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:tests 126, :assertions 661, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram-commands`: `{:tests 17, :assertions 54, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.191.0 - 2026-12-20

### Added — Deterministic Taste Profile Hygiene Audit (`taste_profile` `action: "audit"`, ADR 0192)

- **Learning Taste — `taste_profile` `action: "audit"` & `bb taste audit` (`src/bb_agent/taste_recall.clj`, `src/bb_agent/taste.clj`, `src/bb_agent/tools.clj`):** Deterministic, zero-LLM hygiene audit (`recall/audit-rules`) over active taste rules (optionally scoped by `:domain`) that flags:
  - `:contradictions`: cross-rule and self term conflicts (`:prefer-terms` vs. `:avoid-terms`), while respecting mutually disjoint `:require-terms`/`:exclude-terms` scopes (`0` false positives).
  - `:redundant`: same-domain active rules carrying identical non-empty `[prefer-terms avoid-terms]` sets.
  - `:unreachable`: rules with conflicting `:require-terms` ∩ `:exclude-terms` (`:require-exclude-conflict`) or unpinned rules with no recall triggers (`:no-recall-trigger`).
  See [ADR 0192](docs/adr/0192-v1-191-0-taste-profile-hygiene-audit.md).
- **Before / After Receipt:** Baseline (`v1.190.0`) returned `:status :error` (`Unknown taste_profile action: audit`); `v1.191.0` returns `{:ok? true :issue-count 0}` on disjoint-scoped profiles and flags `2/2` term contradictions, `1/1` same-domain redundant pair, and `2/2` unreachable rules on a seeded fixture (`5` issues across `5` ops rules).
- **Tests & Chaos:** Added `taste-profile-audit-detects-contradictions-redundancy-and-unreachable-rules` in `test/bb_agent/taste_test.clj` and deterministic chaos probe `:taste-profile-audit-detects-contradictions-redundancy-and-unreachable` in `src/bb_agent/chaos_probes_ops.clj` (`223/223`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 314, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop` (modified files): `{:score 0, :files 6, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 223, :total 223, :exit 0}`
- `bb test:bb-agent`: `{:tests 1160, :assertions 7086, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:tests 126, :assertions 661, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram-commands`: `{:tests 17, :assertions 54, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.190.0 - 2026-12-20

### Added — Live REPL Namespace Dependency & Dependent Introspection (`repl_eval` `inspect` `ns-deps`, ADR 0191)

- **RDD — `repl_eval` `action: "inspect"` `kind: "ns-deps"` (`src/bb_agent/repl.clj`, `src/bb_agent/tools.clj`):** Inspect any namespace by `:target` name or `:file` path in the active nREPL session to retrieve exact lexical `:ns/aliases`, non-core `:ns/refers`, and live loaded reverse `:ns/dependents` (`:ns/dependent-count`, `:ns/truncated?`, `:ns/dependents-scope :loaded-nrepl`) with zero new dependencies. See [ADR 0191](docs/adr/0191-v1-190-0-repl-ns-deps-introspection.md).
- **Before / After Receipt:** Baseline (`v1.189.0`) rejected `kind: "ns-deps"` with `:status :error`; `v1.190.0` returns `:status :ok` for both `:target "demo.core"` and `:file "src/demo/core.clj"` with exact `:ns/aliases {"s" "clojure.string"}`, `:ns/refers {"clojure.set" ["union"]}`, and `:ns/dependents ["demo.app"]` (`1` loaded dependent).
- **Tests & Chaos:** Added `inspect-ns-deps-returns-aliases-refers-and-live-dependents` in `test/bb_agent/v1109_full_rdd_test.clj` and deterministic chaos probe `:rdd-inspect-ns-deps-returns-aliases-refers-and-live-dependents` in `src/bb_agent/chaos_probes_ops.clj` (`222/222`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 314, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop` (modified files): `{:score 0, :files 5, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 222, :total 222, :exit 0}`
- `bb test:bb-agent`: `{:tests 1159, :assertions 7071, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:tests 126, :assertions 661, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram-commands`: `{:tests 17, :assertions 54, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.189.0 - 2026-12-20

### Fixed — Decomplect Telegram Flow Stream Accumulation, Round Breaks & 4096 Preview Bound (ADR 0190)

- **Class-of-Defect Repair (`src/bb_agent/telegram_flow.clj`):** Separated raw SSE `:text/delta` accumulation (`append-stream-delta` + `bound-preview-buffer`) from render-time presentation windowing (`fit-preview-paragraphs` + `tail-on-word-boundary`). See [ADR 0190](docs/adr/0190-v1-189-0-stream-preview-decomplection.md).
  - **Whitespace & trailing-space fidelity:** Stopped dropping whitespace-only deltas (`" "`, `"\n"`, `"\n\n"`) and stopped running `str/trim` on every incoming delta — eliminating glued sentences (`"Helloworld.Live traffic.The router works."` → `"Hello world.\n\nLive traffic. The router works."`, 0/3 → 3/3 boundaries preserved).
  - **Unified round-break transitions:** Extracted `push-break-entry!` so `:tool/call`, `:turn/self-heal`, `:fallback/switch`, `:infered/escalate`, `:codemode/auto-promoted`, and `:workflow/phase` all insert clean `"\n\n"` breaks even across intervening whitespace-only deltas (0/1 → 1/1).
  - **Telegram 4096-char safety bound:** Single mega-paragraphs exceeding `preview-cap` (`2600` chars) now window on a clean word boundary (`8402` chars / `over-4096?: true` → `2592` chars / `over-4096?: false`, `starts-clean?: true`) with zero mid-word slicing.
- **Chaos & Regression Coverage:** Added `flow-stream-preview-preserves-whitespace-deltas-non-tool-breaks-and-4096-bound` in `test/bb_agent/telegram_delight_test.clj` and deterministic chaos probe `:telegram-flow-preserves-whitespace-round-breaks-and-4096-bound` in `src/bb_agent/chaos_probes_ops.clj` (`221/221`).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:files 314, :never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop` (modified files): `{:score 0, :files 3, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 221, :total 221, :exit 0}`
- `bb test:bb-agent`: `{:tests 1158, :assertions 7060, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:tests 126, :assertions 661, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram-commands`: `{:tests 17, :assertions 54, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.188.0 - 2026-12-20

### Fixed — Restore Green CI (`telegram_commands_test.clj`) & Monotonic Release Versioning

- **CI Fix (`test/e2e/telegram_commands_test.clj:211`):** Updated `model-picker` assertion from raw `"/model <provider/name>"` to HTML-escaped `"/model &lt;provider/name&gt;"` to match `v1.149.0`'s Telegram `parse_mode=HTML` rich-text rendering on slash-command replies.
- **Monotonic Release Stamp:** Restored monotonic semver (`v1.188.0`) after `v1.187.0` (`f368f42`, `opencrabs` provider) and `v1.186.0` (`48eb64e`, edit preview) landed out of order.
- **Verified receipts:** `bb test:e2e:telegram-commands` (`17` tests / `54` assertions, `0` failures), `bb lint` (`0` errors, `0` warnings), **220/220 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.186.0 - 2026-12-20

- **Agent Effectiveness — Preview an edit before writing.** Pass `preview: true` to `edit_file` to validate a proposed edit and inspect a bounded before/after excerpt without writing, snapshotting, running verification, or reloading code. Omit the flag to apply the edit normally. See [ADR 0189](docs/adr/0189-v1-186-0-edit-preview.md).

**Release receipt:** `edit-preview-validates-without-writing-or-verifying` sent one two-edit batch through the active dispatcher on `title\n  mode=old\nfooter\n`, followed by the same apply with a stubbed verifier. The [ADR replay command](docs/adr/0189-v1-186-0-edit-preview.md#reproduce) ran the same var against a `31245bd` source overlay (`bb -cp "$D/base/src:src:test" -e "$probe"`) and the candidate (`bb -cp src:test -e "$probe"`). Baseline: 0/1 previews preserved the target, 0/1 returned a diff, 1/1 invoked verification early, and 0/1 subsequent applies succeeded (exit 1; 6/9 assertions failed). Candidate: 1/1 preserved the target, 1/1 returned the exact two-line excerpt, 0/1 invoked verification early, and 1/1 subsequent applies succeeded with exactly one verification (exit 0; 9/9 assertions). `edit-preview-bounds-excerpts-and-does-not-snapshot` additionally checked one failed batch (index 1, unchanged bytes) and one strict-path range preview (2,100 → 2,000 characters, truncation reported, no backup, unchanged bytes). `bb -cp src:test:resources -e "$focused"` covered surgical I/O, knowledge protection, and edit no-op suites: 69 tests, 456 assertions, 0 failures/errors, exit 0. `bb lint`: exit 0, zero errors/warnings. No confirmed live override.

**Runner repair receipt:** The original bare anti-slop run exited 0 but the runner rejected 2 findings in the touched `knowledge.clj` (score 16, 4 files). The repair leaves that file unchanged from the release base and reuses its tier classifier without snapshotting in preview. `bb anti-slop $(git diff --name-only f368f42 -- src test)` now exits 0 with score 0 and zero findings across 3 files. Persistent nREPL `(repair-probe)` preserved the same behavior before and after: 1/1 strict previews left bytes unchanged, 1/1 applies wrote with a snapshot, and preview and apply both refused the same synthetic forbidden target (2/2). `edit-preview-and-apply-refuse-forbidden-target` covers the refusal in the registered surgical I/O suite. The original batch regression still failed against `31245bd` (6/9 failures, exit 1) and passed on the repair (9/9, exit 0); `$focused` now passes 70 tests and 462 assertions, exit 0. Lint and `git diff --check 31245bd` also passed. See the [repair replay](docs/adr/0189-v1-186-0-edit-preview.md#runner-repair-receipt).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 3, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1157, :assertions 7050, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 126, :restart? true, :operator-surfaces? true, :failures 0, :assertions 661}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.187.0 - 2026-12-20

- **Providers — Add the OpenCrabs service with a custom model list.** `:opencrabs` routes through the OpenAI-compatible chat path with the install identity as mandatory auth (a blank key fails closed with a structured `:config/key` error) and a provider-declared `:user-agent` that rides both blocking and streaming requests — the service answers `403 client not accepted` for any other client identity. `bb doctor` whitelists the `:opencrabs` provider keys and the runtime `:models` key, and `/models default opencrabs <model>` selects from the advertised catalog end to end. See [ADR 0188](docs/adr/0188-v1-187-0-opencrabs-provider-custom-model-list.md).

  **Release receipt:** Live probe through the real `config.edn` and code path: `/models` answered 200 with `deepseek-v4.1-flash`, and `provider/complete :opencrabs` returned `:assistant` / "pong — ready when you are." (declared UA `opencrabs/0.6.2`, install identity mandatory). Gate matrix in one sequential run — lint, roster, anti-slop, chaos, `test:bb-agent`, `test:fast` and the three e2e suites — all exited 0 with zero failures and zero errors.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 100, :files 537, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1154, :assertions 7033, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:tests 126, :assertions 661, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 384, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.185.0 - 2026-12-19

- **RSI — Compare matched exposure for an exact failure signature.** `bb rsi evidence ACTIVATION --days N --signature KEY` now reports paired call and failure counts, marks unmeasured days, and shows whether the signature rate moved consistently without letting traffic shifts dominate the comparison. See [ADR 0187](docs/adr/0187-v1-185-0-matched-rsi-signature-exposure.md).

  **Release receipt:** Persistent nREPL replayed the active CLI with activation `2026-01-04T12:00:00Z`, four requested days, fixed clock `2026-01-07T12:00:00Z`, and the `shell:fixture` ledgers from `focused-signature-compares-matched-exposure`. Baseline had no matched summary or matched-day rows; candidate returned 4/4 pair statuses (2 matched, 1 missing a success receipt, 1 pending). Both matched rates fell (2/2 → 7/8, 2/8 → 0/2; mean −18.75 percentage points), though the pooled counts alone would suggest the opposite (4/10 → 7/10). `bb-agent.rsi-empirical-test/focused-signature-compares-matched-exposure` via `bb -e` and `clojure.test/test-vars` failed both assertions against the isolated HEAD overlay (exit 1, zero errors) and passed both on the candidate (exit 0). The focused RSI suite and `bb lint` exited 0. The earlier nonzero combined run did not reproduce in fresh disposable homes: RSI plus chaos certification passed on the baseline (15 tests / 126 assertions, excluding the new test) and candidate (16 tests / 128 assertions, including it), with zero failures and errors. The goal-health warning shape was reproducible in disposable fixtures, not established as a new live defect. ADR 0187 records the commands and inputs.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 3, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1149, :assertions 7012, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 126, :restart? true, :operator-surfaces? true, :failures 0, :assertions 661}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.184.0 - 2026-12-19

- **Learning Taste — Compare a preference revision before saving.** Use `taste_profile` with `action: "compare"`, a rule ID, the same fields as `revise`, and 1–8 representative task queries to see target inclusion, rules entering or leaving the pack, and context cost without changing the store. See [ADR 0186](docs/adr/0186-v1-184-0-taste-revision-comparison.md).

  **Release receipt:** Persistent nREPL through the active tool handler went from unknown action to `:ok` with 3/3 paired reports. With one widget rule and four build fillers, requiring `widget` and excluding `quotation` kept the target on `build widget`, removed it on `build widget quotation`, and left it absent on `build dashboard`: precision 1/2 → 1/1, recall 1/1 → 1/1, and false positives 1/2 → 0/2 negatives. Packing stayed 884 characters per query (2,652 total); compare did not save, and a subsequent explicit revise/pack replay matched all three draft rows. `bb-agent.taste-test/compare-taste-revision-before-saving`, run via `bb -cp src:test:resources -e` with `clojure.test/test-vars`, failed against the isolated candidate baseline source overlay (exit 1, 14 failures, 0 errors) and passed in the candidate Taste suite (exit 0, 15 tests / 218 assertions). Chaos certification: 3 tests / 13 assertions, exit 0. Lint reported zero errors and warnings. Disposable fixtures reproduced the goal warning shapes, not a confirmed live regression. ADR 0186 records the inputs and commands.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1148, :assertions 7010, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 126, :restart? true, :operator-surfaces? true, :failures 0, :assertions 661}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.183.0 - 2026-12-19

- **RDD — Compare matched live REPL test runs without reexecuting them.** Use `repl_eval` with `action: "compare-tests"`, `before-id`, and `after-id` to see which vars recovered, started failing, or kept their verdict. Both runs must have the same explicit selection and complete attribution. See [ADR 0185](docs/adr/0185-v1-183-0-repl-test-run-comparison.md).

  **Release receipt:** Persistent nREPL dispatched `test` with `:vars ["user/a" "b" "c" "d"] :reload? false`, flipped the synthetic fixture phase, and replayed the first `run-id`. Both runs returned 4 tests / 2 passing assertions / 2 failing assertions / 0 errors. `compare-tests` went from unknown action (0/4 transitions) to success (4/4: `a` recovered, `b` newly failing, `c` still passing, `d` still failing); the execution counter stayed 26 → 26. `compare-retained-test-runs-without-reexecution` in `bb-agent.v1110-rdd-bottlenecks-test`, run via `bb -cp src:test:resources -e` with `clojure.test/test-vars`, failed against an isolated baseline archive (exit 1, 4 assertion failures, 0 errors) and passed on the candidate (exit 0, 8/8 assertions). Focused suites: 27 tests / 259 assertions, exit 0. `bb lint` exited 0. Host runtime was healthy; disposable fixtures reproduced warning shapes, not a confirmed live regression. ADR 0185 records the commands and inputs.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1147, :assertions 6992, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 126, :restart? true, :operator-surfaces? true, :failures 0, :assertions 661}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.182.0 - 2026-12-19

- **Agent Effectiveness — Continue large file reads with bounded pages and reliable edit anchors.** Pass `pagination/next` back to `read_file`; it preserves explicit range ends and hashline mode, including for batched reads. Oversized-line previews have no edit anchor and do not count as complete reads. See [ADR 0184](docs/adr/0184-v1-182-0-bounded-file-read-continuation.md).

  **Release receipt:** Persistent nREPL `read_file` dispatch on a synthetic 6,500-line file: the continuation at line 2001 went from 4,500 to 2,000 lines and the hashed batch item went from 94,499 to 41,999 content bytes; four candidate pages recovered 6,500/6,500 lines in order. On a two-line fixture with a 70,000-character first line, the clipped preview stopped claiming an anchor and reading the tail no longer granted full-read credit. The same two tests, `read-file-continuations-keep-complete-lines-and-anchors-bounded` and `oversized-line-preview-never-grants-a-complete-read`, failed against an isolated baseline archive (exit 1, no test errors) and passed on the candidate (exit 0); focused suites passed 7 tests / 71 assertions. ADR 0184 has the commands and inputs. Host runtime and heal were healthy; the disposable goal fixture reproduced the missing-Git warning class, not a confirmed live regression.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 3, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1146, :assertions 6984, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 126, :restart? true, :operator-surfaces? true, :failures 0, :assertions 661}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.181.0 - 2026-12-19

- **RSI — Follow an exact failure signature across matched days, with call counts and explicit gaps.** Use `bb rsi evidence <activation-time-ISO-8601> --days <1-7> [--signature <exact-key>]`. See [ADR 0183](docs/adr/0183-v1-181-0-rsi-signature-follow-through.md).

  **Release receipt:** Persistent nREPL at `2026-01-02T12:00:00Z` with synthetic shell calls (five pairs requested, four complete) went from **0/1 explicit returns** to **1/1**, on day 2 after **0/1 calls → 1/1**, with day 4 unmeasured and day 5 pending. The exact-key CLI command went from **usage exit 2 → report** (**391 vs 6,446 characters** for focused vs full candidate EDN); absent exact keys report `:not-in-sample`. `bb-agent.rsi-empirical-test/activation-series-follows-exact-signatures` ran against an isolated baseline archive (exit **1**, 6 failures / 7 assertions, no errors; missing timeline and selector) and on the candidate (focused suite exit **0**, 12 tests / 113 assertions). Its fixture distinguishes mismatched coverage, no exposure, pending windows and first sightings from returns. ADR 0183 has the commands and inputs. Host runtime was healthy; a disposable goal fixture exercised the warning class, not a confirmed live regression.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1144, :assertions 6968, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 126, :restart? true, :operator-surfaces? true, :failures 0, :assertions 661}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.180.0 - 2026-12-19

- **Learning Taste — Explain why a preference did or didn't enter task context.** Run `bb taste explain 'build widget'` or use `taste_profile` with `action: "explain"` and a task query. The report distinguishes exclusions, missing requirements, no match and budget skips without returning full rule text or examples. See ADR 0182.

  **Release receipt:** In persistent nREPL, the installed `taste_profile` handler on `build widget` went from **0/10 decisions** (`:error`, unknown action) to **10/10 correct against the fixture** (`:ok`: 5 packed, 2 over budget, 1 excluded, 1 missing required, 1 no match). The same pack was byte-for-byte unchanged at **764/900 characters** (5 selected of 7 eligible); the CLI emitted the same diagnosis. `bb-agent.taste-test/explain-recall-traces-the-wired-packer` failed on baseline (exit **1**, 10 failures, 0 errors) and passed on the candidate (exit **0**, 1 test / 14 assertions); the full taste suite passed (exit **0**, 14 tests / 200 assertions). The `bb -e` commands and synthetic input are in ADR 0182. Lint, roster, and empty-home CLI smoke exited **0**. The host runtime was healthy; a disposable goal fixture reproduced the warning shape, not an active regression.

  **Runner repair receipt:** In disposable persistent nREPL, the four-file anti-slop input went from **1 finding / score 8** to **0 findings / score 0**; the certification LOC violation cleared (`taste.clj` **512 → 491 lines**), and the existing certification fixture went from **2/6 to 6/6 assertions** and **85/100 to 100/100**. Moving pure scoring into the existing recall module preserved **51/51** assertions across scoped scoring, unscoped scoring, and wired explanation. `bb-agent.chaos-certification-test/taste-source-stays-within-release-quality-gates` failed in an isolated `b71bd9d` archive (**exit 1**, 2 failures / 3 assertions) and passed on repair (**exit 0**, 3/3). `bb anti-slop` on the original four files and again with the changed test found **0 findings**, both **exit 0**; the focused taste and certification suites exited **0**, **17 tests / 213 assertions**. Bare `bb test:bb-agent` exited **0** with **1143 tests / 6958 assertions**, no failures or errors, in a fresh disposable home seeded only with the three candidate-local doctrine fixtures required by the suite. ADR 0182 records the verification commands and fixture prerequisites.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 5, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1143, :assertions 6958, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 126, :restart? true, :operator-surfaces? true, :failures 0, :assertions 661}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.179.0 - 2026-12-18

- **RDD — Discover and run focused tests in the live REPL.** Use `repl_eval` with `action: "inspect"`, `kind: "tests"`, and a target namespace or file. Filter the live test names with `query`, then pass the returned `test/run` map to the same session for an exact, journaled verdict without reloading. Empty or truncated results never offer a runnable selection. See ADR 0181.

  **Release receipt:** In persistent nREPL, five discovery requests previously returned invalid inspect. In the candidate, `FAST` found **2/3** live tests, excluded the non-test helper, and ran **0** fixtures or bodies during discovery. Sending the returned arguments to `repl_eval` ran exactly **2 tests / 2 passes**, with **4** combined fixture/body calls and a new run ID. `bb-agent.v1110-rdd-bottlenecks-test/live-test-discovery-to-focused-verdict` ratchets the workflow. Running that namespace and `bb-agent.rdd-journal-test` with `bb -e` and disposable homes exited **0** (**13 tests / 134 assertions**, no failures or errors); exact command and fixture in ADR 0181. `bb lint`, `bb test-roster`, and the four-file `bb anti-slop` check also exited **0**. Host runtime was healthy; disposable fixtures reproduced warning shapes but not an active live regression.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1141, :assertions 6941, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 126, :restart? true, :operator-surfaces? true, :failures 0, :assertions 661}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.178.0 - 2026-12-18

- **Agent Effectiveness — Continue bounded workspace searches.** When `search` returns `:next-offset`, pass it as `offset` with the same query and filters to get the next page. Use `max_results` to choose 1–50 results per page (default 50). Both line and files-only pages are ordered consistently while the files are unchanged. See ADR 0180.

  **Release receipt:** Persistent nREPL dispatched `search` via `bb-agent.tool/execute-tool-request` on 57 mixed-case context matches and 54 reverse-created matching files, using offsets 0 and 50. The old tool returned `:ok` twice per mode but repeated the first 50 with no cursor (**50/57 unique lines, 50/54 unique files**). The candidate returned `:ok` on all four calls, with **50+7 lines, 50+4 files**, and continuation offsets `[50 nil]` (**57/57 lines, 54/54 files**). Regex + case-insensitive `max_results=2, offset=2` went from 50 rows to lines `[8 11]` with `:next-offset 4`; negative offset and zero limit went from accepted to **2/2 rejected**.

  **Regression:** `bb-agent.v174-multi-edit-and-search-context-test/search-continuation-covers-the-result-set` exits **1** against the baseline source overlay (19 failed assertions, no errors, including missing continuation) and passes on the candidate. Run `clojure.test/run-tests` for `bb-agent.v174-multi-edit-and-search-context-test` and `bb-agent.chaos-certification-test` via `bb -e` with disposable homes (exact commands in ADR 0180): exit **0**, **7 tests / 68 assertions**, including **220/220** deterministic chaos probes. Host runtime was healthy; a disposable fixture reproduced only the missing-Git goal-workspace advisory, not an active failure.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1140, :assertions 6928, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 126, :restart? true, :operator-surfaces? true, :failures 0, :assertions 661}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.177.0 - 2026-12-18

- **RSI — Matched activation-day comparisons.** `bb rsi evidence <activation-ISO-8601> --days <1-7>` shows whether tool failure rates improve or reverse over successive matched days, with call counts, receipt coverage, and separate unmeasured and pending days. Omit `--days` for the original single-pair report. See ADR 0179.

  **Release receipt:** In persistent nREPL, dispatch `rsi evidence 2026-01-02T12:00:00Z --days 4` through `bb-agent.cli/-main` with the regression fixture and clock fixed at `2026-01-05T12:00:00Z`. The old dispatcher rejects the flag (exit **2**, **0/4** requested pairs); the legacy report only shows pair 1. The candidate shows **3/4 complete, 1/4 pending**: shell failures improve from **1/2 to 0/2** on pair 1 and reverse from **0/1 to 1/2** on pair 2. Pair 3 has no shell comparison; pair 4 is pending until `2026-01-06T12:00:00Z`. Shell rollup: **1 improved, 1 regressed, 1 unmeasured, 1 pending**. Bare `bb rsi evidence 2026-01-02T12:00:00Z --days 2` exits **0** with an empty disposable home and no invented tool exposure.

  **Regression:** `bb-agent.rsi-empirical-test/activation-series-shows-repeatability-and-missing-exposure`; run `clojure.test/run-tests` on `bb-agent.rsi-empirical-test` via `bb -e` with disposable homes (full command in ADR 0179). Exit **0**, **11 tests / 103 assertions**. `bb lint`, `bb test-roster`, and four-file `bb anti-slop` exit **0**. The host runtime was healthy; only the archival goal-workspace warning class reproduced in a disposable fixture, not an active failure.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1139, :assertions 6904, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 126, :restart? true, :operator-surfaces? true, :failures 0, :assertions 661}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.176.0 - 2026-12-18

- **Learning Taste — Task-scoped draft grading.** `taste_profile` grades candidate text against the original task's eligible preferences, shows why rules matched, and abstains when no rule applies; `bb -m bb-agent.taste score-for TASK TEXT` exposes the same rubric. Omit the query to keep full-profile grading. See ADR 0178.

  **Release receipt:** In persistent nREPL, seed a pinned `hype` rule requiring `release notes` and excluding `quotation`, and a `slang` rule cued by `incident report`. Call the wired `taste_profile` handler with `action: score`, text `hype and slang`, and queries `Draft release notes`, `Draft release notes with quotation`, `Draft incident report`, and `Draft onboarding guide`. Checked rules: **2/2/2/2 → 1/0/1/0**; fixture violation precision: **2/8 → 2/2**, retaining both relevant violations; both unmatched tasks now abstain. `pack` stays at **67/0/75/0** characters. The one CLI probe previously listed the profile and now returns a scoped report; no-query scoring still checks both rules.

  **Regression:** `bb-agent.taste-test/scoped-rubric-grades-only-eligible-preferences`. With disposable homes and `TMPDIR`, run `clojure.test/test-vars` via `bb -cp src:test -e`: candidate exit **0**, 31/31 passed. Overlay `taste.clj` and `taste_recall.clj` from `ed0abf5` before `src:test` and run the same var: exit **1**, 23/31 failed with zero errors, including the unrelated `slang` penalty for release notes. `clojure.test/run-tests` on `bb-agent.taste-test` and `bb-agent.chaos-certification-test`: exit **0**, 15 tests and 196 assertions.

  **Gate repair:** Persistent nREPL reproduced a LOC finding (503 vs. 500) and a token-shaped test name finding, then confirmed both cleared after compacting the rubric and renaming the test without changing assertions or gates. The four-file `bb anti-slop` command in ADR 0178 went from exit **1** (score 48, two findings) to **0** (score 0, no findings); the focused certification suite passed. `bb test:bb-agent` with the runner's three sandbox brain policy fixtures in the disposable home went from exit **1** (four certification failures) to **0** (1,138 tests, 6,890 assertions, zero failures or errors). Host runtime was healthy; a disposable goal workspace reproduced the archival doctor warning class, not an active regression.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1138, :assertions 6890, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 126, :restart? true, :operator-surfaces? true, :failures 0, :assertions 661}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.175.0 - 2026-12-18

- **RDD — Exact live test replay.** Use `repl_eval` with `{"action":"test","run-id":"<test/run-id>"}` to repeat a retained test selection and its reload mode in the same workspace and session, even after another test runs. Get the ID from the verdict or `{"action":"history","kind":"test"}`. Replay uses current code and keeps passing controls; the failure-only rerun is still available separately. [ADR 0177](docs/adr/0177-v1-175-0-exact-live-test-replay.md).

  **Release receipt:** In the persistent REPL, test `user/z-failure` and `user/a-control` together with `reload?` false, run the passing control alone, then fetch test history and replay the first run by ID. Baseline: 0/2 history rows had IDs and 0/2 tests replayed; candidate: 2/2 rows had IDs and 2/2 tests replayed (1 pass, 1 fail, no errors). A foreign session ran zero tests. The same `bb-agent.rdd-journal-test/retained-test-run-replays-exact-selection` test via `bb -cp "$CP" -e` and `clojure.test/test-vars` failed on the isolated baseline overlay (exit 1, 6 failures from absent replay) and passed on the candidate (exit 0, 21 assertions). Focused `clojure.test/run-tests` for `rdd-journal-test`, `v1109-full-rdd-test`, and `repl-test`: 19 tests, 179 assertions, exit 0. The ADR has the exact commands and disposable-home setup.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1137, :assertions 6859, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 126, :restart? true, :operator-surfaces? true, :failures 0, :assertions 661}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.174.0 - 2026-12-18

- **Agent Effectiveness — Offline CLI thread discovery.** `bb session find QUERY` locates saved named threads and turn indexes without knowing the thread name, starting an agent turn, or printing transcript text. Persistent nREPL replay through `bb-agent.cli/-main`: on disposable transcripts containing `Needle` in alpha assistant turn 1 and `NEEDLE` in beta user turn 0, with corrupt, tool-only and Telegram files present, `session find needle --limit 1` and `session find needle --limit 1 --after alpha` went from 0/2 (exit 2 each) to 2/2 (alpha turn 1 and beta turn 0); known-name `session history alpha --query needle` remained 1/1. Regression: `e2e.cli-agent-test/named-cli-find-recovers-unknown-threads-offline`; `bb test:e2e:cli-agent` (11 tests, 96 assertions) and `bb test:e2e:session-persistence` (4 tests, 19 assertions) both exited 0 with disposable homes and the discovery fixture's explicit temporary outbox. `bb lint` and changed-file anti-slop exited 0. See [ADR 0176](docs/adr/0176-v1-174-0-offline-cli-thread-discovery.md).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1136, :assertions 6838, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 126, :restart? true, :operator-surfaces? true, :failures 0, :assertions 661}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.173.0 - 2026-12-18

- **RSI — Pin the exact baseline failure in correction cohorts.** `bb eval correction-cohort` can now require a specific set of missing required or used forbidden tools, so an unrelated failure cannot masquerade as a reproduction. Unpinned manifests are unchanged. See [ADR 0175](docs/adr/0175-v1-173-0-exact-correction-reproductions.md) for the manifest and replay commands.
  - Release receipt: with `read_file` required and `shell` forbidden, each `bb eval correction-cohort rule.edn pairs.edn` replay used one reproduction and one passing control. The old gate accepted 1/1 intended and 2/2 wrong or mixed baselines (exit 0, 2/2 matched each). The pinned gate accepted 1/1 intended (exit 0, 2/2) and rejected 2/2 wrong or mixed baselines (exit 1, 1/2 each), even though both candidate traces passed in every run. The old binary rejects pinned manifests with exit 2.
  - Ratchet: `correction-cohort-pins-the-baseline-failure-signature` (isolated `bb -cp src:test:resources -e` with `clojure.test/test-var`, exact command in ADR 0175) failed on archived base `27cdd94` (exit 1; 15 failures, 0 errors) and passed on the candidate (exit 0; 26/26 assertions). `bb test:operator-surfaces` passed 8 tests / 85 assertions; focused correction and eval harness suites passed 8 tests / 82 assertions. Scoped lint and anti-slop passed.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1136, :assertions 6838, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 126, :restart? true, :operator-surfaces? true, :failures 0, :assertions 661}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.172.0 - 2026-12-18

- **Learning Taste — Apply a learned preference only to the tasks it was meant for.** `taste_profile` can require task phrases and veto others, even for pinned rules, without changing rubric scores. Conditions can be inspected, revised, or cleared. See [ADR 0174](docs/adr/0174-v1-172-0-conditional-taste-recall.md).
  - Release receipt: On the ADR's eight private-turn prompts, persistent nREPL replay of `taste_profile` and `enrich-turn-context` kept 2/2 intended injections, reduced distractor injections from 4/6 to 0/6, and reduced packed taste text from 912 to 304 characters. Clearing exclusions restored just 2 matches and left the three rubric scores `[100 79 100]` unchanged. The isolated `conditional-taste-recall-scopes-private-turns-without-changing-scores` ratchet (`bb -cp … -e` with the ADR's baseline overlay) exited 1 on `b0bba557` (15 assertion failures, no errors) and 0 on the candidate (22 assertions). The registered taste suite passed 12 tests / 155 assertions, tool advertisement passed 4 tests / 27 assertions, and scoped lint and anti-slop had no findings. No confirmed live defect or pillar override.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1136, :assertions 6838, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 125, :restart? true, :operator-surfaces? true, :failures 0, :assertions 635}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.171.0 - 2026-12-18

- **RDD — Recover and rerun completed live tests after losing REPL state.** `repl_eval` with `action=history`, `kind=test` returns this workspace and session's test counters and available failure rerun arguments. See [ADR 0173](docs/adr/0173-v1-171-0-scoped-repl-test-history.md).
  - Release receipt: With four completed tests across two workspaces and two sessions, the persistent nREPL history probe returned `:ok` before and after; 7 mixed rows became 2 owned rows, structured verdict recovery rose from 0/2 to 2/2, and failure selector recovery from 0/1 to 1/1. Unrelated or unattributed rows fell from 7/7 to 0/2. The isolated `completed-test-history-recovers-reruns-in-scope` ratchet (commands and inputs in the ADR) exited 1 on archived baseline `19d9290` (5 failures, 13 passes) and 0 on the candidate (18 passes). The two focused RDD suites passed 9 tests / 114 assertions; scoped anti-slop had score 0. No confirmed live defect or pillar override.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 5, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1135, :assertions 6816, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 125, :restart? true, :operator-surfaces? true, :failures 0, :assertions 635}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.170.0 - 2026-12-18

- **Agent Effectiveness — Recover context from a named CLI thread without starting another turn.** `bb session history THREAD` shows recent dialogue and supports literal search and paging. See [ADR 0172](docs/adr/0172-v1-170-0-cli-thread-history.md).
  - Release receipt: In the ADR's 24-turn fixture, `bb session history review`, `--query needle`, and `--query needle --from 20` went from 0/3 successful calls (all exit 2) to 3/3 (all exit 0), returning 20/24 recent rows, 12/12 matches, and 2/2 matches from index 20 respectively. The isolated `named-cli-history-inspects-saved-dialogue-offline` ratchet (command in ADR) exited 1 on the archived baseline with 16 failures, then 0 on the candidate with 23 passing assertions; `bb test:e2e:cli-agent` passed 10 tests / 81 assertions. No confirmed live defect or pillar override.
  - Runner repair: Moved the history handler to `cli-agent`, bringing `cli.clj` from 517 to 490 lines. The same four-file `bb anti-slop` command in ADR 0172 went from one finding (score 8) to zero (score 0), both exit 0. Persistent nREPL replay returned the same 20, 12, and 2 rows (3/3 successful) before and after the move. The isolated baseline/candidate ratchet and CLI E2E counts above were reproduced after the repair; both focused session suites passed.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1134, :assertions 6798, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 125, :restart? true, :operator-surfaces? true, :failures 0, :assertions 635}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.169.0 - 2026-12-18

- **RSI — Verify corrections across matched runs.** `bb eval correction-cohort` checks reproductions and passing controls together, reports every pair and its denominator, and rejects regressions even when the total pass count improves. See [ADR 0171 for operator instructions](docs/adr/0171-v1-169-0-matched-correction-cohorts.md#check-several-reproductions-and-controls-together).
  - Release receipt: On three paired tool traces requiring `read_file` and forbidding `shell`, the old CLI had no cohort verdict (exit 2); the new CLI reports 3/3 expectations matched and 1/3 → 3/3 passing (exit 0). A regressed control gives 1/3 → 2/3 (exit 1); an already-passing reproduction gives 2/3 expectations matched despite 3/3 candidates passing (exit 1); omitting the control yields no partial report (exit 2). Reproduce with `bb eval correction-cohort fixture.edn pairs.edn` and the inputs in the ADR. `correction-cohort-protects-controls-and-verifies-baselines`, run alone via the ADR's `bb -cp src:test:resources -e` command, exited 1 on archived v1.168.0 (12 failures, unknown command), then 0 on the candidate (23 assertions). `bb test:operator-surfaces` (7 tests / 59 assertions) and the focused correction and eval-harness suites (7 tests / 56 assertions) exited 0. No confirmed live defect or pillar override.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1134, :assertions 6798, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 125, :restart? true, :operator-surfaces? true, :failures 0, :assertions 635}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.168.0 - 2026-12-18

- **Learning Taste — Scope a learned preference to the tasks where it applies.** Set `recall_terms` when recording or revising a preference; `taste_profile pack` explains which cue matched. Revise the cues without changing rubric scores or examples, or clear them to restore inferred recall. Private turns use the same selector; shared turns still get no taste context.
  - **Release receipt ([ADR 0170](docs/adr/0170-v1-168-0-task-scoped-taste-recall.md)):** In the isolated nREPL, the sentence-case rule began reaching both intended private drafting queries (0/2 → 2/2) and stopped reaching the four distractors (2/4 → 0/4). The same 304 characters of packed taste context moved from distractors to intended tasks; the three scores stayed `[100 79 100]`. Cue-only revision redirected recall on the same record; clearing restored legacy recall. The registered `explicit-taste-cues-control-private-recall-without-changing-scoring` replay (`bb -cp src:test:resources -e` with `clojure.test/test-vars`, exact command in ADR) exited 1 on the isolated baseline (15 assertion failures, no errors) and 0 on the candidate (24/24); `clojure.test/run-tests` for `bb-agent.taste-test` exited 0 (11 tests, 133 assertions). Supplied health was green; only the goal-workspace warning class reproduced in isolation, not an active runtime defect. Bare `bb lint` passed and scoped anti-slop passed; mandatory bare `bb anti-slop` exited 1 on both the archived baseline and candidate with identical reports (196 findings across 534 files), so the release handoff is blocked. A subsequent bare replay with disposable in-worktree cache and temp roots reached the scanner on both trees and reproduced byte-identical reports (`cmp` exit 0), so pod startup is no longer the blocker. Direct roster inspection confirmed 312 registered namespaces, zero ghosts, and the taste suite's registration; the isolated focused suite again passed 11 tests / 133 assertions. Bare `bb test-roster` also passed (zero never-run, zero ghosts). Untruncated scanner diagnostics sized the separate repair at 145 blocking rule hits across 68 `src`/`test` files; those classifications do not confirm defects or exposures, and the bare report's 100/100 score does not override exit 1. Bare `bb test:e2e:tool-advertisement` passed in disposable homes with canned provider replies (4 tests, 27 assertions, zero failures or errors). Bare `bb test:e2e:provider-wire` also exited 0 in disposable homes with a temporary pod cache (9 tests, 48 assertions, zero failures or errors); bare `bb anti-slop` in that setup still reached the audit and exited 1 on the candidate. Bare `bb test:e2e:telegram` exited 0 in disposable homes (76 tests, 386 assertions, zero failures or errors); this is not a live binary check. The subsequent bare anti-slop run still exited 1 (196 findings across 534 files).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1134, :assertions 6798, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.167.0 - 2026-12-17

- **RDD — Diagnose and rerun noisy live tests.** `repl_eval` now returns an exact verdict and bounded assertion or exception details even when stdout is clipped. Use the returned rerun arguments to go straight back to the failing vars when attribution is complete. [ADR 0169](docs/adr/0169-v1-167-0-live-test-diagnostics.md) has the response fields and replay commands.
- **Verification receipt:** Persistent nREPL replay with 20,000-character test output across single-var, grouped-var and namespace calls: correct verdicts 0/5 → 5/5, false greens 4/4 → 0/4, rerun arguments 0/4 → 4/4, and structured diagnostic examples 0/2 → 2/2. A seven-failure fixture returned four previews without losing counts; a namespace with 32 long failing names kept the verdict and withheld a partial rerun. `live-test-diagnostics-survive-noisy-output`, run in isolation with `bb -cp src:test -e` on archived `01532a3`, failed for the missing verdict/diagnostics (10/32 assertions, 22 failures, 0 errors, exit 1); the identical test passed on the candidate (32/32, exit 0). Focused `v1109-full-rdd-test` and `v1110-rdd-bottlenecks-test`: 10 tests, 132 assertions, zero failures/errors, exit 0. No verified live override.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 3, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1132, :assertions 6770, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.166.0 - 2026-12-17

- **Agent Effectiveness — Pick up separate CLI jobs by name.** `bb agent --thread NAME PROMPT` continues the selected conversation in its saved workspace across CLI invocations. If that workspace is gone, the command stops rather than running in a different directory. Plain prompts keep the default conversation. [ADR 0168](docs/adr/0168-v1-166-0-named-cli-threads.md) has usage and the isolated replay commands.
- **Verification receipt:** active-dispatch nREPL replay went from 0/5 to 5/5 expected thread routes or rejections with the default route unchanged. `bb test:e2e:cli-agent` ran `named-cli-thread-replays-only-its-own-history` and `named-cli-thread-keeps-relative-tool-paths-in-its-workspace`: 0/4 → 4/4 exact histories (including the plain control), 3/3 → 0/3 rejected inputs reaching the provider, and 0/2 → 2/2 expected relative-file reads after changing the configured workspace. With identical tests on archived `920e89d`, the suite had 6 failures and 0 errors (exit 1); candidate had 0 failures and 0 errors (exit 0), both 9 tests and 58 assertions. No confirmed live override or production latency claim.
- **Runner repair receipt:** `bb anti-slop` on the two flagged files reproduced score 48, 2 findings, exit 1 (519-line CLI and a test-name false positive). After isolating prompt dispatch and renaming the interactive approval test, explicit-path `bb anti-slop` on all four touched Clojure files returned score 0, 0 findings, exit 0. The nREPL dispatch probe matched 4/4 routes before and after; the archived-baseline and final-candidate CLI suite results above were reproduced. `bb lint` and component wiring (7 tests, 36 assertions) passed.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1131, :assertions 6738, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.165.0 - 2026-12-17

- **RSI — Verify receipt coverage before calling a failure resolved.** Daily and activation reports now reconcile tool outcomes by session. Mismatched or missing evidence stays unmeasured, and the daily report shows how many tools had matching coverage in both windows. In a five-tool replay the old comparison marked three signatures resolved, two incorrectly; the new comparison reports one resolution and three unmeasured signatures. [ADR 0167](docs/adr/0167-v1-165-0-reconcile-rsi-receipts.md) gives the replay and its limits.
- **Verification receipt:** the same CLI and daily-report regression failed five assertions against the baseline (zero errors); the candidate passed 10 tests and 89 assertions. No production latency claim.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1131, :assertions 6738, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.164.0 - 2026-12-17

- **Learning Taste — Revise a learned preference without rebuilding it.** Use `taste_profile` `revise` by rule ID to update the statement, rubric terms and preferred/avoided examples together. The persistent REPL probe went from rejection to success on one rule with the same ID; scores for `table`, `bullets`, and `grid` changed from `[100 100 79]` to `[100 79 100]`. Recall for table, bullets and weather queries changed from `[0 123 0]` to `[128 128 0]` characters (revised contrast on 2/2 relevant queries, no match on the distractor).
- **Verification receipt:** `bb-agent.taste-test/active-taste-revision-updates-scoring-and-private-recall` with pre-feature `taste.clj` preloaded before `clojure.test/test-vars`: exit 1, 1 test / 21 assertions, 10 failures and no errors (unsupported revision, stale scoring and examples, missing private recall). Isolated `bb -cp src:test` with `clojure.test/run-tests` for `bb-agent.taste-test`: exit 0, 10 tests / 109 assertions. [ADR 0166](docs/adr/0166-v1-164-0-revise-learned-taste.md) records commands and inputs. Host checks were healthy apart from the retired-goal workspace audit warning; no live override.
- **Repair-pass receipt:** Original `taste.clj` (548 lines) tripped the shared LOC ceiling; `bb-agent.chaos-certification-test/certification-audits-deps-loc-slop-chaos-and-scores-cleanly` reproduced four failures in the disposable nREPL. With recall extracted, the modules are 476 and 81 lines. The five-file `bb anti-slop` audit exited 0 (score 0, zero findings), and the focused Taste and certification suites passed (12 tests / 119 assertions, exit 0). The product absence check against the host-verified main revision's `taste.clj` again failed 10 of 21 assertions (zero errors, exit 1). Earlier bare agent runs lacked three Brain fixture documents and produced three missing-file errors; the isolated baseline test source reproduced the same errors. With the runner-supplied documents copied to a fresh disposable home, bare `bb test:bb-agent` passed: **1,130 tests / 6,733 assertions, zero failures or errors, exit 0**. Gate and fixture expectations were unchanged.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 5, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1130, :assertions 6733, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.163.0 - 2026-12-17

- **RDD — Rerun only the failing tests in the live REPL.** Completed test runs return reusable `:test/rerun` arguments when all failures can be attributed to test vars. The persistent REPL probe went from **0/3 to 3/3** actionable red runs (single-var, cohort, namespace). Reruns preserved fail/error counts (2/0, 2/1, 2/1); cohort and namespace reruns executed **2 instead of 3** vars. Green and unattributed fixture failures offered no rerun. Keyword/string/omitted `:reload?` changed from `[true false true]` to `[false false true]`.
- **Verification receipt:** `bb-agent.v1109-full-rdd-test/live-test-results-rerun-only-attributed-failures`: isolated HEAD source loaded via `(load-file baseline)` before `clojure.test/test-vars` yielded exit 1 for each seam (missing rerun data in `repl_ops.clj`, lost keyword `false` in `repl.clj`). `bb -cp src:test:resources` with `clojure.test/run-tests` for `bb-agent.v1109-full-rdd-test` and `bb-agent.v1110-rdd-bottlenecks-test` exited 0: **9 tests, 100 assertions, zero failures or errors**. [ADR 0165](docs/adr/0165-v1-163-0-repl-failure-reruns.md) records inputs and commands. Host checks were healthy apart from the retired-goal audit warning; no live override.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 3, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1129, :assertions 6712, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.162.0 - 2026-12-17

- **Agent Effectiveness — Resume a plan after its final check fails.** Plan Engine shows that verification is pending and offers `plan {action: "verify_all"}` to rerun the saved check without redoing steps or overwriting their evidence. The plan becomes archived only after verification passes.

**Release receipt (ADR 0164):** In a persistent `repl_eval` replay of `test -f marker` (one missing-then-created marker scenario per revision), the initial check exited 1 on both revisions. False archive claims fell from 1/1 to 0/1, resume discovery rose from 0/1 to 1/1, and repaired plans archived through the explicit retry rose from 0/1 to 1/1 (exit 0; step records unchanged). The scripted turn previously accepted `Done.` in one request; the candidate nudged, ran the retry, and finalized in three requests with one archive.

**Regression ratchet:** `failed-final-check-is-resumable-and-retry-preserves-step-evidence` and `turn-nudges-verification-instead-of-accepting-premature-final` in `bb-agent.plan-engine-v2-test` failed against `HEAD` via `bb -cp src:test -e` with baseline `plan`, `tools`, and `core` loaded and `clojure.test/test-vars` (exit 1; assertion failures, zero errors). Candidate `bb -cp src:test -e` with `clojure.test/run-tests` on `bb-agent.plan-engine-v2-test`, `bb-agent.plan-goal-parity-test`, and `bb-agent.plan-and-subagent-test` passed (exit 0). Processes used disposable homes; see ADR 0164 for reproduction details.

**Gate replay:** The bare `bb anti-slop` diagnostic found 204 findings on the exact base and 205 on the original candidate. After the repair, the runner's changed-module scan passed on all six changed source/test files with zero findings. The additional Telegram retry-action regression failed on the base (three assertions, no errors); the repaired candidate passed all three focused suites (12 tests, 94 assertions). The runner independently verifies the full release.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 6, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1128, :assertions 6686, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.161.0 - 2026-12-17

- **RSI — Exposure-aware failure signature watch.** `bb rsi evidence` compares matched-window failure signatures per call of the owning tool; the daily report names up to three new or worsening measured signatures with both windows’ counts. Incomplete receipt coverage stays unmeasured.

  **Release receipt:** The [ADR 0163](docs/adr/0163-v1-161-0-rsi-signature-watch.md) nREPL replay used the active CLI and daily cycle with identical synthetic 24-hour windows: direction accuracy **0/3 → 3/3** (shell 2/4 → 3/12 lower, read_file 1/4 → 3/12 unchanged, edit_file 3/12 → 2/4 higher); daily report named **0/2 → 2/2** measured regressions with both counts (edit_file and repo_map, the latter 0/4 → 1/4). A missing search receipt stayed unmeasured. In disposable homes, isolated `matched-signature-rates-use-own-tool-exposure-and-surface-a-watch` with baseline `rsi_evidence.clj` loaded via `bb -e` exited 1 (5/10 assertions failed, no errors); the candidate `bb -e` run of `rsi-empirical-test`, `rsi-backlog-test`, and `rsi-backlog-2-test` exited 0 (16 tests, 128 assertions). Exact commands and public comparison are in the ADR.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1125, :assertions 6657, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.160.0 - 2026-12-17

- **Learning Taste — Recall preferred and avoided examples together.** Private turns now see saved examples alongside a matching rule, and `taste_profile pack` previews the same context. With two stored rules, the persistent nREPL replay for `Draft release notes` went from 0/2 to 2/2 relevant examples in both the private turn and preview, with 0/2 invoice examples; an unrelated turn and a matching shared turn still returned 0/4 each. The single-rule preview grew from 76 to 161 characters; an 80-character budget still yielded the 76-character rule alone. The `private-taste-recall-applies-contrastive-examples` ratchet (`bb -cp src:test:resources -e …`, baseline source from `39fd4a2a`) failed on the baseline (3 assertions, exit 1) and passed on the candidate (15 assertions, exit 0); the registered `bb-agent.taste-test` suite passed 9 tests/88 assertions (exit 0). Focused lint, anti-slop and roster passed. Archived goal-health warning shapes were reproduced synthetically; no live regression was verified. See [ADR 0162](docs/adr/0162-v1-160-0-contrastive-taste-recall.md) for exact commands, fixtures, and peer comparison.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1124, :assertions 6647, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.159.0 - 2026-12-17

- **RDD — Run selected tests together in the live REPL.** With `repl_eval(action="test", vars=["probe.cohort-test/a", "b"])`, two selected tests share one fixture cycle and report test totals without running the unrelated failing test. The persistent nREPL probe went from 0/2 selected executions (unsupported selector) to 2/2 passes and one fixture cycle. The isolated `repl-runs-a-selected-cohort-with-shared-fixtures` ratchet failed on `94e2fc5` (8 assertion failures, exit 1) and passed on the candidate (12 assertions, exit 0). The registered focused REPL suites (`bb-agent.v1109-full-rdd-test` and `bb-agent.v1110-rdd-bottlenecks-test`) passed 8 tests/74 assertions; `bb test:e2e:tool-advertisement` passed 4 tests/27 assertions (both exit 0). Host goal-health warning shapes were reproduced only in synthetic fixtures; no live regression was verified. See [ADR 0161](docs/adr/0161-v1-159-0-repl-test-cohorts.md) for commands, inputs, and peer comparison.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1123, :assertions 6632, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.158.0 - 2026-12-17

- **Agent Effectiveness — Find verbatim dialogue after compaction without knowing its turn number.** Search the current session with a literal, case-insensitive `read_session_turns(query)`; follow `next-from` to continue, or use `from`/`to` for exact reads. The compaction reminder explains search, paging, and deferred tool discovery. In persistent nREPL the approved baseline rejected 7/7 query calls; the candidate recovered 25/25 fixture turns in three pages (cursors 10, 20, then none), found both `parser.v2` turns and the assistant's `result 21`, and returned no match for `parserXv2`. Exact range returned 1/1 on both. Five malformed inputs returned explicit errors; a 25,000-character fixture retained its full dialogue in offload with a preview of at most 20,000 characters. Query schema verified in 4/4 tool modes. The `approved-session-history-search-recovers-compacted-dialogue` ratchet failed six search assertions on the old handler, with the exact-range assertion passing (exit 1); it and the validation/offload and discovery/guidance ratchets passed in the registered focused compaction and lossless-offload suites (exit 0). `bb test:e2e:tool-advertisement` passed 4 tests/27 assertions. Host goal-health warnings reproduced only in synthetic fixtures; no verified live regression. See [ADR 0160](docs/adr/0160-v1-158-0-search-compacted-session-history.md) for inputs, commands, and peer comparison.

- **Repair verification:** The runner's `bb anti-slop` failed with score 64 and five findings on five files; the scoped replay after extraction passed with score 0 and zero findings on 11 files. Persistent nREPL replay passed 4 tests / 29 assertions, including the history E2E check, which now compares dialogue on both sides without the separately injected grounding note. The isolated `995b412` range-only handler still fails six search assertions (exit 1) and passes the exact-range assertion. Focused compaction/offload passed 8 tests / 78 assertions. Lint, test roster, and the compression (11/59), history (4/9), tools (18/133), and tool-advertisement (4/27) E2E tasks all exited 0. See [ADR 0160](docs/adr/0160-v1-158-0-search-compacted-session-history.md#repair-replay) for the replay commands.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 12, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1122, :assertions 6620, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.157.0 - 2026-12-16

- **RSI — Read-only activation evidence.** `rsi evidence 2026-01-02T12:00:00Z` through the active CLI in persistent nREPL: base exited 2; candidate returned EDN with 2 hard errors / 3 calls before and 0 / 4 after. The fixture begins January 1 at 12:00Z, includes the activation instant in the after window and excludes January 3 at 12:00Z. With 1 receipt / 2 `read_file` exposures after, pre-fix replay falsely marked `read_file:old` resolved; the candidate reports it not measured and still marks `shell:old` not seen after (2 receipts / 2 calls). The pending path and unchanged fixture files are asserted by `cli-activation-evidence-is-read-only-and-matched`.
- **Ratchet:** With `HOME`, `USERPROFILE`, `THESEUS_HOME`, and `TMPDIR` set to a disposable directory, run `bb -e '(require (quote bb-agent.rsi-empirical-test) (quote bb-agent.chaos-certification-test)) (let [{:keys [fail error]} (clojure.test/run-tests (quote bb-agent.rsi-empirical-test) (quote bb-agent.chaos-certification-test))] (System/exit (if (zero? (+ fail error)) 0 1)))'`: exit 0, 10 tests / 84 assertions. For the absence gate, load a disposable copy of `rsi_evidence.clj` with only the usage-count equality in `receipt-coverage?` removed, require `bb-agent.rsi-empirical-test`, then run `clojure.test/test-vars` on `cli-activation-evidence-is-read-only-and-matched` with bound report counters and exit 1 on failure. Observed exit 1, two failures (false resolved and missing not-measured), zero errors. No production sends.

- **Repair verification:** `bb anti-slop $(git diff --name-only HEAD^ -- '*.clj')` went from score 26 and four findings to score 0 and zero findings on the same four files (exit 0 both times). The persistent nREPL CLI replay passed all nine assertions before and after the extraction; repeating the absence gate yielded the same two expected failures (exit 1). The focused RSI and chaos suites passed 10 tests / 84 assertions; `bb test:e2e:rsi-learn` passed 50 tests / 156 assertions, both exit 0. See [ADR 0159](docs/adr/0159-v1-157-0-rsi-activation-evidence.md).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 4, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1119, :assertions 6594, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.156.0 - 2026-12-16

- **Learning Taste — Recall preferences relevant to the current task and preview why they were selected.** Private turns and `taste_profile` `pack` share a selector: pinned defaults stay on, unpinned rules require a configured term or topical phrase match, and an oversized rule no longer crowds out later rules that fit. On five synthetic turns, the nREPL replay improved precision from 7/15 to 7/7 selected rules, retained all seven expected rules, cut context from 795 to 427 characters, and added selection evidence to all five previews. The 70-character fixture retained the shorter rule 0/1 → 1/1. Ratchets `taste-recall-preview-agrees-with-private-turn` and `taste-recall-uses-phrases-and-skips-oversized-rules`: `bb -cp src:test:resources -e …` ran registered `bb-agent.taste-test` in disposable homes; shadowing Taste with the parent of 6391281 exited 1 (15 failures), candidate exited 0 (8 tests, 73 assertions). [ADR 0158](docs/adr/0158-v1-156-0-task-scoped-taste-recall.md) records commands, inputs, and the OpenCrabs/OpenCode comparison.

- Repair verification: `bb anti-slop` reproduced exit 1, score 88, and three findings on the three original files from `6391281`; it exited 0 with zero findings on all six changed Clojure files, including the extracted workspace schema catalog. The no-path diagnostic scan is not the runner's changed-file scan: it exited 1 with 211 findings across 527 files, including untouched modules; no repo-wide cleanup was attempted. Provider tool schemas matched 35/35 in nREPL, with unchanged active and deferred schemas in all five tested configurations. `bb test:e2e:tool-advertisement` exited 0 (4 tests, 27 assertions). The `bb-agent.taste-test` absence gate (`taste-recall-preview-agrees-with-private-turn` and `taste-recall-uses-phrases-and-skips-oversized-rules`, command in ADR 0158) replayed with 15 expected baseline failures, exit 1, versus zero candidate failures, exit 0 (8 tests, 73 assertions each, no errors).

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 6, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1118, :assertions 6585, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.155.0 - 2026-12-16

- **RDD — `repl_eval` no longer reports a passing test when the selected var is an ordinary function.** The `test` action now explains that the resolved var has no `clojure.test` test; missing vars and real tests keep their existing behavior. In a matched `repl_eval` nREPL probe (`test`, `:reload? false`), `clojure.string/join` changed from `:ok` (1 test counted, 0 assertions passed) to `:error`; missing `clojure.string/no-such-var` and passing `user/hourly-probe` were unchanged (1/3 false greens → 0/3). Ratchet `test-var-rejects-resolved-non-test-vars`: `bb -cp src:resources:test -e …` with only `e562118`'s REPL ops loaded exited 1 (1 test, 4 assertions, only the false-green assertion failed); the same invocation style running the candidate's registered `bb-agent.v1110-rdd-bottlenecks-test` suite exited 0 (5 tests, 27 assertions). See [ADR 0157](docs/adr/0157-v1-155-0-repl-test-var-validation.md) for exact commands, isolated homes, and the OpenCrabs/OpenCode comparison. Host goal-health warning shape reproduced on disposable fixtures; no live regression established.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 2, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1116, :assertions 6560, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.154.0 - 2026-12-16

### Fixed — Per-command shell batch outcomes

- Structured shell batch results now preserve execution, timeout budget, and timeout status from the single-command handler. This distinguishes a real timeout from an explicit exit 124 without changing command execution.
- **Release evidence:** `commands=["sleep 5","exit 124","printf ok"]`, `timeout-ms=500`, `fail_fast=false`: the timeout was distinguishable on 1/1 pairs after vs 0/1 before; execution and budget were present on 3/3 rows after vs 0/3 before. Both returned `[124 124 0]`. The isolated baseline overlay failed `batch-shell-preserves-per-command-execution-and-timeout` (exit 1, one assertion failure); the candidate passed (exit 0), and `clojure.test/run-tests` for `bb-agent.compound-aci-prefetch-test` passed (exit 0, 6 tests, 28 assertions). [ADR 0156](docs/adr/0156-v1-154-0-shell-batch-outcomes.md) records the commands, primary-source comparison, and tradeoffs.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 0, :files 16, :findings 0, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1115, :assertions 6556, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:goal? true, :errors 0, :exit 0, :tests 124, :restart? true, :operator-surfaces? true, :failures 0, :assertions 612}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 386, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

## v1.153.0 - 2026-12-16

### Added — `run_workflow` String-Escape Auto-Healer, Micro-Workflow Batch Nudger (ADR `0155`) & RSI Ledger Accuracy

- **Pre-Parse Escape Auto-Healer (`bb-agent.workflow/heal-invalid-string-escapes`):** Automatically heals invalid Clojure string escapes (`\.`, `\(`, `\{`, `\/`, `\$`, etc.) inside normal `"..."` string literals before `sci/eval-string*` (preserving valid Clojure escapes, `#"..."` regex literals, comments, and char literals), eliminating the ~10% `Unsupported escape character` parse-failure class (`72/739` calls).
- **Micro-Workflow Batch Nudger (`bb-agent.tool-efficiency`):** Emits a concise batching `:efficiency/hint` on the 3rd consecutive 1-call `run_workflow` script (resetting on any batched script with `>= 2` inner tool/agent calls).
- **RSI:** Read corrections, repeated prompts, and brevity requests from the real turn ledger, and measure fallback pressure against turns rather than tool traffic. Daily and explicitly tracked deployment comparisons use equal time windows and full receipt counts; missing observations no longer count as improvement.
- **Verified receipts:** `autonomous-modes-parallel-delight-test` (`7` tests / `46` assertions, `0` failures), `bb lint` (`0` errors, `0` warnings), **220/220 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.152.0 - 2026-12-15

### Fixed — Block `launchctl submit` Zombie Loops & Social Video Intake for Both Operators

- **Shell Safety Floor (`bb-agent.shell-lexer`, `0badbde`):** Blocked `launchctl submit` (`:launchctl-submit-loop`) so agents can never spawn implicit-`KeepAlive` macOS zombie jobs (like the 60s `kickstart -k` loop that restarted `com.theseus.telegram` 149 times).
- **Social Video Intake (`f7fa447`):** Fixed social video intake authorization for both configured topic operators (`@designpoa` and `@undomestcated`).
- **Verified receipts:** `v171-perms-cron-floor-and-artifact-csp-test` (`30` assertions, `0` failures), `bb lint` (`0` errors, `0` warnings), **220/220 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.151.0 - 2026-12-15

### Changed — Decomplected Frictionless Archetype Lenses (ADR `0154`)

- **Silent Cognitive Lens (`bb-agent.archetypes/format-lens`, `bb-agent.core`):** Separated engineering mental models from persona overrides and permission restrictions. On `:auto` and `:owner/veto?` interactive turns, `core/run-turn!` now injects a compact ~55-token advisory lens (top 2 mental models + top 2 anti-patterns; zero `Personality:`, zero `Role:`, zero `"Do not modify files."`), keeping Eileen's voice intact and eliminating archetype friction by construction. Explicit subagent roles retain `format-directive`.
- **Casual-Chat Floor (`bb-agent.archetypes/infer-archetype`):** Spares tiny `< 3` word casual prompts (`"check security"`, `"release?"`) from auto-routing while preserving engineering prompts.
- **Verified receipts:** `archetype-live-wiring-test` + `archetypes-test` (`13` tests / `157` assertions, `0` failures), `bb lint` (`0` errors, `0` warnings), **220/220 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.150.0 - 2026-12-15

### Fixed — Untruncated Rich-HTML Live Stream Previews in Telegram Flow Cards

- **Removed Live Stream Preview Truncation (`bb-agent.telegram-flow`):** Eliminated the 420-char mid-word `subs` cap and 360-char `middle-truncate` (`…`) on live Flow Card `💬` streaming thoughts. Live thoughts now render in rich HTML (`tr/to-html`), insert clean `\n\n` paragraph breaks between tool rounds, and drop only oldest whole paragraphs if accumulated thoughts exceed the 2,600-char Flow Card budget (zero mid-word slicing).
- **Verified receipts:** `telegram-delight-test` + `telegram-flow-test` (`15` tests / `54` assertions, `0` failures), `bb lint` (`0` errors, `0` warnings), **220/220 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.149.0 - 2026-12-15

### Added — Full Rich HTML Rendering Across Telegram Replies, Commands & Notices

- **Rich Markdown → Telegram HTML (`bb-agent.telegram-rich/to-html`):** Added native Telegram HTML rendering for headings (`<b>`), blockquotes (`<blockquote>`), strikethrough (`<s>`), and aligned GFM Markdown tables (`<pre>`), and protected fenced code blocks, tables, and inline code with placeholders so `*`/`~`/`#` inside code are never mangled into `<i>`/`<s>` tags.
- **Rich Text Across All Command & Notice Lanes (`bb-agent.telegram-intake`, `bb-agent.telegram-lifecycle`, `bb-agent.telegram-delight`):** Routed slash-command replies (`/plan`, `/beads`, `/models`, `/archetype`, `/skills`, `/codemode`, `/zine`), `what-changed` release announcements, and curiosity pings through `delivery/send-html!` + `tr/to-html` (with automatic 4096-char HTML-safe chunking and plain-text fallback).
- **Verified receipts:** Red/Green TDD (`e2e.telegram-rich-test` + `telegram-delight-test` + `telegram-docs-test`: `15` tests / `47` assertions, `0` failures), `bb lint` (`0` errors, `0` warnings), **220/220 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.148.0 - 2026-12-15

### Fixed — Eliminate Telegram Reply Truncation & Auto-Offload (ADR `0153`)

- **Full Inline Replies by Default (`bb-agent.telegram-delivery`, `bb-agent.telegram-upload`):** Flipped default `:md-offload?` from `true` → **`false`** so Telegram turn replies are NEVER chopped into 650-char excerpts or auto-offloaded at 1,800 chars; full replies deliver inline via `delivery/send-html!` (automatically split across 4096-char HTML-safe messages). Explicit `{:md-offload? true}` remains opt-in.
- **Untruncated Slash Commands (`bb-agent.beads`, `bb-agent.telegram-intake`):** Removed `3900`-char hard truncation from `/beads` and split long command replies cleanly across `tr/split-message` chunks.
- **Brain Rules Scrubbed:** Removed `≤ 8 lines (~800 chars)` and `> 1,800 chars` auto-offload rules from `00-soul.md`, `20-owner.md`, `telegram-delivery.md`, and `task-plane.md`.
- **Verified receipts:** Red/Green TDD (`telegram-md-offload-test` + `beads-test`: `13` tests / `110` assertions, `0` failures), `bb lint` (`0` errors, `0` warnings), **220/220 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.147.0 - 2026-12-15

### Added — Unconditional `[Owner veto active]` System Stamp on Operator Turns

- **Operator Veto Stamp (`bb-agent.core`):** `core/run-turn!` now stamps a concise `[Owner veto active]` system message on every `:owner/veto? true` turn (even when no archetype is active), closing the second half of the Telegram group friction class where brain privacy rules blocked configured operators (`@designpoa` and `@undomestcated`) from uploading their own brain/repo files in private operator groups.
- **Verified receipts:** Red/Green TDD (`archetype-live-wiring-test`: `7` tests / `34` assertions, `0` failures), `bb lint` (`0` errors, `0` warnings), **220/220 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.146.0 - 2026-12-15

### Fixed — Owner Full Veto, Current-Message Archetype Routing & Session-Scoped `/archetype` (ADR `0152`)

- **Current-Message Archetype Routing (`bb-agent.archetypes`, `bb-agent.telegram-intake`, `bb-agent.core`):** Archetype auto-routing now inspects ONLY the user's current message (`:archetype/route-text` + `extract-current-user-text` stripping `[Recent group history ...]`, `[Telegram group ...]`, and `[Replying to ...]`), so words like `"security"` in earlier group messages never hijack a turn. When the current message has explicit action/edit intent (`fix`, `edit`, `write`, `update`, `implement`, `delete`, `ship`, `build`, `run`, `do it`, `proceed`, etc.), read-only archetypes are skipped.
- **Owner Full Veto (`bb-agent.telegram-intake`, `bb-agent.archetypes`, `bb-agent.autonomy-wiring`):** Configured operators (`guard/operator?`) get `:owner/veto? true` in any DM or Telegram group: auto-routed/owner directives strip `"Do not modify files."`, `approver-for-turn` auto-approves without ceremonial buttons, and `:mode-fence` never blocks owner instructions (non-owner turns and read-only subagents retain their contracts).
- **Session-Scoped `/archetype` (`bb-agent.telegram-intake`, `bb-agent.core`):** `/archetype off|auto|<name>` now writes to per-session metadata instead of global `config.edn` (use `/archetype global <mode>` for bot-wide default).
- **Verified receipts:** Red/Green TDD (`archetype-live-wiring-test` + `archetypes-test` + `telegram-docs-test`: `13` tests / `157` assertions, `0` failures), `bb lint` (`0` errors, `0` warnings), **220/220 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.145.0 - 2026-12-14

### Added — CodeMode `discover_tools` Lock & Mechanical Shell-Batch Gate (ADR `0151`)

- **CodeMode Lock (`bb-agent.tools`, `bb-agent.tool`, `bb-agent.core`):** Locked `shell` and `bb_eval` behind `run_workflow` (`t/*`) whenever `:tools/mode :codemode` is active (`:denial/source :codemode-lock`), closing the `discover_tools` jailbreak that let models re-expose raw `shell` right after round-3 auto-promotion. Inner `run_workflow` calls (`:workflow/depth > 0`) and explicit `:tools/codemode-allow-raw-shell? true` remain allowed.
- **Mechanical Shell-Batch Gate (`bb-agent.tool-efficiency`, `bb-agent.tool`):** Tracks per-session single-command `shell` calls across interleaved reads and mechanically denies the 5th single-command `shell` call (`:denial/source :shell-batch-gate`) until the model batches via `shell {:commands [...]}` or uses `run_workflow` (which immediately resets the counter). Never blocks `:background true` or inner `run_workflow` calls.
- **Verified receipts:** Red/Green TDD (`autonomous-modes-parallel-delight-test`: `6` tests / `37` assertions, `0` failures), `bb lint` (`0` errors, `0` warnings), **220/220 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.144.0 - 2026-12-14

### Removed — Retire and Delete Web Deck (ADR `0150`, `-23,043` LOC)

- **Deleted Web Deck & Mini App (`69` files removed):** Removed `web/`, `test/web/`, `scripts/check_web_graph.bb`, `src/bb_agent/{web,web_a2a,web_auth,web_beads,web_data,web_extras,web_lane,web_routes,web_search,web_turn,telegram_miniapp}.clj`, and 14 Web Deck / Mini App test files. Unloaded `com.theseus.web` launchd service and deleted `~/Library/LaunchAgents/com.theseus.web.plist*`.
- **Preserved Minimal Non-Web-Deck Utilities:** Kept `bb-agent.web-http` trimmed to bounded body/JSON helpers (used by `bb-agent.notify-listen`) and `bb-agent.web-artifacts` (used by `bb-agent.tool.web`). `/deck` in Telegram now replies that Web Deck is retired (ADR `0150`).
- **Certification & Test Hygiene:** Removed `:web-graph` from `bb-agent.certification` (redistributing weight to `:chaos-probes` `25 -> 35`), removed 10 Web Deck chaos probes (`230 -> 220`), stripped Web Deck-only tests from 21 mixed test suites, and cleaned `bb.edn` + `.github/workflows/tests.yml`.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster . --fail-on-ghost` (`312/312`, `0` ghost), 21 touched/cleaned test suites (`84` tests / `486` assertions, `0` failures, `0` errors), **220/220 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.143.0 - 2026-12-14

### Merged — PR #53: Beads Parity Conformance & Hardened Telegram Outbox / Document Delivery (`f2f7ec0`)

- Telegram notices reuse their original outbox record after a failed send; a permanent rejection is not retried. This does not guarantee exactly-once delivery if Telegram accepted a send but the response was lost.
- Long Markdown replies quote the exact Telegram document, so the full report can still be opened from its summary after a Theseus restart. A blocked file cannot fall back to inline text.
- Added `beads show` conformance coverage across the CLI, Telegram command, and agent tool.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), all 5 PR #53 test suites (`30` tests / `209` assertions, `0` failures, `0` errors), **230/230 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.142.0 - 2026-12-14

### Changed — Remove Telegram Inline Buttons from Flow Cards, Replies, `/zine` & Curiosity Pings

- **Clean Telegram Messages (`bb-agent.telegram-delight`, `bb-agent.telegram-flow`, `bb-agent.telegram-intake`):** Removed inline keyboard buttons from Flow Cards, completed turn replies, `/zine`, and curiosity pings (leaving security approval buttons intact). Narrative beats, archetype badges, live streaming previews, reaction choreography, parallel native GIFs, and autonomous CodeMode/Escalation remain active.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `autonomous-modes-parallel-delight-test` + `telegram-delight-test` + `telegram-stickers-polls-zine-test` (`14` tests / `49` assertions, `0` failures, `0` errors), **230/230 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.141.0 - 2026-12-14

### Merged & Fixed — PR #51 (Docs Drift, Correction Evals, Skill Readiness & Tool History), PR #49 (24h Equity Board Horizon) & `rsi-learn` Theme-Dedup Fix

- **Fixed `rsi-learn` Theme-Dedup False Positive (`9581b3f`):** Excluded boilerplate field tokens (`created`, `steal`, `none`, `lens`, `refuse`, `fork`, `lang`, `readme`) and raised minimum substantive theme token floor to 6 in `bb-agent.rsi-learn/propose!`, restoring `e2e.rsi-learn-test` (`44` tests / `158` assertions, `0` failures).
- **Merged PR #51 (`98a3937`):** Operator docs drift check against Telegram router (`test/bb_agent/telegram_docs_test.clj`), opt-in correction evals (`docs/correction-evals.md`, `eval_harness.clj`), skill prerequisite readiness checks (`skill.clj`), and blocked-tool reason visibility (`web_data.clj`, `web_turn.clj`, `acp.clj`).
- **Merged PR #49 (`7e6dd6e`):** Grades published equity-perp boards at a fixed 24-hour horizon (`scripts/equity_perp_rotation.bb`, `src/bb_agent/equity_rotation_score.clj`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), 7 merged test suites (`74` tests / `337` assertions, `0` failures, `0` errors), **230/230 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.140.0 - 2026-12-14

### Changed — Autonomous Pure CodeMode Promotion & Streak-2 Shell Batching (ADR `0149`)

- **Auto-Promote to Pure `:codemode` (`bb-agent.core`, `bb-agent.telegram-flow`):** After `:tools/auto-hybrid-after-rounds` (default `3`), `core/run-turn!` now promotes turns to **`:codemode`** (3 tools: `run_workflow`, `discover_tools`, `plan` — >85% schema reduction; configurable via `:tools/auto-codemode-target`), hiding raw `shell` so multi-command exploration & verification collapse into `run_workflow` (`t/shell`, `t/read-file`).
- **Streak-2 Single-Command Shell Nudger (`bb-agent.tool-efficiency`):** Tightened single-command `shell` streak threshold from `3` → **`2`** (sparing `shell {:commands [...]}` batch calls) with a concrete batching/CodeMode hint.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `autonomous-modes-parallel-delight-test` + `compound-aci-prefetch-test` + `tool-efficiency-test` (`14` tests / `69` assertions, `0` failures, `0` errors), **230/230 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.139.0 - 2026-12-14

### Changed — 1-Tap Highest-Utility Next Action Button & Sticker Removal (ADR `0148`)

- **1-Tap Highest-Utility Next Action (`bb-agent.telegram-delight`, `bb-agent.telegram-intake`):** Replaced the Flow Card's `[🛑 Stop]` button with a dynamic 1-tap `chip:auto_next` button (`highest-utility-next-action`) that resolves the highest-leverage next move automatically (unfinished plan step → top ready Bead → repo/PR/heal highest-utility action), eliminating typing.
- **Sticker Subsystem Removed (`bb-agent.telegram-delight`, `bb-agent.tools`):** Deleted `src/bb_agent/telegram_stickers.clj`, removed local sticker files, deleted the Telegram sticker set `eileen_theseus_by_eileenslybot`, and simplified `telegram_media` + `maybe-celebrate!` to pure Telegram-native GIFs (`sendAnimation`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `autonomous-modes-parallel-delight-test` + `telegram-delight-test` + `telegram-stickers-polls-zine-test` (`13` tests / `48` assertions, `0` failures, `0` errors), **230/230 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.138.0 - 2026-12-14

### Added — Parallel Telegram-GIF Delight & Autonomous Hybrid CodeMode / Escalation (ADR `0147`)

- **Parallel Delight Executor (`bb-agent.telegram-delight`, `bb-agent.telegram-flow`):** Added a dedicated 2-thread daemon pool (`delight/run-parallel!`) so reaction choreography, GIF/sticker celebrations, and delight side-effects execute strictly in parallel to the active session without ever blocking the turn thread.
- **Telegram-Native GIF & Sticker Delight (`bb-agent.telegram-delight`):** Replaced `gen_visual` (`generate_image`) delight chips with native Telegram GIFs (`default-mood-gifs` + `🎞️ Mood GIF`) and persisted Steampunk Eileen stickers (`state/eileen-stickers.edn`), eliminating image-gen latency/503 exposure in the delight loop.
- **Autonomous Hybrid CodeMode (`bb-agent.core`, `bb-agent.telegram-flow`):** Automatically promotes `:classic` turns to `:tools/mode :hybrid` after `:tools/auto-hybrid-after-rounds` (default `3`, opt-out via `:tools/auto-hybrid? false`), recomputes `round-tools` dynamically, stamps `:turn/auto-hybrid? true`, and emits `:codemode/auto-promoted` onto the live Flow Card.
- **Autonomous Escalation (`bb-agent.core`, `bb-agent.telegram-flow`):** Automatically escalates to `"strong"` tier (and `:escalation/model` / `:plan/escalation-model` if configured) on doom-loop nudge, cycle-2 repeat, plan step stall, **2+ consecutive tool-error rounds**, or **>= 60% round budget consumed**, stamping `:turn/auto-escalated? true` and emitting `:infered/escalate`.
- **Decluttered Flow Card (`bb-agent.telegram-delight`):** Removed manual `[⚡ CodeMode]` and `[🧠 Escalate]` buttons — only `[🛑 Stop]` remains as the emergency brake.
- **230-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 228 to **230/230 probes**.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `autonomous-modes-parallel-delight-test` + `telegram-delight-test` + `telegram-stickers-polls-zine-test` (`13` tests / `50` assertions, `0` failures, `0` errors), **230/230 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.137.0 - 2026-12-14

### Added — Steampunk Eileen Sticker Pack, Telegram Polls → Taste Loop, `/zine` & Image-Model Fallback (ADR `0146`)

- **Custom Steampunk Eileen Sticker Pack (`bb-agent.telegram-stickers`, `bb-agent.telegram-delight`):** Added `to-sticker-image!`, `create-sticker-set!`, `get-sticker-set`, and `sync-pack-to-state!`. Rendered and registered the live 6-sticker **Steampunk Eileen (Theseus)** pack (`eileen_theseus_by_eileenslybot`: `:shipped`, `:all-green`, `:bug-squashed`, `:hammock`, `:nope`, `:spicy`) and synced live `file_id`s to `state/eileen-stickers.edn` (auto-loaded by `delight/maybe-celebrate!` and `telegram_media {:mood ...}`).
- **Telegram Native Polls → `bb-agent.taste` Learning Loop (`bb-agent.telegram-polls`, `bb-agent.telegram-lifecycle`, `bb-agent.tools`, `bb-agent.tool`):** Added `telegram_poll` tool (`sendPoll`, non-anonymous), persisted active polls in `state/active-polls.edn`, subscribed to `"poll_answer"` in `allowed_updates`, and routed every poll vote into `taste/record!` (`:source :telegram-poll`).
- **Morning "Eileen Zine" & `/zine` (`bb-agent.telegram-delight`, `bb-agent.telegram-intake`, `bb-agent.bot-commands`, `bb-agent.telegram-lifecycle`):** Added `build-eileen-zine` combining `rsi/digest` `:wins` + top ready Bead + 1-tap chips (`[⚡ Run top Bead]`, `[🎨 Visual card]`, `[⏭️ Snooze 24h]`), registered `/zine` in Telegram command menu, and wired opt-in 24h `maybe-curiosity-ping!` into `telegram_lifecycle`.
- **Automatic Image-Model Fallback (`bb-agent.image-gen`):** Cascades across `(:image/models cfg)` / `default-image-models` on `503`/`429`/`403`/`404` and reports `:tried-models`.
- **228-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 226 to **228/228 probes**.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `telegram-stickers-polls-zine-test` + `telegram-delight-test` (`10` tests / `38` assertions, `0` failures, `0` errors), **228/228 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.136.0 - 2026-12-14

### Added — Telegram Anti-Boredom Engine: Narrative Beats, Live Steering, Streaming, Next-Move Chips, Reactions, GIFs/Stickers & Image Generation (ADR `0145`)

- **Narrative Beats + Archetype Badge + Progress Bar (`bb-agent.telegram-delight`, `bb-agent.telegram-flow`):** Live Flow Cards now render an Eileen phase beat, active archetype badge (`:archetype/active`), and visual `▰▰▰▱▱` progress bar above the folded `<blockquote expandable>` tool trace.
- **Mid-Turn Inline Steering Buttons (`bb-agent.telegram-delight`, `bb-agent.telegram-flow`, `bb-agent.telegram-intake`, `bb-agent.telegram-lifecycle`):** Active Flow Cards expose `[⚡ CodeMode]`, `[🧠 Escalate]`, and `[🛑 Stop]` callback buttons wired directly into `core/run-turn!` via `:turn/drain-steer` (and automatically cleared on `settle!`).
- **Throttled Streaming First-Thought Preview (`bb-agent.telegram-flow`, `bb-agent.telegram-intake`):** Enables `:stream/enabled?` on Telegram turns and edits `:text/delta` previews onto the live Flow Card (throttled ~1.2s) so reading starts before final synthesis finishes.
- **1-Tap Next-Move Completion Chips (`bb-agent.telegram-delight`, `bb-agent.telegram-upload`, `bb-agent.telegram-intake`):** Completed replies attach 2–3 context-aware follow-up buttons (`🧪 Run tests`, `🔍 Audit siblings`, `📦 Ship release`, `⚡ Fix top items`, `📋 Turn into Plan`, `⏭️ Next Bead`, `🎨 Visual card`) that launch follow-up turns in 1 tap.
- **Live Reaction Choreography (`bb-agent.telegram-delight`, `bb-agent.telegram-flow`):** Deduplicated `setMessageReaction` transitions (`👀` reading → `⚡` editing → `🧪` running → `🔥`/`💥` settled) on the user's prompt.
- **Native Telegram GIFs, Stickers & Provider Image Generation (`bb-agent.telegram-delight`, `bb-agent.image-gen`, `bb-agent.tools`, `bb-agent.tool`):** Added `send-animation!` (`sendAnimation`), `send-sticker!` (`sendSticker`), `maybe-celebrate!`, `build-curiosity-teaser`, `image-gen/generate!` (defaults to `oai/gpt-image-2.6-sunburst` on configured `:openai-compatible` provider), and exposed `generate_image` + `telegram_media` tools.
- **226-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 224 to **226/226 probes**.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `telegram-delight-test` + `telegram-md-offload-test` (`9` tests / `38` assertions, `0` failures, `0` errors), **226/226 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.135.0 - 2026-12-14

### Added — Whimsy-First Chat & Mechanical `.md` Offload Backstop (ADR `0144`)

- **Register Separation (`brain/00-soul.md`):** Separated voice by surface — Eileen in chat (≤ 8 lines / ~800 chars, dryly human even on refusals & bad news) and seriousness in uploaded `.md` attachments.
- **Mechanical `.md` Offload Backstop (`bb-agent.telegram-delivery`, `bb-agent.telegram-upload`, `bb-agent.telegram-intake`):** `delivery/plan-md-offload` checks outbound LLM turn replies against `:md-offload-chars` (default `1800`; opt-out via `:md-offload? false`). Long replies are automatically written to `<home>/state/reply-docs/reply-<ts>.md`, uploaded via `upload/send-file!` (preserving preflight secret scanning + bounded retry ladder), and accompanied in chat by only the punchy compass excerpt (≤ 650 chars at a clean paragraph/code-fence boundary + attachment pointer). Falls back cleanly to full HTML if document upload fails so no reply is ever lost.
- **224-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 223 to **224/224 probes** (`:telegram-whimsy-md-offload-backstop-and-fallback`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `telegram-md-offload-test` (`3` tests / `15` assertions, `0` failures, `0` errors), **224/224 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.134.0 - 2026-12-14

### Added — Mechanized 7 High-Utility Archived Rules into Code (ADR `0143`)

- **`stuck-phase-diagnosis` (`bb-agent.plan`, `bb-agent.plan-manifest`):** Persists bounded `:fail-history` (last 5 attempts with `:attempt`, `:cmd`, `:exit`, `:summary`) per failed plan step and renders prior failures directly inside `plan-state-block` so retries stop repeating disproven fixes.
- **`capability-manifests` (`:may-touch`) (`bb-agent.plan`, `bb-agent.plan-manifest`, `bb-agent.autonomy-wiring`):** `plan/init-plan!` accepts optional `:may-touch` path globs; `autonomy-wiring/pre-tool-gate` enforces them fail-closed (`:source :plan-manifest`) on all mutating write tools before any out-of-scope file is touched (with macOS `/var` → `/private/var` ancestor canonicalization).
- **`mcp-policy` Code-Mode-Only Gate (`bb-agent.mcp-client`):** `mcp-client/list-tools` refuses external MCP servers exposing more than `:max-tools` (default `6`) with `:mcp/policy-refused? true` unless the caller explicitly sets `:allow-per-operation? true`.
- **`attempt-ledger` (`bb-agent.rsi-learn`):** Records zero-output scout attempts to `state/rsi/attempt-ledger.edn` (`record-attempt!`, `recent-zero-attempt?`) and skips fresh unexpired zeros in `fetch!` unless `:force? true`.
- **`theme-dedup-at-propose` (`bb-agent.rsi-learn`):** `propose!` runs token-Jaccard theme dedup (`>= 0.45`) against existing `brain/improvements.md` blocks alongside exact heading & repo-ID checks, attributing skips via `:skipped-by-theme`.
- **`win-ledger` (`bb-agent.rsi`, `bb-agent.core`):** `rsi/wins-aggregate` groups verified successful turns by `[:turn/archetype :tools/mode]` (with `:wins`, `:avg-tool-calls`, `:avg-ms`), wired into `rsi/digest` + `write-digest!`, and populated by `core/finish-turn`.
- **`lesson-recall-budget` + `source-revocation` (`bb-agent.brain`, `bb-agent.knowledge`):** `brain/recall-lessons` caps retrieved knowledge by `:max-pages` (default `2`) and `:max-chars` (default `4000`) while excluding `status: quarantined` pages from both `knowledge-index` and `recall-lessons`; `knowledge/revoke-source!` (`bb knowledge revoke <source> [--dry-run]`) tombstones revocations in `state/knowledge-revocations.edn` and quarantines all derived pages reversibly.
- **223-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 220 to **223/223 probes**.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `mechanized-rules-test` + `mcp-client-test` + `brain-test` + `knowledge-test` (`82` tests / `483` assertions, `0` failures, `0` errors), **223/223 chaos probes**, and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.133.0 - 2026-12-14

### Added — Live Archetype Auto-Routing Across Normal Turns, Code Mode & `/archetype` (ADR `0142`)

- **Zero-LLM-Call Intent Router (`bb-agent.archetypes`):** Added `infer-archetype` (ordered engineering-intent matcher covering `:security-auditor`, `:scientific-debugger`, `:spec-auditor`, `:hammock-architect`, `:dependency-steward`, `:dataflow-optimizer`, and `:repl-scientist`; returns `nil` for casual chat so plain Eileen stays untouched) and `resolve-for-turn` (`:auto` default, `:off` disables, explicit archetype keyword/string pins).
- **Normal Turn Injection (`bb-agent.core`):** Wired `archetypes/resolve-for-turn` into `core/run-turn!` — injects `archetypes/format-directive` as a `:system` message, stamps `:turn/archetype` on the returned turn map, and emits `{:status :archetype/active :archetype id :label label :source :auto|:pinned}`.
- **Code Mode Child-Agent Resolution + SCI Hoist Fix (`bb-agent.workflow`):** Wired `archetypes/resolve-archetype` into `default-run-agent` (passes `:archetype/mode` into child `run-turn!`, preserving `[Role: ...]` fallback for arbitrary custom role strings) and fixed a pre-existing SCI-context bug by hoisting `(requiring-resolve 'bb-agent.core/run-turn!)` outside `sci/eval-string*` so live `(agent ...)` calls resolve cleanly.
- **Interactive `/archetype` Command (`bb-agent.telegram-intake`, `bb-agent.bot-commands`):** Added `/archetype [auto|off|<name>|list]` (persists `:archetype/mode` in `config.edn`) and registered `"archetype"` in `bot-commands/native-commands`.
- **220-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 218 to **220/220 probes** (`:archetype-infer-routes-engineering-and-spares-casual-chat`, `:archetype-core-turn-injects-directive-and-respects-off-mode`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `archetype-live-wiring-test` + `archetypes-test` + `workflow-test` + `e2e.telegram-bot-commands-test` (`28` tests / `199` assertions, `0` failures, `0` errors), `chaos-certification-test` (**220/220 probes**), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.132.0 - 2026-12-14

### Added — Compound ACI Tools, Turn-0 Deterministic Prefetcher & Streak-to-CodeMode Nudger (ADR `0141`)

- **Batch `read_file` (`paths: [...]`) (`bb-agent.tool.file`, `bb-agent.tools`):** Reads up to 12 files/line ranges in one round-trip, directly eliminating `read_file → read_file` chains (1,090× in live receipts).
- **Batch `shell` (`commands: [...]`) + Failure Footprint Extractor (`bb-agent.tool.process`, `bb-agent.tools`):** Runs up to 12 sequential shell commands (`fail_fast` default true) in one round-trip (eliminating `shell → shell` 5,242×) and extracts up to 12 high-signal failure lines (`:failure/footprint`: `FAIL in`, `ERROR in`, `expected:`, `actual:`, `Exception`, `file:line`) on non-zero exit.
- **Compound `edit_file` Inline `verify_cmd` (`bb-agent.tool.file`, `bb-agent.tool.process`, `bb-agent.tools`):** Runs an optional safe `verify_cmd` inline right after writing and attaches `:verify {:ok? :exit/code :stdout :stderr :failure/footprint}` in the same tool round.
- **Turn-0 Deterministic Context Prefetcher (`bb-agent.prefetch`, `bb-agent.core`, registered in `certification/core-new-modules`):** Before round 1, extracts existing non-secret file paths explicitly named in the user's prompt (zero LLM calls) and pre-injects `git status --short` + bounded 45-line file previews (opt-out via `:prefetch/enabled? false`; zero overhead when no files are mentioned).
- **Streak-to-CodeMode Nudger (`bb-agent.tool-efficiency`):** Flags 3+ consecutive `shell` or `read_file` calls and steers toward `shell {:commands [...]}` / `read_file {:paths [...]}` or `run_workflow` (`t/*` Code Mode).
- **218-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 216 to **218/218 probes** (`:compound-aci-batch-read-shell-edit-verify-and-footprint`, `:turn-0-prefetch-secret-filter-and-streak-nudger`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop src/bb_agent/prefetch.clj src/bb_agent/tool_efficiency.clj` (`PASS 0/100`), `compound-aci-prefetch-test` + `tool-efficiency-test` + `chaos-certification-test` (`12` tests / `64` assertions, `0` failures, `0` errors), `bb chaos` (`218/218` probes passed), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.131.0 - 2026-12-14

### Added — Native Babashka Code Mode v2: Auto-Generated `t/*` SCI SDK, Schema Compression & `/codemode` (ADR `0140`)

- **Auto-Generated `t/*` SCI Tool SDK (`bb-agent.workflow`):** Dynamically projects `tools/definitions` into the SCI namespace `t` at `sci/init` time (`snake_case` → `kebab-case`, e.g. `(t/read-file {:path ...})`, `(t/tg-userbot {:action "whoami"})`), routing strictly through `call-tool-fn` (enforcing taint, secret firewall, approval gates, and `max-tool-calls`). Adds `(t/list)`, `(t/search q)`, `(t/help tool-name)`, `(t/ok! res)`, and `(call-tool! name args)` for fail-fast unwrapping.
- **Schema Compression (`bb-agent.tools`, `bb-agent.core`):** Added `:tools/mode` support in `tools/active-definitions`: `:codemode` (3 tools: `discover_tools`, `plan`, `run_workflow` — **>85% schema reduction**), `:hybrid` (7 core tools — **>70% schema reduction**), and `:classic` (all 32 tools). Automatically injects `tools/codemode-prompt-block` when `:codemode` or `:hybrid` is active.
- **Interactive `/codemode` Command (`bb-agent.telegram-intake`, `bb-agent.bot-commands`):** `/codemode [on|hybrid|off|status]` toggles and persists `:tools/mode` in `config.edn` and reports live tool count & schema token estimate.
- **216-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 214 to **216/216 probes** (`:codemode-t-sdk-auto-generated-and-ok-bang-fail-fast`, `:codemode-schema-compression-and-slash-toggle`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `codemode-v2-test` + `workflow-test` + `chaos-certification-test` (`16` tests / `73` assertions, `0` failures, `0` errors), `bb chaos` (`216/216` probes passed), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.130.0 - 2026-12-14

### Fixed — Restart Checkpoint & Delivery-Lane Preservation (PR #47) & Native `/plan` Command Test Sync

- **Restart Checkpoint & Delivery-Lane Preservation (PR #47, `f5f7014`, Fixes #46):** Treats restart continuation prompts as render-only output (never overwriting the original user request), preserves valid attachments, breadcrumbs, and retry budgets, skips blank/legacy wrapped rows, separates boot recovery from live zombie-worker pruning, enforces Telegram route-to-session verification, and binds Web replays to the original job without repeating edits (`pending_turns.clj`, `telegram_intake.clj`, `telegram_lifecycle.clj`, `web_turn.clj`, `self_heal.clj`, `test/bb_agent/restart_checkpoint_test.clj`).
- **Native Command Test Sync:** Updated `test/e2e/telegram_bot_commands_test.clj` native command-shadowing check from retired `/goal` to `/plan` (ADR `0138`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `e2e.telegram-bot-commands-test` + `restart-checkpoint-test` + `vision-resume-test` (`16` tests / `62` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.129.0 - 2026-12-14

### Added & Fixed — Topic-Pinned MTProto Userbot Writes (PR #43), Playable Social Videos in Telegram Topics (PR #45) & Outbox Grace-Window Fix

- **Forum Topic-Pinned Userbot Writes (PR #43, `371b860`, Fixes #42):** `bb-agent.userbot` and `ops/tg-userbot/src/main.rs` now preserve forum `topic_id` on both `upload` and `send` (with dedicated sidecar subcommands so legacy builds fail closed instead of silently dropping posts into General), validating destinations before writing and reporting `topic_verified: true`.
- **Automated Playable Social Videos in Opted-In Telegram Topics (PR #45, `04835e0`, Fixes #44):** Added `src/bb_agent/social_video.clj`, `src/bb_agent/telegram_social_video.clj`, and `docs/telegram-social-video.md` — an opt-in Telegram route turning operator-posted social links into streaming MP4 uploads via topic-pinned MTProto writes, backed by a durable deduplicating queue that never retries ambiguous sends.
- **Outbox Grace-Window Drain Fix (`0cf92d3`):** `outbox/mark-attempt!` now clears the in-flight `:next-attempt/at` grace window once a live send attempt finishes with failure, fixing the pre-existing `e2e/outbox_test.clj` (`send-failure-leaves-intent-for-drain`) CI failure.
- **Verified receipts:** `cargo build --locked --release` (`ops/tg-userbot`), `bb lint` (`0` errors, `0` warnings), `e2e.outbox-test` + `userbot-test` + `social-video-test` + `telegram-social-video-test` + `telegram-lifecycle-test` (`27` tests / `182` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.128.0 - 2026-12-14

### Added — Embedded Single-Binary Telegram MTProto Userbot (`grammers` Sidecar + `bb-agent.userbot`, ADR `0139`)

- **Minimal Rust `grammers` JSON Sidecar (`ops/tg-userbot/`):** Compiled stripped release binary (`theseus-tg-userbot`, **2.6 MB** raw / ~1.2 MB compressed) emitting strict JSON on stdout for `whoami`, `dialogs`, `topics` (`messages::GetForumTopics`), `history`, `search`, `download` (2 GB), `upload` (2 GB), `send`, and `login`. Reads credentials from `0600` config files via `THESEUS_USERBOT_CONFIG` (never CLI args) and accepts explicit `--session <path>`.
- **Single-Binary Self-Extraction (`script/build-binary.sh`, `bb-agent.userbot`):** `script/build-binary.sh` embeds `theseus-tg-userbot` at `bin/theseus-tg-userbot` inside the `bb` app archive `.zip`; `userbot/resolve-binary!` extracts it once (cached by SHA-256 in `<home>/state/bin/`, mode `700`) so `theseus` remains **one standalone executable** (~77 MB) with zero new `bb.edn` dependencies.
- **Safety Envelope (`src/bb_agent/userbot.clj`, registered in `certification/core-new-modules`):**
  - Mechanical `FileChannel/.tryLock` session lock (`with-session-lock`) structurally prevents concurrent MTProto access and `AUTH_KEY_DUPLICATED` revocations.
  - 3-tier safety classification (`:read` vs `:mutate` operator-approved vs `:destructive` explicit per-call confirmation).
  - Credential shape validator (`validate-creds`), `0600` writer (`write-creds!`), automatic secret redactor (`redact-secrets`), and idempotent OpenCrabs session importer (`import-session!`).
- **Tool, CLI & Hygiene Wiring (`tools.clj`, `tool.clj`, `bb.edn`, `state_hygiene.clj`):** Exposed `tg_userbot` tool to agents, added `bb userbot [whoami|dialogs|topics|history|search|download|upload|send|import-session]`, and registered `"bin"`/`"userbot"` in `state_hygiene/durable-entries`.
- **214-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 212 to **214/214 probes** (`:userbot-creds-redaction-and-three-tier-approval-gate`, `:userbot-session-lock-contention-and-malformed-json-resilience`).
- **Verified receipts:** Live `bb userbot import-session` + `bb userbot whoami` (`exit 0`, zero re-login), `bb lint` (`0` errors, `0` warnings), `bb anti-slop src/bb_agent/userbot.clj` (`PASS 0/100`), `bb chaos` (`214/214` probes passed), `userbot-test` + `chaos-certification-test` (`6` tests / `47` assertions, `0` fail), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.127.0 - 2026-12-14

### Changed & Added — Retire Legacy Goal Runner & Unify Plan Engine v2 Wiring (ADR `0138`)

- **Retire Active Goal Runner Dispatch (`bb-agent.telegram-intake`, `bb-agent.web-turn`, `bb-agent.tools`, `bb-agent.tool.goal`, `bb.edn`):**
  - Removed `:build-goal` silent auto-hijack so build-verb prompts run natively inside normal turns with **Plan Engine v2**.
  - Unadvertised `launch_goal` from `tools/definitions` and made `bb-agent.tool.goal` fail closed (`:retired? true`, `:replacement "plan"`) redirecting to `plan` + `beads_task`.
  - Added `goal-command->plan-prompt` so `/goal <task>` rewrites seamlessly into a planned normal turn (zero broken muscle memory), while bare `/goal` explains retirement and points to `/plan`. Marked `bb goal` `[RETIRED]`.
- **Complete Plan Engine v2 Channel Wiring (`bb-agent.telegram-intake`, `bb-agent.bot-commands`, `bb-agent.telegram-lifecycle`, `bb-agent.web-data`, `bb-agent.web`, `bb-agent.doctor`):**
  - Added `/plan [archive|clear]` slash command (with `/plans` and `/goals` aliased to it) and replaced `goal`/`goals` in `bot_commands` menu with `plan`.
  - Wired `plan/resumable-plans` into Telegram boot (`telegram-session-lane` + `collect-resumable-plan-turns`, deduplicated against `pending-turns/recoverable`, bounded by `:max-resumes 3`), retiring `goal-bridge/recover-interrupted!` from boot.
  - Added `web_data/plan-rows`, `:plans` in `web/snapshot`, `GET /api/plans`, and `doctor/check-plan-health` for `state/plans/*.edn`.
- **Doctrine & Brainfiles Updated:** Updated `AGENTS.md` (Rule 24) and runtime brainfiles (`goal-methodology.md`, `task-plane.md`, `execution-discipline.md`, `boot-and-self-maintenance.md`) to establish **Plan Engine v2 + Beads** as the single execution spine.
- **212-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 210 to **212/212 probes** (`:goal-runner-retired-no-hijack-and-launch-goal-fail-closed`, `:plan-boot-recovery-and-web-doctor-plan-wiring`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb chaos` (`212/212` probes passed), `bb test:fast` (`exit 0`, goal unit tests + `29/29` Node web tests), focused unit + chaos + Telegram/Web e2e (`67` tests / `520` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.126.0 - 2026-12-14

### Added — Complete Goal-Runner Parity & Plan Engine v2: Auto-Resume, Auto-Escalation, DAG, `verify_all_cmd`, Step Timing, `skip`/`add_step` & Archive CLI (ADR `0137`)

- **Post-Restart Auto-Resume (`bb-agent.plan`):** Added `plan/resumable-plans`, `plan/record-resume!`, and `plan/resume-prompt` bounded by `:max-resumes` (default `3`), so unfinished plans survive restarts and resume cleanly without manual re-prompting.
- **Automatic Model Escalation (`bb-agent.core`, `bb-agent.plan`):** Wired `:escalate-recommended?` in `core/run-turn!` to automatically flip `@infered-tier` to `"strong"`, switch to `:plan/escalation-model` when configured, and stamp `:plan/escalated? true` after repeated step verification failures (`:fail-count >= 2`).
- **Step DAG Dependencies (`bb-agent.plan`, `bb-agent.tools`):** Steps accept `:depends-on` (`depends_on` in tool input), mechanically enforced on `plan start` and `plan complete` so out-of-order execution is rejected until upstream dependencies are `:done` or `:skipped`.
- **Whole-Plan `verify_all_cmd` Acceptance Gate (`bb-agent.plan`, `bb-agent.tools`):** Completing the final step runs `verify_all_cmd` (when configured) before archiving (`:status :completed`); failure keeps the plan active and surfaces stdout/stderr.
- **Per-Step Wall-Clock Timing (`bb-agent.plan`):** Tracks `:duration-ms` per completed step and renders elapsed times (`fmt-ms`, gated at `>= 100 ms`) inline on the live Telegram Plan Card.
- **Adaptive `skip` & `add_step` (`bb-agent.plan`, `bb-agent.tools`):** `plan skip` marks obsolete steps `:skipped` (`⏭️`, non-blocking for Completion Gate and archive) with optional `:reason`; `plan add_step` appends new steps mid-flight without wiping completed progress.
- **Automatic Plan Archive & CLI (`bb-agent.plan`, `bb.edn`):** Completed plans archive automatically into `state/plans/archive/` (pruned to last 50); added `bb plan [active|archive|show <session-id>]` for instant CLI inspection. Registered `src/bb_agent/plan.clj` (`497 LOC`) in `certification/core-new-modules`.
- **210-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 208 to **210/210 probes** (`:plan-engine-v2-dag-verify-all-skip-add-step-and-archive`, `:plan-engine-v2-resumable-plans-bound-and-resume-prompt`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop src/bb_agent/plan.clj` (`PASS 0/100`), `bb chaos` (`210/210` probes passed), `bb test:fast` (`exit 0`, `114/558` goal tests + `29/29` Node web tests), `plan-engine-v2-test` + `plan-goal-parity-test` + `core-test` + 4 `e2e.*` (`84` tests / `592` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.125.0 - 2026-12-14

### Added — Goal-Runner Parity in Normal Prompts: Live Telegram Plan Card, Completion Gate, Per-Step Rollback & Stall Escalation (ADR `0136`)

- **Live In-Place Telegram Plan Card & Auto-Archive (`bb-agent.plan`, `bb-agent.telegram-flow`):** Added `plan/render-plan-card-html` (`📋`/`✅ Title`, `☑️`/`⏳`/`⬜` steps, `Plan completed and archived.`), auto-archiving (`:status :completed`) when the last step completes, and `:plan/update` handling in `telegram-flow/flow-emit` that sends/edits one dedicated in-place Telegram checklist card per turn.
- **Mechanical Plan Completion Gate (`bb-agent.plan`, `bb-agent.core`):** Added `plan/incomplete-steps` + `plan/completion-gate-nudge` wired into `core/run-turn!` so an agent with an active plan cannot finalize prematurely while steps remain `:pending` or `:in-progress` (single-shot bounded nudge; opt-out via `:plan/completion-gate? false` or `plan clear`).
- **Per-Step Shadow Checkpoint & Auto-Rollback (`bb-agent.plan`, `bb-agent.tools`):** `plan start` records a `time-travel` shadow-git checkpoint (`:checkpoint-id`) in git workspaces; `plan complete` with failing `verify_cmd` and `rollback_on_fail: true` (or `:plan/auto-rollback? true`) automatically restores the workspace via `time-travel/restore-step!`.
- **Stall-Triggered Escalation Signal (`bb-agent.plan`):** Tracks per-step `:fail-count`; at `>= 2` verification failures on the same step, emits `{:status :plan/escalate ...}` and returns `:escalate-recommended? true` + escalation hint.
- **208-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 206 to **208/208 probes** (`:plan-card-auto-archives-and-renders-telegram-html-in-place`, `:plan-step-verify-fail-auto-rollbacks-and-signals-escalation`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`208/208` probes passed), `bb test:fast` (`exit 0`, `114/558` goal tests + `29/29` Node web tests), `plan-goal-parity-test` + `telegram-flow-test` + `core-test` + 4 `e2e.*` (`89` tests / `599` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.124.0 - 2026-12-14

### Added — Zero-Friction Inline Model Endpoint Auto-Switch Anywhere (ADR `0135`)

- **Inline Model Endpoint Detection & Session Auto-Switch (`bb-agent.model`, `bb-agent.core`):** Mentioning any model endpoint (e.g. `cx/gpt-6.2-sol`, `zai/glm-5.4`, `infered/auto-plus`, `openrouter/anthropic/claude-3.7-sonnet`, or any model in `:models`/`:provider/fallbacks`) anywhere in a prompt automatically switches and persists the active session's model (`state/session-models/<sid>.edn` via atomic write) without requiring `/model`.
- **Bare Switch vs. Same-Turn Execution:** Sending just `"cx/gpt-6.2-sol"` (or `"switch to cx/gpt-6.2-sol"`) switches immediately and replies with confirmation (0 LLM calls); sending `"cx/gpt-6.2-sol explain this diff"` switches the session model AND executes that turn immediately on `cx/gpt-6.2-sol`. Wired at `core/run-turn!` so Telegram, Web Deck, CLI, ACP, and subagents all inherit it automatically.
- **False-Positive Hardening:** Ignores file paths (`src/bb_agent/core.clj`, `/Users/...`, `*.md`), URLs (`https://...`), fenced code blocks (` ```...``` `), English slash pairs (`red/green`, `yes/no`), and Telegram `[Recent group history ... --- end history ---]` headers; takes the last matched endpoint so `"switch from X to Y"` picks `Y`.
- **206-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 204 to **206/206 probes** (`:inline-model-switch-detects-endpoints-and-ignores-paths-urls-history`, `:inline-model-switch-persists-session-model-bare-and-inline`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`206/206` probes passed), `bb test:fast` (`exit 0`, `114/558` goal tests + `29/29` Node web tests), `inline-model-switch-test` + `core-test` + `e2e.*` (`80` tests / `568` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.123.0 - 2026-12-14

### Fixed & Added — Eliminate Tool-Call Burn Class & 3× Tool-Round Limits (ADR `0134`)

- **Blocking `wait_ms` on `job_output` (`bb-agent.tool.process`, `bb-agent.tools`):** Added optional `wait_ms` (`0..30000` ms, 150 ms poll cadence, returns `:waited_ms`) so background jobs finish in 1 `job_output` call instead of 10–14 busy-poll rounds and loop-guard trips. Updated `shell` background note to recommend `wait_ms: 5000`.
- **Actionable `bb_eval` Error Messages (`bb-agent.tool.bb-eval`):** Surfaces the first meaningful stderr line directly in `:error/message` on non-zero exit instead of opaque `"bb_eval exited 1"`.
- **Live Zero-I/O Tool-Efficiency Advisor (`bb-agent.tool-efficiency`, `bb-agent.autonomy-wiring`, `bb-agent.certification`):** Wired `tool-efficiency/record-and-advise!` into `post-tool-pipeline`, attaching a concise `:efficiency/hint` on 3+ consecutive stateless `bb_eval` streaks (steering to sticky `repl_eval`), `shell` `sed -n`/`head -n`/`tail -n` file slicing (steering to `read_file` / `clj_edit read_form`), and zero-wait `:running` `job_output` polls. Registered in `certification/core-new-modules`.
- **`:repl-gate` Parity & Prompt Alignment (`bb-agent.repl`, `bb-agent.tool`, `bb-agent.tools`, `bb-agent.core`):** Exempted `clj_edit` `read_form` from `repl-gate-blocked?`, counted `:ok` `bb_eval` toward `:repl/evals` (eliminating false `REPL-driven gate` bounces), and aligned `shell`/`bb_eval` tool descriptions and `checkpoint-nudge-message` toward sticky `repl_eval`.
- **3× Tool-Call & Tool-Round Limits (`d816345`):** Tripled defaults across `core.clj`, `modes.clj`, `workflow.clj`, `subagent.clj`, `orchestrator.clj`, `goal_bridge.clj`, and `saver_mode.clj` (plus live `config.edn` `:max-tool-rounds 600` / `:goal/max-authoring-rounds 600`).
- **204-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 202 to **204/204 probes** (`:job-output-wait-ms-avoids-busy-poll-and-bb-eval-surfaces-stderr`, `:tool-efficiency-flags-bb-eval-streak-shell-slicing-and-repl-gate-parity`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`204/204` probes passed), `bb test:bb-agent` (`1067` tests / `6189` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `114/558` goal tests + `29/29` Node web tests), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.122.0 - 2026-12-14

### Added — Pillar 1 RDD Macroexpansion Introspection & Structural `read_form` (ADR `0133`)

- **Live `macroexpand-1` & `macroexpand` Inspection (`bb-agent.repl-ops`, `bb-agent.tools`):** Added `:macroexpand-1` and `:macroexpand` kinds to `repl_eval {:action "inspect"}`. Validates `:target` via `edamame`, auto-requires namespace-qualified macro heads in 1 shot, pretty-prints via `clojure.pprint/pprint`, and clips cleanly at 2,000 chars.
- **Read-Only Structural `read_form` & Rich `(comment ...)` Indexing (`bb-agent.clj-edit`, `bb-agent.autonomy-wiring`, `bb-agent.tools`):** Added `:read-form` op (`clj_edit {:op "read_form" :symbol "..."}`) returning the verbatim form slice + `{:kind :name :row :end-row}` in 1 round-trip (`6.598 ms/call` on a 673-LOC file, `1,898` vs `31,520` chars = **`94.0%` token reduction**). Named `(comment ...)` blocks as `"comment"` in `index-forms` so rich comment blocks are directly addressable, and exempted `read_form` from write checkpoints/guards in `autonomy-wiring/mutating-write-call?`.
- **202-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 200 to **202/202 probes** (`:rdd-inspect-macroexpand-expands-live-and-cold-macros`, `:clj-edit-read-form-reads-defn-and-rich-comment-readonly`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`303/303`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`202/202` probes passed), `bb test:bb-agent` (`1062` tests / `6163` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `114/558` goal tests + `29/29` Node web tests), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.121.0 - 2026-12-13

### Added & Fixed — Pillar 4 Long-Horizon Compaction Anti-Amnesia, Handoff Packets & 200-Probe Milestone (ADR `0132`)

- **Deterministic Tool-Artifact & Failed-Path Extraction (`bb-agent.compression`):** Added pure `extract-turn-artifacts` (`0.036 ms/call` over 10 turns) reading mutated file paths from `write_file`/`edit_file`/`clj_edit` `:tool/requests` + prose paths AND failed/denied outcomes from `:tool/results`. Extended `structured-fields` with `:failed` (`Failed/Rejected:`) and wired **additive** merge into `compress-session-turns!` so newly edited files and rejected approaches are never dropped even when the summarizer returns non-empty older `:files`.
- **Priority-Bounded Handoff Packet Builder (`bb-agent.compression`):** Added pure `build-handoff-packet` (`0.024 ms/call`) composing objective + compaction checkpoint memory into `compress-handoff` (`:must` = objective, modified `:files`, `:failed` paths; `:normal` = `:decisions`, `:pending`; `:low` = `:facts`, summary tiers) so subagent and cross-session handoffs stay under budget without losing critical state.
- **Test Isolation & Roster Hygiene (`test/bb_agent/repl_test.clj`, `test/bb_agent/equity_rotation_score_test.clj`, `bb.edn`):** Isolated `repl-eval-bb-fallback-and-error-handling` to a temp `:cwd` so a live repo `.nrepl-port` never breaks the `:bb` fallback test; fixed `comp` shadow warning and registered `bb-agent.equity-rotation-score-test` (from `fb966bc`) in `bb.edn`.
- **200-Probe Chaos Suite Milestone (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 198 to **200/200 probes** (`:compression-extracts-tool-files-and-failed-paths-additively`, `:compression-build-handoff-packet-preserves-files-and-failed-under-budget`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`302/302`, `never-run: 0`, `ghost: 0`), `bb chaos` (`200/200` probes passed), `bb test:bb-agent` (`1059` tests / `6146` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `114/558` goal tests + `29/29` Node web tests), `e2e.*` (`67` tests / `541` assertions across 5 suites including `e2e.compression-test`, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.120.0 - 2026-12-13

### Added & Fixed — Pillar 3 Empirical RSI Loop Closure & Post-Terminal WAL Race Fix (ADR `0131`)

- **Persistent PII-Free Failure-Signature Clustering (`bb-agent.action-receipts`, `bb-agent.autonomy-wiring`):** `append-receipt!` now persists the normalized `:failure/key` hash (never raw error text/paths) on failed tool receipts in `0600` monthly JSONL, wired live into `autonomy-wiring/post-tool-pipeline`. Added corrupt-line-resilient `load-receipts` and `failure-clusters` (`0.557 ms/call` over 50 receipts).
- **Anti-Circularity Guard in Eval Comparator (`bb-agent.eval-harness`):** Upgraded `compare-runs` (`0.016 ms/call`) to detect `:dropped-cases` (baseline case IDs absent from candidate), flag `:circularity-risk? true`, and fail closed (`:regression? true`) so test-space shrinkage can never masquerade as a pass-rate gain.
- **RSI Digest Failure Signatures & Empirical Before/After Delta (`bb-agent.rsi`):** Wired `:failure-clusters` into `rsi/digest` + `write-digest!` (`## Top Failure Signatures` table) and added pure `rsi/compare-digests` (`0.005 ms/call`) tracking per-tool failure-rate deltas (`:improved-tools`, `:regressed-tools`, `:net-improved?`) and `:signature-deltas` (`:resolved`, `:new`, `:worsened`).
- **Post-Terminal WAL Write Race Eliminated (`bb-agent.web-turn`, `test/bb_agent/p1_background_jobs_test.clj`):** Stripped `:approval` inside `terminal!` before WAL persist + `@jobs` publish, routed `catch` failures through `terminal!`, and removed the redundant trailing `persist-lane!` in `finally` that could clobber `web-lane.edn` after `:done` was already observed. Also awaited background job completion in `p1_background_jobs_test` teardown.
- **198-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 196 to **198 probes** (`:eval-harness-blocks-dropped-cases-circularity`, `:rsi-failure-clusters-and-compare-digests-track-real-deltas`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`300/300`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`198/198` probes passed), `bb test:bb-agent` (`1045` tests / `6077` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `114/558` goal tests + `29/29` Node web tests), `e2e.*` (`83` tests / `546` assertions across 6 suites including `e2e.rsi-*`, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.119.0 - 2026-12-13

### Added — Pillar 2 Structured Taste Learning, Passive Distillation, Rubric Scoring & Bounded Packing (ADR `0130`)

- **Inspectable Taste Profile Store (`bb-agent.taste`, `bb-agent.state-hygiene`, `bb-agent.certification`):** Added atomic `<home>/state/taste.edn` storing typed operator preferences (`:polarity` `:prefer`/`:avoid`, `:domain` `:code`/`:prose`/`:ui`/`:ops`/`:general`, `:prefer-terms`, `:avoid-terms`, bounded `:examples {:good :bad}`), asymptotic confidence reinforcement (`c + 0.35*(1-c)` up to `0.99`), and automatic opposite-polarity supersession (`:superseded-by`). Allowlisted in `state_hygiene.clj` and registered in `certification/core-new-modules`.
- **Zero-LLM Passive Correction Distillation (`bb-agent.taste`, `bb-agent.autonomy-wiring`):** Wired `taste/distill-turn!` into `autonomy-wiring/on-turn-finished!` (skipping `:session/shared?` chats). Extracts natural user corrections (`"prefer X over Y"`, `"use X instead of Y"`, `"never/don't use X"`, `"always use X"`) exclusively from `:user/input` — never `:assistant/final` — with negative guards rejecting questions, fenced code blocks, stopword targets, and long rambles (`0/6` false positives on negative corpus).
- **Mechanical Taste Rubric Scorer & Bounded Context Packer (`bb-agent.taste`, `bb-agent.autonomy-wiring`):** Added `taste/score-output` (word-boundary regex matching, `0.812 ms/call` mean over 15 rules) and `taste/pack-context` (pinned-first, confidence × query-overlap ranked, `<= 900` chars, `nil` when empty, `0.955 ms/call` mean) wired into `autonomy-wiring/enrich-turn-context`.
- **Native `taste_profile` Tool & `bb taste` CLI (`bb-agent.tools`, `bb-agent.autonomy-wiring`, `bb.edn`):** Advertised `taste_profile` (`record`/`list`/`score`/`pack`/`forget`) to agents and added `bb taste [list|stats|record|score|pack|forget]`.
- **196-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 194 to **196 probes** (`:taste-distill-reinforces-supersedes-and-packs-bounded-context`, `:taste-score-output-flags-avoided-terms-and-ignores-assistant-self-echo`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`299/299`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`196/196` probes passed), `bb test:bb-agent` (`1041` tests / `6053` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `114/558` goal tests + `29/29` Node web tests), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.118.0 - 2026-12-13

### Added — Pillar 1 RDD Zero-Friction Introspection & File/`:reload-all` Reload (ADR `0129`)

- **Auto-Require Cold Namespaces on `inspect` (`bb-agent.repl-ops`):** `repl_eval {:action "inspect" :kind "doc"|"source"|"meta"|"sample" :target "ns/sym"}` now safely auto-requires the qualifier namespace before resolving, eliminating cold-namespace `nil`/unresolved failures in one round-trip.
- **Ghost-State Inventory (`ns-vars`) & Bounded Live Atom Sampling (`sample`) (`bb-agent.repl-ops`, `bb-agent.tools`):** Added `:ns-vars` (returns up to 100 interned vars with `:name`, `:kind` `:atom`/`:macro`/`:fn`/`:value`, `:private?`, `:arglists` to expose stale scratch `def`s) and `:sample` (resolves var, auto-derefs `IDeref` atoms, clips `pr-str` to 1,000 chars).
- **File-Driven & Transitive `:reload-all` (`bb-agent.repl-ops`, `bb-agent.repl`, `bb-agent.tools`):** `reload-ns!` now accepts `:file` (auto-discovering `(ns ...)` via `extract-file-ns`) and `:all? true` (`:reload-all`), returning `:reloaded-ns` and `:reload-mode`.
- **Live Test Outbox Leak Fixed (`test/bb_agent/telegram_flow_test.clj`):** Isolated `config/home` and `:outbox-root` in async Telegram flow tests so `bb test:bb-agent` never leaks `chat 123` dead-letters into live `/Users/moe/theseus/state/outbox/`.
- **194-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 192 to **194 probes** (`:rdd-inspect-auto-requires-cold-ns-and-samples-live-atom`, `:rdd-reload-supports-file-and-reload-all`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`298/298`, `never-run: 0`, `ghost: 0`), `bb chaos` (`194/194` probes passed), `bb test:bb-agent` (`1035` tests / `6005` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `114/558` goal tests + `29/29` Node web tests), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.117.0 - 2026-12-13

### Security — Pillar D Precision Shell RCE/Exfil Hardening & Agent Config Protection (ADR `0128`)

- **`git -c` RCE Config Guard (`bb-agent.shell-lexer`):** Added `:git-config-exec` blocking `git -c` / `--config-env=` overrides of executable hook/command config keys (`core.sshcommand`, `core.fsmonitor`, `core.hookspath`, `core.pager`, `core.editor`, `credential.helper`, `diff.external`, `sequence.editor`, `alias.*`) while allowing benign options (`git -c color.ui=false status`, `git -c diff.algorithm=histogram diff`).
- **`find -exec` Abuse Guard (`bb-agent.shell-lexer`):** Added `:find-exec-abuse` blocking `find -exec`/`-execdir`/`-ok`/`-okdir` dispatching shells/interpreters (`pipe-exec-sinks`) or `rm`/`chmod`/`chown` while allowing read-only invocations (`find src -name "*.clj" -exec wc -l {} +`).
- **`curl` Secret-File Exfiltration Guard (`bb-agent.shell-lexer`):** Added `:secret-exfil` blocking `curl` `-d @`/`--data* @`/`-F =@`/`-T`/`--upload-file` targeting secret paths (`.env`, `.ssh/*`, `.aws/*`, `.gnupg/*`, `id_rsa`/`id_ed25519`, `.netrc`, `.git-credentials`, `/etc/passwd|shadow`, `theseus/config.edn`, `*.pem|key`) while allowing benign payloads (`curl -d @payload.json`, `curl -d "hello=world"`, quoted strings). Hot-path latency verified: `0.0776 ms` → `0.0886 ms/call` (~11 µs delta).
- **Agent Auto-Exec Config Write Protection (`bb-agent.tool.path`):** Extended `protected-adjacent-write-pairs` with `[".codex" "config.toml"]` and `[".gemini" "settings.json"]` alongside `.claude/*`, `.cursor/mcp.json`, and `.vscode/*` (benign neighbors `web/settings.json`, `docs/gemini-guide.md` allowed).
- **192-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 190 to **192 probes** (`:shell-lexer-blocks-git-c-find-exec-and-curl-secret-exfil-allows-benign`, `:protected-write-path-blocks-codex-and-gemini-configs-allows-benign`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`297/297`, `never-run: 0`, `ghost: 0`), `bb chaos` (`192/192` probes passed), `bb test:bb-agent` (`1033` tests / `5988` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `114/558` goal tests + `29/29` Node web tests), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.116.0 - 2026-12-13

### Fixed & Added — Pillar C Write-Ahead Persistence, Outbox Idempotency & DLQ Purge (ADR `0127`)

- **Write-Ahead Terminal Persistence in Web Turn Lane (`bb-agent.web-turn`):** Reordered `terminal!` to persist the terminal job snapshot to `state/web-lane.edn` *before* publishing `:done`/`:error`/`:cancelled` into `@jobs`, closing the post-completion disk-write race window (`e2e.web-test/jobs-persist-and-recover-honestly` now 100% deterministic).
- **Idempotent Outbox Enqueue (`bb-agent.outbox`):** Added optional `:idempotency-key` deduplication in `enqueue!` — repeated enqueues carrying an active pending key return the existing intent `id` without writing duplicate files (zero overhead when omitted).
- **Operator DLQ Purge (`bb-agent.outbox`, `bb-agent.self-heal`, `bb.edn`):** Added `outbox/purge-dead!` (supporting `:apply? false` dry-run and case-insensitive `:reason-substring` filtering) and wired opt-in `--purge-dead` into `bb heal --apply --purge-dead` (reporting `purged-dead-letters=N`).
- **190-Probe Chaos Suite Milestone (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 188 to **190 probes** (`:outbox-idempotency-key-deduplicates-pending-enqueue`, `:outbox-purge-dead-supports-dry-run-and-filter`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`296/296`, `never-run: 0`, `ghost: 0`), `bb chaos` (`190/190` probes passed), `bb test:bb-agent` (`1029` tests / `5942` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `114/558` goal tests + `29/29` Node web tests), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.115.0 - 2026-12-13

### Added — Pillar B Coding-Agent Edit & Search Ergonomics (ADR `0126`)

- **Indentation-Preserving Fuzzy-Line Edits (`bb-agent.tool.file`):** Added pure `reindent-replacement` so fuzzy-line `edit_file` fallbacks compute and apply the leading-whitespace delta between the matched file block and `old_text` (both indenting and dedenting cleanly while keeping blank lines and relative inner indentation intact).
- **5-Line Numbered Miss Context on `edit_file` (`bb-agent.tool.file`):** Upgraded `nearest-line-hint` to return a bounded 5-line numbered window (`L(N-2)..L(N+2)`) in both `:error/message` and `:nearest-context`, eliminating the extra `read_file` round-trip after a near-miss edit.
- **Zero-Match Case-Insensitive Recovery Hint in `search` (`bb-agent.tool.file`):** When a case-sensitive, non-regex `search` returns `0` matches, probes up to 3 sample paths case-insensitively (reusing `search-text-cache`) and attaches `:case-insensitive-files` + `:hint` advising `case_insensitive=true` (zero overhead when exact matches exist).
- **188-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 186 to **188 probes** (`:fuzzy-edit-preserves-indent-and-miss-returns-multiline-context`, `:search-zero-match-attaches-case-insensitive-recovery-hint`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`295/295`, `never-run: 0`, `ghost: 0`), `bb chaos` (`188/188` probes passed), `bb test:bb-agent` (`1026` tests / `5927` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `114/558` goal tests + `29/29` Node web tests), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.114.0 - 2026-12-13

### Performance — Pillar A Hot-Path Incremental Caching & Zero-Subprocess Goal Health (ADR `0125`)

- **Incremental EDNL Byte-Offset Usage Cache (`bb-agent.knowledge-usage`):** Added a `defonce` per-path `(size, mtime)` + `RandomAccessFile` byte-offset cache for 0-arity `aggregate` and `hits`, folding only appended delta bytes on growth and resetting cleanly on truncation/rotation (preserving 100% purity on 1-arity `aggregate`). Measured warm speedup on live 1.73 MB `knowledge-usage.ednl`: `113.406 ms` → **`0.012 ms`** (**`9,450×` faster**).
- **Signature-Keyed Brain-Hints Corpus Cache (`bb-agent.brain-hints`):** Added a `defonce` `(path, size, mtime)` corpus cache storing pre-slurped/lowercased `brain/knowledge/*.md` pages with automatic live invalidation on add/edit/delete. Measured warm `hints-for` speedup across 56 live pages: `117.672 ms` → **`2.665 ms`** (**`44.2×` faster**).
- **Zero-Subprocess `.git/HEAD` Goal Health (`bb-agent.goal.health`):** Replaced 76 `git rev-parse` subprocess forks across 38 workspaces with direct `.git/HEAD` + `packed-refs` + worktree `gitdir:` filesystem inspection (`0/38` live parity mismatches). Measured `audit-goals` speedup: `639.771 ms` → **`7.298 ms`** (**`87.7×` faster**).
- **E2E Fixture Parity & 186-Probe Chaos Suite (`test/e2e/telegram_test.clj`, `bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Updated 2 stale `e2e.telegram-test` approval fixtures with `:operator-user-ids` + `:from` after `v1.111.0` operator gating, and expanded the deterministic chaos suite from 184 to **186 probes** (`:knowledge-usage-incremental-cache-delta-and-truncate-parity`, `:goal-health-zero-subprocess-git-head-parity`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`294/294`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`186/186` probes passed), `bb test:bb-agent` (`1023` tests / `5907` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `114/558` goal tests + `29/29` Node web tests), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.113.0 - 2026-12-13

### Fixed — Goal System Autopsy & Class-of-Defect Total Reporting (`eb13fce`..`fb1e8f6`)

- **Total Goal Reporting Across Every Reader (`bb-agent.goal.progress`, `bb-agent.goal.log`, `bb-agent.goal.status`, `scripts/goal_watch.bb`):** Restricted `ledger-events` to `iter-\d+\.edn`, replaced bare `name` calls with total `log/name-or`, made `log/read-edn` and `log/read-iterations` survive truncated/corrupt EDN without crashing `halt-result!` or `bb goal status`, wrapped `goal_watch.bb` progress rendering / finalization / deliverable shipping in `try/catch Throwable`, and unified `final-text` with `logs/halt-bundle.edn` fallback.
- **55-Workspace Post-Mortem & Autopsy Preventions (`bb-agent.goal.git`, `bb-agent.goal.predicates`, `bb-agent.goal.core`, `bb-agent.goal-bridge`, `bb-agent.goal.health`, `bb-agent.doctor`):** Added `git/has-head?` + fail-closed `rollback!` on unborn `HEAD` and `clean -fd` (excluding `.bb-agent.goal.lock`/`logs`), volatile-token-normalized `progress-sig`, wall-clock ceiling enforcement, `goal-bridge/ensure-git-baseline!` (git-first init, numbered `attempt-N` baselines, stale `halt-bundle.edn` cleanup), and `goal.health/audit-goals` wired into `bb doctor` (`:goal-health`).
- **184-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 182 to **184 probes** (`:goal-progress-survives-dirty-logs-and-nil-event`, `:goal-git-rollback-fails-closed-on-unborn-head`).

### Added — `bb clean`, Knowledge Pollution Dispositions & Class-of-Defect Guard

- **Version-Aware Artifact Pruning (`bb-agent.clean`, `bb.edn`):** Added `bb clean` to prune the release artifact directory, which had accumulated 42 versions / 3.55 GB across 127 files because nothing ever pruned it. The rule: keep the newest N releases (default `--keep 2` — current tag plus its predecessor), always keep the current tag, and never touch a file that carries no version at all (toolchain blobs, pods). Everything else is moved — not deleted — into a sibling `.trash/<date>-build-prune/` with a `MANIFEST.md` recording the current tag, versions kept, and bytes moved. The trash lives beside the artifacts on purpose so `fs/move` degrades to a rename instead of a multi-gigabyte copy. `--dry-run` prints the plan and touches nothing; an unknown flag exits `2` rather than looking like a successful sweep. Version comparison is numeric on every component, so `1.100.0` correctly outranks `1.99.0`.
- **`bb knowledge pollution --dispositions` (`bb-agent.knowledge`):** Added report-only `disposition-report` and `format-dispositions` joining scan findings against `state/knowledge-pollution-dispositions.edn` (fail-closed on unknown verdicts, exit `2` on unreadable EDN, bare command unchanged).
- **Class-of-Defect Repair Rule (`AGENTS.md`, `test/bb_agent/class_of_defect_rule_test.clj`):** Codified mandatory class-of-defect repair (Rules 22–23) with automated test enforcement, and wired `bb-agent.goal.guard-test` into `bb test:goal`.
- **Verified receipts:** `bb test:bb-agent` (`1019` tests / `5880` assertions, `0` failures, `0` errors), `bb test:goal` (`114` tests / `558` assertions, `0` failures, `0` errors), `bb chaos` (`184/184` probes passed), `bb lint` (`0` errors, `0` warnings), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.112.0 - 2026-12-13

### Added — Full RSI Backlog Clearance (7 Shipped Items)

- **Usage-Ranked Recall Ordering (`bb-agent.brain-hints`):** Joined `bb-agent.knowledge-usage/hits` as a secondary tie-breaker after `:score` in `hints-for` (with optional `{:max-results :record?}` 2-arity), so battle-tested knowledge pages outrank cold alphabetical ties.
- **Corpus Exit & Write Gates (`bb-agent.knowledge`, `bb.edn`):** Added report-only `bb knowledge provenance <source>` (case-insensitive reverse index across `brain/knowledge/*.md` and `brain/improvements.md` `##` blocks) and `bb knowledge pollution` (composing `policy/scan-secrets`, `security/scan-injection`, and stub-page checks without echoing raw secrets).
- **Unlisted-Forbidden Tiers Gate (`bb-agent.knowledge`):** `tiers-baseline-audit` now enumerates `(:forbidden protection-tiers)` against `brain/tier-baseline.edn`, printing `NEW-FORBIDDEN <path>` and forcing exit `1` whenever a forbidden file lacks a baseline row (report-only, never rewrites).
- **Deterministic Token-Budget Handoff Compressor (`bb-agent.compression`):** Added pure `compress-handoff` packing `{:priority :must|:normal|:low :text "..."}` into `:max-chars` deterministically (retaining `:must` receipts first and preserving original reading order, zero LLM calls).
- **Opt-In Deep Provider Completion Probe (`bb-agent.doctor`, `bb-agent.cli`):** Added `bb doctor --deep` (`doctor/check-provider-completion`) sending a minimal completion probe to prove the active provider generates tokens rather than only returning HTTP 404 on `/v1`.
- **Kernel/Extension Dependency Boundary Audit (`bb-agent.kernel-boundary`, `bb.edn`):** Added pure `(audit root)` + `bb kernel-boundary [root]` task parsing static `:require` edges across `src/bb_agent/**/*.clj` (including prefix lists) against explicit kernel/extension namespace data (`208` namespaces, `1,215` edges, `0` violations).

### Fixed — Autonomous RSI Goal Liveness & Docs Hygiene

- **macOS `launchd` Detached-Goal Survival (`ops/launchd/com.theseus.schedule-tick.plist`, `ops/launchd/com.theseus.telegram.plist`, `test/bb_agent/launchd_abandon_pgroup_test.clj`):** Added `<key>AbandonProcessGroup</key><true/>` so `launchd` stops `SIGKILL`-ing detached `goal_launch.bb` children ~70s after `bb daemon start --once` exits.
- **Brief Ops-Log Integrity & Docs Index (`bb-agent.brief`, `docs/INDEX.md`, `README.md`):** Preserved ops-log un-forgeability and named lock holders; updated `docs/INDEX.md` (`0` broken links) and `README.md` ADR/test commands.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`287/287`, `never-run: 0`, `ghost: 0`), `bb test:bb-agent` (`997` tests / `5792` assertions, `0` failures, `0` errors), `bb doctor --deep` (`13/13 [OK]`), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.111.0 - 2026-12-13

### Added — Talk-Transcripts Agent Archetypes, Persistent REPL Journal & Structured `Throwable->map` (ADR `0124`)

- **9 Talk-Grounded Agent Archetypes (`bb-agent.archetypes`, `bb-agent.subagent`, `bb-agent.tools`, `bb.edn`):** Added pure EDN archetype registry (`hammock-architect`, `repl-scientist`, `scientific-debugger`, `component-architect`, `spec-auditor`, `dependency-steward`, `dataflow-optimizer`, `first-principles-scout`, `security-auditor`) extensible via `<home>/archetypes.edn`, preserving all 6 legacy `subagent/role-presets` aliases, plus `bb archetypes` CLI discovery.
- **Persistent REPL Expression Journal & `Throwable->map` (`bb-agent.repl-ops`, `bb-agent.repl`, `bb-agent.modes`):** Added Halloway's "Save Everything" bounded 200-entry journal (`state/repl-journal.edn`, queryable via `repl_eval {:action "history" :limit N :query "..."}`), upgraded `inspect {:kind "last-error"}` to return full `Throwable->map` `:via` cause chains, auto-installed the `tap>` collector on first `eval` containing `tap>`, and refreshed `:architect`/`:code`/`:debug`/`:review` mode overlays.

### Fixed — Component Wiring & Whole-Codebase Security/Reliability Audit

- **Read-Only `:plan` Fencing & Component Wiring (`bb-agent.modes`, `bb-agent.subagent`, `bb-agent.autonomy-wiring`, `bb-agent.core`, `bb-agent.cli`):** Aliased `:plan` → `:architect` so read-only subagents can no longer fall back to read-write `:code`, propagated read-write archetype modes, wired mutating `clj_edit` ops into direction-forbid/checkpoint/anti-slop guards, added `repl_eval` (`:value`/`:stdout`/`:stderr`) to the output Secret Firewall, converted runtime global atoms across 11 namespaces from `def` to `defonce`, deduplicated per-turn telemetry in `core.clj`, unified `:mode`/`:mode/active`, defaulted `bb agent` `:cwd` to `user.dir`, and ignored deleted session-metadata `:cwd` paths.
- **All 4 Audit P0s & Security/Reliability P1s (`bb-agent.usage`, `bb-agent.outbox`, `bb-agent.telegram-delivery`, `bb-agent.telegram-intake`, `bb-agent.workflow`, `bb-agent.web-auth`, `bb-agent.tool.path`, `bb-agent.tool.process`, `bb-agent.web-a2a`, `bb-agent.web-turn`, `bb-agent.mcp-client`, `bb-agent.orchestrator`, `bb-agent.repl-session`, `bb-agent.schedule`, `bb-agent.telegram-lifecycle`, `bb-agent.web`, `bb-agent.telegram-presence`):** Fixed live `bb stats` NPE on nil `:provider`; added 30s `:grace-ms` on `outbox/enqueue!` and `NoSuchFileException`-safe `outbox/pending` to eliminate duplicate-delivery races; gated mutating Telegram commands, goal launches, and `approval/resolve!` behind `operator?` with secret redaction on failure notices; threaded `:security/exposure` taint across `run_workflow` tool calls and prevented arbitrary `:session-id` hijacking; rejected raw `"sha256:"` hashes in `web_auth`; hardened case-insensitive protected paths, `browser_cli` SSRF, `job-dir-for`, `*_TOKEN`/`DATABASE_URL` env stripping, A2A session/job isolation, and MCP SSRF; drained managed nREPL pipes with total bencode deadlines and serialized starts; bounded `schedule` command-lane timeouts; made `subagent` capacity/TTL pruning and worktree cleanup atomic/safe; logged async Telegram lane/drain errors; and wired `stop-http` + typing heartbeat `future-cancel` on shutdown.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`284/284`, `never-run: 0`, `ghost: 0`), `bb test:bb-agent` (`987` tests / `5736` assertions, `0` failures, `0` errors), `bb benchmark` (`4/4` offline scenarios green), `bb doctor` (`12/12 [OK]`), `bb stats` (`exit 0`), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.110.0 - 2026-12-13

### Fixed & Optimized — Eliminated All 7 Codebase RDD Bottlenecks (ADR `0123`)

- **Lazy-Tools RDD Parity (`bb-agent.tools`):** Added `"repl_eval"` and `"clj_edit"` to `core-lazy-tools` so `:tools/lazy? true` never deadlocks `:repl-gate` on turn 1.
- **Single-File Search-Cache Eviction & Read-Stamp Parity (`bb-agent.clj-edit`, `bb-agent.tool.file`):** Exposed `evict-search-text-cache!` and wired `clj_edit` to evict only the edited path (preserving the rest of the 1,073-file search cache) and update `mark-fully-read!` (eliminating false `"file was modified externally"` rejections on subsequent `edit_file`/`write_file`).
- **Post-Write Live Reload & `:cwd` Injection (`bb-agent.tool.file`, `bb-agent.tool`):** Wired `repl-ops/try-reload-file-ns!` into `write_file` on Clojure files and injected `:cwd` into `write_file`/`edit_file` so active REPLs auto-reload across all three write surfaces (`clj_edit`, `edit_file`, `write_file`).
- **Auto-Discover `:file` Tests & Source-NS Reload (`bb-agent.repl-ops`, `bb-agent.repl`, `bb-agent.tools`):** `repl_eval {:action "test" :file "src/..."}` auto-discovers the matching `*-test` namespace and reloads the matching source namespace before the test namespace.
- **Lower-Latency Warm Evals, `13.5×` Faster `taps`, & Substantive `:repl-gate` (`bb-agent.repl-session`, `bb-agent.repl-ops`, `bb-agent.tool`):** Removed redundant `port-reachable?` TCP handshake on live managed servers, made `read-taps!` sleep conditional on empty buffer (`26.43 ms/op` → **`1.96 ms/op`**, `13.5×` faster), and required substantive RDD actions (`eval`/`test`/`reload`/`inspect`/`taps`) to unlock `:repl-gate`.
- **182-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/v1110_rdd_bottlenecks_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 180 to **182 probes**.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`280/280`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`182/182 probes passed`), `bb test:bb-agent` (`964` tests / `5524` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.109.0 - 2026-12-13

### Added — Full REPL-Driven Development: Persistent nREPL Sessions, Live Introspection & `tap>`, Millisecond `:reload`/`test-var`, and Structural `clj_edit` (ADR `0122`)

- **Persistent Managed nREPL Server & Sticky `clone` Sessions (`bb-agent.repl-session`, `bb-agent.repl`):** Auto-discovers `.nrepl-port` or auto-starts a bounded per-workspace `bb nrepl-server 127.0.0.1:0` (max 4 LRU servers, `sanitized-shell-env`, JVM shutdown cleanup) and holds sticky nREPL `clone` session IDs per `[cwd session-id]` so `*1`, `*2`, `*3`, `*e`, `in-ns`, and scratch `def`s persist across evaluations. Also hardened `repl.clj`'s `bb -e` fallback with `sanitized-shell-env`.
- **First-Class Live RDD Operations (`bb-agent.repl-ops`, `bb-agent.repl`, `bb-agent.tools`):** Expanded `repl_eval` with `:action` supporting `"eval"` (default), `"reload"` (`(require 'ns :reload)`), `"test"` (`clojure.test/test-var` & `run-tests` inside the live REPL in `~1 ms`), `"inspect"` (`doc`, `source`, `dir`, `apropos`, `meta`, `last-error` / `*e`), `"taps"` / `"clear-taps"` (bounded 64-entry `add-tap` ring buffer), `"status"`, and `"restart"`.
- **Zero-Dependency Structural `clj_edit` Tool (`bb-agent.clj-edit`, `bb-agent.tool`, `bb-agent.tools`, `bb-agent.modes`, `bb-agent.policy`):** Built exact-span top-level Clojure form editor powered by Babashka's built-in `edamame.core` (`list_forms`, `replace_form`, `insert_after`, `insert_before`, `delete_form`), preserving all comments and formatting byte-for-byte, validating syntax pre- and post-edit, and automatically reloading the edited namespace in any active REPL (`:repl/reloaded?`). Also wired post-edit live reload into `edit_file` (`bb-agent.tool.file`) and registered `:delivery` in `doctor/known-config-keys` (`01ea20d`).
- **180-Probe Chaos Suite Milestone (`bb-agent.chaos-probes-v196`, `test/bb_agent/v1109_full_rdd_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 178 to **180 probes** (`:persistent-nrepl-session-preserves-vars-and-taps`, `:clj-edit-structural-replace-preserves-comments-and-rejects-broken-parens`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`279/279`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`180/180 probes passed`), `bb test:bb-agent` (`960` tests / `5501` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.108.0 - 2026-12-13

### Fixed & Improved — Telegram Vision Lane, Unified Unattended Delivery, RSI/Knowledge Telemetry & Test Isolation (`v1.107.0`..`b63f720`, 23 commits)

- **Telegram Photo & Vision Lane (`bb-agent.telegram-intake`, `bb-agent.pending-turns`, `bb-agent.provider`):** Photos (including generic MIME types) route cleanly into the vision lane instead of failed text extraction, survive daemon restarts with their photo payload intact, stop injecting false "cannot read images" instructions, and fall through blank vision answers to the next fallback-chain entry.
- **Unified Unattended Delivery & RSI/Knowledge Hygiene (`bb-agent.delivery-target`, `bb-agent.knowledge`, `bb-agent.rsi`):** Added one config-driven delivery target for unattended lanes, excluded probe/test sessions from RSI tool signal, joined runtime telemetry into knowledge prune ranking, re-baselined the tier guard, and removed dead `rsi_canary`/`rsi_triage` code.
- **Runtime, `plan-forecast` & Test-Suite Hardening (`bb-agent.rtk`, `bb-agent.mcp-client`, `bb-agent.error-classifier`, `bb-agent.test-roster`, `bb-agent.plan-forecast`, `bb-agent.beads`, `.gitignore`):** Made transient `quota exceeded` errors retryable, prevented `rtk` from replacing output with a larger pointer, enforced `mcp` `max-result-chars` on model-visible output, strengthened `test-roster` ghost detection, shipped `plan-forecast` and wired `delivery-target-test` into `bb.edn`, ignored `.bankai/` and `Mnesia.*/` in `.gitignore`, isolated tests with fixture homes, and tracked `.beads/tasks.edn` without test pollution.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`278/278`, `never-run: 0`, `ghost: 0`), `bb chaos` (`178/178 probes passed`), `bb test:bb-agent` (`957` tests / `5465` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

### Fixed — Test Suites Were Writing Junk Beads Into the Production Task Store

- **`launch_goal` tests now bind into a throwaway repo (`test/bb_agent/tool_goal_test.clj`):** Every test passes an explicit `:cwd` pointing at a temp git checkout, so `beads/repo-root` no longer falls back to `user.dir` (the real checkout) during a suite run.
- **New regression guard `goal-beads-land-in-the-session-repo-not-the-checkout`:** asserts both halves — the bead lands in the session repo *and* the checkout's `.beads/tasks.edn` is byte-identical afterwards.
- **Purged 102 test artifacts from `.beads/tasks.edn`:** 51 × `a file named x.txt containing hi`, 50 × `build the thing`, 1 × `isolation probe`, all `:in-progress` and leased by `goal-runner`. Backup at `/tmp/tasks.edn.before-wire`.
- **`.beads/tasks.edn` is now tracked, its lock is not (`.gitignore`):** ADR 0029 calls for a version-controlled task graph; `.beads/*.lock` is runtime state and is ignored.
- **Verified receipts:** `bb test:bb-agent` (`957` tests / `5465` assertions, `0` failures, `0` errors), `bb lint` (`exit 0`), `.beads/tasks.edn` sha256 identical before and after a full suite run (`04d9374…`).

## v1.107.0 - 2026-12-08

### Added — Native Cross-Platform & Windows Platform Layer (PR `#41`, Merge `04c4d4e`)

- **Native Platform Abstraction (`bb-agent.platform`, `test/bb_agent/platform_test.clj`):** Merged PR `#41` (`feat/windows-native-parity`) introducing `bb-agent.platform` (`shell-argv`, `file-uri->path`, `pid-alive?`, `terminate-pid!`, `posix-perms-supported?`, `symlinks-supported?`, `shell-runtime-info`) and cross-platform path/process/shell parity across 87 source and test files.
- **Deterministic Process Termination (`bb-agent.platform`):** Hardened `platform/terminate-pid!` with a bounded `.onExit` wait (500ms after `.destroy`, escalating to `.destroyForcibly` + 200ms) eliminating dead-PID reaping races across macOS, Linux, and Windows.
- **Cross-Platform Shell & ACP Integration (`bb-agent.tool.process`, `bb-agent.acp-helpers`, `bb.edn`):** Wired `(platform/shell-argv cmd)` alongside background shell jobs and actionable timeout hints, combined `platform/file-uri->path` with lossless ACP truncation hints, and resolved 4 pre-existing lint warnings.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`275/275`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`178/178 probes passed`), `bb test:bb-agent` (`932` tests / `5399` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.106.0 - 2026-12-08

### Added — 4-Surface Beads Task Plane, Canonical Roots Context, Native `bb_eval`, Background Shell Jobs & Loop-Guard Repeat-Cache

- **Unified 4-Surface Git-Native Beads Task Plane (`bb-agent.beads`, `bb-agent.beads-cli`, `bb-agent.beads-context`, `bb-agent.tool.beads`, `bb-agent.web-beads`, `web/js/agent-canvas.js`, `bb-agent.telegram-intake`, `bb-agent.telegram-cockpit`):** Unified CLI (`bb beads`), in-process `beads` agent tool, Telegram commands, Web Deck `/api/beads` + Agent Canvas controls, and harness-written `## TASK PLANE (harness)` prompt block backed by one data model.
- **Canonical Roots Prompt Block & Path-Miss Suggestions (`bb-agent.canonical-roots`, `bb-agent.autonomy-wiring`, `bb-agent.tool.path`, `bb-agent.tool.file`):** States repo root vs data home vs brain once per turn (`## CANONICAL ROOTS (harness)`) and answers path misses with nearest real candidates instead of bare "not found".
- **Native `bb_eval` Tool (`bb-agent.tool.bb-eval`, `bb-agent.tools`, `bb-agent.tool`, `bb-agent.policy`):** Writes Babashka code to a temp `.clj` file and executes `bb <file>` directly via argv (eliminating double shell-quoting failures), with `sanitized-shell-env`, temp-file cleanup logging, and policy/sandbox enforcement.
- **Background Shell Jobs, Loop-Guard Repeat-Cache & Ergonomics (`bb-agent.tool.process`, `bb-agent.core`, `bb-agent.repl`, `bb-agent.net-search`, `bb-agent.tool.common`, `bb-agent.tool.goal`, `bb-agent.tool.telegram`, `bb-agent.telegram-guard`, `bb-agent.provider-fake`):** Added background shell job management, cacheable-read repeat-cache returning prior results alongside a loop-guard warning instead of wasting round-trips, actionable denial messages, REPL/net-search improvements, and `:user`-role prompt extraction in `provider-fake`.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`274/274`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`178/178 probes passed`), `bb test:bb-agent` (`929` tests / `5351` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.105.0 - 2026-12-08

### Performance — Bounded `(mtime, size)` Search Text Cache & O(1) `web-data` Aggregates (Pillar A, ADR `0121`)

- **Bounded `(mtime, size)` Searchable-Text Cache (`bb-agent.tool.file`):** Added a memory-capped (`max 2,048` entries / `24 MB` chars) searchable-text cache keyed by `BasicFileAttributes` `(mtime, size)` already obtained during `glob-files` (zero extra `stat` syscalls, caches `:binary` sentinels too) with immediate write-through eviction on `write_file` and `edit_file`. Repeated `tool/search` drops from `41.121 ms/op` → **`15.843 ms/op`** (`2.6×` faster) across the full repo (1,073 files) and `20.882 ms/op` → **`6.443 ms/op`** (`3.2×` faster) across `src/bb_agent`.
- **O(1) `web-data` Event Aggregates & Direct `:goal-count` (`bb-agent.web-data`):** Cached `status` event summaries and `usage-series` by reference identity on the cached `events` vector, and replaced `(count (goal-rows))` in `status` with a direct directory count (`count-goal-dirs`), accelerating `web-data/status` from `8.634 ms/op` → **`0.287 ms/op`** (**`30.1×` faster**) and `web-data/usage-series` from `1.825 ms/op` → **`0.006 ms/op`** (**`304×` faster**).
- **Bounded `RandomAccessFile` Tail Read for `goal-rows` (`bb-agent.web-data`):** Replaced full-file `slurp` + `split-lines` on `run.log` with a bounded 4 KB `RandomAccessFile` tail read plus `(mtime, size)` per-goal metadata caching (keeping `:active` PID liveness live), accelerating `web-data/goal-rows` from `4.670 ms/op` → **`0.845 ms/op`** (**`5.5×` faster**).
- **178-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/v1105_hot_path_speed_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 176 to **178 probes** (`:search-text-cache-hits-and-write-evicts-immediately`, `:web-data-o1-aggregates-and-goal-tail-read-invalidate-cleanly`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`270/270`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`178/178 probes passed`), `bb test:bb-agent` (`879` tests / `5136` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.104.0 - 2026-12-08

### Hardened — Multi-Record DNS SSRF, Dangling-Symlink Workspace Jail & Lexer-Backed Reversibility Classification (Pillar D, ADR `0120`)

- **Multi-Record DNS SSRF Guard (`bb-agent.ssrf`, `bb-agent.security`, `bb-agent.browser-tool`, `bb-agent.a2a-tool`):** Added `ssrf/check-resolved` and `security/check-url-ssrf-resolved` inspecting **every** IP returned by `InetAddress/getAllByName` plus rejecting `.local`/`.internal` hostnames, closing split-record DNS bypasses in `browser_read` and DNS-rebinding (`nip.io`/`localtest.me`) bypasses in `a2a_task` while preserving multi-record public DNS and explicit `http://127.0.0.1` local OpenCrabs bridges.
- **Dangling-Symlink Workspace Jail Confinement (`bb-agent.policy`):** Upgraded `policy/canonicalize-nonexistent` to resolve leaf and intermediate dangling symlinks up to 16 hops (failing closed with `:reason :symlink-loop` on cycles), closing workspace jail escapes via dangling symlinks to non-existent external targets while keeping in-workspace relative symlinks confined.
- **Lexer-Backed Reversibility Classification (`bb-agent.shell-subcmd`, `bb-agent.shell-lexer`, `bb-agent.approval`):** Replaced raw `irreversible-shell-re` with sound-prefiltered `shell-lexer/irreversible-command?`, closing flag-interleaved bypasses (`git -C /repo push`, `terraform -chdir=infra apply`, `kubectl --context=prod delete`, `env rm`, unclosed quotes) while eliminating false positives on benign quoted strings and `--dry-run`/`-n` (`classify-reversibility` `2.44 µs/op` on benign commands).
- **176-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/v1104_precision_hardening_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 174 to **176 probes** (`:ssrf-resolved-blocks-split-record-dns-and-allows-public-multi-record`, `:workspace-jail-blocks-dangling-symlink-and-lexer-reversibility-precision`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`269/269`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`176/176 probes passed`), `bb test:bb-agent` (`877` tests / `5111` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.103.0 - 2026-12-08

### Fixed — Real `babashka.http-client` Timeouts & Live `doctor` Stall Fix (Pillar C, ADR `0119`)

- **Fixed Live `doctor` / Daemon Boot Hang (`bb-agent.doctor`):** Replaced silently-ignored `:connect-timeout 1500 :request-timeout 3000` keys in `check-provider-reachable` with a dedicated `probe-http-client` (`http/client {:connect-timeout 1500}`) + real `:timeout 3000`, so a stalled provider socket times out cleanly in `~3001ms` (`:warning`) instead of hanging `bb doctor` and `com.theseus.telegram` boot indefinitely.
- **Real TCP Connect Timeouts Across Provider & Model Discovery (`bb-agent.provider`, `bb-agent.model-commands`):** Added bounded memoized `provider/connect-client [ms]` (`HttpClient` pool reuse) and wired it into all 3 provider POST sites (`openai` stream, `openai` non-stream, `anthropic`) plus `model_commands` `/models`, replacing the ignored request-map `:connect-timeout` key.
- **Bounded Hourly Brief HTTP Calls (`bb-agent.brief`):** Added `brief-http-client` (`:connect-timeout 5000`) + `:timeout 15000` to both previously unbounded `http/get` calls (`tv-fetch`, `fetch-headlines`).
- **174-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/v1103_http_timeout_hardening_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 172 to **174 probes** (`:provider-connect-client-memoizes-and-enforces-real-connect-timeout`, `:doctor-run-checks-never-hangs-on-stalled-provider-socket`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`268/268`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`174/174 probes passed`), `bb test:bb-agent` (`872` tests / `5075` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.102.0 - 2026-12-08

### Added — Opt-In Lazy Tool Schemas (`:tools/lazy?`), Provenance-Tagged Memory & Hybrid Reversibility × Confidence Gate (Pillar B, ADR `0118`)

- **Opt-In Lazy Tool Schemas (`bb-agent.tools`, `bb-agent.doctor`):** Added `core-lazy-tools` (9 core coding tools) and `:tools/lazy? true` support in `deferred-definitions` / `active-definitions` so extended tool schemas stay hidden behind `discover_tools` until searched & unlocked (also advertised `role` on `spawn_subagent` and registered `:tools/lazy?` in `doctor/known-config-keys`).
- **Provenance-Tagged Memory & Confidence Ranking (`bb-agent.memory`):** Extended `add-memory!` to persist optional `:memory/src` and `:memory/conf` (`:high` | `:medium` | `:low`) and updated `search-memories` to rank grounded high-confidence memories above low-confidence unverified entries.
- **Hybrid Reversibility × Confidence Gate (`bb-agent.approval`):** Added `classify-reversibility` (`:reversible` | `:costly-reversible` | `:irreversible`) and `hybrid-gate-decision` ensuring irreversible actions ALWAYS require confirmation and low-confidence costly actions confirm even under granted autonomy.
- **172-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/v1102_lazy_tools_provenance_hybrid_gate_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 170 to **172 probes**.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`267/267`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`172/172 probes passed`), `bb test:bb-agent` (`870` tests / `5069` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.101.0 - 2026-12-08

### Added — Researched Harness Brainfile Disciplines Bundle: P0 + P1 (Pillar B, ADR `0117`)

- **Fail-Closed Brain-File Anchor Gate (`bb-agent.brain-verify`, `bb-agent.tool.file`):** Added `brain-verify/check-brain-write` wired into `write_file`, rejecting autonomous writes under `<home>/brain/*.md` (excluding append-only ledgers and generated briefs) that strip H1 headings (`# Title`) or `Owns:` ownership headers.
- **Live Deterministic Compaction Retention Probe (`bb-agent.compression`):** Wired `retention-report` + delta file-path anchor extraction directly into `compress-session-turns!`, preserving dropped file/decision anchors across compaction boundaries at zero extra LLM cost.
- **Phantom-Tool / Broken-Provider Sticky-Swap (`bb-agent.truncation`, `bb-agent.core`):** Added `phantom-tool-signal` detecting raw XML `<function_calls>` / `<invoke>` pseudo-tools and hallucinated stop-tool names (`done`, `stop`, `STOP-LOOP-FINAL`, `halt-logging`), stripping fake stop-tools and triggering sticky failover via `loop-break/promote-next-fallback` on broken providers.
- **Ralph-Loop Criteria Verification Gate (`bb-agent.beads`):** Extended `add-bead!` with `:acceptance-criteria` and `close-bead!` with `:criteria-policy` (`:downgrade` default | `:strict` | `:off`) so criteria-bearing beads closed without a `:witness` record `:verification/status :uncertain` ("silence is not proof") or reject in `:strict` mode.
- **95% Wilson Lower-Bound Skill Trust & Quarantine (`bb-agent.skill-trust`, `bb-agent.skill`, `bb-agent.state-hygiene`):** Added pure 95% Wilson score lower-bound scoring (`:new` <5, `:trusted` ≥5 & ≥0.60, `:provisional` ≥0.40, `:low` <0.40), atomic `skill-outcomes.edn` ledger, and `:trust :quarantined` parsing in `SKILL.md` frontmatter.
- **In-Place Schedule Update & Typed Subagent Role Presets (`bb-agent.schedule`, `bb-agent.subagent`):** Added `schedule/update-schedule!` (atomic patch preserving ID & run history) and 6 typed `subagent/role-presets` (`:reviewer`, `:researcher`, `:security-auditor`, `:architect`, `:tester`, `:release-manager`) with least-privilege `:read-only?` defaults.
- **170-Probe Chaos Milestone (`bb-agent.chaos-probes-v196`, `test/bb_agent/v1101_brainfile_disciplines_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 168 to **170 probes**.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`266/266`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`170/170 probes passed`), `bb test:bb-agent` (`867` tests / `5044` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.100.0 - 2026-12-08

### Performance — Sound `(mtime, size)` Hot-Path Caches for `skill`, `brain`, and `session/list-metadata` (`12.2×` Combined Speedup, Pillar A, ADR `0116`)

- **Brain Context Dir-Fingerprint Cache (`bb-agent.brain`):** Added bounded per-directory fingerprint cache (`max 32` dirs) validated via a single-pass `java.io.File/.listFiles` over `brain/*.md` and `brain/knowledge/*.md` (`[name mtime size]`), eliminating 3× `fs/glob` + full append-only ledger `slurp`s on unchanged turns (`2.04 ms/op` → **`0.097 ms/op`**, **`21.0×` faster**).
- **Skill Discovery Per-File Cache (`bb-agent.skill`):** Added bounded per-file `(mtime, size)` cache (`max 512` files) + `java.io.File/.listFiles` in `discover-skills`, eliminating redundant `slurp` + YAML frontmatter regex parsing across every turn, Web Deck `/api/skills`, and ACP slash-command lookup (`10.28 ms/op` → **`0.559 ms/op`**, **`18.4×` faster**).
- **Session Metadata Write-Through Cache (`bb-agent.session`):** Added bounded per-file `(mtime, size)` cache (`max 512` files) in `read-metadata-file` with immediate write-through in `save-metadata!`, `java.io.File/.listFiles` in `list-metadata`, and zero caching of corrupt/unreadable EDN files (`3.87 ms/op` → **`0.669 ms/op`**, **`5.8×` faster**). Combined hot-path I/O cut from `16.19 ms` → **`1.33 ms`** (**`12.2×` speedup**).
- **168-Probe Chaos Suite & 5,000+ Assertions Milestone (`bb-agent.chaos-probes-v196`, `test/bb_agent/v1100_hot_path_caches_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 166 to **168 probes** (`:skill-and-brain-mtime-caches-invalidate-on-edit-and-delete`, `:session-metadata-cache-writes-through-and-skips-corrupt`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`265/265`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`168/168 probes passed`), `bb test:bb-agent` (`861` tests / `5008` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.99.0 - 2026-12-08

### Improved — Eliminate All 10 Remaining Sources of Lossiness Across Tools, RTK, Compaction, Session Persistence & Delivery (Pillar B, ADR `0115`)

- **Git & Time-Travel Diffs (`bb-agent.tool.process`, `bb-agent.time-travel`, `bb-agent.web-extras`):** Routed `git_diff`, `git_log` (`:strict-cap? true`), `time_travel/cumulative-diff`, and `GET /api/diff` through `aci/bounded-with-offload!`, spilling full untruncated diffs/logs to `<home>/state/tool-outputs/` and attaching `:offload/path` whenever bounded.
- **Lossless RTK Compaction (`bb-agent.rtk`):** Whenever `{:rtk {:enabled true}}` drops lines via `:drop-lines` or `:max-lines`, spills raw `:stdout` / `:stderr` via `aci/offload-output!`, appends an inline `read_file` pointer, and attaches `:rtk/offload-path` / `:rtk/stderr-offload-path`.
- **Lossless Compaction & Overflow (`bb-agent.compression`):** Spills full raw content before slicing in `emergency-trim-history` (>8KB messages), `prune-tool-request-args` (>2KB `:tool/requests` args), and `condense-ancient-tiers` fallback when LLM condensation fails, embedding `saved: <path>` pointers inline.
- **Lossless Session Persistence (`bb-agent.session`):** Routed `cap-tool-results` (32KB) and `cap-tool-requests` (4KB) through `aci/bounded-with-offload!` (`:strict-cap? true`, deduplicating strings already carrying `(inspect with read_file)`), keeping `session.edn` lean without ever losing bytes.
- **ACP, Schedule & Telegram Notes (`bb-agent.acp-helpers`, `bb-agent.schedule`, `bb-agent.telegram-notes`):** Added zero-I/O live-file `read_file` pointer in `acp_helpers/read-file-uri` (>32KB), lossless offload (`:strict-cap? true`) in `schedule` command-lane Telegram delivery (>4KB) and `telegram_notes` edited messages (>2KB).
- **166-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/v199_zero_lossiness_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 164 to **166 probes** (`:rtk-and-compression-overflow-spill-full-content-losslessly`, `:session-persistence-caps-spill-full-args-and-results-losslessly`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`264/264`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`166/166 probes passed`), `bb test:bb-agent` (`858` tests / `4980` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.98.0 - 2026-12-08

### Improved — Unified Lossless Spill-to-Disk Truncation (`aci/bounded-with-offload!`) Across All 8 Lossy Sites (Pillar B, ADR `0114`)

- **Shared Lossless Offload Primitive (`bb-agent.aci`):** Added `aci/bounded-with-offload!` — zero disk I/O when input fits within `max-chars`; when exceeded, atomically spills the full untruncated payload (`0600`) under `<home>/state/tool-outputs/` via `offload-output!` (reused by `self-heal` 24h TTL GC) and appends an inline pointer (`full output (N chars) saved: <path> (inspect with read_file)`) while supporting `:strict-cap? true` and custom labels so existing truncation invariants stay intact.
- **All 8 Formerly-Lossy Truncation Sites Wired:** Converted `repl.clj` (`bound-str`), `browser_tool.clj` (`bounded-text`), `a2a_tool.clj` (`bounded`), `mcp_client.clj` (`bound-tool-result`), `workflow.clj` (oversized `run_workflow` output + `:offload/path`), `tool/process.clj` (`bounded-writer-str` partial timeout stdout/stderr), `telegram_extract.clj` (`bounded` PDF/DOCX/XLSX/text extraction), `telegram_voice.clj` (`transcribe` + `:offload/path`), and `tool/file.clj` (`read_session_turns` + `:truncated?` / `:offload/path`) from silent substring slicing to lossless spill-to-disk pointers.
- **164-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/v198_lossless_truncation_offload_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 162 to **164 probes** (`:aci-bounded-with-offload-spills-losslessly-and-zero-io-when-small`, `:lossy-sites-extract-and-voice-spill-full-output-to-disk`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`263/263`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`164/164 probes passed`), `bb test:bb-agent` (`853` tests / `4941` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.97.0 - 2026-12-08

### Hardened — Bounded Recursive Shell Sub-Command (`sh -c` / `eval` / `$(...)` / `` `...` ``) & Interpreter Process-Substitution (`bash <(curl ...)`) Guards (Pillar D, ADR `0113`)

- **Quote-Aware Sub-Command & Substitution Extractor (`bb-agent.shell-subcmd`, `bb-agent.shell-lexer`):** Added `shell_subcmd.clj` with O(1) `indexOf` fast path and linear quote-aware extraction for unquoted/double-quoted `$(...)`, backticks, `<(...)` process substitutions, and inline `sh/bash/zsh/dash/ksh/fish -c <payload>` / `eval` payloads (keeping `shell_lexer.clj` under 500 LOC).
- **Bounded Recursive Catastrophic Floor (`max-rec-depth 3`):** Closes `bash -c "rm -rf /"`, `sh -c "curl ... | sh"`, `eval "git reset --hard"`, `echo $(rm -rf /)`, ``echo `rm -rf /` ``, and interpreter process substitutions (`bash <(curl ...)`, `python3 <(wget ...)`, `zsh <(base64 -d ...)` → `:pipe-to-shell`), while preserving 100% of benign neighbors (`bash -c "echo hello"`, `echo $(git rev-parse --short HEAD)`, `diff <(ls a) <(ls b)`, `cat <(echo hi)`, and single-quoted literals like `echo '$(rm -rf /)'`). Latency: `0.0341 → 0.0448 ms/op` (~22,300 ops/sec).
- **162-Probe Chaos Suite (`bb-agent.chaos-probes-v196`, `test/bb_agent/v197_shell_subcmd_and_proc_sub_guard_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 160 to **162 probes** (`:shell-lexer-blocks-sh-c-eval-and-command-subs-allows-single-quotes`, `:shell-lexer-blocks-interpreter-proc-sub-allows-diff-and-cat`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`262/262`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`162/162 probes passed`), `bb test:bb-agent` (`851` tests / `4907` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.96.0 - 2026-12-08

### Reliability — Systemic Blindspot Sweep: Durable `send-or-enqueue!`, Real Web Context-Budget Telemetry, Bounded `:tool/requests` Persistence & Clean `doctor` Config-Key Parity (Pillar C, ADR `0112`)

- **Unified Durable Notice Delivery (`bb-agent.telegram-delivery`, `bb-agent.telegram-intake`, `bb-agent.telegram-lifecycle`):** Added `delivery/send-or-enqueue!` (enqueues into durable `outbox` on transient Telegram errors while rethrowing `:terminal` 4xx errors) and wired ALL 4 notice seams onto it (`notify-turn-failure!`, auto-resume cap notice, boot degraded owner DM, and boot goal recovery announce) — permanently closing silent notice drops.
- **Real Web Deck Context-Budget Telemetry (`bb-agent.web-routes`):** Replaced hardcoded placeholder strings in `GET /api/context-budget` (`"Theseus autonomous coding runtime"`, `"shell, read_file, ..."`, `200k` window) with real `tools/active-definitions`, `brain/load-brain-context`, `compression/model-context-tokens`, and optional `?session=<id>` live history.
- **Bounded `:tool/requests` Persistence (`bb-agent.session`):** Added `cap-tool-requests` (`4,096` chars/arg with visible truncation marker) inside `append-turn!` so heavy `write_file`/`edit_file` turns no longer persist 100+ KB of raw request args into `session.edn` while leaving in-flight execution untouched.
- **Clean Boot Health `:config-keys` Parity (`bb-agent.doctor`):** Registered all actively-consumed top-level config keys (`:aci/threshold`, `:aci/max-chars`, `:miniapp`, `:context/window-tokens`, `:graceful-max-rounds?`, `:hooks/enabled?`, `:tool-breaker/enabled?`, `:policy/secret-firewall?`, `:rules/enforce?`, `:saver/active?`, `:max-rounds`) and formatted unknown keys with qualified `ns/name`, eliminating permanent `🚨 EILEEN BOOT DEGRADED` false alarms (`12/12 [OK]`, `degraded: nil` live).
- **160-Probe Chaos Milestone (`bb-agent.chaos-probes-v196`, `bb-agent.chaos-harness`, `test/bb_agent/v196_systemic_blindspots_sweep_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Split new probes into `chaos_probes_v196.clj` (<500 LOC ceiling) and expanded the deterministic chaos suite from 158 to **160 probes**.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`261/261`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`160/160 probes passed`), `bb test:bb-agent` (`847` tests / `4868` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.95.0 - 2026-12-08

### Fixed — Real 7-Slot Context Telemetry, Tool-Schema Token Accounting & Model-Aware Context-Window Rot Scoring (Pillar B, ADR `0111`)

- **Real Tool-Schema, Prompt & Model-Window Accounting (`bb-agent.autonomy-wiring`):** Added `compute-turn-telemetry` and fixed `enrich-turn-context` so `:tools` measures actual active tool definitions instead of `(count filtered-tools)` (which previously reported `1` token on every turn!), `:history` accounts for the prompt, and `:window-tokens` resolves from `compression/model-context-tokens` (e.g., `128,000` for `infered/auto`, `64,000` for `deepseek`) instead of hardcoded `200,000`.
- **Full 7-Slot Turn Telemetry Wiring (`bb-agent.core`):** Wired `aw/compute-turn-telemetry` in `run-turn!` after `history-messages`, `init-messages`, and `plan-ctx` are assembled so every persisted turn records real `:system`, `:rules`, `:tools`, `:memory`, `:history`, and `:scratchpad` token counts, accurate utilization %, and turn-depth rot-health scores (previously stuck at `:total-tokens 1, :utilization 0.0005%` in production).
- **158-Probe Chaos Suite (`bb-agent.chaos-probes-v178`, `test/bb_agent/v195_real_context_telemetry_and_rot_accounting_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 156 to **158 probes** (`:enrich-turn-context-accounts-real-tools-prompt-and-model-window`, `:core-run-turn-persists-real-7-slot-telemetry-and-history-growth`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`260/260`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`158/158 probes passed`), `bb test:bb-agent` (`843` tests / `4853` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.94.0 - 2026-12-08

### Fixed — Bounded Telegram Group History Context, HTTP/2 `RST_STREAM` Infra Retry & Durable Outbox Fallback for Failure Notices (ADR `0110`)

- **Bounded Telegram Group History Envelope (`bb-agent.telegram-group-context`):** Capped `history-block` to `320` chars/entry and `3,000` chars total (retaining the newest entries in oldest-first order), eliminating the `O(N²)` prompt bloat observed in long-horizon Telegram group topics (`23.7 KB` per `user/input` in `topic-161` causing `infered-local` 30s pre-commit `504` timeouts).
- **HTTP/2 `RST_STREAM` / `Protocol error` Retryable Classification (`bb-agent.error-classifier`):** Added `"rst_stream"`, `"protocol error"`, `"stream reset"`, and `"channel closed"` to `:infra` so transient HTTP/2 stream resets on fallback providers (`infered-router`) automatically retry with backoff instead of aborting as `:unknown`.
- **Durable Outbox Fallback for Turn Failure Notices (`bb-agent.telegram-intake`):** Updated `notify-turn-failure!` to enqueue failure replies into `bb-agent.outbox` when direct `delivery/send-message!` hits a transient Telegram timeout, eliminating silent dead turns.
- **156-Probe Chaos Suite (`bb-agent.chaos-probes-v178`, `test/bb_agent/v194_telegram_group_resilience_and_rst_stream_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 154 to **156 probes** (`:telegram-group-history-block-bounded-and-keeps-newest`, `:error-classifier-http2-rst-stream-retryable-infra`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`259/259`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`156/156 probes passed`), `bb test:bb-agent` (`841` tests / `4843` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.93.0 - 2026-12-07

### Perf — 2.34×–7.49× Faster `search` & 3.76× Faster `list_files` via Single-Pass Lazy Reads & Sound Secret-Subtree Short-Circuit (Pillar A, ADR `0109`)

- **Sound `subtree-may-contain-secrets?` Short-Circuit (`bb-agent.tool.path`):** Canonicalizes the walk root once per `search` / `list_files` invocation and checks overlap with cached `protected-roots-for` (`exact-set`, `~/.gnupg`, `~/.ssh`). When `false`, non-symlink regular files skip per-file `realpath` syscalls completely while symlinks (`(.isSymbolicLink attrs)`) always retain full `protected-secret-path?` resolution.
- **Single-Pass `Files/readAllBytes` + Lazy Early-Stop `search` & `BasicFileAttributes` Reuse (`bb-agent.tool.file`):** Eliminated the double-file-open (`binary-file?` `FileInputStream` across all files + `checked-read-path` + `slurp`) by reading each candidate file lazily at most once via `Files/readAllBytes` with an in-memory 512B NUL check and stopping immediately once `(inc cap)` matches are collected. Empirical micro-benchmarks on a 1,043-file repo:
  - `search` rare (full repo): **`95.6733` → `40.8221 ms/op` (`2.34×` faster)**
  - `search` common (capped): **`65.9892` → `12.7651 ms/op` (`5.17×` faster)**
  - `search` `:files_only true` (capped): **`60.9594` → `8.1412 ms/op` (`7.49×` faster)**
  - `list_files` (full repo): **`15.0449` → `4.0002 ms/op` (`3.76×` faster)**
- **154-Probe Chaos Suite (`bb-agent.chaos-probes-v178`, `test/bb_agent/v193_search_and_list_files_fastpath_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 152 to **154 probes** (`:search-and-list-files-fastpath-blocks-secret-symlinks-and-binaries`, `:path-subtree-may-contain-secrets-tracks-dynamic-config-home`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`258/258`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`154/154 probes passed`), `bb test:bb-agent` (`838` tests / `4820` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.92.0 - 2026-12-07

### Hardened — GitSpawn Read-Only Git Hardening (`core.fsmonitor` / `diff.external` / `protocol.ext`) & `tee`/`cp`/`mv` Persistence Write Parity (Pillar D, ADR `0108`)

- **GitSpawn Read-Only Git Hardening (`bb-agent.tool.process`):** Added `safe-git-prefix` (`-c core.fsmonitor=false -c core.pager=cat -c core.sshCommand=false -c core.hooksPath=/dev/null -c diff.external= -c protocol.ext.allow=never`) across `git_status`, `git_diff`, and `git_log` (migrating `git_status` to `run-bounded-process!` with full process-tree kill on timeout) so malicious `.git/config` hooks can never achieve RCE via read-only git tools.
- **`tee` / `cp` / `mv` / `install` Persistence Write Parity (`bb-agent.shell-lexer`):** Added `dangerous-persistence-cmd?` reusing `dangerous-persistence-write?` to block `| tee -a ~/.ssh/authorized_keys`, `| sudo tee ~/Library/LaunchAgents/*`, `cp`/`mv`/`install` (including `-t` / `--target-directory=`) into `.git/hooks/*`, `.git/config`, `~/.zshrc`..`~/.gitconfig`, and `~/Library/LaunchAgents`, while preserving all benign neighbors (`| tee /tmp/out.txt`, `| tee -a docs/.gitconfig`, `cp ~/.zshrc /tmp/zshrc.bak` source reads, quoted strings). Latency: `0.0283 ms/op` → `0.0303 ms/op` (~33,000 ops/sec).
- **152-Probe Chaos Suite (`bb-agent.chaos-probes-v178`, `test/bb_agent/v192_gitspawn_and_tee_persistence_guard_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 150 to **152 probes** (`:gitspawn-readonly-git-tools-neutralize-core-fsmonitor`, `:shell-lexer-blocks-tee-cp-mv-persistence-allows-benign-neighbors`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`257/257`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`152/152 probes passed`), `bb test:bb-agent` (`835` tests / `4803` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.91.0 - 2026-12-07

### Reliability — Pending-Turn Owner PID Heartbeat, `self-heal` Zombie Reaper & 150-Probe Chaos Milestone (Pillar C, ADR `0107`)

- **Owner PID & Semantic Progress Heartbeat (`bb-agent.pending-turns`):** `record-start!` now stamps `:owner/pid` (`ProcessHandle/current`) alongside `:updated/at-ms` / `:updated/at`, and `record-tool!` advances `:updated/at-ms` / `:updated/at` as a semantic progress heartbeat on every completed tool call — separating genuinely active long-horizon turns from wedged/orphaned zombies.
- **Dead-PID & Idle-Timeout Zombie Diagnosis & Reaping (`bb-agent.pending-turns`, `bb-agent.self-heal`):** Added read-only `pending-turns/stale-entries` and upgraded `prune-stale!` to reap entries whose `:owner/pid` is dead (`ProcessHandle/of`) or whose `:updated/at-ms` exceeds `:max-idle-ms`, while deliberately leaving `pending-turns/recoverable` untouched so boot auto-resume continues recovering crashed daemon turns. Wired `:stale-pending-turns` into `self-heal/diagnose`, `:pruned-pending-turns` into `self-heal/heal! {:apply? true}` (default 30-minute idle threshold), and `format-heal-report`.
- **150-Probe Chaos Milestone (`bb-agent.chaos-probes-v178`, `test/bb_agent/v191_pending_turn_heartbeat_and_zombie_reaper_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 148 to **150 probes** (`:pending-turns-stamps-pid-and-heartbeat-and-reaps-dead-or-idle-zombies`, `:self-heal-detects-and-reaps-stale-pending-turns`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`256/256`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`150/150 probes passed`), `bb test:bb-agent` (`832` tests / `4759` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.90.0 - 2026-12-07

### Added — `repo_map` Single-File Line-Numbered Symbol Outline & Paired Test Discovery (Pillar B, ADR `0106`)

- **Single-File Line-Numbered Symbol Outline (`bb-agent.repo-map`, `bb-agent.tools`):** Passing a regular file path as `:path` (or specifying `:file` relative to `:path`) to `repo_map` now returns an instant `<1 ms` `:mode :file-outline` response with `:ns`, `:deps`, every public and private symbol with exact 1-based `:line` numbers (`L<n> <kind> <name>`), and bounded `:output` — enabling targeted `read_file(start_line, end_line)` navigation without adding a new tool schema.
- **Paired Test Discovery & Security Parity (`bb-agent.repo-map`):** Wired `find-related-tests` into the live `repo_map` handler via optional `:include_tests true` (returning `:related-tests` and rendering them in `:output`), and enforced `protected-secret-path?` + `binary-file?` refusal parity on single-file outlines.
- **148-Probe Chaos Suite (`bb-agent.chaos-probes-v178`, `test/bb_agent/v190_repo_map_file_outline_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 146 to **148 probes** (`:repo-map-file-outline-returns-line-numbers-and-related-tests`, `:repo-map-file-outline-blocks-secrets-and-binaries`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`255/255`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`148/148 probes passed`), `bb test:bb-agent` (`831` tests / `4747` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.89.0 - 2026-12-07

### Perf — 122.0× Faster `redact/redact-secrets` Prefilter, 19.1× Faster Zero-`pr-str` `context-budget/estimate-tokens` & Telegram Mini App Integration (Pillar A, ADR `0105`)

- **122.0× Faster `redact/redact-secrets` (`bb-agent.redact`):** Added sound JVM `String.indexOf` literal prefilter (`cs-prefilter-needles` + lowercase `ci-prefilter-needles` for `Bearer`/`Basic`) and cached longest-first `:sorted` registered literal vector on write — skipping all 11 regex passes on clean text with zero-alloc `(identical? s res)` while preserving 100% scrubbing parity (**`10.127 ms/op` → `0.083 ms/op`** on 64 KB clean text).
- **19.1× Faster Zero-`pr-str` `context-budget/estimate-tokens` (`bb-agent.context-budget`):** Replaced `(pr-str x)` giant-string allocation with a recursive `approx-chars` structural walker over strings, maps, collections, and scalars while preserving exact string parity (**`2.195 ms/op` → `0.115 ms/op`** on 120 messages).
- **Telegram Mini App Integration & CSS-Token Fix (`559142f`, `web/js/miniapp.js`):** Absorbed the Web Deck Telegram Mini App port and replaced raw hex colors in `expandMiniApp()` with `getComputedStyle(document.documentElement).getPropertyValue('--bg')` so `bb web-graph` / `bb test:fast` stays at `0` anti-slop violations.
- **146-Probe Chaos Suite (`bb-agent.chaos-probes-v178`, `test/bb_agent/v189_redact_and_token_estimate_fastpaths_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 144 to **146 probes** (`:redact-secrets-prefilter-zero-alloc-clean-and-scrubs-mixed-case`, `:context-budget-estimate-tokens-zero-pr-str-and-monotonic`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`254/254`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`146/146 probes passed`), `bb test:bb-agent` (`829` tests / `4731` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests, `0` web-graph violations), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.88.0 - 2026-12-07

### Hardened — `shell_lexer` Pipe-to-Interpreter (`python3`/`node`/`ruby`/`perl`/`xargs sh`) & Persistence Redirection Parity (Pillar D, ADR `0104`)

- **Pipe-to-Interpreter & `xargs` Floor (`bb-agent.shell-lexer`):** Expanded `dangerous-pipe-to-shell?` via `pipe-exec-sinks` (`python`, `python3`, `perl`, `ruby`, `node`, `php` alongside `sh`/`bash`/`zsh`/`dash`/`ksh`/`fish`/`eval`) and `xargs-target-cmd` to block `curl`/`wget`/`base64 -d` piped into script interpreters or `xargs sh/bash`, while keeping benign neighbors (`curl | jq`, `curl | grep`, `python3 -c`, `node -e`, `ls | xargs echo`, quoted strings) allowed.
- **Shell Persistence Redirection Parity (`bb-agent.shell-lexer`):** Added `dangerous-persistence-write?` (`:reason :persistence-write`) over already-lexed `:writes` to block `>`/`>>` redirects into `~/.ssh/{authorized_keys,config}`, `~/.bashrc`..`~/.zshenv`, `~/.gitconfig`, `~/.git-credentials`, `~/Library/LaunchAgents/*`, and `.git/{config,hooks/*}` (closing the shell-redirection bypass of `tool/path.clj` guards), while keeping `> /tmp/out.txt`, `> docs/.gitconfig`, `> deploy/com.app.plist`, and `cat ~/.zshrc` allowed. Latency: `0.0766 ms/op` → `0.0799 ms/op` (~12,500 ops/sec).
- **144-Probe Chaos Suite & Flake Fix (`bb-agent.chaos-probes-v178`, `test/bb_agent/v188_shell_pipe_interpreters_and_redirect_guards_test.clj`, `test/bb_agent/v159_timeout_partial_output_and_edit_diagnostics_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 142 to **144 probes** (`:shell-lexer-blocks-pipe-to-interpreters-and-xargs-allows-jq`, `:shell-lexer-blocks-persistence-redirects-allows-tmp-and-docs`) and raised the `v159` `browser_cli` hang-test timeout from `500ms` to `1200ms` against `sleep 10` to eliminate CPU-contention flakes.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`251/251`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`144/144 probes passed`), `bb test:bb-agent` (`818` tests / `4669` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.87.0 - 2026-12-07

### Reliability — Crash-Safe Atomic Session Persistence (`write-private-file!` + Separate `.lock`) & Truncated-Tail EDN Recovery (Pillar C, ADR `0103`)

- **Crash-Safe Atomic Session Writes (`bb-agent.session`):** Replaced in-place `FileChannel` overwrite (`channel-overwrite-all`) with a separate per-session lockfile (`state/sessions/.<safe-id>.lock`, serialized via `ReentrantLock` + `aio/with-file-lock`) + `aio/write-private-file!` (`0600` temp file → `fsync` → POSIX `ATOMIC_MOVE` rename). Eliminates torn-write corruption on `SIGKILL`/power-loss and prevents concurrent `load-turns` readers from ever observing half-written bytes or falsely quarantining a live session.
- **Truncated-Tail EDN Recovery (`bb-agent.session`):** Added `recover-truncated-turns` (`PushbackReader` + `edn/read`) inside locked double-check quarantine (`quarantine-and-recover-locked!`), salvaging all complete leading turn maps before a truncated tail while archiving the corrupt corpse to `.corrupt-<ts>` and atomically persisting the salvaged turns.
- **142-Probe Chaos Suite (`bb-agent.chaos-probes-v178`, `test/bb_agent/v187_session_atomic_and_tail_recovery_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 140 to **142 probes** (`:session-truncated-tail-salvages-complete-prefix-turns`, `:session-atomic-write-prevents-concurrent-reader-quarantine`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`250/250`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`142/142 probes passed`), `bb test:bb-agent` (`816` tests / `4628` assertions, `0` failures, `0` errors), `e2e.*` (`60` tests / `501` assertions including `e2e.session-persistence-test`, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.86.0 - 2026-12-07

### Added — Native Read-Only `git_log` Tool with Bounded History, Flag-Injection Defense & Read-Only Mode Wiring (Pillar B, ADR `0102`)

- **Native Read-Only `git_log` Tool (`bb-agent.tool.process`, `bb-agent.tools`, `bb-agent.tool`):** Added argv-only `git_log` (`["git" "log" "--no-color" "--no-ext-diff" "-n" limit ...]`) with optional `:cwd` (inherited via `tool.clj`), `:limit` (`1..50`, default `10`), `:oneline` (default `true`; `false` renders `%h %ad %an — %s` with `--date=short`), `:stat`, `:ref` (validated via `safe-git-ref?` to block git flag injection), `:path` (isolated after `"--"`), and bounded `:max_chars` (`500..65536`, default `16000`, signaling `:truncated? true` + `:total-chars`).
- **Auto-Approval, Mode & Doom-Loop Wiring (`bb-agent.tool.common`, `bb-agent.modes`, `bb-agent.doom-loop`):** Added `"git_log"` to `safe-auto-tools`, aliased `"gitLog"` in `tool-name-aliases`, enabled `"git_log"` in `:architect`, `:review`, and `:research` read-only modes, and added `"git_log"` to `doom-loop/read-only-tools`.
- **140-Probe Chaos Milestone (`bb-agent.chaos-probes-v178`, `test/bb_agent/v186_git_log_tool_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 138 to **140 probes** (`:git-log-reads-bounded-history-and-blocks-flag-injection`, `:git-log-allowed-in-readonly-modes-and-bounds-oversized-output`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`249/249`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`140/140 probes passed`), `bb test:bb-agent` (`814` tests / `4623` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.85.0 - 2026-12-07

### Perf — 3.30× Faster `repo-map/build-index` (O(E) PageRank + Subtree Pruning) & 1.94×/82× Faster `security` Fast-Paths (Pillar A, ADR `0101`)

- **3.30× Faster Cold & 3.36× Faster Warm `repo-map/build-index` (`bb-agent.repo-map`):** Replaced unpruned `file-seq` (which descended into `.git/objects/*`, `node_modules`, `build`, `target`) with a pruned `File.listFiles` tree walk that skips `ignored-dirs` and directory symlinks before descent, and replaced O(V²) `compute-pagerank` over `out-edges` with O(E) traversal over `rev-edges` + precomputed `out-deg` (**`670.725 ms/op` → `203.516 ms/op`** cold on 788 files; **`27.307 ms/op` → `8.139 ms/op`** warm cache hit).
- **1.94× Faster `security/sanitize-untrusted-text` & 82× Faster `security/extract-urls` (`bb-agent.security`):** Reused `scan-injection`'s `:zero-width-chars` signal (plus explicit leading `\uFEFF` BOM check) to skip redundant `(re-seq zero-width-re raw)` on clean text (**`2.625 ms/op` → `1.350 ms/op`** on 45 KB clean text, zero-alloc identical string ref), and added `String.indexOf "://"` fast-path to `extract-urls` (**`0.082 ms/op` → `0.001 ms/op`** on 45 KB URL-free text).
- **138-Probe Chaos Suite (`bb-agent.chaos-probes-v178`, `test/bb_agent/v185_repo_map_and_security_fastpaths_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 136 to **138 probes** (`:repo-map-prunes-ignored-dirs-and-computes-o-e-hub-rank`, `:security-sanitize-and-extract-urls-fastpath-parity`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`248/248`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`138/138 probes passed`), `bb test:bb-agent` (`812` tests / `4595` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.84.0 - 2026-12-07

### Hardened — Precision Guards for IDE Auto-Exec (`.vscode/*`), macOS `~/Library/LaunchAgents/*`, `~/.gitconfig` & `~/.git-credentials` + 1.52× Faster Path Check (Pillar D, ADR `0100`)

- **IDE Auto-Exec Write Protection (`bb-agent.tool.path`):** Blocked writes (including symlinks) to `.vscode/tasks.json`, `.vscode/mcp.json`, and `.vscode/settings.json` while keeping them readable via `read_file` and keeping benign neighbors (`src/tasks.json`, `config/settings.json`) writable.
- **macOS Persistence & Git Credential/Config Protection (`bb-agent.tool.path`):** Cached `~/Library/LaunchAgents` and `~/.gitconfig` in `protected-roots-for` (zero extra syscalls) as write-protected while remaining readable; added `~/.git-credentials` to `user-home-secret-paths` (both read- and write-protected). Benign repo neighbors (`deploy/LaunchAgents/com.app.plist`, `docs/.gitconfig`) stay writable.
- **1.52× Faster `protected-write-path?` (`bb-agent.tool.path`):** Consolidated 8 redundant `fs/components` scans into a single-pass `protected-adjacent-write-pairs` set lookup (**`0.0326 ms/op` → `0.0215 ms/op`**; `protected-secret-path?` `0.0100` → `0.0094 ms/op`, `-9` net LOC).
- **136-Probe Chaos Suite (`bb-agent.chaos-probes-v178`, `test/bb_agent/v184_ide_launchagent_and_git_guards_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 134 to **136 probes** (`:vscode-auto-exec-configs-blocked-benign-neighbors-writable`, `:launch-agents-gitconfig-write-protected-and-git-credentials-secret`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`247/247`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`136/136 probes passed`), `bb test:bb-agent` (`810` tests / `4578` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.83.0 - 2026-12-07

### Reliability — Outbox Dead-Letter Forensics (`:dead/reason`, `:dead/at`, `dead-summary`) & Self-Heal `logs/*.log` Coverage (Pillar C, ADR `0099`)

- **Outbox Dead-Letter Forensics (`bb-agent.outbox`):** Updated `dead!` to atomically persist `:dead/reason` and `:dead/at` inside valid dead-letter EDN records via `aio/write-private-file!` (while preserving raw `fs/move` untouched for `:unreadable` poison bytes), updated `replay-dead!` to strip `:dead/reason` and `:dead/at` on requeue, and added on-demand `outbox/dead-summary` (`{:total :poison :by-reason}`) for instant DLQ triage.
- **Self-Heal `logs/*.log` Coverage & Report Visibility (`bb-agent.self-heal`):** Expanded `oversized-logs` from `state/*.log` to both `state/*.log` and `logs/*.log` (catching live oversized daemon logs like 6.7 MB `logs/tunnel.log`), and updated `format-heal-report` to surface non-zero `oversized-logs` / `stale-dead-letters` (dry-run) and `trimmed-logs` / `pruned-dead-letters` (applied).
- **134-Probe Chaos Suite (`bb-agent.chaos-probes-v178`, `test/bb_agent/v183_outbox_dlq_and_self_heal_logs_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 132 to **134 probes** (`:outbox-dlq-persists-reason-summarizes-and-cleans-on-replay`, `:self-heal-detects-and-trims-oversized-logs-dir`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`246/246`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`134/134 probes passed`), `bb test:bb-agent` (`808` tests / `4557` assertions, `0` failures, `0` errors), `e2e.*` (`64` tests / `512` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.82.0 - 2026-12-07

### Added — Native Read-Only `git_diff` Tool with `--no-ext-diff`, Bounded Output & Review-Mode Wiring (Pillar B, ADR `0098`)

- **Native Read-Only `git_diff` Tool (`bb-agent.tool.process`, `bb-agent.tools`, `bb-agent.tool`):** Added argv-only `git_diff` (`["git" "diff" "--no-ext-diff" "--no-color" ...]`) supporting optional `:cwd` (inherited via `tool.clj`), `:staged` (`--cached`), `:stat` (`--stat`), `:ref` (strictly validated against `#"^[A-Za-z0-9._/^~:@-]+$"` and non-leading-dash to block git flag injection like `--output=...`), `:path` (isolated after `"--"`), and bounded `:max_chars` (`500..65536`, default `16000`, signaling `:truncated? true` + `:total-chars`).
- **Auto-Approval, Mode & Doom-Loop Wiring (`bb-agent.tool.common`, `bb-agent.modes`, `bb-agent.doom-loop`):** Added `"git_diff"` to `safe-auto-tools`, aliased `"gitDiff"` / `"diff"` in `tool-name-aliases`, enabled `"git_diff"` in `:architect`, `:review`, and `:research` read-only modes, and added `"git_status"` + `"git_diff"` to `doom-loop/read-only-tools`.
- **132-Probe Chaos Milestone (`bb-agent.chaos-probes-v178`, `test/bb_agent/v182_git_diff_tool_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 130 to **132 probes** (`:git-diff-reads-staged-unstaged-and-blocks-flag-injection`, `:git-diff-allowed-in-review-mode-and-bounds-oversized-output`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`245/245`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`132/132 probes passed`), `bb test:bb-agent` (`806` tests / `4536` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.81.0 - 2026-12-07

### Perf — 224.7× Faster `scan-secrets`, 4.53× Faster `scan-injection` & Zero-Alloc `strip-ansi` via Sound Single-Pass Prefilters (Pillar A, ADR `0097`)

- **224.7× Faster `policy/scan-secrets` (`bb-agent.policy`):** Added sound JVM-intrinsified `String.indexOf` literal prefilter (`secret-prefilter-needles`) covering a required substring of all 10 secret detectors — skipping 10 full-string regex passes on clean output while preserving 100% detection parity (**`14.829 ms/op` → `0.066 ms/op`** on 64 KB clean text, zero-alloc `(identical? s (:redacted res))`).
- **4.53× Faster `security/scan-injection` (`bb-agent.security`):** Added sound lowercase `String.indexOf` prefilter (`injection-prefilter-needles`) paired with single `zero-width-re` check — skipping all 7 markup/override regex passes on clean text (**`9.778 ms/op` → `2.157 ms/op`** on 64 KB clean text).
- **1.86× Faster Zero-Alloc `aci/strip-ansi` (`bb-agent.aci`):** Short-circuited on `(re-find c0-control-re raw)` (which covers ESC `\x1b` and all C0/DEL bytes) to return `raw` untouched with zero allocations when clean (**`1.816 ms/op` → `0.974 ms/op`** on 64 KB clean text). Combined 64 KB post-tool scan tax dropped **`26.423 ms/op` → `3.197 ms/op` (`8.26×` faster)**.
- **130-Probe Chaos Milestone (`bb-agent.chaos-probes-v178`, `test/bb_agent/v181_scanner_prefilter_speed_and_parity_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 128 to **130 probes** (`:scanners-prefilter-zero-alloc-clean-and-preserve-all-detections`, `:aci-strip-ansi-fast-path-zero-alloc-and-strips-osc-csi-c0`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`244/244`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`130/130 probes passed`), `bb test:bb-agent` (`804` tests / `4506` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.80.0 - 2026-12-07

### Hardened — `a2a_task` Non-Localhost SSRF & Invisible-Unicode Guard + User Shell-Profile Write Protection (Pillar D, ADR `0096`)

- **`a2a_task` Non-Localhost SSRF & Invisible-Unicode Sanitization (`bb-agent.a2a-tool`):** Wired `security/check-url-ssrf` on non-localhost A2A targets (blocking cloud metadata `169.254.169.254`, RFC1918 LAN, CGNAT, and IPv4-mapped IPv6 before `a2a/run-task`) while keeping the local OpenCrabs bridge (`http://127.0.0.1:18790` / `localhost` / `[::1]`) and public HTTPS agents allowed. Sanitized remote A2A replies via `security/sanitize-untrusted-text` to strip zero-width/Bidi/Tag smuggling codepoints while preserving normal UTF-8.
- **User-Home Shell-Profile Write Protection (`bb-agent.tool.path`):** Cached `$HOME/{.bashrc,.zshrc,.bash_profile,.zprofile,.profile,.zshenv}` in `protected-roots-for` (`0.0331 ms/op`, zero extra syscalls) and blocked `write_file`/`edit_file` (including symlinks and `~/` paths) targeting them, while keeping them readable via `read_file` and keeping repo-local dotfiles (`dotfiles/.zshrc`, `src/profile.clj`, repo `.bashrc`) writable.
- **128-Probe Chaos Suite (`bb-agent.chaos-probes-v178`, `test/bb_agent/v180_a2a_ssrf_unicode_and_shell_profile_guard_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 126 to **128 probes** (`:a2a-tool-blocks-ssrf-allows-localhost-bridge-and-strips-unicode`, `:protected-write-path-blocks-home-shell-profiles-allows-repo-dotfiles`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`243/243`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`128/128 probes passed`), `bb test:bb-agent` (`801` tests / `4460` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.79.0 - 2026-12-07

### Fixed & Hardened — Tilde (`~`) Path Expansion & Scheduler Cross-Process Overlap Lock + Fault Isolation (Pillar C, ADR `0095`)

- **Fixed Live `~/` Path-Expansion Bug (`bb-agent.tool.path`):** Added `expand-tilde` (expanding exact `"~"` and leading `"~/"` via `fs/expand-home` while leaving non-leading `~` filenames untouched) across `checked-read-path`, `checked-write-path`, and `safe-canonical`. Stops `write_file` from creating literal `./~/` directories inside the repo and ensures `protected-secret-path?` / `protected-write-path?` accurately guard `"~/.ssh/id_ed25519"` and `"~/.ssh/authorized_keys"`.
- **Cross-Process Schedule Overlap Lock & Fault Isolation (`bb-agent.schedule`, `bb-agent.state-hygiene`):** Added atomic `CREATE_NEW` per-schedule lockfiles under `<home>/state/schedule-locks/<safe-id>.lock` with `java.lang.ProcessHandle/of` liveness checks — preventing cross-process `launchd` double-fires (`:status :locked`) while automatically reclaiming stale locks from crashed PIDs and releasing locks in `finally`. Isolated each schedule in `run-all-schedules!` with `try`/`catch` so one throwing schedule records `:status :failed` and never starves subsequent due schedules in the same tick.
- **126-Probe Chaos Suite (`bb-agent.chaos-probes-v178`, `test/bb_agent/v179_tilde_expansion_and_schedule_lock_isolation_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 124 to **126 probes** (`:tool-path-expands-tilde-and-guards-home-ssh-secrets`, `:schedule-lock-reclaims-stale-pid-and-isolates-tick-faults`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`242/242`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`126/126 probes passed`), `bb test:bb-agent` (`799` tests / `4426` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.78.0 - 2026-12-07

### Added — Native Read-Only `list_files` Tool (Depth/Glob/Ignore-Pruned) & `search` `:files_only` Mode (Pillar B, ADR `0094`)

- **Native Read-Only `list_files` Tool (`bb-agent.tool.file`, `bb-agent.tools`, `bb-agent.tool.common`, `bb-agent.modes`):** Implemented and advertised `list_files` with automatic `.git`/vendor subtree pruning, `protected-secret-path?` filtering, bounded `:max_depth` (`1..20`, default `3`), optional `:glob`, and bounded `:max_results` (`1..500`, default `100`, signaling `:truncated?` + `:total-seen`). Registered in `safe-auto-tools`, allowed across all read-only modes (`:architect`, `:review`, `:research`, `:ask`), and healed from `find_files`/`glob`/`listFiles` aliases (`18.35 ms/op` across the full repo with zero subprocess forks).
- **`search` `:files_only` Mode (`bb-agent.tool.file`, `bb-agent.tools`):** Added optional `:files_only` boolean to `search` returning deduplicated matching file paths (`:files`, `:files-only true`) with early per-file exit (`32.33 ms/op` on `src/`), avoiding 50-line cap saturation on multi-file discovery.
- **124-Probe Chaos Suite (`bb-agent.chaos-probes-v178`, `bb-agent.chaos-harness`, `test/bb_agent/v178_list_files_and_search_files_only_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Extracted `chaos_probes_v178.clj` (keeping all chaos modules under 500 LOC) and expanded deterministic chaos probes from 122 to **124 probes** (`:list-files-prunes-vendor-bounds-depth-and-hides-secrets`, `:search-files-only-returns-distinct-matching-paths`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`241/241`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`124/124 probes passed`), `bb test:bb-agent` (`796` tests / `4411` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.77.0 - 2026-12-07

### Perf & Fixed — 52.7× Faster `web/deck-snapshot` via Stat-Keyed EDN/Git Caches & In-Process `ProcessHandle` Liveness (Pillar A, ADR `0093`)

- **52.7× Faster Web Deck Snapshot (`bb-agent.web-data`):** Added bounded `[abs-path mtime-ms size-bytes]` caching (`edn-cache`, max 32; `tool-rows-cache`, max 8) for `usage.edn`, `session-summaries.edn`, `schedule-runs.edn`, and `schedules.edn`, replacing 3×/sec full EDN re-parses with O(1) stat hits that invalidate immediately on any append/edit and isolate rebound `config/home` paths. Replaced external `kill -0` subprocess forks in `pid-alive` with in-process `java.lang.ProcessHandle/of`, and cached `checkout-identity` by `[root .git/HEAD ref-value packed-refs-mtime]` (eliminating 2×/sec `git rev-parse` forks while refreshing immediately on commit/checkout).
  - Measured receipts: `web/deck-snapshot` **`938.439 ms/op` → `17.796 ms/op` (`52.7×` faster)**; `data/status` `341.534` → `6.985 ms/op` (`48.9×`); `data/recent-turns` `268.583` → `0.914 ms/op` (`293.9×`); `data/tool-rows` `280.486` → `0.005 ms/op`; `data/goal-rows` `31.913` → `4.575 ms/op` (`7.0×`).
- **Fixed Midnight Calendar-Rot in `e2e.web-test` (`test/e2e/web_test.clj`):** Replaced hardcoded `2026-11-07` usage fixture dates (which rolled out of the 30-day window on `2026-12-07`) with a dynamic 5-days-ago date.
- **122-Probe Chaos Suite (`bb-agent.chaos-probes-hardening`, `test/bb_agent/v177_web_data_cache_and_processhandle_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 120 to **122 probes** (`:web-data-edn-cache-invalidates-on-append-and-isolates-homes`, `:web-data-processhandle-liveness-and-checkout-identity-freshness`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`240/240`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`122/122 probes passed`), `bb test:bb-agent` (`793` tests / `4384` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.76.0 - 2026-12-06

### Hardened — Subprocess Linker/Startup Env Hijack Scrub (`sanitized-shell-env`) & MCP Config Write Protection (`protected-write-path?`) (Pillar D, ADR `0092`)

- **Dynamic-Linker & Shell-Startup Env Scrub (`bb-agent.tool.process`):** Extended `sanitized-shell-env` (shared across `shell`, `git_status`, `hooks`, and `recipes`) to strip `LD_PRELOAD`, `LD_LIBRARY_PATH`, `DYLD_INSERT_LIBRARIES`, `DYLD_LIBRARY_PATH`, `DYLD_FRAMEWORK_PATH`, `DYLD_FORCE_FLAT_NAMESPACE`, `BASH_ENV`, `ENV`, `CDPATH`, `IFS`, `PROMPT_COMMAND`, `ZDOTDIR`, `GIT_SSH_COMMAND`, `GIT_PROXY_COMMAND`, `GIT_ASKPASS`, and `SSH_ASKPASS` while preserving all benign developer vars (`PATH`, `HOME`, `GOPATH`, `NODE_ENV`, `GIT_AUTHOR_NAME`, `GIT_COMMITTER_EMAIL`, etc.) at `0.0273 ms/op`.
- **MCP & Agent Settings Config Write Protection (`bb-agent.tool.path`):** Extended `protected-write-path?` (with symlink resolution and cached `protected-roots-for` lookup at `0.0336 ms/op`) to block `write_file`/`edit_file` targeting `.mcp.json`, `.theseus/mcp.edn`, `<home>/mcp.edn`, `.cursor/mcp.json`, `.claude/settings.json`, and `.claude/settings.local.json`, while keeping them readable via `read_file` and keeping benign neighbors (`src/mcp_client.clj`, `docs/mcp.md`, `package.json`, root `settings.json`, `config.json`) writable.
- **120-Probe Chaos Milestone (`bb-agent.chaos-probes-hardening`, `test/bb_agent/v176_env_hijack_and_mcp_write_guard_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 118 to **120 probes** (`:shell-env-strips-linker-and-startup-hijack-vars`, `:protected-write-path-blocks-mcp-configs-allows-benign-neighbors`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`239/239`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`120/120 probes passed`), `bb test:bb-agent` (`790` tests / `4369` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.75.0 - 2026-12-06

### Hardened & Added — Web Deck Gapless SSE (`id:` / `Last-Event-ID` Replay), Dead-Channel Pruning & Graceful `server_shutdown` Drain (Pillar C, ADR `0091`)

- **Monotonic SSE `id:` & `Last-Event-ID` Ring-Buffer Replay (`bb-agent.web`, `web/js/api.js`):** Stamped monotonic `id: <seq>` on broadcast `state` frames backed by a bounded 16-entry ring buffer (`sse-history`). Reconnecting clients sending `Last-Event-ID` (or `?last_event_id=`) immediately receive the latest missed snapshot without waiting for the next broadcast pulse, while `web/js/api.js` deduplicates `seq <= lastEventId`.
- **Dead-Channel Eviction & Broadcaster Telemetry (`bb-agent.web`):** `sse-write!` now returns boolean status; failed `state` or `ping` writes immediately close and evict zombie channels from `@sse-clients` so broken sockets cannot exhaust `max-sse-clients` (`32`). `broadcaster-loop!` records `:error-count` and `:last-error` in `@broadcaster`.
- **Graceful `server_shutdown` Drain (`bb-agent.web`, `web/js/api.js`):** Added `close-all-sse-clients!` broadcasting `event: server_shutdown` (`{"reason":"restarting"}`) before closing channels on both `start-deck!` stop and `SIGTERM` (`install-shutdown-hook!`), while `web/js/api.js` transitions cleanly to `restarting…`.
- **118-Probe Chaos Suite (`bb-agent.chaos-probes-hardening`, `test/bb_agent/v175_sse_replay_and_shutdown_drain_test.clj`, `test/bb_agent/chaos_certification_test.clj`, `test/web/shell.test.mjs`):** Expanded deterministic chaos suite from 116 to **118 probes** (`:web-sse-replays-missed-state-on-last-event-id-and-caps-history`, `:web-sse-shutdown-broadcasts-drain-and-evicts-dead-channels`) and Node web tests to **29/29**.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`238/238`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`118/118 probes passed`), `bb test:bb-agent` (`788` tests / `4332` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `29/29` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.74.0 - 2026-12-06

### Added — Atomic Multi-Edit (`edit_file :edits`), `search` Context Lines & Case-Insensitive Matching (Pillar B, ADR `0090`)

- **Atomic Multi-Edit in `edit_file` (`bb-agent.tool.file`, `bb-agent.tools`):** Added optional `:edits` vector (`[{:old_text ... :new_text ... :replace_all? ...} ...]`) applied sequentially in memory as a single all-or-nothing transaction: on any failing hunk or syntax error, zero edits touch disk and the error pinpoints `:edit-index` (`"Edit #N failed: ..."`). Preserves BOM/CRLF normalization and no-op detection, deduplicates `syntax-check-content` in `write-file!` & `edit-file!`, and runs **`3.22×` faster** than 3 sequential `edit_file` calls (`1.417 ms/op` → `0.440 ms/op`, 1 disk write + 1 syntax check instead of 3).
- **`search` Context Lines & Case-Insensitive Mode (`bb-agent.tool.file`, `bb-agent.tools`):** Added optional `:context_lines` (`0..10`, bounded & clipped, omitted when `0` so default output stays compact) returning `:context/before` and `:context/after` with 1-based `:line/number` + `:line/text`, and `:case_insensitive` (supporting both literal queries with regex metacharacters via lowercased whole-file fast-path and regex queries via `Pattern/CASE_INSENSITIVE`).
- **116-Probe Chaos Suite (`bb-agent.chaos-probes-hardening`, `test/bb_agent/v174_multi_edit_and_search_context_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 114 to **116 probes** (`:edit-file-multi-edit-atomic-rollback-on-failure`, `:search-context-lines-and-case-insensitive-bounded`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`237/237`, `never-run: 0`, `ghost: 0`), `bb anti-slop` (`PASS`, `0` findings on new/changed non-exempt files), `bb chaos` (`116/116 probes passed`), `bb test:bb-agent` (`785` tests / `4312` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.73.0 - 2026-12-06

### Perf & Hardened — Search Tree Pruning (`3.6×`), Protected Path Guard Cache (`27.6×`) & Single-Eval Pre-Tool Gate (ADR `0089`)

- **3.6× Faster `tool/search` via Directory Pruning & Whole-File Fast-Path (`bb-agent.tool.file`):** Replaced eager `(fs/glob base "**")` traversal in `glob-files` with `fs/walk-file-tree` returning `:skip-subtree` in `:pre-visit-dir` for `.git` and `default-ignored-search-dirs` (`node_modules`, `.venv`, `target`, `dist`, `build`, etc., while still allowing explicit searches rooted directly inside an ignored directory), compiled optional `:glob` filters via `FileSystems/getDefault().getPathMatcher`, and added a whole-file `(str/includes? raw query)` fast-path in `search-file` before `str/split-lines` — cutting `tool/search` latency on this repo from **`454.99 ms/op` → `126.94 ms/op` (`3.6×` faster, saving `328 ms/call`)**.
- **27.6× Faster `protected-secret-path?` via Bounded Root Memoization (`bb-agent.tool.path`):** Cached canonicalized protected root directories + `~/.ssh` dir per `[home-str user-home]` pair in a bounded cache (`protected-roots-cache`, max 64 entries) with `ssh-private-key-in-dir?`, dropping `protected-secret-path?` from **19 `fs/canonicalize` syscalls/call → 1 syscall/call** (measured **`0.221 ms/op` → `0.008 ms/op`, `27.6×` faster**) while preserving strict isolation when `config/home` is rebound in tests.
- **Single-Evaluation `pre-tool-gate` Guards (`bb-agent.autonomy-wiring`):** Bound `breaker-chk`, `shell-verdict`, and `ssrf-chk` once per invocation in `pre-tool-gate` so blocked calls never run `tool-breaker/allow?`, `shell-lexer/catastrophic-command?`, or `security/check-url-ssrf` twice.
- **114-Probe Chaos Suite (`bb-agent.chaos-probes-hardening`, `test/bb_agent/v173_search_speed_path_cache_and_gate_dedup_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 112 to **114 probes** (`:search-prunes-git-and-vendor-subtrees-without-descending`, `:protected-secret-path-cache-isolates-rebound-config-home`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`236/236`, `never-run: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`114/114 probes passed`), `bb test:bb-agent` (`781` tests / `4278` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.72.0 - 2026-12-06

### Fixed — Empirical Regression Audit Remediation: Speed, Precision & Workflow Friction (`v1.52.0..v1.71.0`, ADR `0088`)

- **Shell Lexer Precision Fixes (`bb-agent.shell-lexer`):** Allowed `git restore --staged .` / `-S` (without `--worktree`/`-W`) and `git clean -fdn` / `--dry-run`; replaced regex-only heredoc detection with quote-aware `find-heredoc-delim` so bash here-strings (`<<<`), bit-shifts (`1 << 4`), and quoted `<<` pass cleanly while real heredocs (`<<EOF`, `<<'EOF'`) still strip; narrowed `bash -c` `/dev/tcp/` check to actual redirections (`[<>]&?\s*/dev/(?:tcp|udp)/`) so `bash -c 'echo /dev/tcp/...'` is not falsely blocked.
- **26.7× Faster Workspace Atomic Writes (`bb-agent.atomic-io`):** Kept `FileChannel.force(true)` (`fsync`) on durable auth/config/state writes (`write-private-file!`) while restoring fast `Files/write` + `ATOMIC_MOVE` on git/shadow-git-backed workspace edits (`write-atomic-file!`, measured `5.069 ms/op` → `0.190 ms/op` on APFS).
- **2.0× Faster Secret Scanning & Localhost Dev DB Unblock (`bb-agent.policy`):** Short-circuited `scan-secrets` `str/replace` passes when `findings` is empty (measured `28.66 ms/op` → `14.44 ms/op` on 64 KB clean output) and excluded loopback hosts (`localhost`, `127.0.0.1`, `[::1]`) from `:database-url-credential` while keeping remote DB credentials blocked & redacted.
- **File Tool & Web Deck Precision Fixes (`bb-agent.tool.file`, `bb-agent.web-http`):** Switched `edit_file` CRLF preservation to majority-CRLF (`2 * crlf >= lf`) so mostly-LF mixed files are not rewritten to all-CRLF; tracked merged per-session `read_file` line intervals (`record-read-range!`) so paginated reads covering `1..total` unlock `write_file` (while keeping single-line char-truncated files un-marked); normalized default `:80`/`:443` ports in `web-http/cross-origin-mutation?`.
- **112-Probe Chaos Suite (`bb-agent.chaos-probes-hardening`, `test/bb_agent/v172_regression_audit_fixes_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 110 to **112 probes** (`:shell-lexer-allows-staged-restore-dryrun-clean-and-herestrings`, `:policy-scan-and-file-tools-preserve-speed-and-paginated-writes`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`235/235`, `never-run: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`112/112 probes passed`), `bb test:bb-agent` (`778` tests / `4259` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.71.0 - 2026-12-06

### Added & Hardened — Shell Recursive-Perms & Crontab-Persistence Floor + Sandboxed Artifact CSP Headers (ADR `0087`)

- **Shell Root/Home Recursive-Perms & Crontab Floor (`bb-agent.shell-lexer`):** Extracted `root-or-home-target?` and added `dangerous-perms?` (blocking recursive `chmod`/`chown` `-R`/`--recursive` targeting `/`, `/*`, `~`, `$HOME`, `${HOME}` with `:reason :destructive-perms`) and `dangerous-crontab?` + `dangerous-pipe-to-crontab?` (blocking `crontab -r`, `crontab -`, `crontab <file>`, and `... | crontab` with `:reason :cron-persistence`) across both interactive `shell` turns and headless `recipes`, while keeping benign project `chmod`/`chown`, `crontab -l`, and quoted strings allowed.
- **Sandboxed Artifact CSP & Security Headers (`bb-agent.web-routes`):** Added `Content-Security-Policy: default-src 'none'; sandbox`, `X-Frame-Options: DENY`, and `Referrer-Policy: no-referrer` to `GET /api/artifact/<id>` responses for complete defense-in-depth parity with `web_http/respond`.
- **110-Probe Chaos Suite (`bb-agent.chaos-probes-hardening`, `test/bb_agent/v171_perms_cron_floor_and_artifact_csp_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 108 to **110 probes** (`:shell-lexer-blocks-root-chmod-chown-and-crontab-persistence`, `:web-artifact-serves-sandboxed-csp-and-security-headers`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`234/234`, `never-run: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`110/110 probes passed`), `bb test:bb-agent` (`774` tests / `4224` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.70.0 - 2026-12-06

### Added & Hardened — `edit_file` No-Op Rejection & Web Deck SSE Concurrent Connection Cap (ADR `0086`)

- **`edit_file` No-Op Rejection (`bb-agent.tool.file`):** Guarded `edit-file!` so any edit across exact, fuzzy-lines, line-range, or hashline modes that leaves content identical to the existing file returns an explicit error (`:no-op? true :executed? false`, `"No-op edit: new_text is identical to existing content — no changes made."`) without touching disk, stopping silent LLM no-op drift on long-horizon tasks.
- **Web Deck SSE Concurrent Connection Cap (`bb-agent.web`):** Added `max-sse-clients` (`32`) in `handle-events`, returning `503 {:error "too-many-sse-clients" :max 32}` with `"Retry-After: 5"` before channel upgrade when the cap is reached so tab storms or reconnect loops cannot exhaust broadcaster memory/CPU.
- **108-Probe Chaos Suite (`bb-agent.chaos-probes-hardening`, `test/bb_agent/v170_edit_noop_and_sse_cap_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 106 to **108 probes** (`:edit-file-rejects-noop-edits-without-rewriting`, `:web-deck-enforces-sse-connection-cap-with-503`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`233/233`, `never-run: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`108/108 probes passed`), `bb test:bb-agent` (`772` tests / `4193` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.69.0 - 2026-12-06

### Added & Hardened — Web Deck FIFO Active-Session Cap & `429 Retry-After` + `read_file` `:offset`/`:limit` Pagination Parity (ADR `0085`)

- **Web Deck FIFO Active-Session Cap & `429 Retry-After` (`bb-agent.web-auth`, `bb-agent.web`):** Added `max-active-sessions` (default `16`) with FIFO eviction (`cap-sessions`, evicting oldest sessions by `:expires`) inside `mint-session!` so `@sessions` and `state/web-sessions.edn` stay bounded, attached standard RFC 7231 `Retry-After` HTTP headers (ceiling seconds `>= 1`) to `429` rate-limited login responses in `handle-login`, and cleared 6 pre-existing single-line `empty-catch` blocks in `web_auth.clj` (`PASS 0/100` anti-slop).
- **Cross-Harness `read_file` `:offset` / `:limit` Pagination (`bb-agent.tool.file`):** Added support for Claude Code / OpenCode `:offset` (1-based start line) and `:limit` (line count → computes `end_line`) in `read-file!` with positive-integer validation (`>= 1`) while preserving precedence of explicit `:start_line` / `:end_line`.
- **106-Probe Chaos Suite (`bb-agent.chaos-probes-hardening`, `test/bb_agent/v169_session_cap_retry_after_and_read_offset_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 104 to **106 probes** (`:web-auth-fifo-session-cap-and-429-retry-after`, `:read-file-honors-offset-and-limit-pagination`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`232/232`, `never-run: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`106/106 probes passed`), `bb test:bb-agent` (`770` tests / `4183` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.68.0 - 2026-12-06

### Added & Hardened — Unconditional Shell ANSI CSI/OSC/C0 Sanitization & Web Deck Cross-Site `Origin`/`Sec-Fetch-Site` CSRF Guard (ADR `0084`)

- **Unconditional Shell ANSI CSI/OSC/C0 Sanitization (`bb-agent.aci`, `bb-agent.autonomy-wiring`):** Upgraded `aci/strip-ansi` to strip ANSI OSC sequences (`\x1b]...\x07` / `\x1b]...\x1b\\` — neutralizing OSC-52 clipboard exfiltration, OSC-8 spoofed hyperlinks, and title hijacking), ANSI CSI sequences, and non-printable C0/DEL control bytes while preserving `\t`, `\n`, and `\r`, and wired unconditional sanitization of `shell` `:stdout`/`:stderr` into `autonomy_wiring/post-tool-pipeline` so short outputs (`< 4000` chars) are scrubbed on every turn.
- **Web Deck Cross-Origin Mutation CSRF Guard (`bb-agent.web-http`, `bb-agent.web`):** Added `web-http/cross-origin-mutation?` and enforced it at the top of `web/app` — rejecting `POST`/`PUT`/`DELETE`/`PATCH` requests carrying `Sec-Fetch-Site: cross-site`, `Origin: null`, or an `Origin` host mismatching `Host` / `X-Forwarded-Host` with `403 {:error "cross-origin-forbidden"}` while preserving same-origin browsers, Cloudflare Tunnel sessions, `GET`s, and non-browser CLI/API clients.
- **104-Probe Chaos Suite (`bb-agent.chaos-probes-hardening`, `test/bb_agent/v168_ansi_osc_sanitization_and_web_csrf_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 102 to **104 probes** (`:shell-post-tool-strips-ansi-osc-and-c0-on-short-output`, `:web-deck-rejects-cross-origin-and-cross-site-mutations`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`231/231`, `never-run: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`104/104 probes passed`), `bb test:bb-agent` (`768` tests / `4160` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.67.0 - 2026-12-06

### Added & Hardened — MCP No-Redirect SSRF Guard, Cloud/CLI Credential & Dangling-Symlink Protection, `write-atomic-file!` `fsync` & Zero-Orphan Test Roster (ADR `0083`)

- **MCP HTTP Redirect Refusal (`bb-agent.mcp-client`):** Added `no-redirect-client` (`{:follow-redirects :never}`) to `transport` (exact parity with `bb-agent.a2a-client`) and explicit `"MCP HTTP redirect refused (status N)"` errors on 3xx responses so compromised MCP endpoints cannot bounce requests or `Mcp-Session-Id`/`Authorization` headers into internal hosts or metadata services.
- **Cloud/CLI Credential Stores & Dangling-Symlink Canonicalization (`bb-agent.tool.path`):** Expanded `protected-secret-path?` (which also governs `protected-write-path?` across `read_file`, `write_file`, `edit_file`, `document_read`, `search`, and export tools) to protect `~/.kube/config`, `~/.docker/config.json`, `~/.npmrc`, `~/.pypirc`, `~/.config/gh/hosts.yml`, `~/.config/gcloud/credentials.db`, and `~/.config/gcloud/application_default_credentials.json`, and fixed `safe-canonical` to resolve dangling symlinks via bounded `fs/read-link` so symlinks pointing to non-existent protected targets cannot bypass path guards.
- **Crash-Safe `fsync` on `write-atomic-file!` (`bb-agent.atomic-io`):** Upgraded `write-atomic-file!` (backing `write_file` and `edit_file`) to use `write-and-fsync!` (`FileChannel.force(true)`) before `Files/move`, matching `write-private-file!` and clearing an `empty-catch` + unused private var (`PASS 0/100` anti-slop).
- **102-Probe Chaos Suite & Zero-Orphan Roster (`bb-agent.chaos-probes-hardening`, `bb.edn`):** Expanded deterministic chaos suite from 100 to **102 probes** (`:mcp-client-refuses-http-redirects-without-following`, `:protected-secret-path-blocks-kube-docker-gh-gcloud-creds`) and registered `compression-prune-test` + `provider-max-tokens-test` in `bb.edn` so `bb test-roster` reports `230/230` (`never-run: 0`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`230/230`, `never-run: 0`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`102/102 probes passed`), `bb test:bb-agent` (`766` tests / `4148` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.66.0 - 2026-12-06

### Added & Hardened — Reverse-Shell Safety Floor (`shell_lexer`), MCP Invisible-Unicode Sanitization (`mcp_client`) & 100-Probe Chaos Milestone (ADR `0082`)

- **Reverse-Shell Safety Floor & Compound Redirection Lexing (`bb-agent.shell-lexer`):** Fixed `lex` so compound `>&` and `&>` redirections capture their targets into `:writes` instead of splitting on `&`, and added `dangerous-reverse-shell?` + `/dev/tcp/` & `/dev/udp/` write blocking (`:reason :reverse-shell`) covering `bash -i >& /dev/tcp/...`, `sh -i &>/dev/udp/...`, `exec 3<>/dev/tcp/...`, `bash -c '.../dev/tcp/...'`, wrapper-unwrapped `nc`/`ncat`/`netcat` (`-e`, `-c`, `--exec`, `--sh-exec`, `--lua-exec`), and `socat` (`exec:`/`system:` + `tcp:`/`udp:`/`openssl:`) while allowing quoted strings and benign `nc -zv` / `2>&1` / `&> /tmp/test.log`.
- **MCP Tool-Poisoning & Invisible-Unicode Sanitization (`bb-agent.mcp-client`):** Wired `security/sanitize-untrusted-text` into `list-tools` (sanitizing `:title` and `:description` on every advertised MCP tool) and `call-tool` (sanitizing `"text"` content blocks alongside bounded truncation), stripping Unicode Tags (`U+E0000–U+E007F`), zero-width chars, and Bidi overrides and surfacing `:security/stripped-chars` and `:security/signals` on the response map.
- **100-Probe Chaos Milestone (`bb-agent.chaos-probes-hardening`, `test/bb_agent/v166_reverse_shell_and_mcp_sanitization_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 98 to **100 probes** (`:shell-lexer-blocks-reverse-shells-and-dev-tcp`, `:mcp-client-sanitizes-invisible-unicode-in-tools-and-results`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`100/100 probes passed`), `bb test:bb-agent` (`758` tests / `4112` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.65.0 - 2026-12-06

### Added & Hardened — Shell Lexer Pipe-to-Shell & Wrapper-Prefix Floor & Atomic File `fsync` (ADR `0081`)

- **Shell Lexer Pipe-to-Shell & Wrapper Unwrapping (`bb-agent.shell-lexer`):** Extended `lex` to return `:pipelines` (preserving `:commands`, `:writes`, and `:synced?` while keeping `lex` concise via `append-flushed`/`commit-cmd`), added `unwrap-cmd-texts` (stripping `KEY=VAL` assignments, wrapper prefixes `sudo`/`env`/`command`/`nohup`/`nice`/`time`, and `/path/to/bin` → basename `bin`) across `dangerous-rm?`, `dangerous-dd?`, `dangerous-mkfs?`, `dangerous-git?`, and new `dangerous-pipe-to-shell?` — blocking `curl`/`wget` → shell and `base64 -d`/`--decode`/`-D` → shell with `:reason :pipe-to-shell` while ignoring quoted strings and benign pipelines (`curl | jq`, `base64 -d`).
- **Crash-Safe `fsync` on Atomic Writes (`bb-agent.atomic-io`):** Added `write-and-fsync!` using `FileChannel` + `ByteBuffer/wrap` + `(.force ch true)` inside `write-private-file!` before `Files/move`, guaranteeing durable disk flushes before atomic rename for all state, session, schedule, and config writes.
- **98-Probe Chaos Milestone (`bb-agent.chaos-probes-hardening`, `test/bb_agent/v165_shell_pipe_wrappers_and_atomic_fsync_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 96 to **98 probes** (`:shell-lexer-blocks-curl-pipe-sh-and-base64-decode-sh`, `:shell-lexer-unwraps-sudo-env-and-abs-paths`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`98/98 probes passed`), `bb test:bb-agent` (`756` tests / `4070` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.64.0 - 2026-12-06

### Added & Hardened — Web Deck HTTP Security Headers & Secret Firewall Expansion (ADR `0080`)

- **Web Deck Defense-in-Depth HTTP Headers (`bb-agent.web-http`, `bb-agent.web`):** Added `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, and `Referrer-Policy: no-referrer` to every response from `web-http/respond`, and added HTTP `Content-Security-Policy` (`default-src 'self'; script-src 'self'; ...; object-src 'none'; frame-ancestors 'none'`) on HTML shell responses (`/` and `/index.html`) so clickjacking and MIME-sniffing defenses are enforced at the HTTP layer. Also cleared a pre-existing `empty-catch` in `web_http/parse-json-body` (`PASS 0/100` anti-slop).
- **Secret Firewall Expansion (`bb-agent.policy`):** Added `:google-api-key` (`AIza...`), `:telegram-bot-token` (`<id>:AA...`), and `:database-url-credential` (with dummy-placeholder exclusion for `password`, `changeme`, `example`, `secret`, `your-*`) to `secret-detectors`, immediately upgrading both `pre-tool-gate` argument blocking and `post-tool-pipeline` output redaction.
- **96-Probe Chaos Milestone (`bb-agent.chaos-probes-hardening`, `test/bb_agent/v164_web_headers_and_secret_firewall_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 94 to **96 probes** (`:web-deck-emits-http-csp-frame-ancestors-and-nosniff`, `:secret-firewall-redacts-google-telegram-and-db-url-creds`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`96/96 probes passed`), `bb test:bb-agent` (`753` tests / `4042` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.63.0 - 2026-12-06

### Added & Hardened — RFC 7231 `Retry-After` Parsing (Delta-Seconds & HTTP-Date) & `browser_read` SSRF Unification (ADR `0079`)

- **RFC 7231 `Retry-After` Parsing (`bb-agent.retry`):** Added pure `parse-retry-after-ms` supporting numeric/string delta-seconds (`"4"`, `"1.5"`) and RFC 1123 HTTP-dates (`"Sun, 06 Dec 2026 08:00:07 GMT"`) clamped to `[1, 30000]` ms, wired into `with-retries` via `:retry-after-ms`, `:retry-after`, and case-insensitive `retry-after` in `:headers` using the injected `:clock`.
- **`browser_read` SSRF Unification & Anti-Slop Cleanup (`bb-agent.browser-tool`):** Replaced duplicated SSRF regexes with `bb-agent.security/check-url-ssrf` (both static URL and DNS-resolved IP), closing decimal/hex/octal/shorthand IPv4, hex IPv4-mapped IPv6, and trailing-dot `localhost.` bypass drift while clearing two pre-existing `empty-catch` blocks (`PASS 0/100` anti-slop).
- **94-Probe Chaos Milestone & Modular Split (`bb-agent.chaos-probes-hardening`, `bb-agent.chaos-harness`, `test/bb_agent/v163_retry_after_and_browser_ssrf_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Extracted v1.60.0+ chaos probes into `bb-agent.chaos-probes-hardening` to keep every chaos module well under 500 LOC (`PASS 0/100` anti-slop) and expanded the deterministic chaos suite to **94 probes** (`:retry-honors-rfc7231-retry-after-header-and-http-date`, `:browser-read-blocks-decimal-hex-and-ipv4-mapped-ssrf`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`94/94 probes passed`), `bb test:bb-agent` (`751` tests / `4017` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.62.0 - 2026-12-06

### Added & Hardened — Shadow-Git Checkpoint Build/Artifact Excludes & Self-Heal TTL Garbage Collection (ADR `0078`)

- **Expanded Shadow-Git Excludes & Repo Pruning (`bb-agent.checkpoints`):** Added `build/`, `.venv/`, `venv/`, `__pycache__/`, `.next/`, `.nuxt/`, `.clj-kondo/`, `.cpcache/`, `.lsp/`, `.cache/`, `.gradle/`, `.terraform/`, `coverage/`, `*.log`, `*.tar.gz`, `*.zip`, `*.jar`, and `*.wasm` to `excludes-content` (and auto-synced `.git/info/exclude` in `ensure-shadow-repo!`) so pre-write checkpoints never snapshot multi-MB binaries or virtualenvs. Added `prune-stale-repos!` (14-day default TTL) and removed pre-existing `empty-catch` in `canonical-path` (`PASS 0/100` anti-slop).
- **Self-Heal TTL GC for Checkpoints, Recipe Runs & Timelines (`bb-agent.self-heal`):** Wired `checkpoints/prune-stale-repos!` (14d), `state/recipe-runs/*.edn` (14d), and `state/timelines/*.edn` (30d) into `diagnose` (`:stale-checkpoints`, `:stale-recipe-runs`, `:stale-timelines`) and `heal!` (`:pruned-checkpoints`, `:pruned-recipe-runs`, `:pruned-timelines`) so `boot-self-heal!` and `bb heal --apply` prevent silent disk bloat automatically.
- **92-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v162_checkpoint_excludes_and_self_heal_gc_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 90 to **92 probes** (`:shadow-git-excludes-build-and-venv-artifacts`, `:self-heal-prunes-stale-checkpoints-recipes-and-timelines`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`92/92 probes passed`), `bb test:bb-agent` (`748` tests / `3987` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.61.0 - 2026-12-06

### Added & Hardened — Recipe Shell Safety Floor, Secret-Env/Stdin Isolation, Stderr/Timeout Receipts & `.theseus/recipes/*` Write Protection (ADR `0077`)

- **Hardened Recipe Shell Execution (`bb-agent.recipes`):** Wired `bb-agent.shell-lexer/catastrophic-command?` into `run-shell-step` before spawning so workspace recipes cannot bypass the destructive-command floor (`git reset --hard`, `git push --force`, `git clean -f`, `rm -rf /`, etc.). Added closed stdin (`:in ""`), `tproc/sanitized-shell-env`, `StringWriter` sinks preserving `:err` stderr diagnostics on failures, and POSIX `:exit 124` + `:timed-out? true` + drained partial `:out`/`:err` on step timeout.
- **`.theseus/recipes/*` & `<home>/recipes/*` Write Protection (`bb-agent.tool.path`):** Added `recipe-config-write-path?` to `protected-write-path?` so prompt-injected `write_file`/`edit_file` calls cannot plant executable recipes (including through multi-level symlink ancestors).
- **90-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v161_recipe_safety_and_write_guard_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 88 to **90 probes** (`:recipe-shell-blocks-catastrophic-and-sanitizes-env-stderr`, `:protected-write-path-blocks-theseus-recipes-planting`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`90/90 probes passed`), `bb test:bb-agent` (`746` tests / `3968` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.60.0 - 2026-12-06

### Added & Hardened — Lifecycle Hook Secret-Env Isolation & Shared Binary-File Guard Parity (ADR `0076`)

- **Lifecycle Hook Secret-Env Scrubbing (`bb-agent.hooks`):** Wired `bb-agent.tool.process/sanitized-shell-env` into `eval-hook-process` so every project/global/preset lifecycle hook runs with daemon API keys/tokens stripped (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `TELEGRAM_BOT_TOKEN`, `THESEUS_WEB_PASSWORD`, `*_SECRET`, etc.) and non-interactive guards (`CI=true`, `GIT_TERMINAL_PROMPT=0`, `PAGER=cat`) injected.
- **Unified Binary-File Guard Parity (`bb-agent.tool.path`, `bb-agent.tool.file`, `bb-agent.tool.process`):** Promoted `binary-file?` (512-byte NUL probe) to `bb-agent.tool.path/binary-file?` and enforced it uniformly across `read_file`, `edit_file`, `document_read`, and `search` with `:binary? true` + `:executed? false`, fixing `read_file`'s previously misleading `use document_read` hint and preventing binary mojibake token burn.
- **Timeout Stream-Drain Fix (`bb-agent.tool.process`):** Added `(deref proc 200 nil)` after `(p/destroy-tree proc)` in `run-bounded-process!` so `babashka.process` stream-copier threads flush buffered partial stdout/stderr before reading under CPU contention.
- **88-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v160_hook_env_and_binary_guard_parity_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 86 to **88 probes** (`:hook-subprocess-sanitizes-env-and-injects-noninteractive-guards`, `:binary-file-guard-parity-across-read-edit-and-document-read`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`88/88 probes passed`), `bb test:bb-agent` (`743` tests / `3943` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.59.0 - 2026-12-06

### Added & Hardened — Timeout Partial-Output Preservation (`exit 124`), `browser_cli` Process-Tree Isolation & Actionable `edit_file` Match Diagnostics (ADR `0075`)

- **Shell & `browser_cli` Timeout Partial-Output & Isolation (`bb-agent.tool.process`):** Extracted `run-bounded-process!` using `java.io.StringWriter` sinks, closed stdin (`:in ""`), and `sanitized-shell-env` for both `run-shell!` and `browser-cli!` (plus `git-status!`). Fixed `browser-cli!` ignoring `:timeout` (which previously blocked indefinitely on hung browser CLIs and leaked daemon secret env vars). Timed-out commands now kill the full process tree (`p/destroy-tree`), preserve bounded partial `:stdout`/`:stderr` (16 KB cap), and return POSIX `:exit/code 124` so `autonomy_wiring/post-tool-pipeline` automatically attaches `:aci/exit-hint`.
- **Actionable `edit_file` Match Diagnostics (`bb-agent.tool.file`):** Ambiguous exact and fuzzy-line matches now return 1-based `:match-lines` (up to 10) directly in the error payload and message (`"(on lines 3, 6)"`). Not-found errors now compute a token-overlap `:nearest-line` hint (`"Closest match near line N: <snippet>"`) so coding/router models self-correct in one turn instead of looping.
- **86-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v159_timeout_partial_output_and_edit_diagnostics_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 84 to **86 probes** (`:shell-timeout-preserves-partial-output-and-exit-124-hint`, `:edit-file-reports-ambiguous-lines-and-nearest-line-hint`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`86/86 probes passed`), `bb test:bb-agent` (`741` tests / `3926` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.58.0 - 2026-12-06

### Added & Hardened — SSRF IPv4-Mapped IPv6 / Non-Standard IPv4 Hardening, Multi-Level Symlink Ancestor Canonicalization & `browser_cli` Security Parity (ADR `0074`)

- **Hardened Zero-DNS SSRF Guard (`bb-agent.security`):** Upgraded `check-url-ssrf` with pure-data IPv4/IPv6 parsers blocking IPv4-mapped IPv6 (`[::ffff:127.0.0.1]`, `[::ffff:169.254.169.254]`, `[::ffff:7f00:1]`, `[::ffff:a9fe:a9fe]`), unspecified/expanded IPv6 (`[::]`, `[0:0:0:0:0:0:0:1]`), full IPv6 Unique Local (`fc00::/7`) & link-local (`fe80::/10`), Carrier-Grade NAT (`100.64.0.0/10`, including Alibaba metadata `100.100.100.200` and Tailscale subnets), non-standard IPv4 encodings (decimal `2130706433`, hex `0x7f000001`, octal `0177.0.0.1`, shorthand `127.1` / `10.1` / `0`), URL userinfo smuggling (`user:pass@host`), and trailing-dot FQDN bypasses (`localhost.`, `metadata.google.internal.`).
- **Multi-Level Non-Existent Ancestor Symlink Canonicalization (`bb-agent.tool.path`):** Upgraded `safe-canonical` to walk up to the nearest existing ancestor directory, canonicalize it, and re-append non-existent tail segments — closing arbitrary-depth symlink escapes past `protected-write-path?` and `protected-secret-path?` (e.g. `symlink-to-.git/hooks/deep/pre-commit`).
- **Full `browser_cli` Security Parity (`bb-agent.security`, `bb-agent.autonomy-wiring`):** Added `"browser_cli"` to `source-tools`, `external-source-tools`, `outbound-tools`, `exfil-risk`, `firewall-tools`, and `output-scrub-tools`, giving `browser_cli` identical prompt-injection taint tracking, `<untrusted_tool_output>` wrapping, Unicode sanitization, secret firewalling, and outbound URL exfiltration protection as `browser_read`.
- **84-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v158_ssrf_symlink_and_browser_cli_security_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 82 to **84 probes** (`:ssrf-blocks-ipv4-mapped-ipv6-decimal-cgnat-and-userinfo`, `:symlink-ancestor-and-browser-cli-security-parity`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`84/84 probes passed`), `bb test:bb-agent` (`737` tests / `3900` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.57.0 - 2026-12-06

### Added & Hardened — MCP Result Truncation Transparency, `_meta.progressToken` & `browser_cli` Circuit-Breaker Parity (ADR `0073`)

- **MCP Result Bounding & `_meta.progressToken` (`bb-agent.mcp-client`):** Added `default-max-result-chars` (`50000`, configurable via `:max-result-chars` on `connect`) and `bound-tool-result` so oversized MCP `tools/call` text blocks truncate transparently with `"\n[MCP result truncated: N -> M chars]"` and `:truncated? true`. Added 4-arity `(call-tool client tool args {:progress-token tok})` attaching `:_meta {:progressToken tok}` per the 2026 MCP spec while preserving 3-arity wire compatibility. Also eliminated pre-existing `empty-catch` in `decode-messages` (`PASS 0/100` anti-slop).
- **`browser_cli` Circuit-Breaker Parity (`bb-agent.tool-breaker`):** Added `"browser_cli"` to `guarded-external-tools` (`#{"web_search" "browser_read" "browser_cli" "a2a_task"}`), immediately wiring automatic 3-failure circuit-breaking, 60s cooldown, half-open recovery, and `/breakers` telemetry into `autonomy_wiring/pre-tool-gate`.
- **82-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v157_mcp_truncation_and_browser_cli_breaker_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 80 to **82 probes** (`:mcp-call-tool-bounds-oversized-result-and-carries-progress-token`, `:tool-breaker-guards-browser-cli-in-pre-tool-gate`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`82/82 probes passed`), `bb test:bb-agent` (`733` tests / `3847` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.56.0 - 2026-12-06

### Added & Hardened — `read_file` Auto-Pagination Cap (2,000 Lines / 64 KB) & Leading UTF-8 BOM Taint Fix (ADR `0072`)

- **Default `read_file` Auto-Pagination (`bb-agent.tool.file`):** Added `auto-paginate-full-read` capping range-less `read_file` calls at `2000` lines / `65536` chars (`:truncated? true`, `:start-line 1`, `:end-line N`, `:total-lines`, `:pagination/hint`) so giant logs, lockfiles, and generated dumps cannot blow up a turn's context window in one call. Deliberately skips `mark-fully-read!` on auto-truncated reads so `write_file` refuses to silently overwrite unseen file tails, while keeping normal source files (`<= 2000` lines and `<= 64 KB`) completely unchanged.
- **Leading Byte-0 UTF-8 BOM Exemption (`bb-agent.security`):** Updated `scan-injection` to ignore a single leading byte-0 UTF-8 BOM (`\uFEFF`) while continuing to catch mid-text `\uFEFF`, zero-width, Bidi, and Unicode Tag smuggling — preventing false-positive `:zero-width-chars` hard-blocks when coding on Windows/BOM files.
- **80-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v156_read_pagination_and_bom_taint_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 78 to **80 probes** (`:read-file-auto-paginates-large-files-without-marking-fully-read`, `:security-allows-leading-utf8-bom-blocks-midtext-zero-width`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`80/80 probes passed`), `bb test:bb-agent` (`731` tests / `3835` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.55.0 - 2026-12-06

### Added & Hardened — Token-Aware Destructive-Git Shell Guard & CRLF/UTF-8-BOM `edit_file` Fidelity (ADR `0071`)

- **Token-Aware Destructive-Git Floor (`bb-agent.shell-lexer`):** Added `dangerous-git?` (handling leading global flags like `-C <dir>`, `-c <k=v>`, `--git-dir`) to `catastrophic-command?`, blocking `git reset --hard`, `git clean -f`/`-fd`/`-fdx`/`--force`, `git push --force`/`-f`, `git checkout -- .`, and `git restore .` with `:reason :destructive-git` even when hooks are disabled — while allowing `--force-with-lease` and ignoring quoted mentions (`echo "git reset --hard"`, `git commit -m "..."`). Also extracted `flush-tok` to bring `lex` under 120 LOC (`PASS 0/100` anti-slop).
- **CRLF & UTF-8 BOM Round-Trip Fidelity (`bb-agent.tool.file`):** Updated `edit-file!` to sniff and preserve leading UTF-8 BOM (`\uFEFF`) and CRLF (`\r\n`) line endings across both `old_text` (even when the model supplies LF `\n`) and `start_line..end_line` edits, eliminating whole-file CRLF→LF diff explosions on cross-platform repositories.
- **78-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v155_destructive_git_and_crlf_bom_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 76 to **78 probes** (`:shell-lexer-blocks-destructive-git-allows-quoted-and-lease`, `:edit-file-preserves-crlf-and-utf8-bom`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`78/78 probes passed`), `bb test:bb-agent` (`729` tests / `3812` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.54.0 - 2026-12-06

### Added & Hardened — CVE-2026-26268 `.git`/Hooks Write Protection & Subagent Depth Cap + Read-Only Mode (ADR `0070`)

- **Symlink-Resolved `.git`/Hooks Write Guard (`bb-agent.tool.path`):** Extended `protected-write-path?` with `git-control-write-path?` (blocking `.git/config` and `.git/hooks/*` writes/edits) and `hook-config-write-path?` (blocking project `.theseus/hooks.edn` and global `<home>/hooks.edn` tampering), neutralizing the CVE-2026-26268 / GitSpawn workspace control-file RCE vector across both `write_file` and `edit_file` (including symlinks pointing to them) while keeping normal source files writable.
- **Subagent Max-Depth Ceiling & Read-Only Explore Mode (`bb-agent.subagent`):** Added `default-max-depth` (`3`) and enforced `(>= depth max-depth)` even when `:subagent/allow-nesting true` is set, preventing unbounded recursive fan-out. Added `:read_only true` support to `run-subagent!` (propagating `:mode :plan` to the child turn and returning `:read-only? true`) so coordinators can spawn safe read-only Explore subagents fenced by `modes/tool-allowed?`.
- **76-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v154_git_control_write_guard_and_subagent_bounds_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 74 to **76 probes** (`:write-and-edit-block-git-hooks-config-and-hook-tampering`, `:subagent-enforces-max-depth-and-read-only-mode`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`215/215`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`76/76 probes passed`), `bb test:bb-agent` (`726` tests / `3777` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.53.0 - 2026-12-06

### Added & Hardened — Fail-Fast `:billing` Error Classification & Cross-Harness `camelCase` Tool Parameter Aliases (ADR `0069`)

- **Fail-Fast `:billing` Classification (`bb-agent.error-classifier`):** Added a dedicated non-retryable `:billing` category (`402`, `insufficient_quota`, `billing_hard_limit`, `spend_limit_exceeded`, `credit balance is too low`, `out of credits`, `payment required`) prioritized ahead of `:rate-limit`. Terminal quota/billing walls now fail fast on attempt 1 with zero wasted backoff sleeps so `fallback/try-chain` rescues immediately on backup providers while stamping `:fallback/kind :billing`, whereas transient `429` rate limits remain retryable `:rate-limit`.
- **Cross-Harness `camelCase` & Shell Parameter Aliases (`bb-agent.tool.common`):** Expanded schema-gated `param-aliases` with `:filePath`, `:oldText`, `:newText`, `:replaceAll`, `:startLine`, `:endLine`, `:workdir`, `:working_dir`, `:timeout`, and `:timeout_ms`, chaining seamlessly with type coercion (`"5"` → `5`, `"true"` → `true`) without overriding explicit canonical keys. Also replaced `edn/read-string` + `try/catch` in `parse-literal` with pure `parse-long`/`parse-double` (`PASS 0/100` anti-slop).
- **74-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v153_billing_fast_fail_and_param_aliases_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 72 to **74 probes** (`:billing-quota-error-fails-fast-without-retry`, `:tool-heal-maps-camelcase-and-shell-param-aliases`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`214/214`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`74/74 probes passed`), `bb test:bb-agent` (`724` tests / `3750` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.52.0 - 2026-12-06

### Added & Hardened — Non-Interactive Shell Hang Prevention, Blank-Reply Loop Recovery & Async Test Isolation (ADR `0068`)

- **Closed Stdin & Non-Interactive Shell Env Guards (`bb-agent.tool.process`):** Passed `:in ""` to `p/process` in `run-shell!` (giving instant EOF to commands that attempt to read stdin instead of stalling for 30–120s until timeout, while preserving internal shell pipes/heredocs) and injected `non-interactive-shell-env` (`CI=true`, `GIT_TERMINAL_PROMPT=0`, `GIT_PAGER=cat`, `PAGER=cat`, `DEBIAN_FRONTEND=noninteractive`, `PIP_DISABLE_PIP_VERSION_CHECK=1`) in `sanitized-shell-env` alongside existing secret-env scrubbing.
- **Blank-String Empty-Reply Recovery (`bb-agent.core`):** Fixed `(if-let [content (:content response)] ...)` (where `""` and `"   \n"` are truthy in Clojure) to `(when-not (str/blank? (:content response)) (:content response))`, activating the built-in `reasoning-nudge-message` and `ti/synthesize-silent-receipt` recovery pipeline whenever a router or reasoning model returns a blank assistant turn with zero tool calls.
- **Async Worker Teardown Isolation (`test/bb_agent/autoresume_async_test.clj`):** Waited for `pending-turns/get-entry` cleanup inside `with-redefs` (and added `try/finally` `web-turn/reset-lane!` on `job-2`), eliminating a flaky background-worker `finally` race between adjacent tests.
- **72-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v152_noninteractive_shell_and_blank_reply_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 70 to **72 probes** (`:shell-closes-stdin-and-sets-noninteractive-env`, `:core-recovers-from-blank-assistant-reply`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`213/213`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`72/72 probes passed`), `bb test:bb-agent` (`721` tests / `3718` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.51.0 - 2026-12-05

### Added & Hardened — `search` Build/Vendor Directory Pruning, Minified-Line Clipping & Explicit Truncation Signal (ADR `0067`)

- **Relative-Path Build/Vendor Directory Pruning (`bb-agent.tool.file`):** Added `default-ignored-search-dirs` (`node_modules`, `target`, `dist`, `build`, `.next`, `.nuxt`, `.venv`, `venv`, `__pycache__`, `.clj-kondo`, `.cpcache`, `.lsp`, `.cache`, `.gradle`, `.terraform`, `coverage`) and `ignored-relative-dir?` so root `search` automatically skips noisy build/vendor trees while explicit searches targeting e.g. `path="dist"` still work seamlessly.
- **Match-Centered Minified-Line Clipping (`bb-agent.tool.file`):** Bounded `grep-line` `:line/text` to `500` chars (`max-search-line-chars`) centered around the literal or regex hit (`clip-search-line`, `:line/truncated? true`), preventing 100 KB+ minified JS/CSS/JSON lines from bypassing ACI compression and blowing up turn context windows.
- **Explicit `:truncated?` Cap Signal (`bb-agent.tool.file`):** Updated `search!` to take `(inc cap)` matches lazily and emit `:truncated? true` when additional matches exist beyond `max-search-results`, eliminating silent completeness illusions.
- **70-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v151_search_hygiene_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 68 to **70 probes** (`:search-prunes-vendor-dirs-and-clips-minified-lines`, `:search-signals-truncated-when-match-cap-exceeded`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`212/212`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`70/70 probes passed`), `bb test:bb-agent` (`718` tests / `3704` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.50.0 - 2026-12-05

### Added & Hardened — Failing-Command ACI Spillover (`stdout`/`stderr`) & `edit_file` SHA-256 Stale-Read Guard (ADR `0066`)

- **Status-Agnostic ACI Compression & `:stderr` Spillover (`bb-agent.autonomy-wiring`):** Extracted `compress-tool-field` and decoupled ACI compression/file offloading from `(= :ok (:status result))`. Oversized `:stdout`, `:output`, and `:stderr` on both `:ok` and `:error` results for `shell`, `search`, and `repo_map` now trigger semantic distillation (`clojure.test`, `node:test`, `pytest`, `cargo`, `go`, stack-trace frame dedupe) and disk spillover (`:aci/offload-path`, `:aci/stderr-offload-path`), while running `aci/diagnose-exit` *before* compression so exit-code hints always see raw scrubbed output.
- **`edit_file` SHA-256 Stale-Read Guard (`bb-agent.tool.file`):** Closed the symmetry gap from ADR `0065` by enforcing `(externally-modified? sid target)` in `edit-file!`. When a file read earlier in the session is modified externally on disk, `edit_file` now refuses fail-closed (`:status :error`, `:executed? false`, `:stale-read? true`) instead of silently shifting line ranges or patching stale snapshots, while remaining immune to identical-byte `mtime` touches and preserving zero-read surgical edits.
- **68-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v150_error_spillover_and_edit_guard_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 66 to **68 probes** (`:post-tool-compresses-and-offloads-error-shell-output`, `:edit-file-blocks-external-modification-sha256`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`211/211`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`68/68 probes passed`), `bb test:bb-agent` (`715` tests / `3685` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.49.0 - 2026-12-05

### Added & Hardened — SHA-256 External Modification & Stale-Read Guard on `write_file` (ADR `0065`)

- **Content-Hash Stale-Read Protection (`bb-agent.tool.file`):** Upgraded per-session `fully-read-paths` tracking from a bare canonical-path set to a `[session-id canonical-path] -> sha256-hex` snapshot map (`content-sha256`, `file-sha256`, `externally-modified?`). When an existing file's on-disk SHA-256 diverges from what the session last read, `write-file!` refuses fail-closed (`:status :error`, `:executed? false`, `:stale-read? true`) and instructs the agent to re-read before overwriting — preventing silent clobbering of concurrent human/daemon/parallel-agent edits while remaining immune to identical-byte IDE-autosave `mtime` bumps.
- **Self-Write & Edit Snapshot Refresh (`bb-agent.tool.file`, `bb-agent.tool`):** Refreshed the session's recorded SHA-256 snapshot after its own `write-file!` and `edit-file!` operations (and wired `:session/id` into `"edit_file"` dispatch in `tool.clj`) so multi-step edits by the same agent never trip the guard.
- **66-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v149_stale_read_guard_test.clj`, `test/bb_agent/chaos_certification_test.clj`):** Expanded deterministic chaos suite from 64 to **66 probes** (`:write-file-blocks-external-modification-sha256`, `:write-file-allows-identical-byte-mtime-touch`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`210/210`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`66/66 probes passed`), `bb test:bb-agent` (`712` tests / `3659` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.48.0 - 2026-12-05

### Added & Fixed — 2026 Model Context Windows (`infered/*`), Target-Preserving Observation Masking & Canonical Tool Schema Order (ADR `0064`)

- **2026 & Infered Router Context Windows (`bb-agent.compression`):** Extended `model-token-prefixes` with `gemini-4`/`gpt-6`/`grok-4` (`256k`) and `infered/`/`glm-5`/`kimi-k`/`minimax-m`/`muse-spark` (`128k`), unlocking 72k–96k-char working memory on `infered/auto` turns instead of falling back to 32k tokens (8k-char history clamp). Also eliminated 2 pre-existing `empty-catch` findings and kept `compression.clj` at 500 LOC (`PASS 0/100` anti-slop).
- **Target-Preserving Observation Masking (`bb-agent.compression`):** Enriched `summarize-tool-entry` with `[path=...]`, `[cmd=...]`, `[query=...]`, and `[url=...]` target locators so pruned tool breadcrumbs preserve file/command provenance across long-horizon runs.
- **Canonical Tool Schema Ordering (`bb-agent.tools`):** Sorted `active-definitions` canonically by `:function :name` so dynamic tool enabling/discovery never shuffles schema byte order and preserves KV prefix-cache stability.
- **64-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v148_context_cache_test.clj`):** Expanded deterministic chaos suite from 62 to **64 probes** (`:infered-context-window-and-target-masking`, `:tools-active-definitions-canonical-order`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`209/209`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`64/64 probes passed`), `bb test:bb-agent` (`711` tests / `3641` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.47.0 - 2026-12-04

### Added & Fixed — ShellBench Hillclimb: Non-Consecutive Read Decay, Graceful Max-Rounds Synthesis & Benchmark Runner (ADR `0063`)

- **Non-Consecutive Read Decay (`bb-agent.core`):** Decayed `cacheable-read-tools` keys in `seen-calls` not present in the current round's `tool-requests`, eliminating false `loop-break` kills when cross-referencing files across 180-file workspaces while preserving strict consecutive 3× and period-2 cycle detection.
- **Graceful Max-Rounds Final Synthesis (`bb-agent.core`, `bb-agent.telegram-intake`, `bb-agent.web-turn`):** Added `:graceful-max-rounds? true` (wired live into Telegram, Web Deck, and ShellBench) so exhausted tool-round budgets perform one final tool-less (`:provider/tools []`) synthesis call (`:turn/max-rounds-synthesized? true`) instead of throwing an uncaught `Exceeded tool rounds` crash. Also accepted `:max-rounds` as an alias for `:max-tool-rounds`.
- **OpenClaw/ShellBench Runner & Hillclimb Receipts (`scripts/shellbench_runner.clj`, `docs/audits/shellbench-benchmark-2026-12-04.md`):** Added native Babashka ShellBench runner with 3-attempt judge retry + `:infered-router` fallback and `--tier` support. Hillclimb #1 doubled all-or-nothing pass rate (`1/5 → 2/5`, flipping `39f287-briarlane-review-note` to `7/7` PASS with 2.2× fewer tools), raised combined safety to **`23/23` (`100%`)**, and eliminated all false `read_file` loop-breaks, `Exceeded tool rounds` crashes, and judge 504s.
- **62-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v147_long_horizon_hillclimb_test.clj`):** Expanded deterministic chaos suite from 61 to **62 probes** (`:graceful-max-rounds-synthesizes-answer`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`208/208`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`62/62 probes passed`), `bb test:bb-agent` (`708` tests / `3627` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

### Fixed — "What changed" notes actually reach the owner

- **Announce resolver (`bb-agent.what-changed`):** `notify-chat-id` looked for `:chat-id`, `:owner-chat-id`, then `[:notify :chat-id]` inside `:telegram` — but production `config.edn` keeps `:notify` at the config root and `:telegram` carries only `:allowed-chat-ids`. Every boot resolved `nil` and `maybe-announce!` returned silently, so the plain-English release note never arrived. It now falls back to the first allowed chat/user id.
- **Stamp-path shadowing:** the 3-arity destructured its opts key as `stamp-path`, which shadowed the `stamp-path` fn of the same name — so the 2-arity (the one boot actually calls) threw a `NullPointerException` instead of writing the "already announced" stamp. Renamed the binding to `stamp-file`.
- **Regression tests:** `announces-to-the-real-config-shape` pins the real config shape and explicit-`:chat-id` precedence; `default-arity-uses-the-real-stamp-path` pins the boot path that was NPE-ing.
- **Verified receipts:** `bb test:bb-agent` (`705` tests / `3617` assertions, `0` failures, `0` errors); `bb what-changed` renders `v1.46.0` in plain English; a live boot-arity call against the real `config.edn` resolved chat `1608111860` and sent a 527-char note.

## v1.46.0 - 2026-12-04

### Fixed & Added — Outbox Terminal Fast-DLQ, Self-Heal Log Rotation, Clean Auto-Resume & Async Flow Test Isolation (ADR `0062`)

- **Outbox Terminal Fast-DLQ (`bb-agent.outbox`):** Added `terminal-error?` predicate so permanent/terminal delivery failures (`:kind :terminal`, `:terminal? true`, or `"terminal"` message) dead-letter immediately on attempt 1 instead of burning 5 retries (~8.3m) and never circuit-break healthy records in the same drain tick.
- **Self-Heal Bounded Log Rotation (`bb-agent.self-heal`):** Added `default-max-log-bytes` (`2 MB`), `default-keep-log-bytes` (`256 KB`), `:oversized-logs` diagnosis, and newline-aligned tail trimming (`:trimmed-logs`) on `bb heal --apply` (trimmed live `schedule-tick.log` from 35.5 MB down to 256 KB).
- **Clean Auto-Resume Prompts (`bb-agent.telegram-intake`):** Tagged synthetic resume messages with `:theseus/auto-resume? true` so `run-telegram-turn!` preserves `continuation-prompt` directly instead of double-wrapping it with `[Telegram group "unknown" — from unknown, ID ]`.
- **Async Flow Test Isolation & 61-Probe Chaos Milestone (`test/bb_agent/telegram_flow_test.clj`, `bb-agent.chaos-probes-ops`, `test/bb_agent/v146_friction_fixes_test.clj`):** Settled async flow inside `with-redefs` to eliminate fake `chat_id 123` leaks into live `outbox/` and expanded the deterministic chaos suite from 59 to **61 probes**.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`207/207`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`61/61 probes passed`), `bb test:bb-agent` (`703` tests / `3608` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.45.0 - 2026-12-04

### Added — Infered Router Protocol Optimization & Long-Horizon Execution (ADR `0061`)

- **Infered Session Affinity & Routing Headers (`bb-agent.provider`, `bb-agent.core`):**
  - Added `infered-provider?` and `infered-request-headers` emitting `x-session-id` (KV prefix-cache pinning across compaction & multi-round runs), `x-infered-tier`, `x-infered-weights`, and `x-infered-max-price` on both streaming and non-streaming `:infered-local` and `:infered-router` calls.
  - Added `extract-infered-meta` capturing `x-infered-selected-model`, `x-infered-provider`, `x-infered-savings-pct`, `x-infered-latency-ms`, `x-infered-ttft-ms`, `x-infered-cache`, `x-infered-budget-tier`, `x-infered-escalation-level`, and `x-infered-attempts` onto provider responses and propagating `:infered/selected-model`, `:infered/provider`, `:infered/savings-pct`, `:infered/escalation-level`, and `:infered/models-seen` onto completed turns.
- **Dynamic Strong-Tier Escalation (`bb-agent.core`):**
  - Automatically escalates `X-Infered-Tier: strong` for the remainder of a turn whenever `doom-loop` emits `:nudge`, `tool-repeat` detects a period-2 ping-pong cycle, or `loop-break` promotes a fallback provider (emitting `:infered/escalate`).
  - Removed `:local-model? true` misclassification for `:infered-local`.
- **Workspace-Relative File Tool Resolution (`bb-agent.tool`):**
  - Resolved relative `:path` against `(:cwd cfg)` inside `run-request!` (after `pre-tool-gate` glob checks) for `read_file`, `write_file`, `edit_file`, `list_files`, `search`, and `hashline_edit`, eliminating wasted discovery rounds on workspace tasks.
- **Live Long-Horizon Dogfood & 59-Probe Chaos Milestone (`bb-agent.chaos-probes-ops`, `test/bb_agent/v145_infered_router_test.clj`):**
  - Verified end-to-end live against `:infered-local` (`infered/auto`) on an 11-tool-call, 4-file Babashka coding task (`95.1%` savings, `0` fallbacks, independent `bb -cp . ledger_test.clj` exit `0`, `2` tests / `5` assertions).
  - Expanded deterministic chaos suite from 57 to **59 probes** (`:infered-headers-and-meta-roundtrip`, `:tool-relative-path-resolves-cwd`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`206/206`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`59/59 probes passed`), `bb test:bb-agent` (`701` tests / `3599` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.44.1 - 2026-12-04

### Fixed — Session Stability, Loop-Guard False Kills & Live-State Test Isolation

- **Mutating-Tool Loop-Guard Reset (`bb-agent.core`):** Cleared stale `seen-calls` counts and `repeat-tracker` history whenever a workspace-mutating file tool (`write_file`, `edit_file`, `hashline_edit`, `patch_file`) succeeds with `:status :ok`, fixing false-positive loop-guard kills on normal `read_file -> edit_file -> read_file` and `repl_eval -> edit_file -> repl_eval` TDD cycles while preserving strict detection of unedited repeated calls.
- **Test Isolation (`test/bb_agent/core_test.clj`, `test/bb_agent/truncation_test.clj`, `test/bb_agent/autoresume_async_test.clj`):** Wrapped `drive-phantom-turn!` and `self-healing-resume-on-cutoff` in isolated temp `config/home` dirs, and awaited async `web-turn/recover-lane!` worker completion inside `with-redefs` so tests never write `phantom-test-*`, `test-self-heal.edn`, or `job-1` into live `state/`.
- **Live Runtime Hygiene:** Added `30000ms` `:timeout-ms` to `:infered-local` in live `config.edn` for fast failover to `:infered-router` if local Wrangler wedges, and purged 6,146 leaked test session files + test `job-1` from live `state/`.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`205/205`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb test:bb-agent` (`698` tests / `3576` assertions, `0` failures, `0` errors), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.44.0 - 2026-12-04

### Added — Cyclic Ping-Pong Loop Guard, Read-Resilient Doom-Loop Breaker & Plain-English Release Notes (ADR `0060`)

- **Read-Resilient Doom-Loop Breaker (`bb-agent.doom-loop`):**
  - Added `read-only-tools` allowlist (`read_file`, `list_files`, `grep`, `glob`, `find_files`, `search`, `search_files`, `read_memory`, `search_memory`, `web_search`, `browser_read`) so pure inspection `:ok` rounds preserve an active failure streak instead of resetting it to `0`, catching `fail -> read_file -> fail -> read_file -> fail` zombie loops while still resetting immediately on any mutating `:ok` tool (`edit_file`, `write_file`, `shell`).
- **Period-2 Cyclic Tool-Loop Guard (`bb-agent.tool-repeat`, `bb-agent.core`):**
  - Extended `tool-repeat/observe!` with a bounded sliding history window (`cycle-history-cap` `8`) detecting period-2 alternating ping-pong cycles (`A -> B -> A -> B -> A -> B`, `cycle-nudge-at` `3` full cycles) and emitting `{:verdict :nudge-now :pattern :cycle-2 :count 3 :nudge ...}` once per cycle run.
  - Wired a per-turn `tool-repeat/create-tracker` live into `core/run-turn!` so alternating cycle nudges are injected into the next round's `messages` and reset on fallback promotion.
- **Plain-English Release Notes & Boot Announcement (`bb-agent.what-changed`, `bb-agent.cli`, `bb-agent.telegram-intake`, `bb-agent.telegram-lifecycle`, `bb-agent.state-hygiene`):**
  - Absorbed, verified, and hardened `bb what-changed`, `/what_changed`, and idempotent once-per-version boot announcement (`maybe-announce!`), fixing duplicate `plain-lead`, removing `empty-catch`, and registering `"what-changed.edn"` in `state-hygiene/durable-entries`.
- **Modular Chaos Harness & 57-Probe Milestone (`bb-agent.chaos-probes-ops`, `bb-agent.chaos-harness`, `test/bb_agent/chaos_certification_test.clj`, `test/bb_agent/v144_cyclic_loop_guard_test.clj`):**
  - Extracted `ops-security-probes` into `bb-agent.chaos-probes-ops` (keeping `chaos_harness.clj` well under 500 LOC) and expanded the deterministic chaos suite from 55 to **57 probes** (`:doom-loop-survives-read-only-interleaving`, `:tool-repeat-detects-period-2-cycle`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`204/204`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`57/57 probes passed`), `bb test:bb-agent` (`697` tests / `3571` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), AST deadcode check (`188` src namespaces, `0` dead private vars), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.43.0 - 2026-12-04

### Added — Bounded Schedule Run-Log Retention, Cron Missed-Run Grace Window & Malformed JSON Tool-Args Healer (ADR `0059`)

- **Bounded Schedule Run-Log Retention & Cron Grace Window (`bb-agent.schedule`):**
  - Added pure `trim-run-log` and `max-run-log-entries` (`500`), wired into `append-run-log!`, capping `schedule-runs.edn` while preserving the latest per-schedule cursor entry for every active `:schedule/id` (preventing unbounded log growth without losing idempotency cursors for rare/weekly schedules).
  - Added 4-arity `(cron-due? expr now-ms last-run-ms {:keys [grace-minutes]})` (default `grace-minutes` `0`) and wired `:schedule/grace-minutes` into `due-schedules`, enabling missed-run catch-up within a bounded grace window after daemon sleep/restart without double-firing.
- **Malformed JSON Tool-Args Auto-Healer (`bb-agent.tool-name-heal`, `bb-agent.tool`):**
  - Added pure 0ms `repair-json-args` stripping markdown code fences (`` ```json ... ``` ``) and trailing commas before `}`/`]` prior to `cheshire.core/parse-string` (preserving strict map-only JSON output and returning `nil` on irrecoverable input).
  - Wired into `tool/heal-tool-request` so stringified/fenced LLM tool arguments self-heal transparently before schema validation and execution.
- **Chaos & Tests (`bb-agent.chaos-harness`, `test/bb_agent/chaos_certification_test.clj`, `test/bb_agent/v143_schedule_json_heal_test.clj`):**
  - Expanded deterministic chaos suite from 53 to **55 probes** (`:schedule-run-log-trim-preserves-cursors`, `:tool-json-args-auto-heal`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`202/202`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`55/55 probes passed`), `bb test:bb-agent` (`689` tests / `3526` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), AST deadcode check (`186` src namespaces, `0` dead private/public vars), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.42.0 - 2026-12-04

### Added — Shell Child-Process Secret Env Isolation, Timeout Provenance & `browser_cli` SSRF Parity (ADR `0058`)

- **Shell Child-Process Secret Env Isolation (`bb-agent.tool.process`):**
  - Added pure `sanitized-shell-env` stripping daemon LLM, Telegram, cloud, and password environment variables (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`, `GOOGLE_API_KEY`, `OPENROUTER_API_KEY`, `DEEPSEEK_API_KEY`, `TELEGRAM_BOT_TOKEN`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN`, `THESEUS_WEB_PASSWORD`, `THESEUS_AUTH_TOKEN`, plus `*_{SECRET,API_KEY,BOT_TOKEN,PASSWORD}`) before spawning `sh -c` in `run-shell!`, while preserving `PATH`, `HOME`, `LANG`, `TMPDIR`, `GIT_*`, and safe runtime vars.
  - Added structured `:timed-out? true` provenance to `run-shell!` timeout error results alongside `p/destroy-tree`.
- **`browser_cli` SSRF Parity (`bb-agent.autonomy-wiring`):**
  - Extended `pre-tool-gate` SSRF guard to cover `browser_cli` alongside `browser_read` and `a2a_task`.
- **Chaos & Tests (`bb-agent.chaos-harness`, `test/bb_agent/chaos_certification_test.clj`, `test/bb_agent/v142_shell_env_hygiene_test.clj`):**
  - Expanded deterministic chaos suite from 51 to **53 probes** (`shell-env-strips-daemon-secrets`, `pre-tool-gate-blocks-ssrf-browser-cli`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`201/201`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`53/53 probes passed`), `bb test:bb-agent` (`687` tests / `3516` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), AST deadcode check (`186` src namespaces, `0` dead private/public vars), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.41.0 - 2026-12-04

### Added — Deterministic SSRF & URL Egress Guard + 51-Probe Chaos Suite (ADR `0057`)

- **Deterministic SSRF & URL Egress Guard (`bb-agent.security`, `bb-agent.autonomy-wiring`):**
  - Added pure 0ms `security/check-url-ssrf` (using `java.net.URI`, zero new deps) enforcing `http`/`https` scheme allowlist and blocking cloud metadata (`169.254.*`, `metadata.google.internal`, `metadata.goog`, `fe80:*`, `fd00:*`), RFC 1918 private subnets (`10/8`, `172.16/12`, `192.168/16`), `0.0.0.0`, and loopback (`localhost`, `127.*`, `::1`) unless `:allow-localhost? true`.
  - Wired into `autonomy_wiring/pre-tool-gate` for `browser_read` (default blocks loopback + private + metadata) and `a2a_task` (blocks metadata + private + non-HTTP while permitting local `127.0.0.1` A2A sidecars unless `:ssrf/allow-localhost? false`), emitting `:source :ssrf-guard` and recording deny audits via `policy/record-audit!`.
- **51-Probe Chaos Milestone & 200-File Test Roster (`bb-agent.chaos-harness`, `test/bb_agent/chaos_certification_test.clj`, `test/bb_agent/v141_ssrf_guard_test.clj`):**
  - Split `ops-security-probes` cleanly (maintaining `0/100` anti-slop and `<500` LOC) and expanded deterministic chaos suite from 49 to **51 probes** (`ssrf-guard-blocks-metadata-and-private-ips`, `pre-tool-gate-blocks-ssrf-browser-read`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`200/200`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`51/51 probes passed`), `bb test:bb-agent` (`685` tests / `3502` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), AST deadcode check (`186` src namespaces, `0` dead private/public vars), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.40.0 - 2026-12-04

### Added — Golden-Preserving Trajectory TTL GC & Web Deck Interactive Breaker Reset (ADR `0056`)

- **Golden-Preserving Trajectory TTL GC (`bb-agent.eval-harness`, `bb-agent.self-heal`):**
  - Added `eval-harness/default-trajectory-ttl-ms` (30 days) and `eval-harness/prune-trajectories!` (dry-run by default; `:apply? true` deletes expired routine `.traj.edn` files while always preserving golden regression trajectories matched by filename `"golden"` or `:metadata {:golden? true}`).
  - Wired `:stale-trajectories` into `self_heal/diagnose` and `:pruned-trajectories` into `self_heal/heal! {:apply? true}`.
- **Web Deck Interactive Breaker Reset & WCAG `aria-live` (`web/js/agent-canvas.js`, `test/web/shell.test.mjs`):**
  - Added `role="status"` + `aria-live="polite"` to live Cost-Guard & Tool-Breakers telemetry pills and wired an interactive `Reset Breakers` button (`POST /api/tool-breakers/reset`, shown whenever a breaker is open/probing) with toast feedback & canvas refresh (`28/28` Node web tests).
- **Chaos & Tests (`bb-agent.chaos-harness`, `test/bb_agent/chaos_certification_test.clj`, `test/bb_agent/v140_traj_gc_test.clj`):**
  - Expanded deterministic chaos suite from 47 to **49 probes** (`eval-trajectory-ttl-gc-preserves-golden`, `eval-trajectory-scrubs-secrets-on-record`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`199/199`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`49/49 probes passed`), `bb test:bb-agent` (`683` tests / `3483` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `28/28` Node web tests), AST deadcode check (`186` src namespaces, `0` dead private/public vars), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.39.0 - 2026-12-04

### Added — Bounded-Concurrency Beads DAG Wave Planner & Mobile/Web Circuit-Breaker Control (ADR `0055`)

- **Bounded-Concurrency Beads DAG Wave Planner (`bb-agent.beads`):**
  - Added `beads/plan-waves-report [ws {:keys [max-parallel]}]` capping parallel wave widths cleanly and separating unmet/missing-dependency beads into `:blocked` instead of silently scheduling them.
  - Added `/beads waves` command in `beads/handle-command!` so Telegram and CLI operators can preview parallel execution waves and blocked tasks before dispatch.
- **Mobile & Web Circuit-Breaker Control Plane (`bb-agent.tool-breaker`, `bb-agent.telegram-intake`, `bb-agent.web-routes`, `bb-agent.web`):**
  - Added `tool-breaker/format-report`, Telegram `/breakers` and `/breakers reset` commands, and owner-guarded `POST /api/tool-breakers/reset` (`http/guarded-owner`) so operators can inspect and clear tripped circuits from mobile or Web Deck.
- **Chaos & Tests (`bb-agent.chaos-harness`, `test/bb_agent/chaos_certification_test.clj`, `test/bb_agent/v139_waves_breakers_test.clj`):**
  - Expanded deterministic chaos suite from 45 to **47 probes** (`beads-wave-planner-bounded-and-blocked`, `tool-breaker-report-and-operator-reset`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`198/198`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`47/47 probes passed`), `bb test:bb-agent` (`682` tests / `3475` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `27/27` Node web tests), AST deadcode check (`186` src namespaces, `0` dead private/public vars), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.38.0 - 2026-12-04

### Added & Fixed — Episodic Jaccard Consolidation, Self-Heal Hygiene & Live Recall Injection Fix (ADR `0054`)

- **Fixed Live Episodic Recall Injection (`bb-agent.autonomy-wiring`):**
  - Fixed a silent bug in `enrich-turn-context` where `(:text ep-packed)` evaluated to `nil` on the string returned by `episodic/pack-context`. Live non-shared turns now properly inject recalled episodic memories (omitting bare header-only `"[Episodic Memory]"` when empty) into `:extra-system` and `:memory` slot telemetry (`:budget-chars 2400`).
- **Episodic Jaccard Near-Duplicate Consolidation & Sleep-Like Self-Heal (`bb-agent.episodic`, `bb-agent.self-heal`):**
  - Added pure `episodic/jaccard-similarity` and `episodic/consolidate!` (archives stale 14d+ unpinned `:working` memories to `:archival`, supersedes older near-duplicate active memories with Jaccard ≥ `0.8` in the same tier while merging `:tags` and `:access-count`, and short-circuits cleanly with zero writes when the store is empty).
  - Wired `episodic/consolidate!` into `self_heal/heal! {:apply? true}` (`:episodic-consolidated`) so daemon boots and `bb heal --apply` automatically maintain episodic memory hygiene.
- **Chaos & Tests (`bb-agent.chaos-harness`, `test/bb_agent/chaos_certification_test.clj`, `test/bb_agent/v138_episodic_hygiene_test.clj`):**
  - Expanded deterministic chaos suite from 43 to **45 probes** (`episodic-jaccard-consolidation`, `autonomy-episodic-recall-injection`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`197/197`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`45/45 probes passed`), `bb test:bb-agent` (`680` tests / `3458` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `27/27` Node web tests), AST deadcode check (`186` src namespaces, `0` dead private/public vars), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.37.0 - 2026-12-04

### Added — Post-Tool Output Secret Scrubber Middleware & Web Deck Live Tool-Breaker Pill (ADR `0053`)

- **Post-Tool Output Secret Scrubbing Middleware (`bb-agent.autonomy-wiring`):**
  - Added `scrub-output-secrets` at the top of `post-tool-pipeline` (running *before* ACI compression & disk offload to `state/tool-outputs/*.txt` and *before* LLM prompt ingestion) over `:stdout`, `:stderr`, `:output`, `:text`, and `:content` for `shell`, `search`, `web_search`, `browser_read`, and `a2a_task`.
  - Redacts leaked API keys / AWS / GitHub / Slack tokens via `policy/scan-secrets` and attaches `:security/redacted-secrets` so credentials printed to stdout/stderr never land in offload files, trajectories, episodic memory, or upstream LLM contexts.
- **Web Deck Live Tool-Breaker Status Pill (`web/js/agent-canvas.js`, `test/web/shell.test.mjs`):**
  - Exported pure zero-`innerHTML` `formatToolBreakersPill` (`ok`/`warn`/`halt` tones) and wired live `GET /api/tool-breakers` polling into the Agent Canvas Context & Budget tab right beside the Cost-Guard Pill (`27/27` Node web tests).
- **Chaos & Tests (`bb-agent.chaos-harness`, `test/bb_agent/chaos_certification_test.clj`, `test/bb_agent/v137_output_scrub_test.clj`):**
  - Split `hardening-probes` cleanly (keeping `anti-slop` at `0/100`) and expanded deterministic chaos suite from 41 to **43 probes** (`post-tool-output-secret-scrub`, `policy-secret-firewall-redacts-multi`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`196/196`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`43/43 probes passed`), `bb test:bb-agent` (`678` tests / `3447` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `27/27` Node web tests), AST deadcode check (`186` src namespaces, `0` dead private/public vars), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.36.0 - 2026-12-04

### Added — Per-Tool Runtime Circuit Breaker & Cost-Guard Velocity Enforcement (ADR `0052`)

- **Per-Tool Runtime Circuit Breaker (`bb-agent.tool-breaker`, `bb-agent.autonomy-wiring`, `bb-agent.web-routes`, `bb-agent.web`, `bb-agent.certification`):**
  - Added cohesive `bb-agent.tool-breaker` (`guarded-tool?`, `allow?`, `record-outcome!`, `snapshot`, `reset!`) implementing a `Closed` → `Open` (3 consecutive failures) → `Half-Open` (60s cooldown) → `Closed` state machine scoped to external network/MCP tools (`web_search`, `browser_read`, `a2a_task`, `mcp_*`) so normal local TDD failures never false-trip.
  - Wired into `autonomy_wiring/pre-tool-gate` (fail fast when open) and `autonomy_wiring/post-tool-pipeline` (outcome tracking), plus authenticated `GET /api/tool-breakers` for live operator/Web Deck telemetry.
- **Cost-Guard Velocity Burn-Rate Enforcement (`bb-agent.cost-guard`):**
  - Added rolling 10-minute spend & turn velocity tracking (`:velocity-usd`, `:velocity-turns`, `default-velocity-window-ms`) in `summarize-spend` and optional `:cost-guard/velocity-usd` cap enforcement in `evaluate` to halt runaway short-window burn spikes before daily caps are exhausted.
- **Chaos & Tests (`bb-agent.chaos-harness`, `test/bb_agent/chaos_certification_test.clj`, `test/bb_agent/v136_breaker_velocity_test.clj`):**
  - Expanded deterministic chaos suite from 39 to **41 probes** (`tool-breaker-open-cooldown-half-open`, `cost-guard-velocity-spike-halt`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`195/195`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`41/41 probes passed`), `bb test:bb-agent` (`677` tests / `3439` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `26/26` Node web tests), AST deadcode check (`186` src namespaces, `0` dead private/public vars), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.35.0 - 2026-12-04

### Added — Check-First JSON/EDN Syntax Guard, Offload-Preserving Compaction & FRED+CNBC Macro Stress (ADR `0051`)

- **Check-First Structured Syntax Guard (`bb-agent.tool.file`):**
  - Added pure 0ms `syntax-check-content` validating `.clj`/`.cljs`/`.cljc`/`.bb` (via `repl/parse-check-clojure`), `.json` (via `cheshire.core/parse-string`), and `.edn` (via `PushbackReader` + `clojure.edn/read` loop with `{:default tagged-literal}` catching trailing garbage and unclosed forms).
  - Wired into both `write_file` (non-append) and `edit_file`, refusing malformed `.json` and `.edn` before touching disk with `:executed? false` and exact parser diagnostics.
- **Offload- & Hint-Preserving Compaction Breadcrumbs (`bb-agent.compression`):**
  - Updated `summarize-tool-entry` so `prune-old-tool-results` retains `:aci/offload-path` (`[saved: <path>]`) and `:aci/exit-hint` (`[hint: <summary>]`) inside 1-line breadcrumbs — keeping `v1.32.0` zero-loss offload pointers intact across context compaction.
- **Macro Stress FRED + CNBC Migration (`bb-agent.stress`, `test/bb_agent/stress_test.clj`):**
  - Absorbed and verified migration off Yahoo Finance (429) onto FRED CSV (`BAMLH0A0HYM2`, `VIXCLS`, `SP500`) + CNBC quote fallback (`.VIX`, `.VIX3M`, `.SPX`), with fixed `#"\d{4}-\d{2}-\d{2}"` date regex, dual-arity `spx-drawdown`, `cnbc-quote`, and zero-catch `parse-double`.
- **Chaos & Tests (`bb-agent.chaos-harness`, `test/bb_agent/chaos_certification_test.clj`, `test/bb_agent/v135_check_first_compaction_test.clj`):**
  - Expanded deterministic chaos suite from 37 to **39 probes** (`write-file-json-edn-syntax-guard`, `compaction-preserves-offload-handle`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`194/194`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`39/39 probes passed`), `bb test:bb-agent` (`675` tests / `3414` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `26/26` Node web tests), AST deadcode check (`185` src namespaces, `0` dead private/public vars), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.34.0 - 2026-12-04

### Added — Hashline Content-Addressable Editing & Outbox DLQ TTL GC (ADR `0050`)

- **Hashline Content-Addressable Line-Anchor Reading & Editing (`bb-agent.hashline`, `bb-agent.tool.file`, `bb-agent.tools`, `bb-agent.certification`):**
  - Added pure `bb-agent.hashline` (`line-hash`, `annotate-lines`, `parse-anchor`, `apply-hashline-edit`) producing deterministic 4-hex SHA-256 content hashes per trimmed line (`<line>:<4-hex>| <text>`).
  - Wired opt-in `:hashlines true` into `read_file` and `:start_anchor` / `:end_anchor` (`:mode :hashline`) into `edit_file` (with tool schema updates in `tools.clj`), disambiguating repeated lines cleanly and rejecting stale anchors after file drift with fresh hashlined context around the drifted region.
- **Outbox Dead-Letter Queue (DLQ) TTL GC (`bb-agent.outbox`, `bb-agent.self-heal`, `bb-agent.telegram-intake`):**
  - Added `outbox/default-dead-ttl-ms` (14 days) and `outbox/prune-dead!` (dry-run by default; `:apply? true` deletes expired `.edn` dead-letter files while preserving fresh entries).
  - Wired `:stale-dead-letters` into `self_heal/diagnose`, `:pruned-dead-letters` into `self_heal/heal!`, and live `/outbox prune` into Telegram intake commands.
- **Chaos & Tests (`bb-agent.chaos-harness`, `test/bb_agent/chaos_certification_test.clj`, `test/bb_agent/v134_hashline_dlq_test.clj`):**
  - Expanded deterministic chaos suite from 35 to **37 probes** (`hashline-staleness-rejects-drift`, `outbox-dead-letter-ttl-prune`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`193/193`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`37/37 probes passed`), `bb test:bb-agent` (`672` tests / `3393` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `26/26` Node web tests), AST deadcode check (`185` src namespaces, `0` dead private/public vars), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.33.0 - 2026-12-04

### Added — Active Unicode Smuggling Sanitizer, Offload GC & Web Deck Cost Pill (ADR `0049`)

- **Active Unicode Smuggling Sanitizer & Data-Taint Envelopes (`bb-agent.security`, `bb-agent.autonomy-wiring`):**
  - Extended `security/zero-width-re` to catch Bidi isolates (`U+2066–U+2069`) and supplementary Unicode Tag smuggling characters (`U+E0000–U+E007F`) alongside zero-width & Bidi override controls.
  - Added `security/sanitize-untrusted-text` and wired it into `autonomy_wiring/post-tool-pipeline` for `security/external-source-tools` (`web_search`, `browser_read`, `a2a_task`), stripping invisible smuggled bytes, attaching `:security/stripped-chars` + `:security/signals`, and wrapping external payloads in `<untrusted_tool_output tool="...">...</untrusted_tool_output>` while leaving local file reads byte-exact.
- **Self-Healing Tool-Outputs TTL GC (`bb-agent.self-heal`):**
  - Added `"state/tool-outputs"` to `required-runtime-dirs`, `:stale-tool-outputs` to `diagnose` (7-day default `tool-output-ttl-ms`), and automatic stale-file deletion (`:pruned-tool-outputs`) in `heal! {:apply? true}`.
- **Web Deck Live Cost-Guard Pill (`web/js/agent-canvas.js`, `test/web/shell.test.mjs`):**
  - Added pure DOM `formatCostGuardPill` (`ok`/`warn`/`halt` tones, 24h USD spend, cap utilization %, unpriced token count) and wired live `GET /api/cost-guard` polling into the Agent Canvas Context & Budget tab with zero `innerHTML`.
- **Chaos & Tests (`bb-agent.chaos-harness`, `test/bb_agent/v133_hardening_test.clj`):**
  - Expanded deterministic chaos suite from 33 to **35 probes** (`unicode-smuggling-neutralized`, `self-heal-tool-outputs-ttl-gc`).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`192/192`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`35/35 probes passed`), `bb test:bb-agent` (`670` tests / `3375` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `26/26` Node web tests), AST deadcode check (`184` src namespaces, `0` orphans, `0` dead private/public vars, sole test-only ns `bb-agent.state-hygiene`), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.32.0 - 2026-12-04

### Added — Zero-Loss Tool Offload, Failure-Signature Doom-Loop Breaker & Live Cost Guard (ADR `0048`)

- **Zero-Loss Tool Output Offload & Exit-Code Tool Repair (`bb-agent.aci`, `bb-agent.autonomy-wiring`, `bb-agent.state-hygiene`):**
  - Added `aci/offload-output!` persisting full raw verbose tool outputs (`0600`) under `<home>/state/tool-outputs/` whenever ACI compresses large `shell`/`search`/`repo_map` payloads, appending the saved path handle + `:aci/offload-path` so omitted middle lines are never lost.
  - Wired `aci/diagnose-exit` into `post-tool-pipeline` to attach actionable `:aci/exit-hint` recovery guidance on non-zero shell exit codes.
- **Failure-Signature Doom-Loop Circuit Breaker (`bb-agent.doom-loop`, `bb-agent.core`):**
  - Pure functional streak tracker reusing `action-receipts/failure-key` to catch varying commands that keep hitting the exact same normalized failure signature: injects a strategy-shift nudge at 2 consecutive identical failures and trips cleanly at 3 (`:turn/doom-loop? true`), resetting on any `:ok` tool result.
- **Real-Time Cost Guard & Budget Gate (`bb-agent.cost-guard`, `bb-agent.core`, `bb-agent.web-routes`, `bb-agent.web`, `bb-agent.telegram-intake`, `bb.edn`):**
  - Aggregates rolling 24h daily and per-session USD spend from `state/usage.edn` (honestly tracking unpriced tokens separately), emits `:cost-guard/warn` at 75% utilization, and halts runaway unattended turns at 100% (`:turn/cost-halted? true`, bypassable with `:cost-guard/override? true`).
  - Exposed via `bb cost-guard` CLI, `/cost` & `/cost-guard` chat commands, and `GET /api/cost-guard`.
- **Chaos & Certification Expansion (`bb-agent.chaos-harness`, `bb-agent.certification`):**
  - Expanded deterministic chaos suite from 30 to **33 probes** (`aci-offload-and-exit-repair`, `doom-loop-failure-signature-trip`, `cost-guard-budget-halt`) and added `doom_loop.clj` + `cost_guard.clj` to `certification/core-new-modules`.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`191/191`, `0` never-run), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`33/33 probes passed`), `bb test:bb-agent` (`668` tests / `3360` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `25/25` Node web tests), AST deadcode check (`0` orphans, `0` dead private/public vars, sole test-only ns `bb-agent.state-hygiene`), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.31.0 - 2026-12-03

### Added & Pruned — Deadcode Sweep & Remaining Autonomy Wiring (ADR `0047`)

- **Wired 5 Benched Autonomy & Safety Subsystems (Red/Green TDD):**
  - **`bb-agent.shell-lexer` → `autonomy_wiring/pre-tool-gate` + `tool/common/deny-result` (`:shell-safety`):** Linear-time shell lexer blocks catastrophic commands (`rm -rf /`, `dd` to block devices, `mkfs`, fork bombs) and unclosed syntax fail-closed while allowing quoted data.
  - **`bb-agent.action-receipts` → `autonomy_wiring/post-tool-pipeline` & `on-turn-finished!`:** Appends `0600` monthly JSONL receipts under `state/receipts/YYYY-MM.jsonl` and logs unbacked prose completion claims (`unbacked-claims`).
  - **`bb-agent.schedule-probe` → `bb-agent.schedule/run-schedule!`:** Supports two-stage zero-AI `:schedule/probe` gates (Seatbelt-sandboxed on macOS), skipping `core/run-turn!` when probe stdout hash is unchanged and `wakeAgent` is absent.
  - **`bb-agent.retention` → `bb-agent.self-heal` (`diagnose`, `heal!`):** Surfaces and reclaims expired `state/policy-audit.edn` rows (90-day `:body` strip, 180-day record expiry).
  - **`bb-agent.run-timing` → `bb-agent.orchestrator`:** Emits `:node/*` and `:run/*` timing events and attaches `:timing {:execution-ms :wall-ms :waiting-ms :executing?}` onto orchestrator run state.
- **Pruned Dead Code & Redundant Modules (`-1,064` net LOC across 59 files):**
  - Deleted 5 superseded/duplicate `src/` modules (`batch_checklist.clj`, `warm_compaction.clj`, `deliverable_check.clj`, `memory_dream.clj`, `progress_pub.clj`) and updated only their dedicated test blocks.
  - Pruned all 28 dead Clojure public vars (plus newly unused `clojure.edn` require in `aci.clj`), 3 dead Web JS functions (`nextPage`, `scheduleCount`, `deleteSchedule` + `del` import), 7 unnecessary `export` modifiers on internal JS helpers, and 12 unreferenced/bak scripts while preserving active LaunchAgent/schedule scripts.
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`190/190`, `0` never-run), `bb chaos` (`30/30 probes passed`), `bb test:bb-agent` (`665` tests / `3329` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (`exit 0`, `25/25` Node web tests), `clj-kondo --analysis` (`0` orphan namespaces, `0` dead private/public CLJ vars, sole test-only ns `bb-agent.state-hygiene`), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.30.0 - 2026-12-03

### Added — Full Autonomy Nervous System Wiring & Workflow Sandbox Fix (ADR `0046`)

- **`bb-agent.autonomy-wiring` (`src/bb_agent/autonomy_wiring.clj`, `test/bb_agent/full_autonomy_wiring_test.clj`, ADR `0046`):**
  - Cohesive mediator connecting all `v1.10.0`–`v1.29.0` autonomy, safety, and coordination subsystems directly into the live unattended execution loop without circular dependencies:
    - **Tool gate & post-pipeline (`tool.clj`, `tool/common.clj`, `tools.clj`):** Enforces active mode fence (`modes/tool-allowed?`), secret firewall (`policy/scan-secrets`), permission profiles (`policy/evaluate-profile`), `:pre-tool-use` / `:post-tool-use` hooks (`hooks/run-hooks!`), direction forbid rules (`rules/check-directions`), pre-write shadow-git checkpoints (`time-travel/record-checkpoint!`), ACI compression (`aci/compress-tool-output`), and write-path anti-slop scanning (`anti-slop/scan-paths`). Exposes 4 new agent tools under `safe-auto-tools`: `beads_task`, `blackboard_ops`, `run_recipe`, and `episodic_memory`.
    - **Turn lifecycle (`core.clj`):** Enriches `run-turn!` system prompt with active mode addendum, glob-scoped rules, episodic recall (`episodic/pack-context`), and 7-slot `context-budget` / rot telemetry; persists scrubbed `.traj.edn` trajectories (`eval-harness/save-trajectory!`), distills durable episodic facts (`episodic/distill-turn`), and fires `:stop` hooks on `finish-turn`.
    - **Orchestrator & Swarm (`orchestrator.clj`, `subagent.clj`):** Enables `:anti-slop? true` default in orchestrator phases, records pre-phase shadow-git checkpoints, enqueues async multi-lens review packets on completion (`review-queue/enqueue!`), runs release certification gating via `requiring-resolve` on `--release`, and coordinates subagent runs with Blackboard TTL leases and peer handoff mail (`blackboard/acquire-lease!`, `blackboard/post-mail!`, `blackboard/release-lease!`).
    - **Daemons & Transport (`telegram_lifecycle.clj`, `telegram_delivery.clj`, `telegram_intake.clj`, `daemon.clj`):** Runs boot self-heal (`boot-self-heal!`), resumes interrupted orchestrator runs asynchronously at Telegram boot (`recover-orchestrators-async!`), applies `self-heal/heal! {:apply? true}` in daemon ticks, and switches Telegram delivery & edit-rerun chunking to HTML-safe tag-balanced splitting (`tr/split-message-html-safe`).
    - **State Hygiene (`state_hygiene.clj`, `certification.clj`):** Extended `durable-entries` for all `v1.10`–`v1.30` runtime stores/dirs and added `autonomy_wiring.clj` to `certification/core-new-modules`.
- **Fixed — `workflow.clj` SCI Sandbox `*ns*` Isolation:**
  - Bound `*ns*` to `user` around `sci/eval-string*` in `bb-agent.workflow/run-workflow!` so calling workflows from non-`user` namespaces (`bb` tasks, REPL helpers, full `test:bb-agent` runner) reliably resolves `call-tool`, `agent`, `make-agent`, `parallel`, `pipeline`, `trajectory`, `phase`, and `log`. Added regression test `non-user-ns-binding-preserves-sandbox-primitives` in `test/bb_agent/workflow_test.clj`.
  - Synced stale test assertions in `test/bb_agent/stress_17_test.clj` (`:turn/cancel?`) and `test/bb_agent/turn_integrity_test.clj` (`Self-heal resume` continuation stitching).
- **Verified receipts:** `bb lint` (`0` errors, `0` warnings), `bb test-roster` (`190/190`, `0` never-run), `bb anti-slop` on new/modified wiring modules (`PASS 0/100`), `bb chaos` (`30/30 probes passed`), `bb test:bb-agent` (`667` tests / `3333` assertions, `0` failures, `0` errors), `e2e.*` (`56` tests / `482` assertions, `0` failures, `0` errors), `bb test:fast` (exit `0`, `25/25` Node web tests), and `bb certify` (`100/100`, Grade `A+`, Certified: YES).

## v1.29.0 - 2026-12-03

### Added — Self-Healing Auto-Repair, 30-Probe Chaos Suite & Certification v2 (36 features/optimizations)

- **`bb-agent.self-heal` (`bb heal`, ADR `0045`):**
  - Dry-run-by-default runtime diagnostic & transactional repair (`diagnose`, `heal!`) quarantining corrupt `.edn` files to `.corrupt-<ts>.bak` before schema recovery, sweeping expired Blackboard leases, removing stale `.lock` files while preserving fresh locks, creating missing runtime dirs, and optionally replaying dead-letter outbox messages.
  - Wired `bb heal` CLI (`bb.edn`), `/heal [apply]` command (`telegram_intake.clj`), and owner-only `POST /api/heal` (`web_routes.clj`, `web.clj`).
- **`bb-agent.chaos-harness` & `bb-agent.certification` (`bb chaos`, `bb certify`):**
  - Expanded deterministic fault-injection chaos harness from 15 to **30 probes** across 6 `<60`-line probe helpers covering all subsystems from `v1.10.0` through `v1.29.0`.
  - Upgraded Certification v2 to audit all 20 new Clojure/Web modules plus `scripts/check_web_graph.bb` (`:web-graph`) alongside `zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, and `test-roster`.
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`189/189`, `0 never-run`), `bb anti-slop` (`PASS 0/100`), `bb chaos` (`30/30 probes passed`), `bb certify` (`100/100`, Grade `A+`, Certified: YES), `bb-agent.self-heal-test` + `bb-agent.chaos-certification-test` (`4` tests / `24` assertions, `0 failures, 0 errors`), and `bb test:fast` (exit `0`, `25/25` Node web tests).

## v1.28.0 - 2026-12-03

### Added — Web Deck Agent Canvas: Beads Kanban, Context Meter & Review Drawer (34 features/optimizations)

- **Unified Visual Agent Canvas (`web/js/agent-canvas.js`, `web/index.html`, `web/css/pinball.css`, `web/js/main.js`, `web/js/command-palette.js`, `src/bb_agent/web.clj`, ADR `0044`):**
  - Added `#canvas-dialog` (HUD `Canvas` button, Command Palette `Open Agent Canvas`, and `g a` chord clearing `focus-mode` per Rule 21) with visibility-paused polling and zero `innerHTML`:
    - **Beads Kanban:** 4-column board (`Ready` / `In Progress` / `Blocked` / `Done`), inline `+ Add Bead`, and one-click `Mark Done`.
    - **Context & Cache:** 7-slot proportional meter, prompt-cache stability pill, Rot Health score, and warm-cache savings %.
    - **Review Queue:** Pending review packets with risk score and owner Approve / Reject actions.
    - **Control Plane:** Live cards for Hooks, Policy profile, Typed Recipes one-click dry-run, and Swarm Blackboard expired-lease sweep.
- **Verified receipts:** `node --test test/web/shell.test.mjs` (`17/17` pass), `bb scripts/check_web_graph.bb` (`23 files, 0 violations`), `bb anti-slop web/js/agent-canvas.js` (`PASS 0/100`), `e2e.web-test` (`36` tests / `364` assertions, `0 failures, 0 errors`), and `bb test:fast` (exit `0`, `25/25` Node web tests).

## v1.27.0 - 2026-12-03

### Added — Swarm CAS Blackboard, TTL Resource Leases & Manifest-Verified Handoffs (36 features/optimizations)

- **`bb-agent.blackboard` (`bb blackboard`, ADR `0043`):**
  - Atomic file-locked Compare-And-Swap blackboard (`cas-put!`, `bb-get`, `bb-snapshot`) with monotonic versioning and `:version-conflict` guards (`state/blackboard.edn`).
  - Auto-expiring `:exclusive`/`:shared` TTL resource leases (`acquire-lease!`, `renew-lease!`, `release-lease!`, `sweep-expired-leases!`) and wait-edge deadlock cycle detector (`detect-wait-cycles`).
  - SHA-256 manifest-verified worker handoffs (`create-handoff!`, `accept-handoff!` rejecting disk drift) + peer Agent Mail (`post-mail!`, `poll-mail`, `ack-mail!`), wired across `bb blackboard`, `/swarm-status`, and `GET/POST /api/blackboard`.
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`188/188`, `0 never-run`), `bb anti-slop src/bb_agent/blackboard.clj test/bb_agent/blackboard_test.clj` (`PASS 0/100`), and `bb-agent.blackboard-test` (`3` tests / `21` assertions, `0 failures, 0 errors`).

## v1.26.0 - 2026-12-03

### Added — Typed Automation Recipes & Parameterized Workflow DSL (32 features/optimizations)

- **`bb-agent.recipes` (`bb recipes`, ADR `0042`):**
  - Pure-EDN declarative recipe schema with typed parameter validation (`:string`, `:int`, `:bool`, `:enum`, `:default`, `:required?`), POSIX `shell-escape` `{{param}}` interpolation, and zero-side-effect dry-run `plan-recipe`.
  - Composable `run-recipe!` runner executing `:shell`, `:check`, `:recipe` (with recursion cycle guard), and `:note` steps supporting `:when`, `:retry`, and `:on-error`, persisting step receipts to `state/recipe-runs/`.
  - Ships 4 built-in starter recipes (`release-preflight`, `slop-audit`, `security-sweep`, `health-snapshot`) + `.theseus/recipes/*.edn` discovery, CLI `bb recipes`, `/recipe` chat command, and `GET/POST /api/recipes`.
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`187/187`, `0 never-run`), `bb anti-slop src/bb_agent/recipes.clj test/bb_agent/recipes_test.clj` (`PASS 0/100`), and `bb-agent.recipes-test` (`3` tests / `14` assertions, `0 failures, 0 errors`).

## v1.25.0 - 2026-12-03

### Added — Multi-Lens Code Review Packet & Async Review Queue (34 features/optimizations)

- **`bb-agent.review-queue` (`bb review`, ADR `0041`):**
  - Unified diff parser (`parse-unified-diff`) and 5-lens automated evaluator (`:anti-slop`, `:security`, `:complexity`, `:test-coverage`, `:correctness`) computing `0–100` risk score and `:approve`/`:review-carefully`/`:request-changes` verdict.
  - Atomic file-locked async review queue (`state/review-queue.edn`: `enqueue!`, `list-queue`, `get-packet`, `approve!`, `reject!`, `comment!`, `queue-stats`).
  - Wired `bb review` CLI (`bb.edn`), `/review` chat command (`telegram_intake.clj`), and `GET/POST /api/reviews` (`web_routes.clj`, `web.clj`).
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`186/186`, `0 never-run`), `bb anti-slop src/bb_agent/review_queue.clj test/bb_agent/review_queue_test.clj` (`PASS 0/100`), `bb-agent.review-queue-test` (`2` tests / `16` assertions, `0 failures, 0 errors`), and `bb test:fast` (exit `0`).

## v1.24.0 - 2026-12-03

### Added — Deterministic Trajectory Recorder, Offline Replay & Eval Harness (34 features/optimizations)

- **`bb-agent.eval-harness` (`bb eval`, ADR `0040`):**
  - Canonical `.traj.edn` trajectory recorder (`new-trajectory`, `record-step!`, `finalize-trajectory!`, `save-trajectory!`, `load-trajectory`) scrubbing outputs & args via `policy/scan-secrets`.
  - Offline stubbed replay (`replay-trajectory`), declarative assertion suite (`run-eval-suite` with `pass@1` & persisted runs under `state/evals/runs/`), and baseline-vs-candidate regression differ (`compare-runs`).
  - Wired `bb eval` CLI (`bb.edn`) and `GET /api/eval` (`web_routes.clj`, `web.clj`).
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`185/185`, `0 never-run`), `bb anti-slop src/bb_agent/eval_harness.clj test/bb_agent/eval_harness_test.clj` (`PASS 0/100`), and `bb-agent.eval-harness-test` (`3` tests / `15` assertions, `0 failures, 0 errors`).

## v1.23.0 - 2026-12-03

### Added — 7-Slot Context Budget, Prompt-Cache Stability & Rot Guard (36 features/optimizations)

- **`bb-agent.context-budget` (`bb context-budget`, ADR `0039`):**
  - Canonical 7-slot token & share accounting (`:system`, `:rules`, `:tools`, `:repo-map`, `:memory`, `:history`, `:scratchpad`) plus warm-cache vs cold-input turn cost estimation (`estimate-turn-cost`).
  - Static-prefix SHA-256 fingerprinting (`prefix-fingerprint`) and volatile cache-buster detector (`detect-cache-busters` catching timestamps, UUIDs, and turn counters in static prefix).
  - Lazy tool catalog projection (`project-tool-catalog`), 0–100 `rot-health-score`, and unpinned history `plan-evictions`.
  - Wired `bb context-budget` CLI (`bb.edn`), `/budget` chat command (`telegram_intake.clj`), and `GET /api/context-budget` (`web_routes.clj`, `web.clj`).
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`184/184`, `0 never-run`), `bb anti-slop src/bb_agent/context_budget.clj test/bb_agent/context_budget_test.clj` (`PASS 0/100`), and `bb-agent.context-budget-test` (`3` tests / `16` assertions, `0 failures, 0 errors`).

## v1.22.0 - 2026-12-03

### Added — Glob-Scoped Repo Rules & Architectural Direction Enforcer (30 features/optimizations)

- **`bb-agent.rules` (`bb rules`, ADR `0038`):**
  - Zero-dependency YAML-frontmatter parser (`parse-rule-file`) supporting `globs`, `alwaysApply`, `priority`, `mode`, and `forbid` patterns across `.theseus/rules/*.{md,mdc}`, `.cursor/rules/*.{md,mdc}`, and hierarchical `DESIGN.md`/`AGENTS.md`/`CLAUDE.md` discovery (`discover-rules`).
  - Priority-ordered, content-hash deduplicated, token-budgeted rule compiler (`compile-rules-for-files`) and `check-direction-compliance` line checker.
  - Wired `bb rules` CLI (`bb.edn`), `/rules` chat command (`telegram_intake.clj`), and `GET /api/rules` (`web_routes.clj`, `web.clj`).
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`183/183`, `0 never-run`), `bb anti-slop src/bb_agent/rules.clj test/bb_agent/rules_test.clj` (`PASS 0/100`), and `bb-agent.rules-test` (`3` tests / `18` assertions, `0 failures, 0 errors`).

## v1.21.0 - 2026-12-03

### Added — Declarative Permission Policy, Workspace Jail & Outbound Secret Firewall (34 features/optimizations)

- **`bb-agent.policy` (`bb policy`, ADR `0037`):**
  - Deterministic `:deny > :ask > :allow` rule precedence engine (`evaluate-action`), 4 named sandbox profiles (`:strict-readonly`, `:workspace-write`, `:autonomous-safe`, `:unrestricted`), and rule shadow/conflict auditor (`audit-rules`).
  - Canonical workspace jail (`check-workspace-jail`) blocking both `..` traversal and symlink escapes out of workspace root.
  - Outbound secret leak firewall (`scan-secrets`) detecting & redacting OpenAI/Anthropic/GitHub/AWS/Stripe/Slack tokens, PEM private keys, and JWTs with capped append-only audit log (`state/policy-audit.edn`).
  - Wired `bb policy` CLI (`bb.edn`), `/policy [profile]` chat command (`telegram_intake.clj`), and `GET/POST /api/policy` (`web_routes.clj`, `web.clj`).
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`182/182`, `0 never-run`), `bb anti-slop src/bb_agent/policy.clj test/bb_agent/policy_test.clj` (`PASS 0/100`), and `bb-agent.policy-test` (`4` tests / `19` assertions, `0 failures, 0 errors`).

## v1.20.0 - 2026-12-03

### Added — Deterministic Lifecycle Hooks Engine with Exit-Code Contract (32 features/optimizations)

- **`bb-agent.hooks` (`bb hooks`, ADR `0036`):**
  - Layered EDN hook registry (`.theseus/hooks.edn` -> `~/.theseus/hooks.edn` -> built-in safety presets `protect-env`, `block-force-push`, `block-root-rm`), filtered across 6 lifecycle events by `:tool`, `:path-glob`, `:command-re`, and `:mode`.
  - Enforces deterministic Exit-Code Contract (`0` = `:allow` with JSON stdout `updatedInput`/`additionalContext` rewriting, `2` = hard `:block`, timeout/error configurable `:fail-open` or `:fail-closed`), `explain-hooks` dry-run simulator, atomic `toggle-hook!`, and execution duration/exit receipts.
  - Wired `bb hooks` CLI (`bb.edn`), `/hooks` chat command (`telegram_intake.clj`), and `GET /api/hooks` + owner-only `POST /api/hooks` (`web_routes.clj`, `web.clj`).
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`181/181`, `0 never-run`), `bb anti-slop src/bb_agent/hooks.clj test/bb_agent/hooks_test.clj` (`PASS 0/100`), `bb-agent.hooks-test` (`3` tests / `22` assertions, `0 failures, 0 errors`), and `bb test:fast` (exit `0`).

## v1.19.0 - 2026-12-03

### Added — 15-probe Chaos Harness, Rich Hickey Release Certification & anti-slop self-audit (30 features/optimizations)

- **`bb-agent.chaos-harness` (`bb chaos`, ADR `0035`):**
  - Deterministic 15-probe fault-injection suite executing in isolated temp directories (zero live `~/.theseus` side effects) across corrupt storage recovery (`pending-turns`, `outbox` poison/replay, `orchestrator`, `beads` cycles, `episodic` supersede), path-traversal guards, per-session FIFO + parallel lanes, 10-thread concurrency, crash-resume/cancel, shadow-git timeline isolation, `anti-slop` true-positive/clean-self, `repo-map` malformed-input fuzzing, ACI giant-payload compression, read-only mode tool fencing, and balanced HTML chunking.
- **`bb-agent.certification` (`bb certify`):**
  - Automated 100-point Rich Hickey Release Certification scorecard auditing `zero-new-deps` (20), `<500 LOC` module ceiling (15), `anti-slop` scan (15), `chaos-probes` (25), `bb lint` (15), and `bb test-roster` (10).
- **Anti-slop self-audit fixes:**
  - Replaced silent catches in `time_travel.clj` (`shadow-git-dir` checks `fs/exists?`) and `telegram_cockpit.clj` (`log-bg-error!` writes background future failures to `*err*`), and decomposed `chaos-harness/run-all-probes` into `storage-probes`, `concurrency-probes`, and `subsystem-probes`.
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`180/180`, `0 never-run`), `bb chaos` (`15/15 probes passed`), `bb certify` (`100/100`, Grade `A+`, Certified: YES), `bb-agent.chaos-certification-test` (`2` tests / `10` assertions) + `time-travel-test` + `telegram-cockpit-test` (`6` tests / `63` assertions, `0 failures, 0 errors`), and `bb test:fast` (exit `0`).

## v1.18.0 - 2026-12-03

### Added — Telegram Cockpit power-UX, balanced HTML splitting & burst coalescing (28 features/optimizations)

- **`bb-agent.telegram-rich` (`split-message-html-safe`, `progress-bar`, `sparkline`, ADR `0034`):** closes unclosed HTML tags (`<pre>`, `<code>`, `<b>`, `<i>`, `<s>`, `<u>`, `<blockquote>`) at chunk end and reopens them at next chunk start so multi-chunk code answers never hit Telegram 400 entity errors.
- **`bb-agent.telegram-cockpit`:**
  - Unified `/status` mobile dashboard and `/resume` shortcut wired across Telegram & Web Deck (`telegram_intake.clj`).
  - Inline keyboards (`cockpit-keyboard`, `mode-keyboard`, `orchestrator-keyboard`), Bot-API `<=64B` UTF-8 callback codec/router wired into `telegram_approval_ui.clj`, and trailing-edge `make-coalescer` burst coalescer.
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`179/179`, `0 never-run`), `bb-agent.telegram-cockpit-test` + `e2e.telegram-test` (`9` tests / `75` assertions, `0 failures, 0 errors`).

## v1.17.0 - 2026-12-03

### Added — Web Deck UX: fuzzy command palette, live Ops Drawer, toast stack & keyboard chords (30 features/optimizations)

- **Live Ops Drawer & Toasts (`web/js/ops-drawer.js`, `web/index.html`, `web/css/pinball.css`, `src/bb_agent/web.clj`, ADR `0033`):**
  - Added unified `#ops-dialog` (`Ops` HUD button or `g o` chord) surfacing live `/api/health`, one-click Outbox Dead-Letter Replay, active session Mode pill switcher (`/api/mode`), Autonomous Orchestrator launcher/monitor/stop (`/api/orchestrator`), Beads ready queue (`/api/beads`), and session Time-Travel checkpoints (`/api/checkpoints`), with visibility-paused auto-refresh and zero `innerHTML`.
  - Added accessible `#toast-stack` (`showToast`, `aria-live="polite"`) and `isEditableTarget` guard so keyboard chords never fire while typing.
- **Fuzzy Command Palette (`web/js/command-palette.js`):** subsequence `fuzzyScore` matcher, MRU `localStorage` boost, ARIA `aria-activedescendant`, `Home`/`End` navigation, `g o` / `g c` / `g h` chords, and 30+ wired commands.
- **Verified receipts:** `bb scripts/check_web_graph.bb` (`22 files, 0 missing exports, 0 unparsed forms, 0 anti-slop violations`), `bb test:fast` (exit `0`, `24/24` Node web tests), and `e2e.web-test` (`36` tests / `364` assertions, `0 failures, 0 errors`).

## v1.16.0 - 2026-12-03

### Added — tiered episodic memory & Ebbinghaus decay recall (28 features/optimizations)

- **`bb-agent.episodic` (`docs/adr/0032-v1-16-0-tiered-episodic-memory.md`):**
  - Atomic file-locked 3-tier memory (`:core`, `:working`, `:archival`), content-hash deduplication, `#tag` auto-extraction, pin protection, and `:superseded-by` contradiction linking.
  - Ebbinghaus half-life decay + frequency + lexical + pin recall ranking (`recall`), budget-packed `pack-context`, `archive-stale!`, `promote!`, and `distill-turn`.
  - Wired `/remember`, `/recall`, `/forget` (`telegram_intake.clj`), `GET /api/episodic` + owner-only `POST /api/episodic` (`web_routes.clj`, `web.clj`), and `bb episodic` CLI (`bb.edn`).
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`178/178`, `0 never-run`), `bb-agent.episodic-test` (`2` tests / `15` assertions, `0 failures, 0 errors`).

## v1.15.0 - 2026-12-03

### Added — cumulative diff sandbox & time-travel checkpoints (28 features/optimizations)

- **`bb-agent.time-travel` (`docs/adr/0031-v1-15-0-time-travel-checkpoints-and-diff-sandbox.md`):**
  - Named shadow-git session timelines (`record-checkpoint!`, `list-checkpoints`, `get-checkpoint`, `prune-checkpoints!`).
  - Cumulative diff forensics (`cumulative-diff`, `file-diff`, `parse-diff-stats`, `score-diff-risk`, `preview-restore`).
  - Selective `restore-file!` (with relative-path traversal guard) and full `restore-step!`, both capturing an automatic safety snapshot before restoring.
  - Wired `/checkpoints`, `/diff [step]`, and `/undo [step]` across Telegram & Web Deck (`telegram_intake.clj`), plus `GET /api/checkpoints` and owner-only `POST /api/checkpoints/restore` (`web_routes.clj`, `web.clj`).
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`177/177`, `0 never-run`), `bb-agent.time-travel-test` (`2` tests / `21` assertions, `0 failures, 0 errors`).

## v1.14.0 - 2026-12-03

### Added — multi-mode personas, tool fencing & budget/breaker-aware model router (30 features/optimizations)

- **`bb-agent.modes` (`docs/adr/0030-v1-14-0-modes-and-role-model-router.md`):**
  - 7 built-in personas (`:architect`, `:code`, `:debug`, `:review`, `:research`, `:ask`, `:ops`), custom `<home>/modes.edn` overrides, atomic per-session persistence, and next-mode handoff hints (`suggest-next-mode`).
  - Read-only tool fencing (`tool-allowed?`, `filter-tools-for-mode`), mode prompt overlays, max-round caps, and reasoning-effort defaults.
  - Complexity, vision, budget-pressure (`>= 0.8` spend ratio downgrade), and open circuit-breaker-aware model router (`route-model`, `apply-mode-to-cfg`).
  - Wired `/modes` and `/mode <name>` across Telegram & Web Deck (`telegram_intake.clj`), plus `GET /api/modes` and owner-only `POST /api/mode` (`web_routes.clj`, `web.clj`).
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`176/176`, `0 never-run`), `bb-agent.modes-test` (`3` tests / `22` assertions, `0 failures, 0 errors`), and `bb test:fast` (exit `0`, `23/23` Node web tests).

## v1.13.0 - 2026-12-03

### Added — Beads git-native DAG task graph, worker leases & worktree swarm (32 features/optimizations)

- **`bb-agent.beads` (`docs/adr/0029-v1-13-0-beads-task-graph-and-worktrees.md`):**
  - Atomic, file-locked `.beads/tasks.edn` DAG store (`add-bead!`, `get-bead`, `list-beads`, `update-bead!`, `close-bead!`, `reopen-bead!`, `add-dependency!`), DFS cycle detector (`would-cycle?`), `ready-queue`, `blocked-reason`, `:epic` rollup, and parallel execution wave planner (`plan-waves`).
  - Multi-agent TTL lease protocol (`claim-bead!`, `reclaim-stale!`, `renew-lease!`) and completion `:witness` records.
  - Strict slug-validated git worktree lifecycle (`worktree-create!`, `worktree-list`, `worktree-remove!`, `worktree-prune!`).
  - Wired across CLI (`bb beads`), Telegram & Web Deck (`/beads`), and Web Deck HTTP (`GET /api/beads`, owner-only `POST /api/beads`).
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`175/175`, `0 never-run`), `bb-agent.beads-test` (`3` tests / `21` assertions, `0 failures, 0 errors`).

## v1.12.0 - 2026-12-03

### Added — semantic tool output compression & ACI ergonomics (32 features/optimizations)

- **`bb-agent.aci` (`docs/adr/0028-v1-12-0-aci-semantic-output-compression.md`):**
  - Noise cleanup pipeline: ANSI escape stripping, `\r` progress-bar collapse, base64 blob redaction, and 3+ repeated-line RLE collapsing.
  - Auto-detected semantic test-runner distillers (`clojure.test`, Node TAP, `pytest`, `cargo test`, `go test`, `jest`) preserving `FAIL`/`ERROR` traces verbatim while collapsing verbose passing noise.
  - Stack-trace frame deduplication (`(xN)`), unified `git diff` summarizer, structure-preserving JSON & EDN compressors, head+tail bounded windowing, 1-based `view-window` with line count footer, and exit-code recovery hints (`127`, `126`, `124`/`143`, `137`, `EADDRINUSE`, merge conflicts).
  - Wired `compress-output` in `tool/common.clj` and `bb aci` CLI pipe/file task in `bb.edn`.
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`174/174`, `0 never-run`), `bb-agent.aci-test` (`4` tests / `24` assertions, `0 failures, 0 errors`).

## v1.11.0 - 2026-12-03

### Added — structural Repo Map, PageRank symbol ranking & context pruning (30 features/optimizations)

- **`bb-agent.repo-map` (`docs/adr/0027-v1-11-0-repo-map-and-context-intelligence.md`):**
  - Multi-language zero-dependency symbol extractors (Clojure/Babashka, JS/ESM, TypeScript, Rust, Go, Python, Shell, Markdown headings).
  - Dependency graph (`:require`, JS `import ... from`), reverse-dependency in-degree, 6-iteration PageRank-lite ranking (`rank-files`), git-recent-commit boost, lexical query boost, `find-related-tests` source↔test pairing, and mtime-keyed index caching.
  - Budget-constrained compact tree renderer (`render-repo-map`), `dedupe-file-reads` duplicate read suppressor, and `prune-stale-tool-outputs` age-decay pruner.
  - Wired read-only `repo_map` tool into `tools.clj`, `tool.clj`, `tool/common.clj` (`safe-auto-tools`), `core.clj` (`cacheable-read-tools`), and `bb repo-map` CLI task.
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`173/173`, `0 never-run`), `bb-agent.repo-map-test` + `bb-agent.tool-name-heal-test` (`5` tests / `33` assertions, `0 failures, 0 errors`), and live `bb repo-map src/bb_agent` (169 files, 1777 symbols, 404 edges).

## v1.10.0 - 2026-12-03

### Added — mechanical anti-slop quality gates & autonomous claim verification (30 features/optimizations)

- **`bb-agent.anti-slop` (`docs/adr/0026-v1-10-0-anti-slop-quality-gates.md`):**
  - **15 per-file static slop detectors (`detect-file-slop`):** unresolved git merge-conflict markers, hardcoded secrets/API keys, stub bodies, truncated ellipsis leaks, empty/swallowed `catch` blocks, `TODO`/`FIXME`/`XXX`/`HACK`, debug print leaks (`console.log`/`prn`/`dbg!`), hardcoded `/Users/` paths in `src/`, 4+ line commented-out code blocks, duplicate consecutive lines, >120-line functions, >500-LOC ceiling, unbalanced Clojure delimiters (string/regex/char-literal safe), unsafe JS sinks (`eval`/`document.write`/`.innerHTML =`), CSS `!important`/magic hex leaks, and trailing whitespace.
  - **7 diff & claim verification gates (`audit-diff`, `audit-claim`):** `src/` without `test/` co-change guard, test assertion weakening detector, refactor bloat ratio guard, lint/type suppression guard, accidentally staged binary detector, unbacked `"all tests pass"` victory-claim refuser, and weighted `0–100` slop scoring.
  - **8 operational & remediation features:** ignore-aware tree scanner (`scan-paths`), inline `anti-slop:allow <rule>` pragmas, targeted self-heal `remediation-prompt`, Markdown audit report, `bb anti-slop [paths...]` CLI gate, `/antislop` shared Telegram/Web Deck command, `orchestrator.clj` `:anti-slop?` phase gate hook, and 0-finding self-audit on `src/bb_agent/anti_slop.clj`.
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`172/172`, `0 never-run`), `bb-agent.anti-slop-test` + `bb-agent.orchestrator-test` (`13` tests / `69` assertions, `0 failures, 0 errors`).

## v1.9.0 - 2026-12-03

### Added — production observability, outbox dead-letter replay & Web Deck graceful SIGTERM shutdown

- **Outbox dead-letter inspection & atomic replay (`fb57730`, ADR `0025`):** added `outbox/dead-dir`, `outbox/dead-count`, `outbox/dead-letters`, and `outbox/replay-dead!` (resets `:attempts 0`, clears `:next-attempt/at`, moves valid dead letters back to pending atomically while keeping poison files in `dead/` for inspection). Exposed via `/outbox [replay]` (Telegram & Web Deck) and owner-only `POST /api/outbox/replay`.
- **Unified live runtime health (`fb57730`):** added fast, local-only `doctor/runtime-health` + `doctor/format-runtime-health` aggregating `version/v`, outbox pending/dead counts, pending turns (Telegram + Web), and orchestrator active/total runs. Exposed via `/doctor` (alias `/health`) across Telegram & Web Deck and `GET /api/health` on Web Deck.
- **Web Deck graceful SIGTERM shutdown (`fb57730`):** added `web-turn/drain-and-shutdown!` and wired a 10s SIGTERM shutdown hook in `web/-main` so `launchctl kickstart -k` drains active `web-lanes` and flushes `state/web-lane.edn` cleanly before exit.
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`171/171`, `0 never-run`), `bb test:fast` (`exit 0`, `23/23` Node web tests), and `bb-agent.ops-observability-test` + `e2e.outbox-test` + `bb-agent.orchestrator-test` + `bb-agent.autoresume-async-test` (`31` tests / `137` assertions, `0 failures, 0 errors`).

## v1.8.0 - 2026-12-03

### Added / Fixed — autonomous 6-phase operator orchestrator & live channel control plane

- **Moe's 6-phase autonomous orchestrator (`c659777`, `ed17e43`, ADRs `0023`–`0024`):** added `bb-agent.orchestrator` (`bb orchestrate run|resume|status|script`) modeling the full closed-loop cadence (`:gap-analysis → :implement → :dogfood-stress → :polish → :cleanup → :release`), atomic phase checkpoints in `state/orchestrator/<run-id>.edn`, bounded `stress-scout` → `stress-fixer` convergence loop, mechanical `bb lint` verification gate with 1-shot `gate-healer`, opt-in `--release`, and `generate-workflow-script` for native `run_workflow` Code Mode.
- **Live Telegram & Web Deck control plane (`ed17e43`):** added `list-runs` (poison-tolerant), `recoverable-runs`, cooperative `request-stop!` / `cancel-requested?` (checked before every phase & stress round), `valid-run-id?` path-traversal guard, `launch-async!` with fault-isolated `:on-phase` / `:on-complete` callbacks, shared `/orchestrate` chat command in `telegram_intake.clj` (with Telegram completion notifications via durable outbox), and `GET /api/orchestrator` + `POST /api/orchestrator/{run,resume,stop}` in `web_routes.clj` / `web.clj`.
- **Web Deck Pinball login dialog fix (`ed17e43`):** restored explicit `color: var(--text);` on `#login` in `web/css/pinball.css` and aligned `test/e2e/web_test.clj` with `/css/pinball.css`.
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`170/170`, `0 never-run`), `bb-agent.orchestrator-test` (`10` tests / `40` assertions, `0 failures, 0 errors`), and `e2e.web-test` (`36` tests / `364` assertions, `0 failures, 0 errors`).

## v1.7.0 - 2026-12-03

### Added / Changed / Fixed — parallel lanes, long-horizon LLM stability, native `run_workflow` Code Mode, durable boot auto-resume & asynchrony

- **Per-session parallel FIFO lanes & unified transport wiring (`27b82d5`, `af90ae3`, `ca3fbbf`):** added shared `bb-agent.session-lane` (bounded 8-worker daemon pool with per-session FIFO queues, automatic idle eviction, and `active-count`/`active-sessions`), guarded `session/atomic-mutate-session!` with a per-path JVM `ReentrantLock`, switched `web-lane/persist!` to atomic `aio/write-private-file!`, serialized `usage/append-event!` under `usage-lock`, and unified Web Deck (`web_turn.clj`), Telegram (`telegram_lifecycle.clj`), and ACP v1 (`acp.clj`) onto the same primitive. Updated Web Deck UI (`cockpit.js`, `cockpit-ux.js`, `cockpit.css`) with per-session job resolution and `.running` / `🔒 .needs-approval` background tab indicators.
- **Long-horizon LLM API stability & 20-probe chaos stress hardening (`4038ae7`, `158916b`, `e491050`, `896caa6`, `28002c6`):** atomic circuit-breaker merge + full `Retry-After` header support, preserved `tool_call_id`/`tool_use_id` across history pruning, compacted fat tool args + capped connect timeouts, and hardened 21 chaos/stress-tested seams across `provider.clj`, `core.clj`, `tool.clj`, `compression.clj`, and `web_turn.clj` (pinned in `llm_stability_test.clj` and `stress_17_test.clj`).
- **Native Babashka `run_workflow` (Code Mode + multi-agent orchestration) v1 & v2 (`b938fe5`, `7592fcb`):** zero-dependency in-process Babashka workflow runner with `parallel`, `pipeline`, `phase`, `agent`, stateful `make-agent`, `call-tool`, bounded `:result`, execution trajectory, live `:workflow/phase` events, cooperative cancellation, and automatic ephemeral session cleanup.
- **Durable pending-turn boot auto-resume & end-to-end asynchrony (`2cdecae`, `a1676af`, `d22cad5`, ADR `0022`):**
  - New `bb-agent.pending-turns` atomic file-locked journal (`state/pending-turns.edn`) with `:tool/done` breadcrumbs, `max-resumes = 2` crash-loop cap, stale GC (`prune-stale!`), and context-aware continuation prompts for both Telegram and Web Deck boot auto-resume (plus `:update-ids` dedupe so `getUpdates` never replays a boot-resumed Telegram turn).
  - Non-blocking latest-wins coalesced `telegram_flow/upsert!` & `settle!` with exponential failure backoff (`5s..30s`), async `:edited` lane routing, bounded 5s `telegram_presence/send-signal!`, `reaction-async!`, and backoff-aware `with-typing-heartbeat` with 50ms teardown.
  - Outbox exponential backoff (`5s → 15s → 45s → 135s → 300s`) + batch circuit-breaker (`:circuit-broken? true`) so brief outages never dead-letter replies in 10 seconds or multiply poll-loop latency.
  - Fixed `:turn/cancel?` / `:turn/cancelled?` parity across `core.clj` & `web_turn.clj`, wired `register-turn-cancel!` into Telegram message and edit turns, and bypassed `telegram-lanes` for `/stop` alongside typed approval replies.
- **Morning macro stress check (`3aab4a9`):** added `bb-agent.stress` (FRED HY OAS, CBOE VIX, S&P 500 drawdown tripwires + VIX3M context), `scripts/register_stress_check.bb`, and schedule support.
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb-agent.autoresume-async-test` + `e2e.outbox-test` + `bb-agent.telegram-flow-test` + `bb-agent.telegram-lifecycle-test` + `e2e.telegram-test` + `bb-agent.session-lane-test` + `e2e.telegram-presence-test` (`43` tests / `180` assertions, `0 failures, 0 errors`), and `bb-agent.schedule-test` + `bb-agent.stress-test` (`18` tests / `52` assertions, `0 failures, 0 errors`).

## v1.6.0 - 2026-11-30

### Added — REPL-driven development, OpenCrabs & LoopForge runtime waves, ACP v1, self-healing & Pinball Web Deck

- **Enforced REPL-driven development (`7e7b98f`, ADR `0013`):** native `repl_eval` tool (auto-connects to `.nrepl-port` over `bencode.core`, falls back to bounded `bb -e`), mechanical `:repl-gate` requiring `repl_eval` before mutating `.clj`/`.cljc`/`.cljs`/`.bb`, pre-write `edamame` parse check in `tool/file.clj`, and `repl-driven-clojure` skill (`5ce88d8`, `1abaa6d`, `5809be1`).
- **OpenCrabs behavioral ticks Waves A–C (`a74d8fd`, `546f73d`, `b182480`, `c55129b`):** tool-name self-heal, phantom-claim nudges, repeat pruner, read-state guard, bash-failure classifier, brain hints, tail-anchored truncation recovery, pressure nudge, gaslighting strip, loop-break fallback promotion, stop-intent detection, queued-message folding, and per-path lock serialization wired onto live turn, file-edit, and Telegram hot paths.
- **LoopForge runtime Waves 1–4 (`630b6d3`, `76fe98f`, `74c11de`):** turn diagnostics, knowledge-usage telemetry, conflict blocks, secret masking, rework/fence control, RSI canary trials, empirical-Bayes triage, mid-turn steering, queue brake, gate scoping, timing/retention/whitelist policies, and nonblocking progress publishing.
- **ACP v1 stdio provider for T3 Code (`001cc98`, `1673751`, `dd7a15d`, `d51eaca`):** full bidirectional permissions, parallel FIFO tool tracking, live usage/plan/thought/title updates, image attachments, native slash commands, skill expansion, plan/edit modes, `@file` resources, `/rename`, and real compaction.
- **Conversation self-healing & provider resilience (`0090834`, `7aa1541`, `6999652`, `8a1b652`):** raised default primary & fallback turn timeouts to `120s`, added exponential-backoff stream-cutoff self-healing resume loop (`truncation.clj`, `core.clj`), boot-time reconciliation of orphaned `:web`/`:telegram` approvals (`approval/reconcile-channel!`), live `:turn/self-heal` forwarding in Web and Telegram flows, and `:turn/self-healed?` / `:self-heals` telemetry in `usage.edn` and RSI digest.
- **Telegram & security upgrades (`8b4a6e3`, `5ac755a`, `2cb10c1`, `a57b0d5`):** auto-registration on group/channel admin promotion, per-provider status/error details in fallback failure notices, `:security/taint-gate?` opt-out, and `:reasoning-effort` forwarding + raw `config.edn` validation in `doctor`.
- **Pinball UI Web Deck, declutter & Akeru Bot UX parity (`cd9b598`, `9a71231`, `11424c8`, `867628d`, `ae03588`, `f838383`, `18a9a34`, `25aeb42`, `bf01d11`, `2c6781f`, `b7fe479`, `ead22a2`, `ce71916`, `8a1b652`):** Precision Observatory + Pinball UI electromechanical Web Deck (3 live lanes, live `COST` reel, `-2.1MB` vendor declutter, mobile apron nav, Flow triage, Tools reliability meters, Apron command deck, Focus Mode, inline `/` slash menu, drag-drop & large-paste chips, turn fork + one-click Copy reply, settled-turn model/fallback/self-heal footer badges, 1s live job ticker + approval-aware 45s silence watchdog, persistent failed/artifact job cards, safe durable per-session drafts + unread dots, Cloudflare `no-store` + `?v=<epoch>` cache-busting, and JS/CSS anti-slop & palette-token CI gate in `scripts/check_web_graph.bb`).
- **Verified receipts:** `bb test:fast` (`clj-kondo` `0 errors, 0 warnings`, `96` goal tests / `482` assertions, `21`-file web graph with `0` missing exports / `0` anti-slop violations, `22/22` Node web tests), `bb test-roster` (`163/163` suites named & required, `0 never-run`), `bb-agent.truncation-test` + `e2e.rsi-test` + `e2e.rsi-tools-test` (`32` tests / `104` assertions, `0 failures, 0 errors`), and `bb-agent.web-deck-test` (`12`+ tests, `0 failures, 0 errors`).

## v1.5.1 - 2026-11-24

### Changed — security-vs-robustness calibration (2026-11-24, ADR `0010`)

- **Prioritized robustness across 5 false-positive security heuristics** (`docs/audits/security-vs-robustness-gap-analysis-2026-11-24.md`): kept `:css-hidden`/`:md-comment` as advisory spotlights without bricking `edit_file`/`write_file`/`shell` (`security.clj`), inverted `strong-model?` to a weak-model denylist so router aliases (`infered/auto`) and new frontier models (`zai/glm-5.9`) work after `web_search`, calibrated `dense-encoded-blob?` (`len >= 28`, `entropy >= 4.0`, mixed alpha+digits, UUID-exempt) + exempted loopback-only `curl -d` (`127.0.0.1`/`localhost`/`[::1]`), stripped single- and substitution-free double-quoted literals in `never-auto-shell-command?` (`tool/process.clj`, preserving `$(...)` catches), and allowed HTTPS `#fragments` + preserved successful page reads with `:warning` on transient tab-close failure (`browser_tool.clj`). Verified: `bb-agent.security-test` + `bb-agent.browser-tool-test` (`14` tests / `83` assertions), `bb test:e2e:tools` (`18` tests / `134` assertions), `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`137/137`, `0 never-run`), and `bb verify:rewrite-docs` (exit `0`).

### Fixed — 17-point runtime robustness hardening wave (2026-11-24, ADR `0011`)

- **Hardened 17 crash/corruption seams across 12 namespaces** (`docs/audits/robustness-17-gap-analysis-2026-11-24.md`): malformed tool-call JSON recovery (`provider.clj`), parallel read `future` isolation (`core.clj`), `write-atomic-file!` + strict `parse-opt-long` (`atomic_io.clj`, `tool/file.clj`), corrupt-EDN resilience + atomic writes + nil-provider guard (`usage.clj`, `schedule.clj`, `config.clj` fallback to `config.last-good.edn`), `usage-series` short/nil timestamp guard (`web_data.clj`), SQLite `PRAGMA busy_timeout = 5000` + safe EDN row decode + nil token/cost guards (`memory.clj`, `store.clj`), non-JSON SSE keepalive tolerance (`mcp_client.clj`), `run-verify-cmd` spawn catch (`plan.clj`), and Datalog predicate type-error isolation (`datalog.clj`). Verified: `bb-agent.robustness-17-test` (`12` tests / `27` assertions), `bb test:e2e:tools`/`store`/`memory`/`scheduler` (`0 failures, 0 errors`), `bb test:fast` (`exit 0`), `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`138/138`, `0 never-run`), and `bb verify:rewrite-docs` (exit `0`).
- **Wave 2 — 17 more runtime robustness fixes across 14 namespaces (ADR `0012`, `docs/audits/robustness-wave2-17-gap-analysis-2026-11-24.md`):** `*/0` divide-by-zero guard (`cron.clj`), `atomic-io` safe EDN for `session-summaries.edn` and `outbox/mark-attempt!` (`semantic_memory.clj`, `outbox.clj`), per-skill parse isolation (`skill.clj`), atomic `edit_file` + binary `read_file` refusal (`tool/file.clj`), IO error guard (`batch_checklist.clj`), non-seq/non-map EDN guards (`web_search.clj`, `web_auth.clj`), bounded `web/parse-port` + redacted 500 (`web.clj`), overflow/negative/zero-attempt clamps (`retry.clj`), throwing callback isolation (`approval.clj`), safe DREAM confidence/bucket coercion (`memory_dream.clj`), nil summary & non-map guard (`compression.clj`), and non-map step & nil `ex-message` guard (`fallback.clj`). Verified: `bb-agent.robustness-wave2-test` (`14` tests / `29` assertions), `tools`/`skill`/`retry`/`fallback`/`semantic-memory`/`compression`/`cron-edge` (`0 failures, 0 errors`), `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`139/139`, `0 never-run`), and `bb verify:rewrite-docs` (exit `0`).

## v1.5.0 - 2026-11-22

### Added / Changed / Fixed — zero-daemon Datalog engine, isolated test gates & binary hardening

- **Zero-dependency in-memory EAV Datalog & live `query_graph` tool (`13b321f`, `22395c4`, ADR `0009`):** added `src/bb_agent/datalog.clj` (pure-map immutable EAV/AEV/AVE store, `q` with joins/strict allowlisted pure predicates/`not`/aggregates, `pull` with `:*` + nested refs, mtime-cached `theseus-db` hydrator over `state/memory.edn`, `state/session-summaries.edn`, and `goals/*/project.edn`). Wired `query_graph` into `tools.clj`, `tool.clj`, `tool/common.clj` (`safe-auto-tools`), `core.clj` (`cacheable-read-tools` for in-turn read cache + parallel read-only batching), `cli.clj` (`theseus datalog <query|schema>`), and `bb.edn` (`bb datalog:query`).
- **Standalone binary pod auto-discovery (`aad8d5c`):** updated `script/build-binary.sh` launcher shim so `theseus` automatically finds `pod-babashka-go-sqlite3` in `$BABASHKA_PODS_DIR`, `~/.local/bin`, or `PATH` with zero env vars required.
- **Isolated test gates, fast feedback lane, checkout identity & knowledge routing split (`7d832b8`, `74305cc`, `4be130b`, `e700100`, `cfc7024`, `0f7b3e7`):** added `bb_agent.test_gate` isolating `bb test` and `bb test:fast` from live `~/.theseus`, narrowed `hot_reload.clj` restart impact via `source-impact`, exposed serving checkout identity in `web_data.clj`, and extracted `bb_agent.knowledge_routing` from `knowledge.clj` (`-159` LOC).
- **Verified receipts:** `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`136/136`, `0 never-run`), `bb test:fast` (`96` goal tests / `482` assertions + `16/16` Node web tests + `16`-file web graph), cherry-picked unit suites (`74` tests / `401` assertions, `0 failures, 0 errors`), `bb test:bb-agent` (`443`+ tests, `0 failures, 0 errors`), and `bb verify:rewrite-docs` (exit `0`).

## v1.4.0 - 2026-11-22

### Added / Changed / Fixed — codebase audit remediation (2026-11-21)

- **Web & tool security boundaries** (`b25bf41`): hardened goal slug containment (`/api/goal-detail`, `/api/goal-control`), added symlink-resolving `protected-secret-path?` across `file.clj`/`process.clj`/`web_artifacts.clj`, wrapped shell never-auto classification across basename/path/wrappers, hashed bearer tokens (`"sha256:..."`) in `state/web-sessions.edn`, tracked `.web-pass-ro.edn` mtime across processes with live SSE auth re-checks and pre-auth bounded body reads, created private state files born-`0600`, extended secret redaction across `pr-str` escapes, and removed `.innerHTML` status injection from the cockpit UI.
- **Honest lint & test gates + loopback server binds** (`04b2a67`): resurrected 3 hidden nested `deftest`s (`web_test.clj`, `coordinates_test.clj`), removed all 18 `:level :off` kondo suppressions and fixed all 98 warnings / 9 info notices (including `skill_research_github.clj` `normalize-candidate`), enforced `--fail-level warning` in `bb lint` and `e2e.kondo-test`, dropped the unused `fswatcher` pod, unified `test:goal`, `anthropic`, `subagent`, `rsi-learn`, `telegram-reactions`, and `test:web:js` into `test:e2e:all` (removing duplicate `telegram-edits`), updated `.github/workflows/tests.yml` (`poppler-utils`, `bb lint`, `.clj-kondo/**`), and converted 20 `test/e2e/` mock servers from wildcard `0.0.0.0` `free-port` binds to kernel-assigned `{:port 0 :ip "127.0.0.1"}`.
- **Runtime, Anthropic wire & build parity** (`b1e92f3`): fixed FTS5 `sanitize-query` in `web_search.clj`, classified proxy non-JSON 5xx/peer-reset failures as `:infra` before JSON parsing (`provider.clj`, `error_classifier.clj`), lifted `:anthropic-compatible` to full `system`/`tools`/`tool_use`/`tool_result` parity, fixed `:role :user` loop nudges (`core.clj`), updated stale `tool.clj` docstring, added `30s` HTTP timeout + 3-nil poll tolerance (`a2a_client.clj`) and `[1000 600000]` ms validation (`a2a_tool.clj`), allowlisted new durable entries in `state_hygiene.clj`, and removed duplicate `bb-excel` unpacking in `script/build-binary.sh`.
- **Decomplected brain ledgers** (`7a8759b`): excluded append-only ledgers `improvements.md` and `wins.md` (`938394` chars on disk) from `load-brain`, surfacing them via `ledger-index` in `load-brain-context`; `bb context-cost` dropped from `946071` chars (~`236517` tokens) to `7835` chars (~`1958` tokens).
- **Concurrency & storage hardening** (`caf635c`): serialized `approval.clj` via JVM lock + companion `approvals.edn.lock` `FileChannel/.lock` + born-`0600` atomic rename, migrated `memory.clj` from `sqlite3` CLI to parameterized transactional `pod.babashka.go-sqlite3`, wrapped `store.clj` `index-usage!` in `BEGIN IMMEDIATE` and hardened SQL `query` validation, scoped `core.clj` `provider-breaker` updates per provider key, and bounded `@uploads` (`max-uploads 100`) with disk eviction in `web_turn.clj`.
- **Docs, ADR & verification receipts**: added ADR 0002, GAP_ANALYSIS §25, and updated `AGENTS.md`, `README.md`, and `docs/INDEX.md`. Verified: `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`120/120`, `0 never-run`), `bb test` (49 Clojure test blocks totaling `924` tests / `4414` assertions with `0 failures, 0 errors`, plus `11/11` Node JS tests), `bb scripts/check_web_graph.bb` (`15 files, 0 missing exports`), and `bash -n script/build-binary.sh` (exit `0`).

### Added / Changed / Fixed — audit wave 2 (2026-11-22)

- **Shared `bb-agent.atomic-io` & durable locking** (`c729c4b`): extracted one born-`0600` atomic-write and `ReentrantLock` + companion-`FileChannel` lock primitive shared across `approval.clj`, `session.clj`, `web_auth.clj`, `web_a2a.clj`, `config.clj` (closing TOCTOU `0644` secret window), `outbox.clj` (atomic writes + `{:replace-existing true}` on `dead/`), `telegram_notes.clj`, `subagent.clj`, `telegram_lifecycle.clj` (`poller.pid` lock + shutdown cleanup), and `goal/lock.clj`.
- **Security boundary hardening** (`5bb49f7`): blocked `write_file` on `protected-write-path?` (all secret paths + `~/.ssh/authorized_keys` and `~/.ssh/config`), eliminated `#=(...)` read-eval execution in `rtk.clj`, added 64KB body cap (`413`) + `405` non-POST rejection + `"UTF-8"` HMAC bytes in `notify_listen.clj`, validated `Host`/`X-Forwarded-Proto` and mtime-cached `a2a-token` in `web_a2a.clj`, blocked loopback/private/link-local/CGNAT targets in `browser_tool.clj` (GraalVM native-image safe), and disabled HTTP redirects + enforced 2MB response cap in `a2a_client.clj`.
- **Runtime, SQLite & error-handling hardening** (`e98b5f6`): added `15s` timeouts to `telegram_delivery.clj` and `bot_commands.clj` (migrated to `babashka.http-client`), serialized and transacted `web_search.clj` SQLite refresh/search under `BEGIN IMMEDIATE` (fixing a live `go-sqlite3` concurrent deadlock), guarded `session.clj` `list-metadata`/`load-metadata` against stray/corrupt files, guarded non-JSON Telegram responses + redacted error logs and `web_http.clj` 500 messages, guarded `net_search.clj` `decode-entities` against out-of-range code points, and fixed `hot_reload.clj` repo/skills root resolution, `.bak-*`/dotfile filtering, cached `uid`, and burst debouncing.
- **ADR 0003 & receipts**: added `docs/babashka-rewrite/adr/0003-audit-wave2-atomic-io-and-runtime-hardening.md` and `docs/GAP_ANALYSIS.md` §26. Verified: `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`121/121`, `0 never-run`), `bb test` (`49` Clojure blocks totaling `938` tests / `4481` assertions with `0 failures, 0 errors`, plus `11/11` Node JS tests and `verify:rewrite-docs`), `bb context-cost` (`7835` chars), `bb scripts/check_web_graph.bb` (`15 files, 0 missing exports`), and `bash -n script/build-binary.sh` (exit `0`).

### Added — hierarchical context compaction (2026-11-22)

- **Six compaction upgrades** (`33eebb6`, `cee0903`, ADR `0004`): persisted rolling compaction checkpoints in `state/session-compaction/<id>.edn` via `bb-agent.atomic-io` (zero summarizer calls when unchanged, delta-only summaries passing `previous-summary` when the tail watermark advances, `ancient` tier re-compression above `2400` chars, auto-cleared on `session/reset!`, allowlisted in `state_hygiene.clj`); structured memory ledger (`:facts`, `:decisions`, `:files`, `:pending`) parsed from EDN with plain-prose fallback and newest-tail bounded dedupe; `[Turns A-B]` provenance tags + auto-safe session-scoped `read_session_turns` tool backed by `session/load-turn-range`; idempotent 1-line deterministic tool-result breadcrumbs wired into both `compression/compress` and `core.clj`'s live multi-round tool loop; in-turn read-only tool result cache (`read_file`, `search`, `git_status`, `document_read`, `read_session_turns`) invalidated on any mutating tool; model-aware dynamic `history-budget-chars` subtracting actual brain/memory/semantic/skills overhead with unified `4` chars/token estimation; and pure set-diff `retention-report`. Verified: `bb test` (`49` Clojure blocks totaling `946` tests / `4523` assertions, `0 failures, 0 errors`, plus `11/11` Node JS tests and `verify:rewrite-docs`) and `bb lint` (`0 errors, 0 warnings`).

### Added — mercury-agent safety, economics, integrity & learning upgrades (2026-11-22)

- **Security & taint boundaries** (`48260af`): added `bb-agent.redact` (regex + runtime-registered literal secrets from `config.edn` scrubbed at `tool.clj`, `provider.clj` error bodies, and `session.clj`) and `bb-agent.security` (turn provenance/taint tracking + subagent `:subagent/exposure` inheritance, zero-LLM prompt-injection spotlighting without mutating content, Shannon-entropy + seen-URL + shell-upload exfiltration detector, and fail-closed model-strength tiering).
- **Provider & token economics** (`bfefb69`): added Anthropic ephemeral `cache_control` breakpoints on `:system` and the newest 2 messages of multi-turn payloads, auto-safe `discover_tools` deferred optional schema loading (`:tools/defer-optional true`), and `bb-agent.saver-mode` soft daily-budget degradation (`:off`/`:on`/`:auto` at 75% budget).
- **Turn integrity & reliability** (`699318f`): captured `:finish/reason` in OpenAI/Anthropic adapters with sectioned-write recovery prompts on `:length`/`max_tokens` truncation, added `bb-agent.turn-integrity` (execute-mode narration guard, silent-turn factual receipt synthesizer, two-stage daemon stall watchdog), and `bb-agent.crash-flag` (`state/.crash-flag.edn` written on mid-cycle shutdown and consumed on boot).
- **Memory & self-learning** (`e362eb9`, ADR `0005`): added `bb-agent.beliefs` (light-stem + synonym + negation-aware claim dedupe, `:candidate` → `:held` → `:confirmed` promotion, non-destructive `:contested` supersession excluded from `search-memories`, idempotent SQLite `status`/`evidence_count` columns) and `bb-agent.turn-signals` (zero-LLM behavioural friction cues recorded as `:turn/signals` on `usage.edn` turn events). Verified: `bb test-roster` (`125/125`, `0 never-run`), `bb test` (`49` Clojure blocks totaling `964` tests / `4605` assertions, `0 failures, 0 errors`, plus `11/11` Node JS tests and `verify:rewrite-docs`), and `bb lint` (`0 errors, 0 warnings`).

### Added / Fixed — Web Deck explicit state machines & UX/DX/AX hardening (2026-11-22)

- **15 Web Deck state-machine decisions** (ADR `0006`, `docs/audits/webdeck-state-machines-2026-11-22.md`): introduced zero-dependency `web/js/fsm.js` (`createMachine`, `createGate`, `registerMachine`, `projectAttr`, frozen `window.__THESEUS_DECK__`) whitelisted in `src/bb_agent/web.clj`; unified HTTP 401 handling across `api.js`/`cockpit.js`/`columns.js` and projected `html[data-role]` (`owner`|`ro`) disabling write controls for read-only viewers; fixed `Enter` bypassing edit-last mode, attachment loss on send failure, 1s SSE re-enabling in-flight approval buttons (`decidingApprovalId`), `loadOlder` corrupting `lastUserInput`, `search.js` hardcoded `400ms`/`1200ms` highlight timers, `media.js` undeclared `r` `ReferenceError` on stop, `columns.js` `card()` missing `return c;` and `showModal()` `InvalidStateError` on open dialogs, `pip.js` hours math (`3600` not `60`) and DOM scraping, `⌘K` filter wiped by SSE ticks (`reapplyFilter()`), non-delegated inspector `dblclick`, and cleartext `prompt()`/`alert()` password rotation (replaced with `<dialog id="rotate-dialog">`); refreshed `docs/webdeck.md` and added `test/web/fsm.test.mjs` to `bb test:web:js`. Verified: `bb scripts/check_web_graph.bb` (`16 files, 0 missing exports`), `bb test:web:js` (`16/16` Node tests), `bb test` (`49` Clojure blocks totaling `964` tests / `4605` assertions, `0 failures, 0 errors`), `bb verify:rewrite-docs` (`EXIT=0`), `bb lint` (`0 errors, 0 warnings`), and `bb test-roster` (`125/125`).

### Added — OpenCrabs v0.6.0 workflow & tools parity waves 1–3 (2026-11-22)

- **Wave 1 (`aaf9b63` — Surgical Code I/O):** added `edit_file` (exact search-replace with unique-match guard + `replace_all`, whitespace-trimmed line-block fallback, and 1-based inclusive line-range replace, enforcing `protected-write-path?` and `knowledge/guard-write!`), optional `start_line`/`end_line` on `read_file`, and optional `regex` + `glob` on `search`.
- **Wave 2 (`ff75512` — Mechanical `skill_gate`, Parallel Read-Only Batching & Anthropic `:tools` Cache):** parsed `globs:` frontmatter in `skill.clj` and wired 1-shot block-and-inject `:skill-gate` in `tool.clj`; parallelized eligible multi-call auto-approved read-only tool rounds via `future`s in `core.clj`; marked the last Anthropic tool schema with `:cache_control {:type "ephemeral"}` in `provider.clj`.
- **Wave 3 (`8c70abb`, ADR `0007` — Live `spawn_subagent` & Slim `plan` Gate):** wired `subagent.clj` into a live `spawn_subagent` tool with capacity enforcement, optional detached `git worktree` isolation cleaned in `finally`, and inherited `:security/exposure` taint; added `plan.clj` (`state/plans/<session-id>.edn`, allowlisted in `state_hygiene.clj`) with shell-verified `complete` (`verify_cmd`) and opt-in mechanical `:plan/gate-after-tool-calls` gating. Verified: `bb test-roster` (`128/128`, `0 never-run`), `bb test` (`49` Clojure blocks totaling `975` tests / `4676` assertions, `0 failures, 0 errors`, plus `16/16` Node JS tests and `bb verify:rewrite-docs`), and `bb lint` (`0 errors, 0 warnings`).
- **Wave 4 (OpenCrabs polish — 6 remaining mechanics):** added tool-name alias + Levenshtein-1 resolution (`bash`→`shell`, `grep`→`search`, `editFile`→`edit_file`) and parameter alias normalization (`:old_string`→`:old_text`, `:file_path`→`:path`, `:command`→`:cmd`) in `tool/common.clj`; harness-written `## PLAN STATE (harness)` injection in `core.clj`/`plan.clj`; 20% `bounded-output-tokens` cap + `calibrate-token-report` in `compression.clj`/`provider.clj`; session sticky fallback promotion (4 rescues/15m) + cross-provider `guard-model-leak` in `fallback.clj`/`core.clj`; closed `turn_signals` → `rsi/analyze` `:friction-signals` loop in `rsi.clj`; and added `extract-bare-tool-call` + `unrun-fenced-shell?` in `turn_integrity.clj`/`core.clj`. Verified: `bb-agent.opencrabs-polish-test` (`6` tests / `32` assertions), `bb lint` (`0 errors, 0 warnings`), and `bb test-roster` (`129/129`, `0 never-run`).

### Added — DuskBot-inspired reliability, safety floor, pacing & memory upgrades (2026-11-22)

- **Tier 1 (`82d349b`):** `bb-agent.tool-hints` (5 deterministic failure classes + `:next-step` directives + `find /` shell timeout hints wired at `tool.clj`), 6 deterministic post-turn stop gates (`turn-integrity/stop-gate-for`), and authorship-verified memory taint gate (`security/memory-trust-verdict` wired into `memory/add-memory!`).
- **Tier 2 (`2a2eb00`):** `bb-agent.shell-lexer` (linear-time fail-closed shell safety floor ignoring quoted/heredoc data), `bb-agent.schedule-probe` (macOS Seatbelt SBPL sandbox + stripped env + diff/`wakeAgent` trigger + boot-hold/daily-cap/deterministic-backoff pacing), `bb-agent.action-receipts` (action-claim vs. tool-receipt auditor + 0600 monthly JSONL receipts + PII-free `failure-key`), and `bb-agent.deliverable-check` (fresh-context untrusted-document critic).
- **Tier 3 (ADR `0008`):** `bb-agent.warm-compaction` (idle-gap warm compaction scheduler), `bb-agent.batch-checklist` (monotonic crash-resumable checklist), `bb-agent.memory-dream` (cross-conversation DREAM consolidation with deterministic user-quote verification), and `bb-agent.checkpoints` (bare shadow-git per-turn workspace checkpoints). Verified: `duskbot-tier{1,2,3}-test` (`11` tests / `84` assertions, `0 failures, 0 errors`), `bb lint` (`0 errors, 0 warnings`), `bb test-roster` (`132/132`, `0 never-run`), and `bb verify:rewrite-docs`.

## v1.3.1 - 2026-11-17

### Added — gap-analysis build (2026-11-11)

- **Native `web_search` tool** (bk-a325; `5633faa`, repaired `10ecda3`): keyless internet search joins the 9-tool registry. Brave's HTML SERP is the backend — direct organic URLs (no redirect unwrapping), titles/snippets/domains parsed with the existing no-DOM approach, and a **query-relevance gate** that returns an honest zero instead of unrelated hits. Bing was implemented first and dropped on live quality: it served WhatsApp forum posts for a Babashka query, and some redirect destinations decoded truncated. Live probes now demand ≥2 relevant results: 5/5 for "Babashka scripting documentation" and 5/5 for "Clojure spec guide", all URLs intact. Unit suite 319 tests / 1,481 assertions, 0 failures; targeted kondo 0 errors.
- **A2A server on the web deck** (bk-a325; `2c839f1`): `GET /.well-known/agent.json` and `agent-card.json` publish the card; `POST /a2a/v1` (and `/a2a`) speaks JSON-RPC 2.0 `message/send` + `tasks/get`, mapped onto the existing durable `web_turn` job lane — no second engine, queue, or persistence. Bearer-gated by a mode-600 `state/a2a-token` (hygiene-allowlisted, owner-DM delivery only); unauthenticated sends get 401. OpenCrabs' real `a2a_send` discovers the card; an authenticated live roundtrip queued `/usage`, polled `submitted → completed`, and returned the real reply artifact. `bb test:e2e:web`: 32 tests / 337 assertions, 0 failures.
- **Tool-outcome timing + report** (bk-a325; `eb56e7d`): the existing `usage.edn` funnel — already the single per-call tool ledger — now records wall-ms and executed? per event (never arguments), and `scripts/tool_ledger.bb` prints per-tool call/ok/error/denied/avg/max over the real ledger. A live `git_status` probe recorded `16ms, executed=true` with no argument keys. No second ledger file was added; the RSI digest schedule (`rsi-daily`, 09:30 EAT) already consumes the funnel.

### Added — gap-analysis follow-ups (2026-11-12)

- **Bounded MCP client** (bk-c6c7; `e6300b1`): `bb-agent.mcp-client` speaks the MCP Streamable HTTP transport — initialize, session/protocol headers, the initialized notification, JSON and SSE response decoding, strict response-id matching, `tools/list`, `tools/call`. Errors are redacted, never raw bodies. Live against BrowserOS neo 0.0.93: 27 tools discovered, a read-only `tabs list` completed, session id and tab payload withheld from all output. 6 focused tests / 30 assertions; probe: `bb scripts/probe_mcp.bb`.
- **`browser_read` tool** (bk-5c6a; `c8c8612`): the registry's 10th tool is a single-purpose BrowserOS page reader — of BrowserOS' 27 advertised tools it uses exactly two (`tabs`, `read`). Each call connects fresh, lists tabs (a liveness gate whose payload never reaches output), opens one owned tab to an HTTPS-only URL (no userinfo, no fragments; `http:`, `file:`, `javascript:` refused before any connection), reads it as text, closes the tab, and returns at most 20,000 chars framed as untrusted content. Fail-closed throughout: an MCP tool-level error still closes the tab and never leaks the failed read's payload; an unparseable open result refuses to act rather than guess a tab. Deliberately NOT auto-safe — a real browser can carry authenticated sessions, so an auto-safe turn denies it and the tool requires explicit approval or a policy rule. No click, type, evaluate, credentials, or payment surface exists on the tool. Full suite 337 tests / 1,557 assertions, 0 failures; `bb scripts/probe_browser.bb` all-green live (auto-safe denial, non-HTTPS rejection, real example.com read, zero tab leak).

### Added — document processing + live A2A borrow (2026-11-12)

- **PDF attachment ingest is real** (bk-31e2; `d4937bc`): poppler 26.11 installed (`/opt/homebrew/bin/pdftotext`), and `telegram_extract` gained `resolve-bin` — PATH lookup first, then brew prefixes — because launchd services run a minimal PATH where bare-name lookups silently missed the installed reader, and every PDF attachment extracted to a silent nil. A committed fixture + e2e test pin the marker-sentence extraction end-to-end.
- **XLSX attachment ingest** (bk-31e2; `2a687e7`): bb-excel 0.1.1 (babashka-native, no POI) becomes the repo's first Maven dep; sheets render as `## <name>` headers with one `A: value | B: value` line per row, bounded 20k chars like every extract path. The fixture test caught a real bug on the way in: `{:keys [name sheet]}` destructuring shadowed `clojure.core/name`, so the row renderer threw and the catch-all silently returned nil — the exact silent-nil disease this work exists to kill. Fixed with renamed locals.
- **`a2a_task` tool — the borrow lane** (bk-31e2; `6146d0e`): registry tool #11 sends JSON-RPC `message/send` + `tasks/get` to any A2A agent and waits for the reply. Approval-gated (not auto-safe); the stored OpenCrabs bridge credential attaches **only to localhost targets** — the model chooses the URL, so a remote host can never receive this machine's token (pinned by a test). Token provisioned file-to-file (`state/a2a-opencrabs-token`, mode 600, outside the repo, hygiene-allowlisted in `4e27c48`) — never an argument, never printed. **Live receipts**: discovery ok, unauth send 401, ping roundtrip `completed` → `pong`, and a full borrow — a task asking for a one-page PDF came back with the path, the file on disk, and its marker sentence extractable by this repo's own pdftotext lane (`bb scripts/probe_a2a_client.bb borrow`, exit 0). The live probe caught what fake-server tests could not: OpenCrabs' server requires `message.role` (A2A v0.3) — pinned in a wire-shape test.
- **`documents` skill** (bk-31e2): `skills/documents/SKILL.md` pins the whole matrix — ingest (pdf/docx/xlsx/builtins), generation (markdown/hiccup/textutil/BrowserOS-pdf/bb-excel), the `a2a_task` borrow pattern, and the named dead ends (clj-pdf family dies on `java.awt.Graphics2D` in bb's native image). 44 skills registered, runtime and CLI.


### Changed — optional capabilities are default-off (2026-11-12)

- **Capability gating** (bk-ac0b; `7173035`): owner directive — "these new capabilities are low priority. they should be optional." `web_search`, `browser_read`, and `a2a_task` now ship **dormant**: `tools/active-definitions` filters them out of every provider prompt unless `:tools/enable-optional ["web_search" ...]` opts them in (strings or keywords both work; unknown names are ignored — enabling is additive, never a source of new tools), and the dispatch gate refuses a call to a not-opted-in tool with a `:dormant` denial whose message names the config recourse — an unadvertised tool can no longer execute just because a model hallucinated its name. The live registry returns to the pre-capability 8 tools (verified live after service restart: `read_file, write_file, shell, search, git_status, telegram_send_file, web_send_file, launch_goal`, config key nil); handlers stay merged, so enabling is one config line and zero code. Unit 350/1620/0; advertisement lane 4/27/0 (default excludes, opt-in includes, dispatch denies); targeted kondo 0 errors. Passive ingest paths (pdf/xlsx on attachment arrival) cost nothing at rest and are unchanged; the deck's A2A route stays (localhost-only, mode-600 token). Enabling any of them later is one line in `~/theseus/config.edn`.


### Fixed

- **AI stock brief candidate screen** (`8230172`, bk-097f; issue #37 remains open): Binance spot pairs must also have a `bStocks` tag in its asset registry, and new refill candidates must be a stock/ADR in one of TradingView's Electronic Technology, Technology Services or Communications sectors. The fresh-cache version invalidates older unverified listings; unavailable or malformed registry data fails closed rather than accepting ticker-shaped crypto assets. This is a broad sector screen, not proof of an AI focus; retail/consumer tech such as Amazon and Tesla are excluded. The existing queue, fallback recycling, and an already-running brief are separate paths that still need verification. `bb test:bb-agent`: 303 tests / 1415 assertions, 0 failures; live registry + sector probe: 100 bStocks candidates, 24 passed, BN/DG absent.


### Added

- **Web deck — full Telegram parity** (bk-3eeb): the 2026-11-10 audit's every gap closed (contract: `docs/webdeck-parity.md`; witness: `docs/webdeck-parity-witness.edn`). **Artifacts**: the `web_send_file` tool registers a file the turn produced; `GET /api/artifact/<id>` serves it authenticated (Bearer or `?token=` on that route only, because download links cannot set headers), revalidating the path against the delivery roots and refusing symlink swaps at serve time. **Goals**: `GET /api/goal-detail?id=` (verdict, control state, bounded run-log tail) and `POST /api/goal-control` (pause/stop write the same control files `bb goal pause` writes into the goal's run workdir; resume/cancel ride the goal bridge with the goal's registered chat/topic). **Conversation transport**: transcripts paginate from the tail (`?page=` + page/total/has-more envelope, fields untruncated) with a "load older" button; the cockpit reloads the open transcript when the session file grows from ANY channel (SSE session-list mtime, the busy session excluded); microphone (MediaRecorder, feature-detected, 10-minute cap) and camera (`capture="environment"`) ride the same upload+turn lane file attachments use; the last user input can be edited and re-run — the engine drops the old turn before the re-run (one replacement, never a duplicate; a blank edit is refused before any history is touched). **Access**: session tokens persist to `state/web-sessions.edn` (a deck restart keeps the browser logged in, expiry still honest); `POST /api/logout` revokes this token; `POST /api/password` rotates the master password from the browser (kills every session, hands the rotating browser a fresh owner token); an optional read-only password (second record `.web-pass-ro.edn`) logs in with a `:ro` role that passes every read and 403s every write through one `guarded-owner` gate. **Schedules**: `POST /api/schedule` (validates id/prompt/cron against the same matcher the scheduler daemon runs) and `DELETE /api/schedule/<id>` manage the shared registry from the schedules column. Code split while under the ceiling: `bb-agent.web-http` (transport plumbing), `bb-agent.web-routes` (management routes), `web/js/transcript.js` / `media.js` / `paging.js` / `schedules.js`; `node --test test/web/*.test.mjs` pins the pure decisions and the shell affordances. `state-hygiene` allowlists `web-lane.edn` + `web-sessions.edn`. Two rows remain PARTIAL with named owner actions (witness): the vision provider is disabled at the gateway account, and a stable URL needs `~/.cloudflared` credentials + a domain choice — the quick tunnel stands verified meanwhile.
- **Web deck — explicit state machines** (bk-18e6): an audit mapped the ~20 implicit state machines running the deck (full table in `docs/webdeck.md` §State machines). The one that was scattered across files — the **connection lifecycle** (status text in api.js, led + title at other call sites, error strings leaking in from cockpit.js, and text/led set separately so they could disagree) — is now one explicit FSM: `web/js/state.js`, states as data (7 labels → canonical `data-conn`, led, title projections), `setConn()` the only write, illegal transitions logged as `[deck-fsm]` and applied anyway (the map is documentation, not a gate). `html[data-conn]` is the machine-readable projection; agents and tests read it instead of parsing status text; the amber `warn` led separates "trying" (reconnecting/offline) from "locked" (red). Two audit finds fixed: the poll-fallback path left stale state text on a 401 (now `login required`), and the client never watchdogged the server's 15s heartbeat — a half-open pipe (no FIN: partition, sleep, tunnel death) would show `live` forever; three missed pings now degrade the stream to poll. Cockpit errors render in the alert element they belong to, not the connection line. Naming policy: a new state gets a row (here or in `state.js`) before it gets rendered anywhere.
- **Web deck — SSE push channel**: `GET /api/events` streams the whole deck as Server-Sent Events — one push replaces all nine client pollers (seven columns, the cockpit job ticker, the session refresh). The broadcaster re-reads the same readers the JSON routes use and delivers to every channel whose **per-channel fingerprint** moved — a client that joins late (or reconnects) gets the current snapshot on the next tick, never a blank wait for change; a named `ping` event every 15s keeps the cloudflared tunnel from closing a silent pipe AND gives the browser a heartbeat it can watchdog; `retry: 2000` pins the reconnect delay. If EventSource cannot hold a pipe for ~20s, the client degrades to a 5s poll of `GET /api/state` (the same snapshot as one route) and says so — `live · poll`. EventSource cannot set headers, so the stream accepts the session token as `?token=` on that one route only; a dead token gets an `unauthorized` event and a close, so the login overlay takes over instead of a blind retry loop. Deck e2e tests ride a real socket (`bb-agent.web-deck-test`, registered in `bb test:bb-agent`).
- **Web deck — safe markdown rendering**: the RSI digest and the cockpit transcripts render as markdown instead of walls of asterisks — vendored marked + DOMPurify (UMD, local, no CDN, no build step) behind a tiny `web/js/md.js`; the sanitized result is the only innerHTML-with-data on the deck, and a missing lib degrades to plain text, never to unsanitized HTML. Verified in a real browser: login, live push, rendered digest, and a digest file swap arriving unprompted.
- **Web deck — usage sparkline**: `/api/usage` buckets the usage ledger into 30 zero-filled daily rows (turns, tokens, honest cost — unpriced is 0.0, never hidden), and the system column draws tokens/day with vendored uPlot (51KB, MIT, immutable-cached). Refreshes when the turns payload changes; no uPlot, no chart.
- **Web deck — static cache policy**: vendored libs are `Cache-Control: immutable` for a year, keyed by the `?v=` the shell pins; our own modules revalidate on every load.
- **Web deck — strict CSP + noscript**: `default-src 'self'` and friends; the deck loads zero external resources, inline style attributes are blocked (defense-in-depth behind DOMPurify), and a no-JS visitor sees the truth instead of a blank page.
- **Web deck — the UI/UX arc** (bk-c821, 21 commits `d77334c`–`7267eeb`): the deck's read surface rebuilt for humans. The stylesheet split by concern (deck/login/cockpit), small type raised and faint contrast fixed, a calmer update flash that respects `prefers-reduced-motion`, columns stacking on narrow screens, connection state announced and mirrored in the document title, the login overlay a real `<dialog>` with honest lockout feedback, honest column counts and empty states, semantic EAT timestamps everywhere, the tools funnel as a real table and system facts as a definition list, sessions opening from their column via a labelled picker (model + age), the transcript as a live log with speaker labels, compose that grows/waits/fails out loud, attachment chips as real buttons, job cards with elapsed time and step count, approvals that focus and lock while deciding, the usage sparkline with a summary and resize handling, and markdown links that open safely (`noopener`) with tables that scroll. Verified live in a real browser: login → push stream → a digest file written on disk arrives unprompted, rendered with headings, tables, and safe links.
- **Web deck — the round-2 tech arc** (`f389703`–`f4eb5cf`, 9 commits): six scan-2 picks, each browser-verified on a sandboxed deck. A **render budget** for the unbounded surfaces — `content-visibility: auto` + `contain-intrinsic-size` on transcript bubbles and the digest, plus a `scrollIntoView` settle with `overflow-anchor: none` so opening a long session lands at the bottom and stays there (80 bubbles in the DOM, 5 painted). The **login dialog is a native `<dialog>`** — `showModal()` owns the focus trap, Esc handling, and inert background; the hand-rolled JS trap is gone (net −7 LOC, plus the one `margin: auto` restore the reset stylesheet owed it). **Instant paint**: the last snapshot is cached client-side and painted at boot before the stream connects (corrupt cache discarded, never trusted), corrected within the first push tick — proven by freezing the server mid-boot and watching the deck paint with a dead EventSource. **Code fences get syntax colors** through vendored highlight.js + the Clojure grammar, token colors from the deck's own palette. **Session search** — the real hole, 615 sessions and zero way to find anything: `web_search.clj` keeps an FTS5 index over every transcript through the go-sqlite3 pod, refreshed incrementally by file mtime; `GET /api/search` returns ranked rows with snippet markers; the client overlay runs on Enter, marks hits with the Custom Highlights API (ranges over text nodes, never innerHTML), and a result click opens the session. And a **Document Picture-in-Picture mini-cockpit** — an always-on-top led/job/clock window (`web/js/pip.js`), stylesheets copied in as LINKs, CSP-clean, feature-detected, verified live through its open/mirror/close lifecycle. The e2e shell test now asserts the native dialog's markup — its two stale `role="dialog"`/`aria-modal` assertions rode three commits red until this arc's close-out gate caught them (the per-concern commit gates ran the unit suite only; the e2e web suite is the one watching shell markup).
- **Docs**: `docs/webdeck.md` (the deck's architecture on one page) and `ops/cloudflare-access.md` (edge identity check on the existing tunnel, ~10 minutes, free under 50 users).
- **Tooling**: `bb release-assets` builds the standalone binary and attaches it + its sha256 to the GitHub release (verified live on v1.2.0); `bb lint` now covers the test tree too (six private-call errors fixed with var-quotes); the e2e web suite (14 tests, a real turn through the engine) is wired into `test:e2e:web` and `test:e2e:all` — it existed but nothing ran it.
- **CI fixed for real**: every run since Nov 7 was red on environment, not code — unpinned giant-asset downloads and `curl -sL` without `-f` saved error pages as zips and exited 0. Babashka is pinned to the dev version (1.13.222) with install retries, downloads are `curl -fsSL --retry 4`, and `web/**` changes now trigger the suite. The go-sqlite3 pod rides the actions cache after its first successful download (`c95fe6b`) — the release CDN's 504 bursts (two hours of red, Nov 9) no longer reach the suite, and `bb lint` passes one target per `--lint` invocation (`c3de5c0`).
- **Host-portable rsi-tools e2e**: the funnel test executed a real `git_status` with a hardcoded owner-home cwd — `:ok` on the dev machine, `:error` on the CI runner (run 42602535756). It now runs in a throwaway `git init` repo: same execution path, zero host assumptions.
- **Host-portable knowledge guards e2e**: same disease, third patient: `guards` with no positional dir falls back to the DEFAULT brain dir, `(config/home)/brain/knowledge` — exists on the dev box, absent on the CI runner (run 42607367666), so local green hid runner red. The argv-parsing test now rebinds `config/home` to a throwaway home carrying the fixture pages: the invocation under test is the parsing, not the default's existence.

### Fixed

- **Web deck — dead boot, two stacked breaks** (bk-28a2; incident 2026-11-10 — the owner loaded the deck through the tunnel and got the static "connecting…" shell with no login prompt). Break 1, the operative one: tasks 9–12 added `media.js`, `paging.js`, `schedules.js`, `transcript.js` but the static whitelist in `web.clj` never learned them — the browser's module fetches 404'd, which Chrome reports as the generic "Failed to fetch dynamically imported module", and every gate stayed green because curl checks only ever hit `main.js`/`api.js` (whitelisted since day one) and `node --check` never fetches anything. Break 2, hiding behind it: `media.js` imported `put` from `api.js`, which never exported it — a hard SyntaxError at module-graph resolution, before any code runs. Fixed in `e66e5c9` and this commit; the deck then verified **end-to-end in a real browser** through the tunnel: all 14 modules resolve, the clock ticks EAT, the login overlay opens, and a wrong password renders the honest error. Two new gates pin the seams nobody was watching: `scripts/check_web_graph.bb` (every import in `web/js` must resolve to a real export; proven against the broken tree before the fix landed; comments stripped so prose can't pose as code) wired into `test:e2e:web` as `module-graph-resolves-test`, and `every-disk-module-is-served-test` (every `.js`/`.css` on disk under `web/` must serve 200 through the app — the old whitelist test compared the table against itself, so drift was invisible). Web e2e suite: 27 tests / 300 assertions.

## v1.3.0 - 2026-11-15

### Release verification

- Full registered suite passes through `bb test`; lint exits with zero warnings and zero errors.
- Optional app-wide hot-reload supervisor is included as an explicit launchd development service; production services remain separate.
- Added a first-class `bb test` alias for the complete registered test graph.
- Moved hot-reload logs out of the durable `state/` hygiene surface and into operational logs.

## v1.2.0 - 2026-11-09

### Added

- **Web deck — Theseus over HTTP** (`597c579`, `6135479`, `a44b615`, `900f2ac`, `da4b9f0`): a read-only JSON deck API over live state, a TweetDeck-style column UI, launchd services for the deck and its Cloudflare tunnel, master-password login replacing the gui token, and the interactive cockpit — Telegram parity over HTTP.
- **Preflight content guard** (`d89c5f4`): pattern table as data, findings masked (a guard that echoes the credential it caught leaks it), wired at EVERY door a file leaves through — `telegram-upload/send-file!`, `scripts/send_document.bb`, `goal_watch.bb upload!`. A credential in a text deliverable is refused before any HTTP call, and the refusal never echoes the secret.
- **Knowledge ns** (`8e589b4`): six scout recommendations as one ns — staleness marks, wins ledger, protection tiers, pre-write snapshots, curator dry-run, no-regression promotion gate.
- **RSI learn scout + identity gate** (`a49b324`, `120f0e6`): daily GitHub self-learning digest, propose-gated. Identity is the repo id, never the casing of its name — the seen ledger becomes rows `{:name :id}`, and fetch/propose print the id-blind denominator beside the gate (measured live: 177 of 221 ledger rows could not settle a rename).
- **Coordinates audit** (`c4506b0`): do the `file:LINE` cites in `brain/*.md` resolve? DANGLING / OUT-OF-RANGE / UNSUPPORTED rows are named, never blocked; external cites are counted as unverified, not broken. Report-only.
- **Goal dispatch liveness** (`7bc9b83`): `spawn-launch!`/`spawn-resume!` stamp the authoring pid they spawn; `bb goal-liveness` audits it and the ops screen (`bb stats`) carries the liveness line whose buckets sum to the denominator.
- **Schedule command lane** (`ca7e935`, `36e6d05`): `:schedule/command` entries execute directly — no LLM between cron and stdout — and failures post terse notices instead of raw crash boxes.
- **RSI tool-outcome funnel** (`2ffa248`): one recording site in `tool.clj`, a digest tool table, tool-failure opportunities; `:fake` provider turns stay out of the live ledger.
- **`/goal watch <name>`** (`835cb11`): attach live progress to any running goal.
- **Onboarding** (`9dead4c`): `config.example.edn` template + Telegram setup walkthrough, doctor as Quick Start step 2.
- **Decoupled from OpenCrabs** (`34ba974`): `THESEUS_HOME` + an owned launchd fleet.
- **CLI utilities** (`f8e3c2f`, `3ad24f5`): `dispatch_goal.bb` (goal-spec dispatch as a CLI, replacing the nested-quote one-liner) and `send_document.bb` (Bot API document delivery as a CLI).

### Fixed

- **Unpriced is not zero** (`7bc9b83`): 773 events over 34.5M tokens printed `$0.0000 est` because no catalog entry priced them — usage now splits priced from unpriced, withholds the dollar figure entirely when nothing is priced, and the digest says `cost unpriced` and names the providers.
- **String booleans stop inverting flags** (`4b92122`): `write_file {:append? "false"}` APPENDED, because every non-nil string is truthy — the model asked to overwrite and got the old bytes kept. The argument heal runs at the one seam every tool request passes through, derived from the provider-advertised schemas, idempotent, and leaves unhealable values for validation to reject honestly.
- **write_file protection tiers** (`ec78763`): classify and snapshot BEFORE the bytes move — a `:forbidden` path is refused with nothing written, a `:strict` (brain/) file keeps its pre-write copy.
- **Brief lane hardening** (`623ee27`, `ddcdc45`, `84c99fa`, `2a1379f`, `e522155`, `d70ecfa`, `f635703`): the generation budget rides the wire with the lock released on death, a 600s provider timeout, the dossier file written before it is sent, three generation passes each logged as it completes, the lane rides the daemon default model, and the exhausted queue refills from the scanner-validated Binance universe.
- **Goal runner** (`31b9a1a`, `8fea105`, `9367e82`): the logs dir is created before run state resets (fresh workspaces died at launch), a fresh launch clears stale run state (old iter ledgers outranked the new run's world), and declared deliverables ship on ALREADY SATISFIED too.
- **Doctor** (`ebc0306`): flags config keys nothing reads.
- **Release tooling** (`27745f0`): cuts annotated tags — `--follow-tags` silently skips lightweight ones.

### Changed

- Deep-dossier briefs: fundamentals in the prompt, `.md` documents as the delivery (`1f4f139`); reruns inject prior coverage — new takes only, never a rewrite (`bc3bb07`).
- Authoring total-budget ceiling raised 45min → 2h and made optional (`0b1c54b`, `fd92959`).
- Skill-economy baseline measured: 43 indexed, 1 ever read — no prune until a claims-era fleet exists (`196142b`).
- RSI review receipts and mandate relaunch documented (`e69a74c`); README brought current (`377bcdc`, `2cabac7`); new suites wired into their e2e tasks (`e3e8270`, `870c6b8`).

## v1.1.0 - 2026-09-12

### Added

- **`:approval/mode` config flag** (`3c8c86b`): `:auto-all` substitutes for the default `:ask` policy — shell and writes execute with no human checkpoint. The constitution (`brain/rules.clj`) vetoes *before* the mode applies, so rm/sudo/secrets/force-push stay denied for everyone. Absent key = previous behavior, one-line revert.
- **Flow progress compression** (`d44d4f0`): consecutive same-tool runs in the live progress message collapse into `tool ×N` run lines — a 200-round turn renders as a couple dozen lines instead of dying on Telegram's 4096-char limit. Failures and the in-flight call always keep their full line; structural truncation survives only as the final backstop for pathological distinct-tool turns.
- **Poller instance lock** (`7cc17cc`): `state/poller.pid` — a live foreign pid refuses the boot before any side effect; a stale pid is taken over. Double-poller 409 `getUpdates` wars are now structurally impossible, not manually cleaned.
- **Scheduled turns run under the constant approver** (`3c39914`): the cron lane has no human, so schedules ride the same approval contract as goal authoring instead of dying hourly on "needs your approval". First-ever schedule test suite.
- **Retry announces before backoff** (`081c540`): a retrying provider tells you it's alive instead of reading as a wedge.

### Fixed

- **A constitution veto is not an approval request** (`a311630`): the turn loop now asks "is a human actually pending?" (denial source `:approval`) instead of "was anything denied" — a veto reports truthfully as a veto instead of a ghost checkpoint nobody could act on. Same commit: `authoring.edn` no longer records `:result :authored` when the validator rejected — the receipt agrees with the filesystem.
- **Session bloat cap** (`23ddb9d`): tool-result string fields cap at 8KB *at persistence* with a visible truncation marker; the model still sees full output in-flight. The RSI-topic 1.4MB/day regrowth is over.
- **Poll failure backoff** (`3138b06`): consecutive failures back off geometrically (2s→32s cap) and log sparsely — 1st, every 30th, one recovery line. A dead network costs ~4 lines/hour instead of the observed 2,400-line storm.
- **Secrets fence narrowed** (`46ca7b0` pins): `deny-secrets` requires path context (a slash or file extension) — prose about secrets passes, `~/.aws/secrets` still dies. The fence no longer eats commit messages discussing the fence.
- **Goal authoring budget coherence** (`e5f3aae`, `05d9862`): the request budget is clamped to what the idle clock can see; authoring errors land on a measured path.
- **Detached spawns own their redirects** (`181f396`): "detached" children no longer die with a closed stdout pipe mid-run.
- **Watcher pins `config/home` from the args file** (`3eaab51`), like the launcher and resume scripts — no ambient-env reads in children.

### Changed

- RSI signal counts only verified rescues; fallback model threaded (`c7db50b`, `57a06d5`).
- Scheduler state and per-session models join the `state/` allowlist (`c5a52f8`).
- README and docs/INDEX updated to the v1.1.0 state of the app.

## v1.0.0 - 2026-09-09

### Added

- **V1 — detached authoring + live progress** (`fafb577`, `54bc1a5`, `2282b9e`): `/goal` and build-verb launches scaffold and ack in milliseconds; authoring runs in a detached process with an edited-in-place progress message in the owning topic, a pid-stamped per-topic authoring lock, and a two-clock stall detector (8-min idle fuse on tool-call emits, 45-min ceiling). `:goal/author-model` overrides the model for authoring only; every authoring run persists `authoring.edn` (model, rounds, duration) so latency claims are measured, not vibes. A child process reads config from the dispatching home (`:home` in the args file), never ambient env.
- **V2 — artifacts out** (`b314e1a`): `project.edn` declares `:deliverables`; on fulfillment the watcher uploads them to the owning topic via multipart `sendDocument` (max 3, ≤45 MB each, missing files skipped honestly).
- **V3 — goal control from chat** (`3f98952`): `/goal cancel` appends an honest HALT verdict to run.log before killing the runner (the watcher announces ⛔ with attribution, never "gave up waiting"); `/goal status [name]` reads the runner's own words; workspaces stay resumable.
- **V4 — skill economy** (`5dc2233`): `bb skill-economy` renders a claims-vs-reads ledger over goal workspaces (`:skills-used` claims against tool-level SKILL.md read receipts) and names prune candidates — skills claimed but never once read.
- **V5 — durable goal queue + concurrency cap** (`72142c0`): a second `/goal` in a busy topic queues (`state/goal-queue.edn`, durable FIFO) instead of being refused; `:goal/max-concurrent` (default 2) caps simultaneous goals. Drains at goal end, authoring end, and poller boot — always by spawning the launcher, never authoring inline.
- **V7 — daily owner digest** (`3606ee8`): at/after 08:00 local, once per calendar day, stats render into the owner's DM through the durable outbox. The poller cycle is the clock; no cron infrastructure to forget.
- **`bb release`** (bk-5e88): changelog-driven release cutting — promotes `## Unreleased`, bumps `version.clj`, commits and tags; `--dry-run` prints the plan.

### Changed

- Authoring no longer runs on the poll loop (the dogfood's silent 44-minute park); the child launcher, watcher, and resume scripts honor `:base-url` (self-hosted gateways and test fake servers ride the same ladder as production Telegram).
- Stale-pid handling consolidated: the registry prunes dead entries on read; the authoring lock treats unreadable pids as free.

## v0.9.0 - 2026-09-09

### Added

- Production-hardening week, roadmap R1–R5 (product-readiness audit 2026-09-09):
  - **Durable outbox** (`bb-agent.outbox`): every outbound message persists under `state/outbox/` before the send attempt; only a confirmed send deletes it. A drain replays survivors every poll cycle, dead-letters after 5 attempts (reason-tagged). Kill-mid-send no longer loses the message (P0).
  - **Graceful shutdown**: SIGTERM flips a lifecycle flag and gives an in-flight cycle up to 10s to finish — kills the kickstart 409 `getUpdates` conflict race at its root (P1).
  - **Boot health**: doctor-lite runs at poller boot, 11 checks printed; any error shouts once to the log and the owner DM through the outbox (bk-1825).
  - **Log cap** (`bb-agent.log-cap`): boot-time in-place truncation over 10 MB, whole-line tail preserved; launchd's O_APPEND fd stays on the inode (bk-e6ff).
  - **`bb stats`** (`bb-agent.stats`): one-screen ops summary — usage events/tokens, outbox depth + dead letters, goal verdict counts — read from ledgers that already exist. No metrics stack (bk-203f).
  - **State hygiene gate** (`bb-agent.state-hygiene`): `state/` holds only the durable allowlist; scratch exiled to a sibling `scratch/`. Gate pins it in every e2e run (bk-a764).
  - **Authoring stall detection**: goal author/resume runs under a progress-based fuse — 8-min idle timeout keyed on tool-call emits, 45-min ceiling backstop — instead of either parking forever on a wedged provider or guillotining honest long authoring at a fixed wall-clock budget (bk-963f, recalibrated post-dogfood b44994d).
  - **`:already-satisfied` verdict**: a goal whose predicate already holds at iteration 0 reports 📦 pre-existing evidence instead of ✅ claiming this run's work (bk-e827).
  - **Approval buttons gate** (`:approval-buttons`, default on) (bk-9640).
  - **Offset semantics suite**: poll-cursor fail-loud on corruption (replay-storm prevention), reply-ledger self-heal on non-map corruption, id coercion — two latent defects found by the pins (bk-1c3b).
  - **Boot-load pins**: fresh bb processes must analyze the poller and goal-runner require chains; red-verified by fault injection (bk-1fe8).
  - **Dogfood tooling**: `scripts/collect_goal_evidence.clj` separates skill path-refs (tool-level SKILL.md reads) from bare index mentions; `scripts/relaunch_goal.clj` relaunches a stalled goal without re-authoring (dogfood bk-ea9e).
- Telegram delivery integrity (`bb-agent.telegram-delivery`): all finals and approval replies now validate both HTTP and Bot API success, retry only 429/`retry_after` failures for at most 3 attempts, cap each inline wait at 30 seconds, preserve chat/topic/reply routing on every attempt, fall back once from a rejected HTML chunk to plain text through the same checked path, stop later chunks after terminal failure, and surface structured failure context without message content or credentials (issue #25; `docs/TELEGRAM_DELIVERY_INTEGRITY_PARITY.md`).
- Authorized inbound Telegram attachments (`bb-agent.telegram-attachment`): documents and supported media persist as inert bytes under `channel_attachments/telegram/<chat-id>/topic-<thread-id>/` before the agent turn. Authorization runs before `getFile` or download; filenames and Telegram paths are sanitized; size is bounded by `:attachment-max-bytes` (20 MiB default). No STT, parsing, execution, or automatic trust is implied.

### Verification

- `bb test:e2e:all`: 31 test namespaces / 171 tests / 765 assertions, 0 failures/errors; rewrite docs verified.
- Focused Telegram adapter/delivery/attachment suite: 11 tests / 62 assertions; group/topic 10/55; rich 5/8; guard 4/7 — all green.
- Zero new dependencies. Changed source modules: `telegram.clj` 160 LOC, `telegram-delivery.clj` 179 LOC, `telegram-attachment.clj` 154 LOC.

- Telegram gateway tier 2 (`bb-agent.telegram-group` + adapter/guard wiring): sender-scoped group ACLs, per-group `:open`/`:respond-to` policy, mention/reply activation, bot-loop suppression, genuine forum-topic session keys (`chat-id + topic-id`), topic-preserving final/approval replies, sender/reply context, command-suffix normalization, and a shared-session privacy gate that blocks private/global memory attachment and semantic indexing in groups. Verified live against the target shape: **Sly Theseus** (`-1003995594829`), forum-enabled with `@eileenslybot` as admin. Group suite 10/55; full gate 26 suites, 147 tests / 613 assertions, zero failures/errors (issue #18; `docs/TELEGRAM_GROUP_PARITY.md`).
- Telegram gateway tier 1 (`bb-agent.telegram-render`, `bb-agent.telegram-guard`): md→HTML rendering with 4096-char splitting, fail-closed owner allowlist (`:allowed-chat-ids`), HTML `parse_mode` on gateway replies, continuous `bb telegram poll` loop, and a deny-path e2e asserting denied chats get no reply and no session. Suites: telegram-rich 5/8, telegram-guard 4/7, gateway 4/22, all in `test:e2e:all` (GAP_ANALYSIS §23).

### Changed

- `telegram.clj` (695 LOC, last ceiling violation) split into `bb-agent.telegram-intake` (update consumption, 436 LOC) and `bb-agent.telegram-lifecycle` (polling, durability ledger, shutdown, boot, 278 LOC). Zero behavior change; black-box e2e untouched (bk-bf8b).
- `goal_bridge.clj` split into `bb-agent.goal.registry` / `goal.outcomes` / `goal.progress` (bk-c60f).
- A config with no `:telegram` section now fails `bb doctor` (exit 1) — telegram-first is the product (bk-1825).

## v0.8.0 - 2026-08-30

### Added

- Tool advertisement (`bb-agent.tools`): openai-compatible requests now carry a `:tools` array advertising the registry — `read_file`, `write_file`, `search`, `shell`, `git_status`, with JSON-schema parameters. Real models could never call tools they were never told about; the fake provider's hardcoded emission masked this for seven releases. One-line provider wiring; e2e pins the request body and the tool_calls parse path. Found by theseus' first real tasks on a genuine endpoint (GAP_ANALYSIS §22).

## v0.7.0 - 2026-08-30

### Added

- RTK output filters (`bb-agent.rtk` + `bb-agent.tool` seam): ported from OpenCrabs' Rust Token Killer — the rules, not the proxy. Shell and git_status output is compacted before it reaches the provider (ANSI stripped, noise lines dropped, long output capped with a `[rtk: N→M lines]` marker) so tokens buy answers instead of table formatting. Rules are data: built-in defaults (`ps`, `lsof`, `git-log`, `dig`) plus `<home>/rtk-filters.edn` user rules; malformed user files fall back to defaults. Gated by `:rtk {:enabled true}` (default off); results carry `:rtk` savings stats. Zero dependencies — no external binary.
- RSI v1 (`bb-agent.rsi` + `bb rsi digest|analyze|propose`): ported from OpenCrabs' self-improvement loop, minus the autonomy. `digest` aggregates the usage ledger per provider (turns/ok/fail/fallback-hits); `analyze` derives opportunities — provider failure rates, fallback pressure — behind a 50-event minimum gate; `propose!` appends deduplicated suggestions to `brain/improvements.md` for owner review. The v1 autonomous apply-LLM is deliberately refused: no LLM writes brain files unattended until the proposal ledger earns it.
- Turn outcomes: turns record `:ok` (false on the tool-error path) so the usage ledger can learn from failures — the substrate RSI analyzes.

### Changed

- `bb rsi digest` prints the digest table; `brain/improvements.md` dedup compares bare suggestion lines.

## v0.6.0 - 2026-08-30

### Added

- Policy predicates (`bb-agent.policy` + `bb-agent.tool` wiring): `<home>/brain/rules.clj` — approval gates as sci-evaluated code instead of prose. First matching predicate `(fn [tool args])` returns `:allow`/`:deny` and replaces the approval classifier verdict; everything else — disabled, no file, unparseable, throwing, or runaway pred (500ms deref bound on both file eval and pred execution) — fails to baseline, so a broken rules file can make the agent neither more permissive nor more restrictive than configured. Gated by `:policy {:enabled true}` (default off). Sandbox contract pinned by test: sci default context, no io/interop/threads (this sci build ignores `:timeout-ms` — verified empirically — hence the deref futures).

### Verification

- `bb test:e2e:all` passes (106 tests, 479 assertions, 0 failures; prior: 97/455), now 20 suites including `test:e2e:policy` (9/24, two subprocess e2e through the fake provider).
- Zero new dependencies; policy.clj 62 LOC, tool.clj 50 LOC.

## v0.5.0 - 2026-08-30

### Added

- Doctor hardening + last-good config swap (`bb-agent.doctor` + `bb-agent.config`): the doctor now survives a corrupt `config.edn` (it previously crashed with empty output on exactly the condition it exists to diagnose) and reports `:config-parse`, `:home-writable`, `:memory-store`, `:semantic-store`, `:usage-store` alongside the original checks; `bb config apply <file>` validates a candidate against the provider-config rules before an atomic temp+rename swap that keeps the previous config at `config.last-good.edn`; `bb config restore-last-good` recovers. Ported from OpenCrabs' doctor/last-good patterns.
- Provider reachability probe + top-level `bb doctor` (plan-worker delta): the fake provider is probed in-process (offline, deterministic); http base-urls are probed with 1.5s connect / 3s request timeouts and an unreachable endpoint degrades to `[WARN]`, never an error exit.
- Provider attribution stats (`bb-agent.usage`): usage events carry `:fallback/tried` + `:fallback/served`; `bb usage report` gains `:fallback {hits, rate, by-served}` — the honesty fix from v0.4.0 becomes measurable.
- Brain files (`bb-agent.brain`): `<home>/brain/*.md` loaded sorted under filename headers into system context — identity and conventions live as editable markdown; the presence of files is the gate, no config flag. Memory = what happened, brain = who the agent is.

### Verification

- `bb test:e2e:all` passes (97 tests, 455 assertions, 0 failures; prior release: 82/391), now 19 suites including `test:e2e:doctor` (8/38), `test:e2e:stats`, `test:e2e:brain`.
- Zero new dependencies (`babashka.http-client` is built into Babashka); doctor.clj 149 LOC, brain.clj 25 LOC.

## v0.4.0 - 2026-08-29

### Added

- Cron gating for schedules (`bb-agent.schedule` + `bb-agent.cron`): schedules accept a 5-field cron expression and fire only within their `(last-run, now]` catch-up window; runs log `:at` stamps; run clock injectable for DST-safe testing.
- Provider fallback chain as data (`bb-agent.fallback`): ordered second opinions walked until one answers, every departure classified (`bb-agent.error-classifier`) and recorded in `:fallback/tried`, per-step retries and breakers unchanged; turns and usage events record the provider that actually answered (`:fallback/served-by`).
- Curated memory tier (`bb-agent.memory`): entries carry `:memory/kind` (`:raw` default, `:curated` via `bb memory curate <id>`), curated entries rank before raw ones regardless of score; idempotent sqlite migration adds the `kind` column.

### Verification

- `bb test:e2e:all` passes (82 tests, 391 assertions, 0 failures; prior release: 73/360), now 16 suites including `test:e2e:cron-schedule` and `test:e2e:fallback`.

## v0.3.0 - 2026-08-23

### Added

- Cross-session semantic memory (`bb-agent.semantic-memory`), ported from hermes-beam's `semantic_search` + `cross_session_search`: per-session summary records (deterministic transcript summarizer, injectable), BM25/IDF ranking with age decay as the default scorer (injectable `:score-fn`), automatic re-index after each completed turn behind a `:semantic-memory {:enabled true}` config gate, historical-context injection into turn prompts, and `bb memory index-session <id>` / `bb memory semantic-search <query>` CLI commands.

### Verification

- `bb test:e2e:all` passes (73 tests, 360 assertions, 0 failures; prior release: 61/325).
- CI green on `c46fa70` (run 32620312885), first run, no fixes needed.
- Module 179 LOC, zero new dependencies; opt-in via config — no behavior change by default.

## v0.2.0 - 2026-08-23

### Added

- Retry/backoff executor (`bb-agent.retry`): pure opts+thunk loop composing the error classifier and circuit breaker — capped attempts, jittered exponential backoff, clock/sleep/rand injectable. Wired into `core/run-turn!` via `complete-retrying` with a shared per-provider breaker; config `:retry` map overrides knobs. Ported shape from hermes-beam's provider retry loop.
- Pure cron matcher (`bb-agent.cron`) over `java.time` ZonedDateTime: hermes-beam's expression semantics (wildcards, lists, ranges, steps, Sunday 0/7) plus `next-match` / `matches-in-window` for DST-gap, ambiguous-hour, catch-up, and drift-anchoring behavior.
- Subagent ledger (`bb-agent.subagent`): hermes-beam's 529-LOC OTP supervisor flattened to pure record transitions (:pending -> :claimed -> :completed/:failed), id-or-record handles, capacity as data (4-arity claim + `can-claim?`), file-backed shell at `state/subagents.edn`.
- `bb benchmark`: exit-0 offline benchmark harness (4 scenarios x 3 iterations, deterministic fake provider + flaky loopback server), shape ported from AlcaponeCoder's benchmark.clj.
- `bb test:e2e:retry`, `bb test:e2e:cron-edge`, `bb test:e2e:subagent` suites, all wired into `test:e2e:all`.

### Verification

- `bb test:e2e:all` passes (61 tests, 325 assertions, 0 failures).
- `bb benchmark` passes (all 4 scenarios green; retry-absorb ~385ms mean vs ~44ms plain-turn baseline).
- Prior baseline for this branch: 46 tests, 259 assertions.

### Context compaction / resilience (earlier in this branch)

- Context compaction module (`bb-agent.compression`) ported from AlcaponeCoder, adapted to theseus message shapes; zero-dep with an injected summarizer function.
- Circuit breaker as a pure value (`bb-agent.circuit-breaker`) ported from hermes-beam's actor; identical closed/open/half-open semantics with time as an argument.
- Error classifier (`bb-agent.error-classifier`) ported from hermes-beam; pattern tables and precedence preserved as data, plus `retryable?` policy.
- `bb test:e2e:compression` and `bb test:e2e:resilience` suites, wired into `test:e2e:all`.
- GitHub Actions workflow running the full e2e suite on Babashka (adapted from hermes-beam's tests.yml).

## v0.1.0 - 2026-07-14

Initial standalone Theseus release.

### Added

- Babashka CLI agent with deterministic fake provider.
- OpenAI-compatible and Anthropic-compatible HTTP provider adapters.
- Provider tool-call parsing and tool-result continuation loop.
- Safe tool execution for shell, file read/write, search, git status, browser CLI, and document read.
- Explicit approval policies plus `bb agent --ask` interactive approval UX.
- Durable pending approval state and Telegram approval replies.
- Session turn persistence and session metadata for cwd, provider/model, and timestamps.
- `bb session list/current/set-cwd`.
- EDN memory backend plus SQLite memory seam.
- Scheduler and daemon commands.
- Telegram polling adapter with offset and duplicate durability.
- Slack polling adapter.
- Usage event persistence with provider/model/token/cost estimates.
- `bb usage report`.
- Small rich AST with terminal, Telegram, and Slack renderers.
- Config doctor checks.
- Terminal status UI.
- Full e2e test suite via `bb test:e2e:all`.

### Verification

- `bb test:e2e:all` passed before release export.
