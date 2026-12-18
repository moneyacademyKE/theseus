# ADR 0174 — Conditional taste recall (v1.172.0)

**Decision:** Add explicit conditions to task-scoped taste recall. **Pillar:** Learning Taste.

## Problem and comparison

ADR 0170 made private-turn recall selective, but a cue can still match tasks that want different treatment. A standing preference for customer-facing drafts should not become a rule for internal review just because both prompts say “release notes.” Using rubric words to narrow recall would change how the same writing is scored. Adding more recall cues broadens the match.

| System | Documented scoping mechanism | Implication for Theseus |
|---|---|---|
| [OpenCrabs primary README](https://raw.githubusercontent.com/opencrabs/opencrabs/main/README.md), “Brain Files” and “Epistemic Engine” | `USER.md` for always-loaded preferences; learned corrections in `MEMORY.md`, described in the Brain Files table as on-demand in the main session; memory search combines lexical and semantic retrieval. | Separating durable learning from its retrieval is useful. Search ranking is not an explicit per-preference veto. |
| [OpenCode primary instructions docs](https://opencode.ai/docs/instructions.md) | Global and nested `AGENTS.md` guidance combines by workspace/path; instructions can be discovered as the agent explores a project. | Inspectable scope is valuable, but a directory boundary cannot separate two audiences working on the same changelog. |
| Theseus (existing) | Pinned rules and ranked query cues with a bounded prompt pack. | Low operational cost; one overlapping cue can still select a misapplied preference. |
| Theseus (chosen) | Existing cues/ranking, plus user-editable required and excluded task phrases on each preference. | Predictable within one workspace and independent of the scoring rubric; user must supply representative wording. |

## Decision and tradeoffs

Use `taste_profile` with `action=record` or `action=revise` and optional `require_terms` and `exclude_terms` arrays. Every required phrase must match; any exclusion vetoes recall, including for pinned rules. Requirements do not nominate a non-pinned rule by themselves: a cue still has to match. Omit a field to leave it unchanged or pass `[]` to clear it. `list` shows conditions, `get` returns the stored fields, and `pack` shows required matches for selected rules. Existing profiles need no migration. Conditions use the same case-insensitive word/phrase boundaries as recall, not sentiment or intent inference. Shared turns still do not auto-inject the profile. This is guidance selection, not access control.

This is one substantial feature, not a bundle: a user can now record, inspect, and correct a standing preference that distinguishes overlapping tasks in the same workspace without duplicating rules, changing scores, or reminding the agent each time. Doing nothing has zero implementation cost but leaves the user choosing between overbroad cues and underspecified preferences. Disabling recall for those rules drops useful guidance too. The chosen change adds two optional lists to the existing store and one predicate to the packer; no dependencies, new files in the application home, services, or schema migration. It adds up to 16 bounded literal checks per scoped rule with short-circuiting and no I/O beyond the existing store read; no wall-time or production latency claim. A quotation mentioning an excluded phrase can veto a wanted match, and synonyms can miss requirements. More exact cues reduce false positives on the fixture, not necessarily on all natural-language prompts. No embeddings, regex editor, inferred exceptions, new score mode, or automatic scope mining.

## Live signal and research

Host attested `main` at `3be67f13aa20fdd2990f601c306eca064064a72c` with no occupied paths. The supplied checkout is `b0bba557f99eefbffc5c6d1f4d9a43d37ba6c455` (v1.171.0) and is the before image. Host heal and doctor exited 0; runtime reported healthy with no pending turns or pending/dead outbox items on its existing build, not on this candidate. The warning covering 41 goal workspaces is an artifact audit: `goal-health-graveyard-audit-and-doctor-test` reproduced missing `.git`, a watcher exception marker, and a halt bundle without a matching log entry in disposable workspaces (7/7 assertions, exit 0). This shows why these signatures trigger a warning; it does not establish that the host events were recent, transient, or an active regression. Host timestamps and individual cases cannot be verified from the receipts. No confirmed live override. Web search returned no relevant results; bounded direct public reads supplied the primary documents above.

## Measured replay

On a persistent `bb -cp "$repo/src:$repo/test:$repo/resources" nrepl-server 0` started from a disposable directory, use `repl_eval` to evaluate the following against the supplied baseline first; reload `bb-agent.taste-recall` then `bb-agent.taste` and replay on the candidate after forgetting the synthetic rule. Use fresh disposable `HOME`, `USERPROFILE`, `THESEUS_HOME` and an explicit `THESEUS_OUTBOX_ROOT` for the server. These are synthetic prompts, with no model or external send:

```clojure
(require '[bb-agent.autonomy-wiring :as wiring] '[clojure.string :as str])
(def tool (get (wiring/tool-handlers) "taste_profile"))
(def cfg {:cwd (System/getenv "THESEUS_HOME")
          :outbox-root (System/getenv "THESEUS_OUTBOX_ROOT")
          :hooks/enabled? false})
(def id (get-in (tool {:action "record" :rule "Use sentence case headings" :domain "prose"
                     :prefer_terms ["sentence case"] :avoid_terms ["title case"]
                     :good_example "Fix backup retries" :bad_example "Fix Backup Retries"
                     :recall_terms ["release notes" "changelog entry"]
                     :require_terms ["customer-facing" "draft"]
                     :exclude_terms ["internal review" "incident drill"]}) [:rule :id]))
(def queries ["Draft customer-facing release notes"
              "Draft a customer-facing changelog entry"
              "Draft release notes for operators"
              "Review customer-facing release notes"
              "Draft customer-facing release notes for internal review"
              "Draft a customer-facing changelog entry for an incident drill"
              "Draft a customer-facing FAQ"
              "Draft customer-facing prerelease notes"])
(defn observe []
  (mapv (fn [q]
          (let [result (tool {:action "pack" :query q})]
            [(count (:context result)) (boolean (seq (:selected result)))
             (str/includes? (str (:extra-system (wiring/enrich-turn-context
                                                  cfg q [] {:skip-telemetry? true})))
                            "Learned Taste Profile")]))
        queries))
(defn scores []
  (mapv #(get-in (tool {:action "score" :domain "prose" :text %}) [:result :score])
        ["sentence case" "title case" "release notes"]))
[(observe) (scores)]
[(:status (tool {:action "revise" :id id :exclude_terms []})) (observe) (scores)]
```

- **Before (`repl_eval :ok`):** conditions absent from storage; private injection on the first six prompts. 2/2 intended matches and 4/6 distractors, precision 2/6, total 912 taste characters (6 × 152). Clearing exclusions returned `:error` (no recognized change).
- **After (`repl_eval :ok`):** both lists persisted; private injection on only the first two prompts. 2/2 intended matches and 0/6 distractors, precision 2/2, total 304 taste characters (2 × 152), 608 fewer across the eight turns. Clearing exclusions returned `:ok` and restored only the two previously excluded matches (608 characters total); the required phrases still applied. Scores stayed `[100 79 100]` on the three strings before, after, and after clearing.

## Regression ratchet and focused verification

Run from the candidate checkout. The overlay isolates unfixed source without switching worktrees or changing the test. The named test reuses the eight prompts above and also covers input normalization, no-write invalid edits, pinned vetoes, and shared-turn isolation.

```sh
d=$(mktemp -d "$PWD/.taste-final.XXXXXXXX")
trap 'rm -rf "$d"' EXIT
mkdir -p "$d/home" "$d/theseus" "$d/outbox" "$d/base/bb_agent"
export HOME="$d/home" USERPROFILE="$d/home" THESEUS_HOME="$d/theseus"
export THESEUS_OUTBOX_ROOT="$d/outbox"
for f in taste.clj taste_recall.clj tools.clj; do
  git show "b0bba557f99eefbffc5c6d1f4d9a43d37ba6c455:src/bb_agent/$f" > "$d/base/bb_agent/$f"
done
probe=$(cat <<'CLJ'
(require '[clojure.test :as t] 'bb-agent.taste-test)
(binding [t/*report-counters* (ref t/*initial-report-counters*)]
  (t/test-vars [#'bb-agent.taste-test/conditional-taste-recall-scopes-private-turns-without-changing-scores])
  (let [{:keys [fail error] :as result} @t/*report-counters*]
    (println (pr-str result))
    (System/exit (if (zero? (+ fail error)) 0 1))))
CLJ
)
bb -cp "$d/base:src:test:resources" -e "$probe"  # expected exit 1
bb -cp src:test:resources -e "$probe"            # expected exit 0
bb -cp src:test:resources -e "(require '[clojure.test :as t] 'bb-agent.taste-test) (let [r (t/run-tests 'bb-agent.taste-test)] (System/exit (+ (:fail r) (:error r))))"
bb test:e2e:tool-advertisement
```

Baseline exit 1 (7 passes, 15 assertion failures, no errors), including missing persisted conditions and unwanted private injections. Candidate exit 0 (22 passes). Registered `bb-agent.taste-test`: 12 tests, 155 assertions, exit 0. Tool advertisement: 4 tests, 27 assertions, exit 0. Scoped lint and anti-slop on `taste.clj`, `taste_recall.clj`, `tools.clj`, and `taste_test.clj` exited 0 with no findings. Publication, certification on the stamped candidate, binary swap, and the matching live Telegram check are runner responsibilities and are not claimed here.
