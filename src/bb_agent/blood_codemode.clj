(ns bb-agent.blood-codemode
  "Ergonomic helpers for Code Mode / run_workflow scripts over the Blood
  adapters.

  One concern: give a workflow script short, memorable verbs instead of
  adapter-qualified names. Every helper delegates to exactly one underlying
  adapter call and hands back that call's receipt unchanged.

  Two rules hold across the whole surface:
    * A missing binary, a timeout, or a throwing adapter is a value, never an
      exception. A helper whose adapter throws returns
      {:ok? false :error :exception :err \"<message>\"}.
    * Helpers invent no state. `brepl-eval!` is the only stateful one, and it
      hands the session back inside its receipt.

  `bindings-map` is the injection point: a symbol -> fn map a SCI or
  run_workflow script can splice into its environment."
  (:require [bb-agent.blood-bankai :as bankai]
            [bb-agent.blood-bankai-sync :as bbsync]
            [bb-agent.blood-unison :as unison]
            [bb-agent.blood-unison-repl :as unison-repl]
            [bb-agent.blood-marrow-session :as marrow-session]
            [bb-agent.blood-verify :as bv]
            [bb-agent.blood-repl :as brepl]
            [bb-agent.blood-doctor :as doctor]
            [bb-agent.blood-health-watch :as watch]
            [bb-agent.blood-session-scan :as session-scan]
            [bb-agent.blood-brain-search :as brain-search]
            [bb-agent.blood-coords :as blood-coords]
            [bb-agent.blood-db :as blood-db]
            [bb-agent.blood-db-codegraph :as blood-db-codegraph]
            [bb-agent.blood-db-query :as blood-db-query]
            [bb-agent.blood-file-search :as blood-file-search]
            [bb-agent.blood-usage-stats :as blood-usage-stats]
            [bb-agent.blood-shell-lexer :as blood-shell-lexer]
            [bb-agent.config :as config]
            [clojure.string :as str]))

(defn- safely
  "Run `thunk` and turn a thrown exception into a uniform failure receipt, so
  no adapter throw escapes into a workflow script."
  [thunk]
  (try
    (thunk)
    (catch Throwable t
      {:ok? false
       :error :exception
       :err (str (or (ex-message t) t))})))

;; ---------------------------------------------------------------------------
;; bloodbankai - the task store
;; ---------------------------------------------------------------------------

(defn bbk-prime
  "Read the bloodbankai briefing - the one-screen primer an agent reads
  before it writes to the store."
  ([] (bbk-prime {}))
  ([opts] (safely #(bankai/prime opts))))

(defn bbk-ready
  "List the tasks an agent may start now, in policy order."
  ([] (bbk-ready {}))
  ([opts] (safely #(bankai/ready opts))))

(defn bbk-create!
  "File a new task in the bloodbankai store. `m` carries the task fields
  (:title :description :priority :kind :parent :labels) and the run opts
  (:bin :timeout :cwd :extra-env) in one map."
  [m]
  (safely #(bankai/create! m)))

(defn bbk-presets
  "List the built-in formula preset names."
  ([] (bbk-presets {}))
  ([opts] (safely #(bankai/formula-presets opts))))

;; ---------------------------------------------------------------------------
;; blood-bankai-sync - the Beads -> BloodBankai migration
;; ---------------------------------------------------------------------------

(defn bbk-sync-plan
  "Plan the Beads -> BloodBankai migration without touching the store.

  `beads` is a seq of Beads bead maps; `existing-tasks` is the task list
  already in the BloodBankai store. Returns the plan the sync module
  computes: {:to-create [...] :skipped [...] :existing-count n}."
  [beads existing-tasks]
  (safely #(bbsync/plan-sync beads existing-tasks)))

(defn bbk-sync!
  "Create the BloodBankai tasks missing for `beads`.

  With one argument the opts map is empty; with two it carries :dry-run?
  :cwd :bin :existing-tasks plus anything `blood-bankai` accepts
  (:timeout :extra-env). A dry run plans and creates nothing."
  ([beads] (bbk-sync! beads {}))
  ([beads opts] (safely #(bbsync/sync! beads opts))))

;; ---------------------------------------------------------------------------
;; bloodunison / blood-verify - the compiler bridge
;; ---------------------------------------------------------------------------

(defn bu-eval
  "Evaluate one expression with bloodunison."
  ([expr] (bu-eval expr {}))
  ([expr opts] (safely #(unison/eval-expr expr opts))))

(defn bu-type
  "Report the inferred type of one expression."
  ([expr] (bu-type expr {}))
  ([expr opts] (safely #(unison/type-expr expr opts))))

(defn bu-hash
  "Content hash of one expression: {:ok? bool :hash str-or-nil :err str}."
  ([expr] (bu-hash expr {}))
  ([expr opts] (safely #(bv/content-hash expr opts))))

(defn bu-lsp
  "LSP diagnostics for one file, parsed into {:line :col :message :raw} maps
  with a :clean? verdict."
  ([file] (bu-lsp file {}))
  ([file opts] (safely #(bv/lsp-check-file! file opts))))

(defn bu-verify
  "Verify one named snippet inside `source`:
  {:ok? bool :name str :out str :err str}."
  ([name source] (bu-verify name source {}))
  ([name source opts] (safely #(bv/verify-snippet! name source opts))))

(defn bu-repl-eval!
  "Evaluate one or more expressions in the `bloodunison repl --json` NDJSON REPL.

  `lines` may be a vector/seq of expression strings or a single (optionally
  newline-separated) expression string. Delegates to
  `bb-agent.blood-unison-repl/eval-session!`."
  ([lines] (bu-repl-eval! lines {}))
  ([lines opts]
   (let [line-vec (cond
                    (string? lines) (->> (str/split-lines lines)
                                         (remove str/blank?)
                                         vec)
                    (sequential? lines) (mapv str lines)
                    (nil? lines) []
                    :else [(str lines)])]
     (safely #(unison-repl/eval-session! line-vec opts)))))

;; ---------------------------------------------------------------------------
;; blood-repl - the Blood REPL session
;; ---------------------------------------------------------------------------

(defn brepl-eval!
  "Evaluate a Blood expression in a REPL session; the receipt carries the
  session back. With one argument the session starts fresh, with two it is
  the session to continue."
  ([expr] (brepl-eval! (brepl/new-session) expr))
  ([session expr] (brepl-eval! session expr {}))
  ([session expr opts] (safely #(brepl/eval! session expr opts))))

;; ---------------------------------------------------------------------------
;; blood-marrow-session - persistent warm Marrow NDJSON session
;; ---------------------------------------------------------------------------

(defn marrow-eval!
  "Evaluate an expression or Marrow command (`:doc`, `:where`, `:callers`,
  `:xray`, `:break`, `:fork`, `:back`, `:reset`, ...) in a persistent warm
  `bloodunison marrow --json` session."
  ([expr] (marrow-eval! expr {}))
  ([expr opts] (safely #(marrow-session/eval! expr opts))))

;; ---------------------------------------------------------------------------
;; blood-doctor - operator health
;; ---------------------------------------------------------------------------

(defn doctor!
  "Operator health and latency report for the Babashka x Blood hybrid."
  ([] (doctor! {}))
  ([opts] (safely #(doctor/doctor! opts))))

;; ---------------------------------------------------------------------------
;; blood-health-watch - latency drift and missing binaries
;; ---------------------------------------------------------------------------

(defn watch!
  "Check the hybrid toolchain against a saved blood-bench baseline.

  `baseline-path` is the saved report to compare against. With no baseline
  the check reads healthy: a machine nobody has baselined yet has nothing to
  have drifted from. `opts` may carry :n, :plan, :bins,
  :max-regression-pct and :update-baseline?.

  The receipt is the watcher's own: {:ok? bool :regressions [...] :missing
  [...] :improved [...] :summary str :current [...] :baseline-path str}."
  ([baseline-path] (watch! baseline-path {}))
  ([baseline-path opts] (safely #(watch/check! baseline-path opts))))

;; ---------------------------------------------------------------------------
;; blood-session-scan - forensic counts over session logs
;; ---------------------------------------------------------------------------

(defn scan-sessions!
  "Scan Theseus session logs for forensic counts: turns, halted turns, tool
  results, errors, denials, and the named defect-class markers.

  `path` is one `.edn` session file or a directory of them. `opts` may carry
  :bin, :timeout-ms and :no-fallback?. The native Blood scanner is used when
  its binary is present; pure Babashka otherwise.

  The receipt is the scanner's own: {:ok? bool :engine :blood|:babashka
  :data {:files n :turns n :errors n ...}}."
  ([path] (scan-sessions! path {}))
  ([path opts] (safely #(session-scan/scan! path opts))))

;; ---------------------------------------------------------------------------
;; blood-brain-search - ranked search over the Theseus brain corpus
;; ---------------------------------------------------------------------------

(defn- default-brain-dir
  "The corpus `search-brain!` reads when the caller names no directory: the
  brain markdown tree under the Theseus data home."
  []
  (str (config/home) "/brain"))

(defn search-brain!
  "Search the brain markdown corpus for `query`, best hit first.

  With one argument the corpus is the default brain directory under the
  Theseus home; with two the corpus is `dir`; with three `opts` is handed to
  the search adapter (:limit :bin :timeout-ms :no-fallback?).

  The receipt is the adapter's own: {:ok? bool :engine :blood|:babashka
  :data {:files_scanned n :total_hits n :hits [...]}}."
  ([query] (search-brain! (default-brain-dir) query))
  ([dir query] (search-brain! dir query {}))
  ([dir query opts] (safely #(brain-search/search! dir query opts))))

;; ---------------------------------------------------------------------------
;; Tier-1 native kernels: coords, file-search, usage-stats, shell-lexer
;; ---------------------------------------------------------------------------

(defn audit-coords!
  "Audit brain markdown `path:LINE` citations against `repo-root` using
  native Blood `blood-coords` (graceful Babashka fallback)."
  ([] (audit-coords! (default-brain-dir) (System/getProperty "user.dir")))
  ([brain-dir repo-root] (audit-coords! brain-dir repo-root {}))
  ([brain-dir repo-root opts] (safely #(blood-coords/audit! brain-dir repo-root opts))))

(defn search-files!
  "Binary-safe recursive literal workspace search using native Blood
  `blood-file-search` (graceful Babashka fallback)."
  ([dir pattern] (search-files! dir pattern {}))
  ([dir pattern opts] (safely #(blood-file-search/search! dir pattern opts))))

(defn usage-stats!
  "Single-pass `usage.edn` telemetry aggregation using native Blood
  `blood-usage-stats` (graceful Babashka fallback)."
  ([] (usage-stats! (str (config/home) "/state/usage.edn")))
  ([path] (usage-stats! path {}))
  ([path opts] (safely #(blood-usage-stats/aggregate! path opts))))

(defn lex-shell!
  "Lex a shell command string into tokens, segments, and safety flags using
  native Blood `blood-shell-lexer` (graceful Babashka fallback)."
  ([cmd] (lex-shell! cmd {}))
  ([cmd opts] (safely #(blood-shell-lexer/lex! cmd opts))))

;; ---------------------------------------------------------------------------
;; BloodDB v0.9.0 - Graph-RAG context, provenance blame, and CodeGraph query
;; ---------------------------------------------------------------------------

(defn blooddb-context!
  "Single-call Graph-RAG query over BloodDB (`theseus.bdb` by default)."
  ([opts] (blooddb-context! (blood-db/default-db-path) opts))
  ([db-path opts] (safely #(blood-db-query/context! db-path opts))))

(defn blooddb-blame
  "Return provenance/blame metadata for `id` in BloodDB (`theseus.bdb` by default)."
  ([id] (blooddb-blame (blood-db/default-db-path) id {}))
  ([db-path id] (blooddb-blame db-path id {}))
  ([db-path id opts] (safely #(blood-db-query/blame db-path id opts))))

(defn codegraph-context!
  "Single-call BloodDB Graph-RAG query over persisted CodeGraph nodes
  (`theseus.bdb` by default)."
  ([query] (codegraph-context! (blood-db/default-db-path) query {}))
  ([db-path query] (codegraph-context! db-path query {}))
  ([db-path query opts] (safely #(blood-db-codegraph/query-context! db-path query opts))))

;; ---------------------------------------------------------------------------
;; The helper list, the doc, and the injection map
;; ---------------------------------------------------------------------------

(def ^:private helper-entries
  "The one list of helpers: [symbol one-line-description]. `helpers-doc` and
  `bindings-map` both read from here, so the two cannot drift apart."
  [['bbk-prime "Read the bloodbankai briefing - the store's one-screen primer."]
   ['bbk-ready "List the tasks an agent may start now, in policy order."]
   ['bbk-create! "File a new task in the bloodbankai store."]
   ['bbk-presets "List the built-in formula preset names."]
   ['bbk-sync-plan "Plan the Beads -> BloodBankai migration."]
   ['bbk-sync! "Create the BloodBankai tasks missing for a set of beads."]
   ['bu-eval "Evaluate one expression with bloodunison."]
   ['bu-type "Report the inferred type of one expression."]
   ['bu-hash "Content hash of one expression."]
   ['bu-lsp "LSP diagnostics for one file, parsed."]
   ['bu-verify "Verify one named snippet inside source."]
   ['bu-repl-eval! "Evaluate one or more lines in the BloodUnison NDJSON REPL."]
   ['brepl-eval! "Evaluate a Blood expression in a REPL session."]
   ['marrow-eval! "Evaluate an expression or command in a persistent warm Marrow session."]
   ['doctor! "Health and latency report for the Blood toolchain."]
   ['watch! "Check the hybrid toolchain against a saved latency baseline."]
   ['scan-sessions! "Scan Theseus session logs for forensic counts."]
   ['search-brain! "Search the brain corpus for a query, ranked."]
   ['audit-coords! "Audit brain markdown path:LINE citations via native blood-coords."]
   ['search-files! "Binary-safe recursive literal search via native blood-file-search."]
   ['usage-stats! "Single-pass usage.edn telemetry aggregation via native blood-usage-stats."]
   ['lex-shell! "Lex a shell command into tokens, segments, and safety flags via native blood-shell-lexer."]
   ['blooddb-context! "Single-call Graph-RAG context query over BloodDB (theseus.bdb)."]
   ['blooddb-blame "Provenance/blame metadata lookup for a BloodDB record ID (theseus.bdb)."]
   ['codegraph-context! "Fast Graph-RAG query over persisted CodeGraph nodes in BloodDB."]
   ['helpers-doc "This description of every helper."]])

(def helpers-doc
  "Every helper in this namespace, one line each: the symbol, then what it
  does. Meant to be pasted into a workflow prompt or read from a script."
  (str "bb-agent.blood-codemode helpers (Code Mode / run_workflow):\n\n"
       (str/join "\n"
                 (map (fn [[sym desc]]
                        (format "  %-15s %s" (name sym) desc))
                      helper-entries))))

(def ^:private this-ns
  "The namespace the helpers live in, captured at compile time. `*ns*` cannot
  be used here: it is rebound to the caller's namespace, so resolving against
  it would look the helpers up in the wrong place."
  'bb-agent.blood-codemode)

(defn bindings-map
  "A symbol -> fn map for SCI / run_workflow injection.

  Every value is a thin lambda over its helper var, so a redefined helper
  (or a redefined adapter underneath it) still takes effect in a script that
  captured this map earlier."
  []
  (into {}
        (map (fn [[sym _]]
               [sym (if (= sym 'helpers-doc)
                      (fn [] helpers-doc)
                      (fn [& args] (apply (ns-resolve this-ns sym) args)))]))
        helper-entries))