(ns bb-agent.workflow-helpers
  "Cohesive Turbo Code Mode & CodeGraph batch helpers for `run_workflow` SCI
   scripts (ADRs 0246, 0247, 0251) plus compact prompt-block generation."
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [bb-agent.clj-delims :as clj-delims]
            [bb-agent.code-graph :as code-graph]
            [bb-agent.graph-changes :as graph-changes]
            [edamame.core :as edamame]
            [bb-agent.workflow-kit :as wf-kit]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.set :as cset]
            [clojure.string :as str]
            [clojure.test :as clj-test]))

(def static-str-ns
  {'trim str/trim
   'triml str/triml
   'trimr str/trimr
   'trim-newline str/trim-newline
   'lower-case str/lower-case
   'upper-case str/upper-case
   'capitalize str/capitalize
   'reverse str/reverse
   'split str/split
   'split-lines str/split-lines
   'join str/join
   'replace str/replace
   'replace-first str/replace-first
   're-quote-replacement str/re-quote-replacement
   'escape str/escape
   'index-of str/index-of
   'last-index-of str/last-index-of
   'includes? str/includes?
   'starts-with? str/starts-with?
   'ends-with? str/ends-with?
   'blank? str/blank?})

(def static-set-ns
  {'union cset/union
   'intersection cset/intersection
   'difference cset/difference
   'subset? cset/subset?
   'superset? cset/superset?
   'select cset/select
   'rename-keys cset/rename-keys
   'map-invert cset/map-invert})

(def static-edn-ns
  {'read-string edn/read-string})

(def static-json-ns
  {'parse-string json/parse-string
   'generate-string json/generate-string})

(defn- around
  "Quote the offending line in a rejection so a repair needs no re-read.
   Short lines are quoted whole; a line longer than 120 chars is windowed
   around 1-based `col` with a caret. Quoting from column 0 was the blind spot
   behind 'Unclosed (' at line 1, col 1 on long one-line workflow scripts:
   the real delimiter sat past the 120-char cutoff and the excerpt showed
   nothing wrong."
  [^String s ln col]
  (when-let [line (some-> (str/split s #"\r?\n") (nth (dec ln) nil))]
    (let [t (str/trim line)]
      (if (<= (count t) 120)
        (str "\n  near: " t)
        (let [c (min (max 1 col) (count line))
              lo (max 0 (- c 45))
              hi (min (count line) (+ c 80))
              win (str (when (pos? lo) "…")
                       (subs line lo hi)
                       (when (< hi (count line)) "…"))
              caret (apply str (repeat (+ (if (pos? lo) 1 0) (- c lo)) " "))]
          (str "\n  near: " win "\n        " caret "^"))))))
(declare check-delimiters-raw)

(def ^:private long-single-line-script-threshold 200)

(defn long-line-script-advice
  "Actionable advice attached to delimiter errors whose caret window hides
   the real culprit: a long single-line `:script` (>200 chars), or a multi-line
   script whose offending line exceeded the 120-char excerpt window (the
   `around` caret clip is marked with `…`). Without this the model burns turns
   chasing 'Unclosed (' at line 1 or a caret pointing at a clipped line."
  ([s] (long-line-script-advice s nil))
  ([s err]
   (when (and (string? s)
              (or (and (not (clojure.string/includes? s "\n"))
                       (not (clojure.string/includes? s "\r"))
                       (> (count s) long-single-line-script-threshold))
                  (clojure.string/includes? (str err) "…")))
     (str "\nRewrite as a short multi-line :script and prefer "
          "(sh-many [...] cwd) / (edit-many [{:path ... :old ... :new ...}]) "
          "over inlining long commands or file contents. Put large content in "
          "the :args map and reference it from :script (no Clojure escaping), "
          "or call edit_file / t/edit-file directly."))))

(defn- parses?
  "Does a real Clojure reader accept every form in `s`? Returns true, false, or nil when no
  reader is reachable, so the fast heuristic keeps its authority rather than silently
  waving bad scripts through."
  [^String s]
  (try
    (let [rd ((requiring-resolve 'clojure.tools.reader.reader-types/string-push-back-reader) s)]
      (loop []
        (when-not (identical? ::eof (read {:eof ::eof :read-cond :allow :features #{:clj}} rd))
          (recur)))
      true)
    (catch Exception _ false)))

(defn check-delimiters
  "Delimiter balance pre-check with actionable rewrite advice when the caret window hides
  the real delimiter.

  A speed heuristic may pre-check; it may not outrank the compiler. `check-delimiters-raw`
  models strings, char literals and comments and nothing else, so any construct it mis-reads
  desynchronises its state and the report names a delimiter bug that is not in the file. A
  false positive is the costliest output this helper can produce: the caller re-reads,\n  re-edits and rolls back working code chasing an imaginary error. So confirm every reported
  imbalance against a real reader and stay silent when the reader disagrees. Genuinely
  unbalanced text is still rejected, because no reader will accept it."
  [^String s]
  (when-let [err (check-delimiters-raw s)]
    (when-not (true? (parses? s))
      (str err (long-line-script-advice s err)))))

(defn long-single-line-script-error
  "Mechanical pre-check for the dominant run_workflow defect class: a long
   single-line :script with nested quoted strings (an inlined escaped :script
   or shell command). One bad quote past column 120 used to cost multiple
   'Unclosed (' at line 1, col 1 rounds; reject at the door with the working
   batched forms instead of charging a delimiter-chasing turn."
  [s]
  (when (and (string? s)
             (not (str/includes? s "\n"))
             (not (str/includes? s "\r"))
             (> (count s) long-single-line-script-threshold)
             (some? (re-find #"\\\"" s)))
    (str "run_workflow rejects long single-line scripts with nested quoted "
         "strings (" (count s) " chars, no newlines)."
         (long-line-script-advice s))))

(defn- check-delimiters-raw
  "Fast O(n) delimiter balance pre-check that skips string, character-literal
   and line-comment bodies. Returns nil when balanced, or a pinpoint error
   message with line/col naming the root cause (an unterminated string is
   reported as the string, not as the paren it swallowed).

   bd-de03: every imbalance in the script is named in this ONE lexical pass.
   Bailing on the first fault charged a whole round per fault — a script with
   two stray closers cost two refusals before the caller could fix both, and
   46 run_workflow parse rounds in the last-300 window were that class."
  [^String s]
  (when (string? s)
    (let [n (.length s)
          pairs {\( \) \[ \] \{ \}}
          closers #{\) \] \}}
          max-faults 6
          faults (volatile! [])
          render (fn render-all [msgs truncated?]
                   (when (seq msgs)
                     (if (= 1 (count msgs))
                       (first msgs)
                       (str (if truncated? "at least " "")
                            (count msgs)
                            " delimiter faults found in one pass:\n"
                            (str/join "\n"
                                      (map-indexed (fn [idx m]
                                                     (str (inc idx) ". " (str/trimr m)))
                                                   msgs))))))]
      (loop [i 0 line 1 col 1 in-str? false esc? false in-comment? false stack [] str-open nil]
        (if (>= i n)
          ;; An unterminated string swallows every delimiter after it, so the
          ;; unclosed paren is a symptom, not the bug. Name the quote instead:
          ;; 100+ halted turns were spent chasing "Unclosed '('" at a line that
          ;; held nothing wrong (v2.129.0).
          (let [tail (cond
                       (and in-str? (some? str-open))
                       [(str "Unclosed string opened at line " (:line str-open) ", col " (:col str-open)
                             " — the closing \" is missing, so every delimiter after it went unread."
                             (around s (:line str-open) (:col str-open)))]

                       (seq stack)
                       (mapv (fn [{:keys [ch line col]}]
                               (str "Unclosed '" ch "' opened at line " line ", col " col
                                    " (expected '" (pairs ch) "')."
                                    (around s line col)))
                             stack)

                       :else [])]
            (render (into [] (concat @faults tail)) false))
          (let [ch (.charAt s i)
                nl? (= ch \newline)
                next-line (if nl? (inc line) line)
                next-col (if nl? 1 (inc col))]
            (cond
              in-comment?
              (recur (inc i) next-line next-col false false (not nl?) stack str-open)

              in-str?
              (cond
                esc? (recur (inc i) next-line next-col true false false stack str-open)
                (= ch \\) (recur (inc i) next-line next-col true true false stack str-open)
                (= ch \") (recur (inc i) next-line next-col false false false stack nil)
                :else (recur (inc i) next-line next-col true false false stack str-open))

              (= ch \\)
              ;; character literal (\(, \], \\, \newline, ...): the backslash makes
              ;; the next char data, not structure. Without this the closer was
              ;; counted and reported as "Mismatched delimiter".
              (let [nxt (when (< (inc i) n) (.charAt s (inc i)))
                    ;; A backslash outside a string is only ever a char literal, so the char
                    ;; after it is data whatever it is — except whitespace or a comment start.
                    ;; Excluding `\"` here was the defect: `\"` IS the double-quote character
                    ;; literal, so every source containing one (this file has several, e.g. the
                    ;; `(= ch \")` test in this very loop) opened a phantom string that swallowed
                    ;; the delimiters after it. The pre-check then reported a "Mismatched
                    ;; delimiter" error in committed, clj-kondo-clean files — and a caller cannot
                    ;; fix a bug that does not exist, so each round spent hunting it is pure loss
                    ;; ending in a self-inflicted rollback of working code.
                    lit? (and (some? nxt)
                              (not (Character/isWhitespace nxt))
                              (not= nxt \;))]
                (if lit?
                  (recur (+ i 2)
                         (if (= nxt \newline) (inc line) line)
                         (if (= nxt \newline) 1 (+ col 2))
                         false false false stack str-open)
                  (recur (inc i) next-line next-col false false false stack str-open)))

              (= ch \;)
              (recur (inc i) next-line next-col false false true stack str-open)

              (= ch \")
              (recur (inc i) next-line next-col true false false stack {:line line :col col})

              (contains? pairs ch)
              (recur (inc i) next-line next-col false false false
                     (conj stack {:ch ch :line line :col col}) str-open)

              (contains? closers ch)
              ;; bd-de03: record the fault and keep scanning. Once the stack is
              ;; drained a further closer is an independent fault, not a re-read
              ;; of the same one, so the pass must not stop here.
              (let [top (peek stack)
                    ;; bd-dbb1: a closer that MATCHES the opener on top of the
                    ;; stack is correct — pop it and stay silent. Reporting it
                    ;; named a line that was already balanced, so a caller told
                    ;; to "fix both faults" edited working code. The mismatch
                    ;; branch now fires only on a genuine mismatch, and the
                    ;; unexpected-closer branch only on an empty stack.
                    matching? (and top (= ch (pairs (:ch top))))
                    fault (if top
                            (str "Mismatched delimiter '" ch "' at line " line ", col " col
                                 " — expected '" (pairs (:ch top)) "' to close '" (:ch top)
                                 "' from line " (:line top) ", col " (:col top) "."
                                 (around s line col))
                            (str "Unexpected closing delimiter '" ch "' at line " line ", col " col "."
                                 (around s line col)))]
                (when-not matching?
                  (vswap! faults conj fault))
                (if (>= (count @faults) max-faults)
                  (render @faults true)
                  (recur (inc i) next-line next-col false false false
                         (if top (pop stack) stack) str-open)))

              :else
              (recur (inc i) next-line next-col false false false stack str-open))))))))

(defn compact-map-output
  "Per-key smart truncation for oversized workflow map outputs so every key
   remains visible instead of tail-chopping the last keys off."
  [val max-chars]
  (if (and (map? val) (pos? (count val)) (> (count (pr-str val)) max-chars))
    (let [per-key (max 400 (quot max-chars (max 1 (count val))))]
      (into (empty val)
            (map (fn [[k v]]
                   (let [s (pr-str v)]
                     (if (> (count s) per-key)
                       [k {:truncated? true
                           :chars (count s)
                           :preview (subs s 0 (min 300 (count s)))}]
                       [k v]))))
            val))
    val))

(def ^:private forbidden-workflow-symbols
  '#{slurp spit load-file eval requiring-resolve resolve run_workflow run-workflow!
     Thread/sleep Long/parseLong java.util.regex.Pattern/quote})

(defn- forbidden-java-interop-head?
  "Recognize `.method`, `Class/static`, and `java.*` interop heads statically."
  [h]
  (and (symbol? h)
       (let [n (name h)
             ns (namespace h)]
         (or (str/starts-with? n ".")
             (and ns (some #(str/starts-with? ns %)
                           ["java." "javax." "sun." "com.sun."]))
             (boolean (and ns (re-matches #"^[A-Z][A-Za-z0-9_.]*$" ns)))))))

(defn- forbidden-workflow-call
  "Return the first statically forbidden invocation head in `forms`.
   Skips quoted forms so prose/data mentioning a denied fn is not rejected."
  [forms]
  (loop [stack (vec (reverse forms))]
    (when-let [form (first stack)]
      (let [more (rest stack)
            h (when (and (seq? form) (symbol? (first form))) (first form))]
        (cond
          (and (seq? form) (= 'quote (first form)))
          (recur more)

          (and h (or (contains? forbidden-workflow-symbols h)
                     (forbidden-java-interop-head? h)))
          h

          (coll? form)
          (recur (into more (reverse form)))

          :else
          (recur more))))))

(defn parse-script-forms
  "Parse an entire workflow script before any form can fire a tool."
  [s]
  (try
    {:forms (vec (edamame/parse-string-all (str s)
                                           {:all true
                                            :auto-resolve {:current 'user}
                                            :readers (fn [_] identity)}))}
    (catch Exception e
      (let [d (or (ex-data e) {})
            ln (long (or (:row d) (:line d) 1))
            col (long (or (:col d) (:column d) 1))
            msg (or (:message d) (ex-message e) (str (class e)))
            detail (or (:error (clj-delims/enrich-parse-error (str s) e)) msg)
            hint (or (long-line-script-advice s msg)
                     "The script does not read as Clojure. Fix the named line and column, keep the script short and multi-line, and resubmit once.")]
        {:error {:kind :parse
                 :message (str "Workflow parse failed at line " ln ", col " col ": " detail)
                 :hint hint
                 :line ln
                 :col col}}))))

(defn preflight-script
  "Reject delimiter errors, unparsable forms, and forbidden direct calls
   before SCI evaluation begins (no partial tool side effects)."
  [s]
  (if-let [delim-err (check-delimiters s)]
    {:kind :delimiter
     :message delim-err
     :hint (long-line-script-advice s delim-err)}
    (let [parsed (parse-script-forms s)]
      (if-let [err (:error parsed)]
        err
        (if-let [sym (forbidden-workflow-call (:forms parsed))]
          (let [remedy (if (= 'Thread/sleep sym)
                         "Use (sleep-ms ms) (clamped 0..5000ms) or (t/job-output {:job_id id}) to poll background jobs."
                         "Use (t/read-file {:path ...}), (t/write-file ...), (t/shell ...), (sh-argv [...]), or (sh-many [...] cwd).")
                msg (str "run_workflow sandbox denies direct `" sym "` calls. " remedy)]
            {:kind :forbidden :message msg :hint msg})
          nil)))))

(def ^:private safe-shell-arg-re #"^[A-Za-z0-9_./:=@%+-]+$")

(defn shell-quote-arg
  "Quote one argv element for POSIX shell consumption, avoiding inline
   shell-escaping inside workflow :script strings."
  [x]
  (let [s (str x)]
    (if (re-matches safe-shell-arg-re s)
      s
      (str "'" (str/replace s "'" "'\\''") "'"))))

(defn normalize-shell-result
  "Normalize a `shell` tool result into the argv-helper receipt shape."
  [cmd res]
  (let [res (or res {})
        ok? (= :ok (:status res))
        stderr (or (:stderr res) (when-not ok? (:error/message res)) "")]
    {:cmd cmd
     :exit (or (:exit/code res) (:exit res))
     :stdout (or (:stdout res) "")
     :stderr stderr
     :ok? ok?
     :status (:status res)
     :failure/class (:failure/class res)
     :failure/hint (:failure/hint res)}))

(def guards-and-traps-block
  "Shared guards-and-traps register injected into both :hybrid and :codemode
   prompt blocks so LLMs see the denial seams before burning a round on them."
  (str "## GUARDS & TRAPS (each denial costs a whole round — switch forms, don't retry)\n"
       "- `:codemode-lock`: `shell` and `bb_eval` are locked in `:codemode`; `discover_tools` cannot unlock them. Use `run_workflow` with `(t/shell {:commands [...] :cwd ...})` or `(sh-many [...] cwd)` (or `(t/shell {:cmd ... :cwd ...})` for one command).\n"
       "- `:mode-fence`: `:codemode` advertises only `plan` + `run_workflow`; `:hybrid` allows direct `shell`/`edit_file`/`read_file` alongside `run_workflow`. Trust `## TURBO CODE MODE` in the harness block instead of probing a locked tool.\n"
       "- `:shell-batch-gate`: after 4 single-command `shell` calls, batch with `shell {:commands [...]}` or `run_workflow`.\n"
       "- `:repl-gate`: production `.clj`/`.cljc`/`.cljs`/`.bb` edits (including batched `:files`) require a substantive `repl_eval` first; test files are exempt.\n"
       "- Sandbox traps: `run_workflow` forbids `slurp`, `spit`, `Thread/sleep`, `Long/parseLong`, `java.util.regex.Pattern/quote`, Java interop (`(.getMessage e)`), and nested `run_workflow`
         (`sandbox denies direct <sym>`); for exceptions `ex-message`/`ex-data`,
         for files/search/processes `t/read-file`, `t/search`, `t/shell`, `t/write-file`, `t/repl-eval`. For scratch file I/O use paths under the repo or `~/.opencrabs/state/tmp`; `/tmp` is denied as an unsafe path.\n"
       "- EDIT-SHAPE/ANCHOR: inside `run_workflow` use `(edit-many [{:path p :old a :new b}])` or `(t/edit-file {:path p :old a :new b})`; every entry needs `:path`. Re-read before matching `old_text`.\n"
       "- BIG CONTENT: put large strings or payloads in `run_workflow`'s `:args` map and reference `args` from `:script` (no Clojure escaping), or call `edit_file` / `t/edit-file` directly with `:path`.\n"
       "- `DELIM/SYNTAX`: the whole `:script` is parsed before any tool fires (`Workflow parse failed` = zero inner tool calls); keep it short and multi-line, prefer `sh-many`/`edit-many`/`sh-argv`.\n"
       "- SHELL-ARGV: prefer `(sh-argv [\"bb\" \"lint\"] {:cwd cwd})`, `(bb-cmd [\"lint\"] {:cwd cwd})`, or `(git-cmd [\"status\" \"--short\"] {:cwd cwd})` over hand-quoted shell strings. For a real pipeline, call `(t/shell {:cmd ... :cwd cwd})` explicitly.\n"
       "- A denial is a receipt naming the working form — switch to it in the same turn.\n"))

(defn codemode-prompt-block
  "Compact tool-discipline prompt block injected when `:tools/mode` is
   `:hybrid` or `:codemode`, or nil in `:classic` mode."
  [cfg]
  (case (:tools/mode cfg)
    :hybrid
    (str "## HYBRID MINIMAL-CALL MODE (`:tools/mode hybrid`)\n"
         (when (:cwd cfg)
           (str "Active workspace (`cwd`): `" (:cwd cfg) "` — ALWAYS pass relative paths (e.g. `src/foo.clj`), never guess another repo path.\n"))
         "GOAL: Complete every task in the FEWEST possible tool calls (target 0–2 total calls, 0 errors).\n"
         "1. **Check `## TURN-0 PREFETCH` FIRST:** if all files you need are already shown in full (e.g. `12/12 lines`), DO NOT re-read them or run `ls`/`search` — answer directly (0 tool calls for read-only audits!) or jump straight to `edit_file` (1 tool call!).\n"
         "2. **Direct compound workhorses FIRST** — NEVER wrap 1–4 file reads, searches, edits, or tests in `run_workflow`.\n"
         "3. **Read ONCE if missing files:** batch ALL needed files in ONE `read_file {:paths [\"src/a.clj\" \"test/a_test.clj\"]}` call (up to 12 files), or `search {:path \"src\" :query \"...\" :context_lines 4}`.\n"
         "4. **Create + Edit + Verify in ONE SINGLE CALL:** use `edit_file {:files [{:path \"src/new.clj\" :content \"...\"} {:path \"src/old.clj\" :old_text ... :new_text ...}] :verify_cmd \"...\"}` — `:content` creates/overwrites new files alongside edits, and `:verify_cmd` runs in `cwd` right after writing (eliminating separate `write_file` and `shell` calls!).\n"
         "5. **Stop immediately once `verify_cmd` passes (exit 0):** never run redundant follow-up `shell` or `read_file` calls; skip `plan`, `beads`, `git_status` on small tasks.\n"
         "6. **Reserve `run_workflow`** strictly for 5+ file programmatic fan-outs or CodeGraph queries.\n"
         "7. **Edit-First, Never Scratch-Probe:** NEVER create `/tmp` scratch projects or run 3+ speculative syntax probes before editing. Make your batched `edit_file {:files [...] :verify_cmd \"...\"}` call by Round 1–2 and iterate directly on real compiler/test diagnostics.\n"
         "8. **Native Blood fast-path kernels (ONE `shell` call — trust directly, no redundant `find`/`grep` cross-checks):** `bb blood:scan [dir]` (recursive, binary-safe exact session EDN file/byte/error/denial/halt counts), `bb blood:brain <query>` (exact-phrase boosted full-text search over brain markdown), `bb blood:graph [--callers SYM] [dirs...]` (static Clojure CodeGraph: files/LOC/defs/tests/edges/caller paths).\n"
         "9. **Deliverables in Telegram:** `telegram_send_file` is ONLY available inside a live Telegram chat/topic (never in CLI/RSI/scheduled turns — write to disk with `t/write-file` instead). Inside a live Telegram chat/topic, upload `.md` reports, benchmarks, or file deliverables directly with `telegram_send_file`.\n"
         "10. **Runtime Limits (plan within them):** `spawn_subagent` cap `300s` default / `600s` max (split big tasks into parallel `<5m` worktrees); `run_workflow` cap `120s` default / `300s` max (`println` captured in `:stdout`/`:output`); round-budget cliff fires at 65% of max rounds (stop recon and run targeted tests, not 60s full suites mid-turn); `blood_file_search` skips files >1 MB and early-exits at `limit + 1`.\n"
         "11. **Workflow script hygiene (top failure class):** keep `:script` short and multi-line, prefer `sh-many`/`edit-many` over hand-rolled loops, use `(sleep-ms ms)` (0..5000ms) instead of `Thread/sleep`, and never call `slurp`, `spit`, `Thread/sleep`, or nested `run_workflow` (all sandbox errors); an empty `:script` is also rejected.\n"
         guards-and-traps-block
         "VERIFY ONCE, THEN CITE: if the receipt already carries the proof (commit sha, tag, test count), cite it — do not re-run the same check or the same `run_workflow`. An identical `run_workflow` in one turn is replayed automatically: a replay means you already have the answer.\n"
         "Narrate mid-turn: 1 crisp sentence before each tool round.")

    :codemode
    (str "## TURBO CODE MODE (`:tools/mode codemode`)\n"
         "BE FAST: pack recon into ONE `run_workflow` (parallel reads + search + git-status), edits + `(verify-changed!)` into another. NEVER burn a round on a single read or `(t/help ...)`. Skip `beads`/`blackboard_ops`/`skill_manage` on small tasks.\n"
         "Narrate mid-turn: 1 sentence per tool round — learned, next.\n"
         guards-and-traps-block
         "VERIFY ONCE, THEN CITE: cite the receipt you hold (sha, tag, test count); an identical `run_workflow` in one turn replays automatically — never re-run it.\n"
         "Pre-loaded bindings: `cwd` / `repo`, `str/*`, `set/*`, `edn/read-string`, `json/parse-string`, `json/generate-string`.\n"
         "Batch & CodeGraph (8-wide):\n"
         "- `(inspect-repo dir)` | `(find-symbol \"ns/sym\")` | `(graph-impact \"ns/sym\")` | `(graph-context \"ns/sym\")` | `(graph-callees \"ns/sym\")` | `(call-path from to)`\n"
         "- `(file-outline p)` | `(read-range p 1 80)` | `(read-with-callers p \"ns/sym\")` | `(search-and-read pat dir 4)` | `(changed-files dir)` | `(diff-summary dir)`\n"
         "- `(read-many [\"a.clj\" \"b.clj\"])` | `(grep-many [\"pat1\" \"pat2\"] dir)` | `(edit-many [{:path p :old a :new b}])` | `(check-syntax [p])`\n"
         "- `(lint-changed dir)` (~150ms) | `(test-file p)` / `(run-ns-tests ['ns])` (~40ms in-proc) | `(verify-changed! dir)` | `(edit-and-verify! edits dir)`\n"
         "- `(sh-many [\"bb lint\" \"bb test:fast\"] cwd)` | `(parallel xs f)` | `(sleep-ms ms)` (0..5000ms) | `(t/ok! res)` | `(call-tool! \"name\" args)`\n"
         "- `(sh-argv [\"bb\" \"lint\"] {:cwd cwd})` | `(bb-cmd [\"lint\"] {:cwd cwd})` | `(git-cmd [\"status\" \"--short\"] {:cwd cwd})` — argv vectors, shell-quoted safely; pass `{:allow-fail? true}` for expected nonzero exits.\n"
         "Core `t/*` signatures:\n"
         "- `(t/read-file {:path p :start_line 1 :end_line 200})` | `(t/search {:pattern re :path dir})` | `(t/list-files {:path dir :glob \"*.clj\"})`\n"
         "- `(t/shell {:cmd \"...\" :cwd dir :timeout-ms 30000 :background false})` | `(t/shell {:commands [\"cmd1\" \"cmd2\"] :cwd dir})` | `(sh-many [\"cmd1\" \"cmd2\"] dir)` | `(t/job-output {:job_id id})` | `(t/job-kill {:job_id id})`\n"
         "- For edits use `(edit-many [{:path p :old a :new b}])` or `(t/edit-file {:path p :old a :new b})`; every edit entry must carry `:path`. Bare `edit_file {:files [...]}` with `:verify_cmd` is rejected by the outer harness.\n"
         "- `(t/git-status {:cwd dir})` | `(t/git-diff {:cwd dir})` | `(t/git-log {:cwd dir :limit 10})` | `(t/repo-map {:path dir :graph_op \"changes|architecture|wiring|impact|tests\" :query \"...\"})`\n"
         "- `(t/clj-edit {:path p :op \"replace_form\" :symbol \"ns/sym\" :code \"...\"})` (ops: `read_form`, `replace_form`, `insert_after`, `delete_form`)\n"
         "- `(t/edit-file {:path p :old \"...\" :new \"...\"})` | `(t/write-file {:path p :content \"...\"})` | `(t/repl-eval {:code \"...\" :cwd dir})`\n"
         "- `(t/telegram-send-file {:path p :caption \"...\"})` (live Telegram chat/topic only; else `t/write-file`) | `(t/web-search {:query q})` | `(t/browser-read {:url u})`\n"
         "- `(t/session-search {:query q})` | `(t/read-session-turns {:from 1 :to 5})` | `(t/spawn-subagent {:task \"...\" :worktree true})`\n"
         "- `(t/plan {:action \"start|complete\" :step 1})` | `(t/beads {:action \"add|claim|complete|ready|board\" :title \"...\" :id \"...\" :witness \"...\"})`\n"
         "Native Blood (`t/shell`): `bb blood:scan [dir]` | `bb blood:brain <query>` | `bb blood:graph [--callers SYM] [dirs...]`\n"
         "11. **Workflow script hygiene (top failure class):** keep `:script` short, split long one-liners into lines, use `sh-many`/`edit-many` over hand-rolled loops, use `(sleep-ms ms)` (0..5000ms) instead of `Thread/sleep`, and never call `slurp`, `spit`, `Thread/sleep`, or nested `run_workflow` — all sandbox errors; an empty `:script` is also rejected.\n"
         "Runtime limits: `run_workflow` cap `120s`/`300s` (`println` in `:stdout`); `spawn_subagent` cap `300s`/`600s` max (parallel `<5m` subtasks); round-budget cliff at 65% (targeted tests, not 60s suites); `blood_file_search` caps at `1 MB`.\n"
         "Specialist tools (`(t/help ...)`): tg_userbot, telegram_media, telegram_poll, generate_image, episodic_memory, taste_profile, query_graph, run_recipe, bb_eval, a2a_task, blood_session_scan, blood_brain_search, blood_file_search | All: `(t/list)`.")

    nil))

(def ^:private max-sleep-ms 5000)

(defn clamp-sleep-ms
  "Clamp a workflow sleep duration (ms) into the safe bound [0, 5000]."
  [ms]
  (let [n (cond
            (number? ms) (long ms)
            (string? ms) (or (parse-long (str/trim ms)) 0)
            :else 0)]
    (max 0 (min max-sleep-ms n))))

(defn- ns-sym->rel-path [ns-sym]
  (str (-> (str ns-sym)
           (str/replace "." "/")
           (str/replace "-" "_"))
       ".clj"))

(defn- ensure-cwd-classpath!
  "Ensure `<cwd>/src` and `<cwd>/test` are on Babashka's classpath when present."
  [cwd]
  (let [root (str (or cwd "."))
        sep java.io.File/pathSeparator
        existing (set (some-> (cp/get-classpath)
                              (str/split (re-pattern (java.util.regex.Pattern/quote sep)))))]
    (doseq [sub ["src" "test"]]
      (let [dir (fs/path root sub)]
        (when (fs/directory? dir)
          (let [d (str (fs/canonicalize dir))]
            (when-not (or (contains? existing d) (contains? existing (str dir)))
              (cp/add-classpath d))))))))

(defn- reload-project-deps!
  "Reload the file-backed project dependencies of `ns-sym` (and its source
   namespace) deepest-first, so an edited dependency cannot survive in this
   host JVM as a stale function object. Best-effort: a dep that refuses to
   reload is skipped, never fatal."
  [ns-sym]
  (let [s (str ns-sym)
        src-ns (when (str/ends-with? s "-test") (subs s 0 (- (count s) 5)))]
    (when (and src-ns (not= src-ns s))
      (try
        (eval (read-string
                ((requiring-resolve 'bb-agent.repl-selector/upstream-dep-reload-form)
                 (symbol src-ns) (symbol s))))
        (catch Exception _ nil))
      (try (require (symbol src-ns) :reload) (catch Exception _ nil)))))

(defn- require-test-ns!
  "Reload `ns-sym` and the project dependencies it was compiled against,
   falling back to `load-file` on `<cwd>/test/<ns-path>.clj`
   when `require` reports the namespace missing from classpath."
  [cwd ns-sym]
  (reload-project-deps! ns-sym)
  (try
    (require ns-sym :reload)
    (catch Exception e
      (let [missing? (or (instance? java.io.FileNotFoundException e)
                         (boolean (re-find #"(?i)Could not (?:find namespace|locate)"
                                           (str (ex-message e)))))
            candidate (fs/path (str (or cwd ".")) "test" (ns-sym->rel-path ns-sym))]
        (if (and missing? (fs/regular-file? candidate))
          (load-file (str candidate))
          (throw e))))))

(defn- run-in-host-ctx!
  "Execute `f` on a fresh daemon Thread so Babashka's thread-local SCI context
   is not pinned to the sandboxed `run_workflow` ctx (where `require` and
   `load-file` cannot locate `clojure.test` or repo namespaces)."
  [f]
  (let [p (promise)
        th (doto (Thread. (fn []
                            (try
                              (deliver p {:ok true :val (f)})
                              (catch Throwable t
                                (deliver p {:ok false :err t})))))
             (.setDaemon true))]
    (.start th)
    (try
      (let [res (deref p)]
        (if (:ok res)
          (:val res)
          (throw (:err res))))
      (catch InterruptedException e
        (.interrupt th)
        (throw e)))))

(defn- path->ns [p]
  (-> (str p)
      (str/replace #"^test/" "")
      (str/replace #"\.clj$" "")
      (str/replace "/" ".")
      (str/replace "_" "-")))

(defn edit-many-preflight
  "Validate a whole `edit-many` batch BEFORE any edit fires.

   Why: a botched upstream `args` lookup (string keys read from a keyword-keyed map)
   turned 12 entries into `{:path p :old nil :new nil}` and burned a whole turn on 12
   doomed `edit_file` calls. One malformed entry now fails the batch up front, naming
   the index, before a single write."
  [edits]
  (when-not (sequential? edits)
    (throw (ex-info "edit-many requires a sequential collection of edit maps."
                    {:edit-many/value edits})))
  (doseq [[idx entry] (map-indexed vector edits)]
    (when-not (map? entry)
      (throw (ex-info (str "edit-many entry " idx " is not a map.")
                      {:edit-many/index idx :edit-many/entry entry})))
    (let [blank? (fn [v] (or (nil? v) (and (string? v) (str/blank? v))))
          p (:path entry)]
      (when (blank? p)
        (throw (ex-info (str "edit-many entry " idx
                             " has no :path — every entry needs the file it edits.")
                        {:edit-many/index idx :edit-many/keys (set (keys entry))})))
      (let [usable? (some (fn [[a b]] (and (not (blank? (get entry a)))
                                           (not (blank? (get entry b)))))
                          [[:old_text :new_text] [:old :new]])
            overwrite? (contains? entry :content)
            multi? (seq (:edits entry))]
        (when-not (or usable? overwrite? multi?)
          (throw (ex-info
                  (str "edit-many entry " idx " (" p ") has no usable span: pass "
                       ":old/:new (or :old_text/:new_text) with non-blank values, "
                       "or :content to overwrite. Got old=" (pr-str (:old entry))
                       " new=" (pr-str (:new entry))
                       " keys=" (pr-str (vec (sort (map name (keys entry)))))
                       ". Nothing was written.")
                  {:edit-many/index idx
                   :edit-many/path p
                   :edit-many/keys (set (keys entry))}))))))
  edits)

(defn build-bindings
  "Build the Turbo Code Mode + CodeGraph SCI bindings map for one workflow run."
  [{:keys [cfg call-tool-fn parallel-fn check-cancel! inner-calls]}]
  (let [read-many-fn (fn [paths]
                       (into {}
                             (map vector paths
                                  (parallel-fn paths #(call-tool-fn "read_file" {:path (str %)})))))
        sh-argv-fn (fn sh-argv-fn
                     ([argv] (sh-argv-fn argv {}))
                     ([argv opts]
                      (let [opts (or opts {})
                            argv-vec (when (and (coll? argv) (not (map? argv)))
                                       (mapv str argv))]
                        (when-not (seq argv-vec)
                          (throw (ex-info "sh-argv requires a non-empty argv vector of command parts."
                                          {:argv argv})))
                        (let [cmd (str/join " " (map shell-quote-arg argv-vec))
                              call-opts (assoc (dissoc opts :allow-fail?)
                                               :cmd cmd
                                               :cwd (str (or (:cwd opts) (:cwd cfg) ".")))
                              res (call-tool-fn "shell" call-opts)
                              norm (normalize-shell-result cmd res)]
                          (if (or (:allow-fail? opts) (:ok? norm))
                            norm
                            (throw (ex-info
                                    (str "Shell command failed (exit " (:exit norm) "): " (:cmd norm)
                                         (when-let [cls (some-> norm :failure/class name)]
                                           (str " (class :" cls ")"))
                                         (when-let [hint (when (string? (:failure/hint norm))
                                                            (not-empty (:failure/hint norm)))]
                                           (str ": " hint))
                                         (when (not-empty (:stderr norm))
                                           (str " | " (:stderr norm))))
                                    (assoc norm :tool/name "shell"))))))))
        bb-cmd-fn (fn bb-cmd-fn
                    ([args] (bb-cmd-fn args {}))
                    ([args opts]
                     (sh-argv-fn (into ["bb"] (map str args)) opts)))
        git-cmd-fn (fn git-cmd-fn
                     ([args] (git-cmd-fn args {}))
                     ([args opts]
                      (sh-argv-fn (into ["git"] (map str args)) opts)))
        sh-many-fn (fn sh-many-fn
                     ([cmds] (sh-many-fn cmds nil))
                     ([cmds cwd]
                      (mapv (fn [chunk]
                              (check-cancel!)
                              (call-tool-fn "shell"
                                            (cond-> {:commands (mapv str chunk)}
                                              cwd (assoc :cwd (str cwd)))))
                            (partition-all 12 cmds))))
        grep-many-fn (fn grep-many-fn
                       ([patterns] (grep-many-fn patterns nil))
                       ([patterns dir]
                        (into {}
                              (map vector patterns
                                   (parallel-fn patterns
                                                (fn [pat]
                                                  (call-tool-fn "search"
                                                                (cond-> {:pattern (str pat)}
                                                                  dir (assoc :path (str dir))))))))))
        edit-many-fn (fn [edits]
                       (mapv (fn [chunk]
                               (check-cancel!)
                               (call-tool-fn "edit_file"
                                             {:files (mapv #(if (map? %) % {}) chunk)}))
                             (partition-all 12 (edit-many-preflight edits))))
        inspect-repo-fn (fn inspect-repo-fn
                          ([] (inspect-repo-fn (:cwd cfg)))
                          ([dir]
                           (let [d (str (or dir (:cwd cfg) "."))
                                 [st lg ls] (parallel-fn
                                             [(fn [] (call-tool-fn "git_status" {:cwd d}))
                                              (fn [] (call-tool-fn "git_log" {:cwd d :limit 5 :oneline true}))
                                              (fn [] (call-tool-fn "list_files" {:path d :max_depth 2 :max_results 60}))])]
                             {:git-status st :git-log lg :files ls})))
        graph-impact-fn (fn graph-impact-fn
                          ([sym] (graph-impact-fn sym (:cwd cfg)))
                          ([sym dir]
                           (code-graph/query (str (or dir (:cwd cfg) "."))
                                             {:graph_op "impact" :query (str sym)})))
        find-symbol-fn (fn find-symbol-fn
                         ([sym] (find-symbol-fn sym (:cwd cfg)))
                         ([sym dir]
                          (code-graph/query (str (or dir (:cwd cfg) "."))
                                            {:graph_op "lookup" :query (str sym)})))
        call-path-fn (fn call-path-fn
                       ([from-sym to-sym] (call-path-fn from-sym to-sym (:cwd cfg)))
                       ([from-sym to-sym dir]
                        (code-graph/query (str (or dir (:cwd cfg) "."))
                                          {:graph_op "path" :query (str from-sym) :target (str to-sym)})))
        diff-summary-fn (fn diff-summary-fn
                          ([] (diff-summary-fn (:cwd cfg)))
                          ([dir]
                           (let [d (str (or dir (:cwd cfg) "."))
                                 [diff-res report]
                                 (parallel-fn
                                  [(fn [] (call-tool-fn "git_diff" {:cwd d :stat true}))
                                   (fn [] (graph-changes/analyze {:root d :mode :combined}))])]
                             {:stat (or (:stdout diff-res) (:output diff-res) "")
                              :files (vec (:files report))
                              :affected-tests (vec (:tests report))
                              :architecture (:architecture report)})))
        affected-tests-fn (fn affected-tests-fn
                            ([] (affected-tests-fn (:cwd cfg)))
                            ([dir]
                             (let [d (str (or dir (:cwd cfg) "."))
                                   report (graph-changes/analyze {:root d :mode :combined})]
                               {:files (vec (:files report))
                                :tests (vec (:tests report))
                                :architecture (:architecture report)
                                :coverage (:coverage report)})))
        read-with-callers-fn (fn read-with-callers-fn
                               ([path sym] (read-with-callers-fn path sym (:cwd cfg)))
                               ([path sym dir]
                                (let [d (str (or dir (:cwd cfg) "."))
                                      [form callers]
                                      (parallel-fn
                                       [(fn [] (call-tool-fn "clj_edit" {:path (str path) :op "read_form" :symbol (str sym)}))
                                        (fn [] (code-graph/query d {:graph_op "callers" :query (str sym)}))])]
                                  {:path (str path) :symbol (str sym) :form form :callers callers})))
        sleep-ms-fn (fn [ms]
                      (check-cancel!)
                      (let [n (clamp-sleep-ms ms)]
                        (when (pos? n)
                          (Thread/sleep (long n)))
                        {:slept-ms n}))
        run-ns-tests-fn (fn [ns-names]
                          (let [cwd (:cwd cfg)
                                syms (mapv #(symbol (str %)) ns-names)
                                out (java.io.StringWriter.)
                                summary (run-in-host-ctx!
                                         (fn []
                                           (binding [*out* out
                                                     clj-test/*test-out* out]
                                             (ensure-cwd-classpath! cwd)
                                             (doseq [s syms]
                                               (require-test-ns! cwd s))
                                             (apply clj-test/run-tests syms))))
                                ok? (and (zero? (:fail summary 0)) (zero? (:error summary 0)))]
                            (swap! inner-calls conj {:tool/name "repl_eval"
                                                     :tool/args {:action "test" :namespaces (mapv str syms)}
                                                     :status (if ok? :ok :error)})
                            (assoc summary :status (if ok? :ok :error) :output (str out))))
        lint-changed-fn (fn lint-changed-fn
                          ([] (lint-changed-fn (:cwd cfg)))
                          ([dir]
                           (let [d (str (or dir (:cwd cfg) "."))
                                 changed (->> (:files (graph-changes/analyze {:root d :mode :combined}))
                                              (filter #(str/ends-with? (str %) ".clj"))
                                              vec)]
                             (if (empty? changed)
                               {:status :ok :skipped? true :files []}
                               (call-tool-fn "shell"
                                             {:cwd d
                                              :cmd (str "clj-kondo --lint " (str/join " " (map #(pr-str (str %)) changed)))
                                              :timeout-ms 15000})))))
        verify-changed-fn (fn verify-changed-fn
                            ([] (verify-changed-fn (:cwd cfg)))
                            ([dir]
                             (let [d (str (or dir (:cwd cfg) "."))
                                   analysis (affected-tests-fn d)
                                   changed (filterv #(str/ends-with? (str %) ".clj") (:files analysis))
                                   test-files (vec (:tests analysis))
                                   test-nss (mapv path->ns test-files)
                                   [lint-res test-res]
                                   (parallel-fn
                                    [(fn []
                                       (if (empty? changed)
                                         {:status :ok :skipped? true :files []}
                                         (call-tool-fn "shell"
                                                       {:cwd d
                                                        :cmd (str "clj-kondo --lint " (str/join " " (map #(pr-str (str %)) changed)))
                                                        :timeout-ms 15000})))
                                     (fn []
                                       (if (empty? test-nss)
                                         {:status :ok :skipped? true :tests []}
                                         (let [reqs (str/join " " (map #(str "(quote [" % "])") test-nss))
                                               syms (str/join " " (map #(str "(quote " % ")") test-nss))]
                                           (call-tool-fn "shell"
                                                         {:cwd d
                                                          :cmd (str "bb -e '(require (quote [clojure.test :as t]) " reqs
                                                                    ") (let [r (t/run-tests " syms
                                                                    ")] (System/exit (+ (:fail r) (:error r))))'")
                                                          :timeout-ms 45000}))))])]
                               {:changed changed
                                :affected-tests test-files
                                :architecture (:architecture analysis)
                                :lint lint-res
                                :tests test-res
                                :ok? (and (= :ok (:status lint-res))
                                          (= :ok (:status test-res)))})))
        edit-and-verify-fn (fn edit-and-verify-fn
                             ([edits] (edit-and-verify-fn edits (:cwd cfg)))
                             ([edits dir]
                              (let [d (str (or dir (:cwd cfg) "."))
                                    paths (->> edits (keep :path) distinct vec)
                                    snapshots (into {}
                                                    (keep (fn [p]
                                                            (let [f (java.io.File. (str p))]
                                                              (when (.isFile f)
                                                                [p (slurp f)]))))
                                                    paths)
                                    edit-results (edit-many-fn edits)
                                    verify (verify-changed-fn d)
                                    lint-failed? (= :error (get-in verify [:lint :status]))]
                                (if lint-failed?
                                  (do
                                    (doseq [[p orig] snapshots]
                                      (spit (str p) orig))
                                    {:ok? false
                                     :rolled-back? true
                                     :restored-files (vec (keys snapshots))
                                     :edits edit-results
                                     :verify verify})
                                  {:ok? (boolean (:ok? verify))
                                   :rolled-back? false
                                   :edits edit-results
                                   :verify verify}))))]
    (merge
     (wf-kit/build-kit-bindings {:cfg cfg
                                 :call-tool-fn call-tool-fn
                                 :parallel-fn parallel-fn
                                 :inner-calls inner-calls
                                 :check-delimiters-fn check-delimiters})
     {'read-many (fn read-many [& args] (apply read-many-fn (take 1 args)))
      'sh-many (fn sh-many [& args] (apply sh-many-fn (take 2 args)))
      'sh-argv (fn sh-argv [& args] (apply sh-argv-fn (take 2 args)))
      'bb-cmd (fn bb-cmd [& args] (apply bb-cmd-fn (take 2 args)))
      'git-cmd (fn git-cmd [& args] (apply git-cmd-fn (take 2 args)))
      'grep-many (fn grep-many [& args] (apply grep-many-fn (take 2 args)))
      'edit-many edit-many-fn
      'inspect-repo inspect-repo-fn
      'graph-impact graph-impact-fn
      'find-symbol find-symbol-fn
      'call-path call-path-fn
      'diff-summary diff-summary-fn
      'affected-tests affected-tests-fn
      'read-with-callers read-with-callers-fn
      'run-ns-tests run-ns-tests-fn
      'sleep-ms sleep-ms-fn
      'lint-changed lint-changed-fn
      'verify-changed! verify-changed-fn
      'edit-and-verify! edit-and-verify-fn})))