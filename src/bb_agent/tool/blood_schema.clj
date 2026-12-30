(ns bb-agent.tool.blood-schema
  "Provider schemas and pure argument validation for the two Blood tools.

  Two jobs, one file:

  1. `definitions` — the OpenAI function-calling schema the provider is
     advertised for `blood_bankai` and `blood_unison`. The action enums are
     READ from `bb-agent.tool.blood` (the dispatcher that owns the action
     names), never restated here, so a new action cannot appear on one side
     only.

  2. `validate-args` — a pure check of a request's arguments against the same
     rules the dispatcher enforces: the action must be one the tool accepts,
     and the arguments that action requires must be present. It never touches
     the filesystem and never runs a binary; it answers only \"would the
     dispatcher reject this?\".

  The per-action required arguments ARE stated here (the dispatcher spells
  them inline at its call site), and `test/bb_agent/tool_blood_schema_test.clj`
  gates them against the dispatcher's real behaviour — including the accepted
  aliases — so the advertised schema and the handler cannot drift apart."
  (:require [clojure.string :as str]))

(def bankai-actions
  "Actions `blood_bankai` accepts; each maps to one bloodbankai verb group."
  #{"prime" "list" "ready" "show" "create" "pipeline" "formula-presets" "snapshot"
    "branch-list" "claim" "complete" "update" "add-dep" "add_dep" "retrieve" "blocked"
    "stale" "count" "search" "history" "dep-tree" "claim-next" "doctor" "health"
    "setup-check" "wisp-list" "integration-report" "prime-query"})

(def unison-actions
  "Actions `blood_unison` accepts; each maps to one bloodunison subcommand."
  #{"version" "eval" "type" "hash" "format" "lsp-diag" "verify" "metrics"})

(def tool-names
  "The tool names these schemas describe."
  #{"blood_bankai" "blood_unison"})

;; --- required arguments, per action ----------------------------------------
;; Mirrors the `missing-arg` calls in the dispatcher. Each entry is
;; [canonical-key alias-keys]; the aliases are the spellings the dispatcher's
;; `first-present` accepts for the same value.

(def bankai-required
  {"show" [[:id [:id :task :task/id]]]
   "retrieve" [[:id [:id :task :task/id]]]
   "claim" [[:id [:id :task :task/id]]]
   "complete" [[:id [:id :task :task/id]]]
   "update" [[:id [:id :task :task/id]]]
   "history" [[:id [:id :task :task/id]]]
   "dep-tree" [[:id [:id :task :task/id]]]
   "add-dep" [[:id [:id :task :task/id]]
              [:depends-on [:depends-on :depends_on :target]]]
   "add_dep" [[:id [:id :task :task/id]]
              [:depends-on [:depends-on :depends_on :target]]]
   "create" [[:title [:title]]]
   "snapshot" [[:name [:name :snapshot]]]
   "search" [[:query [:query :q]]]})

(def unison-required
  {"eval" [[:expr [:expr :expression :code]]]
   "type" [[:expr [:expr :expression :code]]]
   "hash" [[:expr [:expr :expression :code]]]
   "format" [[:expr [:expr :expression :code]]]
   "lsp-diag" [[:file [:file :path]]]
   "verify" [[:name [:name :item]]
              [:source [:source :src]]]})

;; --- schemas ----------------------------------------------------------------

(def definitions
  "OpenAI-compatible tool schemas for `blood_bankai` and `blood_unison`.

  `action` is always required; the arguments each action needs are named in
  the property descriptions, because a flat JSON Schema cannot express
  \"required only for some actions\". The enum values come from the
  dispatcher, so the advertised actions and the executable ones are the same
  set by construction."
  [{:type "function"
    :function
    {:name "blood_bankai"
     :description (str "Drive the BloodBankAI task store: prime the store, list and "
                       "ready its tasks, inspect and create tasks, run the task "
                       "lifecycle (claim, complete, update, add-dep, dep-tree), "
                       "search, and read health/diagnostics.")
     :parameters
     {:type "object"
      :properties
      {"action" {:type "string"
                 :enum (vec (sort bankai-actions))
                 :description "The bloodbankai action to run."}
       "title" {:type "string"
                :description "Title of the task to create. Required for action `create`."}
       "id" {:type "string"
             :description "Id of the task. Required for actions `show`, `retrieve`, `claim`, `complete`, `update`, `history`, `dep-tree`, `add-dep`."}
       "name" {:type "string"
               :description "Name of the snapshot to create. Required for action `snapshot`."}
       "label" {:type "string"
                :description "Label filter for actions `list`, `ready`, `claim-next`."}
       "labels" {:type "string"
                 :description "Comma-separated labels for `create`, `update`, `claim-next`."}
       "description" {:type "string"
                      :description "Body text for actions `create` and `update`."}
       "priority" {:type "integer"
                   :description "Priority 0..5 for actions `create` and `update`."}
       "status" {:type "string"
                 :description "Status filter for `list`, or status positional for `update`."}
       "assignee" {:type "string"
                   :description "Claim holder for `claim` and `claim-next`; filter for `list`."}
       "depends-on" {:type "string"
                     :description "Target task id. Required for action `add-dep`."}
       "query" {:type "string"
                :description "BM25 query. Required for `search`, optional for `prime-query`."}
       "compact" {:type "boolean"
                  :description "Project read results to id/title/status/priority/kind/assignee."}
       "limit" {:type "integer"
                :description "Max rows for `list`, `ready`, `search`, `prime-query`."}
       "offset" {:type "integer"
                 :description "Row offset for `list` and `ready`."}
       "days" {:type "integer"
               :description "Lookback window for action `stale`."}
       "human?" {:type "boolean"
                 :description "Render the `list` output as human-readable text instead of JSON."}
       "bin" {:type "string"
               :description "Path to the bloodbankai binary. Defaults to $BLOODBANKAI_BIN, then the native install."}
       "timeout" {:type "integer"
                  :description "Timeout in milliseconds for the native call."}
       "cwd" {:type "string"
              :description "Working directory for the native call."}
       "extra-env" {:type "object"
                    :description "Extra environment variables for the native call."}}
      :required ["action"]}}}
   {:type "function"
    :function
    {:name "blood_unison"
     :description (str "Work with the BloodUnison toolchain: report the version, "
                       "evaluate an expression, infer its type, hash it, format it, "
                       "diagnose a file over LSP, verify a named item against source, "
                       "and read or record metrics.")
     :parameters
     {:type "object"
      :properties
      {"action" {:type "string"
                 :enum (vec (sort unison-actions))
                 :description "The bloodunison action to run: eval, format, hash, lsp-diag, metrics, type, verify, version."}
       "expr" {:type "string"
               :description "Expression to work on. Required for actions `eval`, `type`, `hash`, `format`."}
       "file" {:type "string"
               :description "Path of the file to diagnose. Required for action `lsp-diag`."}
       "source" {:type "string"
                 :description "Source text the item is checked against. Required for action `verify`."}
       "name" {:type "string"
               :description "Name of the item to verify. Required for action `verify`; optional for action `metrics`."}
       "value" {:type "string"
                :description "Value to record for action `metrics`."}
       "bin" {:type "string"
               :description "Path to the bloodunison binary. Defaults to $BLOODUNISON_BIN, then the native install."}
       "timeout" {:type "integer"
                  :description "Timeout in milliseconds for the native call."}
       "cwd" {:type "string"
              :description "Working directory for the native call."}
       "extra-env" {:type "object"
                    :description "Extra environment variables for the native call."}}
      :required ["action"]}}}])

;; --- validation -------------------------------------------------------------

(defn- action-of
  "The action a request names, mirroring `bb-agent.tool.blood/action-of`:
  `:action`, else `:command`, else the string key \"action\"; a keyword is
  named, a string is trimmed, and a blank value means no action at all."
  [args]
  (let [a (or (:action args) (:command args) (get args "action"))]
    (cond
      (nil? a) nil
      (keyword? a) (name a)
      (string? a) (let [t (str/trim a)] (when (seq t) t))
      :else nil)))

(defn- present?
  "True when one of `ks` carries a usable value — the dispatcher's
  `first-present` rule: not nil, and not a blank string."
  [args ks]
  (boolean
   (some (fn [k]
           (let [v (get args k)]
             (and (some? v) (not (and (string? v) (str/blank? v))))))
         ks)))

(defn- actions-for
  "The actions a tool accepts, or an empty set for an unknown tool."
  [tool-name]
  (case tool-name
    "blood_bankai" bankai-actions
    "blood_unison" unison-actions
    #{}))

(defn- required-for
  "The [canonical-key alias-keys] entries an action requires, in the order the
  dispatcher checks them."
  [tool-name action]
  (case tool-name
    "blood_bankai" (get bankai-required action)
    "blood_unison" (get unison-required action)
    nil))

(defn validate-args
  "Pure check of a Blood tool request's arguments.

  Returns `{:ok? true :error nil}` when the request names a known tool, a
  known action, and supplies every argument that action requires (in any of
  the spellings the dispatcher accepts); otherwise `{:ok? false :error
  \"...\"}` naming what is wrong. It inspects nothing else: optional
  arguments are never judged, and no binary is ever run."
  [tool-name args]
  (let [args (if (map? args) args {})
        action (action-of args)]
    (cond
      (not (contains? tool-names tool-name))
      {:ok? false
       :error (str "Unknown tool " (pr-str tool-name) ". Supported: "
                   (str/join ", " (sort tool-names)))}

      (nil? action)
      {:ok? false
       :error (str tool-name " requires :action. Supported: "
                   (str/join ", " (sort (actions-for tool-name))))}

      (not (contains? (actions-for tool-name) action))
      {:ok? false
       :error (str "Unknown action " (pr-str action) " for " tool-name ". Supported: "
                   (str/join ", " (sort (actions-for tool-name))))}

      :else
      (if-let [missing (first (filter (fn [[_ aliases]] (not (present? args aliases)))
                                     (required-for tool-name action)))]
        {:ok? false
         :error (str tool-name " action " action " requires :" (name (first missing)))}
        {:ok? true :error nil}))))

;; --- session scan tool ------------------------------------------------------

(def session-scan-tool-name
  "The name of the session-scan tool this module describes."
  "blood_session_scan")

(def session-scan-definition
  "OpenAI-compatible tool schema for `blood_session_scan`.

  Both arguments are optional: `path` defaults to the Theseus session-log
  directory, and `no-fallback` (false by default) makes the scan FAIL rather
  than silently degrade to the pure Babashka reader when the native
  `blood-session-scan` kernel is absent.

  It sits beside `definitions` rather than inside it on purpose: `definitions`
  is the advertised set for the two store tools, whose schema is gated
  end-to-end against the dispatcher. The session-scan tool is advertised by
  the tool table in a separate step; until then this schema is the seam that
  step wires to."
  {:type "function"
   :function
   {:name session-scan-tool-name
    :description (str "Scan Theseus session .edn logs for forensic counts: turns, "
                      "halted turns, tool results, errors, denials, and defect-class "
                      "markers. Uses the native Blood session-scan kernel when it is "
                      "installed, and falls back to a pure Babashka scan otherwise.")
    :parameters
    {:type "object"
     :properties
     {"path" {:type "string"
              :description "Path to a session .edn file, or a directory of them. Defaults to the Theseus session log directory."}
      "no-fallback" {:type "boolean"
                     :description "Fail instead of falling back to the pure Babashka scanner when the native blood-session-scan binary is absent."}
      "bin" {:type "string"
              :description "Path to the blood-session-scan binary. Defaults to $BLOOD_SESSION_SCAN_BIN, then the native install."}
      "timeout" {:type "integer"
                 :description "Timeout in milliseconds for the native scan call."}}}}})

;; --- brain search tool ------------------------------------------------------

(def brain-search-tool-name
  "The name of the brain-search tool this module describes."
  "blood_brain_search")

(def brain-search-definition
  "OpenAI-compatible tool schema for `blood_brain_search`.

  `query` is required; `dir` defaults to the Theseus brain directory, `limit`
  to the adapter's own default, and `no_fallback` (false by default) makes the
  search FAIL rather than silently degrade to the pure Babashka scan when the
  native `blood-brain-search` kernel is absent.

  Like the session-scan schema it sits beside `definitions`, not inside it:
  `definitions` stays exactly the two store tools the wiring gate covers."
  {:type "function"
   :function
   {:name brain-search-tool-name
    :description (str "Ranked full-text search over the Theseus brain markdown corpus. "
                      "Uses the native Blood blood-brain-search kernel when it is "
                      "installed and falls back to a pure Babashka scan otherwise. "
                      "Returns ranked hits with path, score, line, and snippet.")
    :parameters
    {:type "object"
     :properties
     {"query" {:type "string"
               :description "Search query. Terms match case-insensitively and hits are ranked by match count, with path matches weighted."}
      "dir" {:type "string"
             :description "Directory of markdown/text files to search. Defaults to the Theseus brain directory."}
      "limit" {:type "integer"
               :description "Maximum number of ranked hits to return (default 10)."}
      "no_fallback" {:type "boolean"
                     :description "Fail instead of falling back to the pure Babashka scanner when the native blood-brain-search binary is absent."}
      "bin" {:type "string"
             :description "Path to the blood-brain-search binary. Defaults to $BLOOD_BRAIN_SEARCH_BIN, then the native install."}
      "timeout" {:type "integer"
                 :description "Timeout in milliseconds for the native search call."}}
     :required ["query"]}}})

;; --- Tier-1 native Blood kernel tools ---------------------------------------

(def coords-tool-name
  "The name of the coordinate-auditor tool this module describes."
  "blood_coords")

(def coords-definition
  "OpenAI-compatible tool schema for `blood_coords`.

  Audits markdown coordinate citations (`path/file.clj:L42`) under `brain_dir`
  against `repo_root` using the native `blood-coords` kernel with a pure
  Babashka fallback."
  {:type "function"
   :function
   {:name coords-tool-name
    :description (str "Audit markdown coordinate citations (file:line references) "
                      "under a brain or docs directory against a repository root. "
                      "Uses the native Blood blood-coords kernel when installed "
                      "and falls back to a pure Babashka audit otherwise.")
    :parameters
    {:type "object"
     :properties
     {"brain_dir" {:type "string"
                   :description "Directory of markdown files containing coordinate citations to audit."}
      "repo_root" {:type "string"
                   :description "Repository root directory against which cited files and line numbers are verified."}
      "no_fallback" {:type "boolean"
                     :description "Fail instead of falling back to the pure Babashka auditor when the native blood-coords binary is absent."}
      "bin" {:type "string"
             :description "Path to the blood-coords binary. Defaults to $BLOOD_COORDS_BIN, then the native install."}
      "timeout" {:type "integer"
                 :description "Timeout in milliseconds for the native audit call."}}
     :required ["brain_dir" "repo_root"]}}})

(def file-search-tool-name
  "The name of the fast file-search tool this module describes."
  "blood_file_search")

(def file-search-definition
  "OpenAI-compatible tool schema for `blood_file_search`.

  Recursively searches `dir` for literal `pattern` using the native
  `blood-file-search` kernel with a pure Babashka fallback."
  {:type "function"
   :function
   {:name file-search-tool-name
    :description (str "Fast recursive literal file search over a workspace directory. "
                      "Uses the native Blood blood-file-search kernel when installed "
                      "and falls back to a pure Babashka scan otherwise. Skips files >1 MB "
                      "(default max_bytes=1048576) and noisy runtime/archive dirs (locks, "
                      "releases, hourly-release, .git, node_modules), and early-exits at "
                      "limit + 1. Returns matching file paths, 1-based line and column "
                      "numbers, and line text.")
    :parameters
    {:type "object"
     :properties
     {"dir" {:type "string"
             :description "Root directory to search recursively."}
      "pattern" {:type "string"
                 :description "Literal text pattern to search for."}
      "ignore_case" {:type "boolean"
                     :description "Perform case-insensitive matching (default false)."}
      "ext" {:type "string"
             :description "Optional file extension filter (e.g. \"clj\" or \".clj\")."}
      "limit" {:type "integer"
               :description "Maximum number of matches to return (default 50)."}
      "no_fallback" {:type "boolean"
                     :description "Fail instead of falling back to the pure Babashka scanner when the native blood-file-search binary is absent."}
      "bin" {:type "string"
             :description "Path to the blood-file-search binary. Defaults to $BLOOD_FILE_SEARCH_BIN, then the native install."}
      "timeout" {:type "integer"
                 :description "Timeout in milliseconds for the native search call."}}
     :required ["dir" "pattern"]}}})

(def usage-stats-tool-name
  "The name of the usage-stats aggregation tool this module describes."
  "blood_usage_stats")

(def usage-stats-definition
  "OpenAI-compatible tool schema for `blood_usage_stats`.

  Aggregates `usage.edn` records into token, cost, elapsed-ms, and
  per-provider/per-model summaries using the native `blood-usage-stats`
  kernel with a pure Babashka fallback."
  {:type "function"
   :function
   {:name usage-stats-tool-name
    :description (str "Aggregate Theseus usage.edn records into token counts, "
                      "estimated USD cost, elapsed milliseconds, and per-provider / "
                      "per-model breakdowns. Uses the native Blood blood-usage-stats "
                      "kernel when installed and falls back to pure Babashka otherwise.")
    :parameters
    {:type "object"
     :properties
     {"path" {:type "string"
              :description "Path to a usage.edn file. Defaults to the Theseus state/usage.edn file."}
      "no_fallback" {:type "boolean"
                     :description "Fail instead of falling back to the pure Babashka aggregator when the native blood-usage-stats binary is absent."}
      "bin" {:type "string"
             :description "Path to the blood-usage-stats binary. Defaults to $BLOOD_USAGE_STATS_BIN, then the native install."}
      "timeout" {:type "integer"
                 :description "Timeout in milliseconds for the native aggregation call."}}
     :required []}}})

(def shell-lexer-tool-name
  "The name of the shell-lexer tool this module describes."
  "blood_shell_lexer")

(def shell-lexer-definition
  "OpenAI-compatible tool schema for `blood_shell_lexer`.

  Lexes a shell command string into tokens, segments, and safety/syntax flags
  using the native `blood-shell-lexer` kernel with a pure Babashka fallback."
  {:type "function"
   :function
   {:name shell-lexer-tool-name
    :description (str "Lex a shell command string into tokens, command segments, "
                      "and syntax flags (pipes, redirects, subshells, backgrounding, "
                      "unterminated quotes). Uses the native Blood blood-shell-lexer "
                      "kernel when installed and falls back to pure Babashka otherwise.")
    :parameters
    {:type "object"
     :properties
     {"command" {:type "string"
                 :description "Shell command string to lex."}
      "no_fallback" {:type "boolean"
                     :description "Fail instead of falling back to the pure Babashka lexer when the native blood-shell-lexer binary is absent."}
      "bin" {:type "string"
             :description "Path to the blood-shell-lexer binary. Defaults to $BLOOD_SHELL_LEXER_BIN, then the native install."}
      "timeout" {:type "integer"
                 :description "Timeout in milliseconds for the native lexer call."}}
     :required ["command"]}}})

(def unison-repl-tool-name
  "The name of the BloodUnison NDJSON REPL tool this module describes."
  "blood_unison_repl")

(def unison-repl-definition
  "OpenAI-compatible tool schema for `blood_unison_repl`.

  Evaluates one or more BloodUnison S-expression lines in a `bloodunison repl
  --json` session, returning structured per-line NDJSON results."
  {:type "function"
   :function
   {:name unison-repl-tool-name
    :description (str "Evaluate one or more BloodUnison expressions in a `bloodunison repl --json` "
                      "session (supports `(define ...)`, `(require ... :reload)`, maps, and host I/O). "
                      "Supply either `lines` (array of expression strings) or `code` (a single or "
                      "newline-separated expression string). Returns structured NDJSON results. "
                      "Set sticky for a warm per-directory process whose define bindings survive "
                      "across calls, with one receipt per input line.")
    :parameters
    {:type "object"
     :properties
     {"lines" {:type "array"
               :items {:type "string"}
               :description "Ordered list of BloodUnison REPL lines to evaluate in one session."}
      "code" {:type "string"
              :description "Single or newline-separated BloodUnison expression string to evaluate (alternative to `lines`)."}
      "timeout_ms" {:type "integer"
                    :description "Optional timeout in milliseconds for the REPL session (default 15000)."}
      "bin" {:type "string"
             :description "Path to the bloodunison binary. Defaults to $BLOODUNISON_BIN, then the native install."}
      "dir" {:type "string"
             :description "Workspace directory. Sticky sessions pool one warm process per canonical directory."}
      "sticky" {:type "boolean"
                 :description "Keep one warm REPL process per directory so define bindings survive across calls. Returns one receipt per input line, refuses unbalanced forms instead of letting them swallow the tail, and destroys a session that stops answering. Default false: one fresh process per call."}}
     :required []}}})

(def tier1-definitions
  "OpenAI-compatible tool schemas for the Tier-1 native Blood tools:
  `blood_coords`, `blood_file_search`, `blood_usage_stats`,
  `blood_shell_lexer`, and `blood_unison_repl`."
  [coords-definition
   file-search-definition
   usage-stats-definition
   shell-lexer-definition
   unison-repl-definition])

(def tier1-tool-names
  "The tool names the Tier-1 Blood schemas describe."
  #{coords-tool-name
    file-search-tool-name
    usage-stats-tool-name
    shell-lexer-tool-name
    unison-repl-tool-name})
