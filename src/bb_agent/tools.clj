(ns bb-agent.tools
  "Tool definitions advertised to LLM providers (OpenAI function-calling
  format). One source of truth: the provider sends these verbatim, the
  handlers in bb-agent.tool.* execute them, and policy predicates see the
  same names."
  (:require [clojure.string]
            [bb-agent.workflow-helpers :as wf-helpers]
            [bb-agent.workspace-tool-schemas :as workspace]))

;; The Blood tool schemas (`blood_bankai`, `blood_unison`) live in
;; `bb-agent.tool.blood-schema`. They cannot come in through the `:require`
;; form above: that module pulls `bb-agent.tool.blood` -> `bb-agent.tool.common`
;; -> `bb-agent.tools`, and a load cycle is an error, not a warning. Resolve it
;; here instead — after this namespace exists, so the schemas still land in
;; `definitions` eagerly and the registry stays one source of truth.
(require '[bb-agent.tool.blood-schema :as blood-schema])

(def ^:private blood-schema-definitions
  "The Blood tool schemas, owned by `bb-agent.tool.blood-schema`."
  blood-schema/definitions)

(def ^:private blood-schema-tool-names
  "The tool names the Blood schemas describe."
  blood-schema/tool-names)

(def ^:private blood-session-scan-definition
  "The `blood_session_scan` tool schema, owned by `bb-agent.tool.blood-schema`.

  It sits beside `blood-schema/definitions` rather than inside it: the store
  tools' advertised set stays exactly the two store tools, and the scan tool
  joins the advertised registry on its own seam."
  blood-schema/session-scan-definition)

(def ^:private blood-session-scan-tool-name
  "The tool name the session-scan schema describes."
  blood-schema/session-scan-tool-name)

(def ^:private blood-brain-search-definition
  "The `blood_brain_search` tool schema, owned by
  `bb-agent.tool.blood-schema`. It joins the advertised registry on its own
  seam, beside the session-scan schema."
  blood-schema/brain-search-definition)

(def ^:private blood-brain-search-tool-name
  "The tool name the brain-search schema describes."
  blood-schema/brain-search-tool-name)

(def ^:private blood-tier1-definitions
  "The Tier-1 native Blood tool schemas (`blood_coords`, `blood_file_search`,
  `blood_shell_lexer`, `blood_unison_repl`), owned by
  `bb-agent.tool.blood-schema`."
  blood-schema/tier1-definitions)

(def ^:private blood-tier1-tool-names
  "The tool names the Tier-1 Blood schemas describe."
  blood-schema/tier1-tool-names)

(def ^:private base-definitions
  "Every tool definition except the ones owned by a schema module."
  (into workspace/definitions
   [{:type "function"
    :function
    {:name "telegram_send_file"
     :description "Send a local file to the current Telegram chat as a document or photo (Telegram sessions only)."
     :parameters
     {:type "object"
      :properties {"path" {:type "string" :description "Local file path to send"}
                   "caption" {:type "string" :description "Optional caption (max 1024 characters)"}
                   "photo?" {:type "boolean" :description "Send as photo instead of document (optional)"}}
      :required ["path"]}}}
   {:type "function"
    :function
    {:name "web_send_file"
     :description "Send a local file to the current web deck conversation as a downloadable artifact (web cockpit sessions only). Use it whenever the user is on the web deck and asks for a file, a report, or any generated output."
     :parameters
     {:type "object"
      :properties {"path" {:type "string" :description "Local file path to send"}
                   "caption" {:type "string" :description "Optional caption (max 200 characters)"}}
      :required ["path"]}}}
   {:type "function"
    :function
    {:name "web_search"
     :description (str "Search the web and return results (title, URL, snippet). "
                       "Keyless; read-only. Use it for anything you need to know "
                       "about the outside world: documentation, prices, news, APIs. "
                       "The query itself is visible to the search engine.")
     :parameters
     {:type "object"
      :properties {"query" {:type "string" :description "What to search for"}
                   "limit" {:type "integer" :description "Max results, 1-8 (default 5)"}}
      :required ["query"]}}}
   {:type "function"
    :function
    {:name "browser_read"
     :description "Read a public HTTPS web page through the local BrowserOS reader. Opens and closes one owned tab; cannot click, type, run scripts, or access credentials."
     :parameters
     {:type "object"
      :properties {"url" {:type "string" :description "Public HTTPS URL to read"}}
      :required ["url"]}}}
   {:type "function"
    :function
    {:name "a2a_task"
     :description (str "Send a task to a remote A2A agent and wait for its reply "
                       "(JSON-RPC message/send + tasks/get). Use it to borrow "
                       "capabilities this agent lacks: polished document "
                       "generation (xlsx with formulas, styled pdf/docx), image "
                       "analysis, or any skill the remote agent advertises. "
                       "The local OpenCrabs bridge is at http://127.0.0.1:18790. "
                       "Network side effect; subject to approval. The stored "
                       "bridge credential is attached only to localhost targets.")
     :parameters
     {:type "object"
      :properties {"url" {:type "string" :description "Base URL of the remote A2A agent (e.g. http://127.0.0.1:18790)"}
                   "text" {:type "string" :description "The task to send"}
                   "timeout-ms" {:type "integer" :description "Optional wait cap in milliseconds (default 180000, max 600000)"}}
      :required ["url" "text"]}}}
   {:type "function"
    :function
    {:name "read_session_turns"
     :description "Recover verbatim turns from the current session on disk. Pass from and to for an exact inclusive range (e.g. from [Turns A-B] provenance), or query for case-insensitive literal dialogue search with optional bounds. Max 10 turns per call."
     :parameters
     {:type "object"
      :properties {"from" {:type "integer" :description "0-based inclusive starting index or search continuation; search defaults to 0"}
                   "to" {:type "integer" :description "0-based inclusive ending index; search defaults to the end of history"}
                   "query" {:type "string" :description "Literal text to find in user messages and final replies; omit for range reads"}}}}}
   {:type "function"
    :function
    {:name "query_graph"
     :description "Run a read-only zero-daemon Datalog query or pull over Theseus's hydrated EDN state (memories/beliefs with :memory/supersedes refs, session summaries, and goals). Pass query=\"schema\" to inspect attributes and allowed predicates."
     :parameters
     {:type "object"
      :properties {"query" {:type "string" :description "EDN Datalog query vector (e.g. \"[:find ?t :where [?e :memory/status :confirmed] [?e :memory/text ?t]]\") or \"schema\""}
                   "pull" {:type "string" :description "Optional EDN pull pattern (e.g. \"[:memory/text {:memory/supersedes [:memory/id :memory/text]}]\")"}
                   "ref" {:type "string" :description "Lookup ref EDN for pull mode (e.g. \"[:memory/id \\\"m1\\\"]\" or \"[:goal/slug \\\"demo\\\"]\")"}
                   "limit" {:type "integer" :description "Optional max result rows (1-200, default 50)"}}
      :required []}}}
   {:type "function"
    :function
    {:name "repo_map"
     :description "Use graph_op for Clojure code navigation with query=namespace/var. Otherwise build a structural PageRank-ranked repository symbol & dependency map within a character budget, OR pass a single file path (or :file) for an instant line-numbered symbol outline (public + private) with optional paired test discovery (:include_tests true)."
     :parameters
     {:type "object"
      :properties {"path" {:type "string" :description "Root directory to map, or a single file path for an instant line-numbered symbol outline (default '.')"}
                   "graph_op" {:type "string" :enum ["lookup" "callers" "callees" "impact" "tests" "context" "path"
                                                     "architecture" "wiring" "siblings" "observations"
                                                     "relationships" "changes" "metrics" "planning"]
                               :description "Callers/callees follow calls; impact/tests follow references. Relationships: typed incoming/outgoing edges. Wiring: tool name. Observations: optional tool. Architecture, metrics and changes need no query."}
                   "targets" {:type "array" :items {:type "string"} :description "Planning capsule: qualified vars (defaults to query)"}
                   "mode" {:type "string" :enum ["combined" "staged" "unstaged" "release"] :description "Changes comparison (default combined)"}
                   "baseline" {:type "string" :description "Required release baseline revision"}
                   "candidate" {:type "string" :description "Release candidate revision (default HEAD)"}
                   "target" {:type "string" :description "Destination namespace/var for graph_op=path"}
                   "file" {:type "string" :description "Optional file path relative to :path for single-file symbol outline"}
                   "include_tests" {:type "boolean" :description "When outlining a file, also discover paired test files via find-related-tests (default false)"}
                   "query" {:type "string" :description "Graph: namespace/var, namespace for requires, or tool name for wiring. Directory: search terms."}
                   "budget_chars" {:type "integer" :description "Character budget for compact map or outline output (default 6000)"}}
      :required []}}}
   {:type "function"
    :function
    {:name "repl_eval"
     :description "Full persistent Clojure/Babashka REPL (auto-connects to .nrepl-port or manages a sticky per-workspace `bb nrepl-server` session preserving *1/*2/*e/def/in-ns, and journals successful expressions). Actions: eval (default), reload (require :reload), test (live clojure.test: pass :ns \"my.ns-test\" for a namespace or :var \"my.ns-test/fn-name\" for one var — never ns/ns), retest (zero-arg reload & re-run of last failing test vars, or last selection when green/all?), compare-tests (classify changes between two retained explicit selections without rerunning), inspect (including live test discovery with kind=tests), taps, clear-taps, history (search saved REPL journal), status, restart."
     :parameters
     {:type "object"
      :properties {"action" {:type "string" :description "One of: eval (default), reload, test, retest, compare-tests, inspect, trace (time-travel recording/value inspector/diffs: op=trace|untrace|run|timeline|inspect|diff|clear|status), speculate (parallel virtual-thread sci/fork verifier), taps, clear-taps, history, status, restart"}
                   "op" {:type "string" :description "For action=trace: trace, untrace, run (trace+eval+restore), timeline (fn/thread/query/only_errors), inspect (idx+path+def), diff (from_idx/to_idx or idx arg0->ret), stack, stats, find (live predicate), graph (call-flow DAG+Mermaid), lens (http/sql/tool I/O view), save/load (.edn.gz), flowbook (.html/.md), clear, status"}
                   "code" {:type "string" :description "Clojure expression(s) to evaluate (for action=eval)"}
                   "codes" {:type "array" :items {:type "string"} :description "Batch up to 12 Clojure expressions evaluated sequentially in the same sticky REPL session (preserving *1/*2/def) in ONE call"}
                   "batch" {:type "array" :description "Batch up to 12 repl_eval action maps (e.g. [{action: \"reload\", ns: \"...\"}, {action: \"test\", ns: \"...\"}]) sequentially in ONE call"}
                   "fail_fast" {:type "boolean" :description "Stop codes/batch on first error (default true)"}
                   "setup" {:type "string" :description "Shared Clojure prelude evaluated once before forking universes (for action=speculate)"}
                   "candidates" {:type "array" :description "Competing candidate code strings or {:id :code} maps evaluated in parallel isolated sci/fork universes (for action=speculate)"}
                   "verify" {:type "string" :description "Deterministic Clojure verification predicate evaluated in each fork (for action=speculate)"}
                   "ns" {:type "string" :description "Namespace symbol (for eval, reload, test, inspect)"}
                   "var" {:type "string" :description "Single test var name or ns/var (for action=test)"}
                   "vars" {:type "array" :items {:type "string"} :minItems 1 :maxItems 32
                           :description "Run only these test vars together with shared fixtures (action=test). Use one namespace, inferred from a qualified name or supplied via ns/file. Mutually exclusive with var."}
                   "file" {:type "string" :description "Clojure file path for reload, test, or inspect kind=tests; test operations resolve the associated *-test namespace"}
                   "all?" {:type "boolean" :description "Use :reload-all instead of :reload (for action=reload, default false)"}
                   "dependents?" {:type "boolean" :description "Reload target ns and all transitive loaded reverse dependents in topological order (for action=reload, default false; ideal after macro/protocol edits)"}
                   "run-id" {:type "string" :description "For action=test, replay the exact selection and reload mode of a retained test run in this workspace/session. Use test/run-id from the verdict or test history. Mutually exclusive with ns, file, var, vars and reload?."}
                   "before-id" {:type "string" :description "Baseline test/run-id for compare-tests; the run must use an explicit :vars selection."}
                   "after-id" {:type "string" :description "Candidate test/run-id for compare-tests. Replay the baseline selection to match order and reload mode."}
                   "kind" {:type "string" :description "Introspection kind for action=inspect: doc, source, dir, ns-vars (ghost-state inventory), ns-deps (live lexical aliases, non-core refers, and loaded nREPL reverse dependents by target namespace or file), sample (bounded live value/atom deref), spec (live registration and description for :namespace/name or namespace/name), tests (discover live clojure.test vars by target namespace or file; use returned test/run to run a complete selection without reloading), macroexpand-1, macroexpand, apropos, find-doc (bounded docstring + symbol search across loaded namespaces, project vars first), meta, last-error. For action=history, use test to retrieve completed test runs, exact replay IDs, and failure-only rerun arguments scoped to the current workspace and session."}
                   "target" {:type "string" :description "Symbol or pattern to inspect; for kind=tests use a namespace or supply file instead"}
                   "query" {:type "string" :description "Optional case-insensitive substring filter for history or inspect kind=tests"}
                   "limit" {:type "integer" :description "Max entries for taps, history, or inspect kind=tests (default 20; tests accepts 1–32)"}
                   "reload?" {:type "boolean" :description "Reload test namespace before running (for action=test, default true)"}
                   "cwd" {:type "string" :description "Optional working directory"}
                   "timeout-ms" {:type "integer" :description "Optional timeout in ms (500-30000, default 10000)"}}
      :required []}}}
   {:type "function"
    :function
    {:name "clj_edit"
     :description "Structural top-level Clojure form inspector and editor powered by edamame (no paren drift, preserves all comments/formatting, auto-reloads namespace if a live REPL is active). Ops: list_forms, read_form, replace_form, insert_after, insert_before, delete_form."
     :parameters
     {:type "object"
      :properties {"path" {:type "string" :description "Path to a Clojure/Babashka file (.clj/.cljc/.cljs/.bb) (not required for op=tx)"}
                   "op" {:type "string" :description "One of: list_forms (default), read_form, replace_form, insert_after, insert_before, delete_form, tx (atomic multi-file AST transaction with pre-commit lint gate)"}
                   "edits" {:type "array" :description "Vector of {:path :op :symbol :form} structural edits applied atomically (for op=tx)"}
                   "dry_run" {:type "boolean" :description "Validate multi-file AST transaction without writing to disk (for op=tx, default false)"}
                   "symbol" {:type "string" :description "Target top-level form symbol name (required for mutating ops)"}
                   "form" {:type "string" :description "Valid Clojure form text (for replace_form, insert_after, insert_before). Keep one call to a few hundred lines: a larger payload is cut mid-stream by the provider and arrives as malformed JSON."}
                   "occurrence" {:type "integer" :description "Optional 1-based occurrence index when multiple top-level forms share :symbol"}
                   "reload?" {:type "boolean" :description "Auto-reload namespace in active REPL after edit (default true)"}}
      :required []}}}
   {:type "function"
    :function
    {:name "plan"
     :description "Manage the structured session plan (actions: init, start, complete, advance, batch_update, skip, verify_all, add_step, status, clear). Prefer `advance` (completes current step + starts next ready DAG step in 1 call / 1 Plan Card edit) or `batch_update` (multi-step atomic updates) on long tasks. Use verify_all to retry the saved whole-plan check once all steps are terminal."
     :parameters
     {:type "object"
      :properties {"action" {:type "string" :description "One of: init, start, complete, advance, batch_update, skip, verify_all, add_step, status, clear"}
                   "title" {:type "string" :description "Plan title (for init) or new step title (for add_step)"}
                   "steps" {:type "array" :description "Ordered step titles (strings) or objects ({title, depends_on}) (for init)"}
                   "step" {:type "integer" :description "1-based step index (for start/complete/advance/skip)"}
                   "step_id" {:type "integer" :description "Alias for `step` (1-based step index)"}
                   "updates" {:type "array" :description "For action=batch_update: up to 12 step transitions [{step_id, status: \"done\"|\"in_progress\"|\"skipped\"|\"failed\", note?, reason?}] applied atomically in 1 save"}
                   "depends_on" {:type "array" :items {:type "integer"} :description "Optional 1-based prerequisite step indices (for add_step)"}
                   "verify_cmd" {:type "string" :description "Optional shell verification command (exit 0 required to mark step done)"}
                   "verify_all_cmd" {:type "string" :description "Optional whole-plan shell verification command required before archiving (for init)"}
                   "verify_timeout_ms" {:type "integer" :description "Optional ceiling in ms for verify_cmd / verify_all_cmd (default 600000). Raise it when the gate is the real suite: bb test:bb-agent takes ~4 min."}
                   "rollback_on_fail" {:type "boolean" :description "Auto-rollback workspace to the step's shadow checkpoint if verify_cmd fails (default false)"}
                   "reason" {:type "string" :description "Optional skip reason (for skip)"}
                   "note" {:type "string" :description "Optional completion note"}}
      :required ["action"]}}}
   {:type "function"
    :function
    {:name "spawn_subagent"
     :description "Run a focused child agent turn in-process with optional detached git worktree isolation (worktree=true) and inherited security taint. Wall-clock cap: default 300s (5m), hard max 600s (10m), clamped to parent turn deadline — split large tasks into parallel <5m subtasks. Subject to approval policy."
     :parameters
     {:type "object"
      :properties {"prompt" {:type "string" :description "Clear task brief for the subagent"}
                   "role" {:type "string" :description "Optional talk-grounded archetype or legacy role preset: hammock-architect (architect), repl-scientist (tester), scientific-debugger, component-architect, spec-auditor (reviewer), dependency-steward (release-manager), dataflow-optimizer, first-principles-scout (researcher), security-auditor"}
                   "worktree" {:type "boolean" :description "Isolate execution in a git worktree and return changed files + diff including untracked files (default false). Worktree calls fan out in parallel."}
                   "keep_worktree" {:type "boolean" :description "When worktree=true, retain the named branch worktree (theseus/wt-<id>) for merge/inspection (default false)"}
                   "read_only" {:type "boolean" :description "Run in read-only Explore mode (no writes). Read-only calls fan out in parallel safely (default false)."}
                   "include_handoff" {:type "boolean" :description "Attach priority-bounded parent checkpoint handoff (modified files, failed attempts, decisions) when available (default true; set false for clean-room child tasks)"}
                   "max_rounds" {:type "integer" :description "Optional max tool rounds (1-36, default 24)"}
                   "timeout_ms" {:type "integer" :description "Wall-clock timeout in ms (default 300000 = 5m, max 600000 = 10m; clamped to parent deadline)"}}
      :required ["prompt"]}}}
   {:type "function"
    :function
    {:name "run_workflow"
     :description "Execute a sandboxed Babashka/Clojure Code Mode workflow script with injected primitives: (call-tool name args), (agent prompt opts), (make-agent sys-prompt opts), (parallel items f), (pipeline items f), (trajectory opts), (phase name), (log & xs), and args. Wall-clock cap: default 120s (2m), hard max 300s (5m), clamped to parent deadline; stdout from println/prn is captured automatically in :stdout (and :output when return value is nil). Use for fan-out/fan-in over many files, multi-step tool chaining without flooding context, or staged multi-agent pipelines."
     :parameters
     {:type "object"
      :properties {"script" {:type "string" :description "Clojure/Babashka workflow script body. Keep it compact (a few hundred lines): a larger payload is truncated mid-stream and rejected as malformed JSON."}
                   "args" {:type "object" :description "Optional map exposed as `args` inside the script. Keys are canonicalised to keywords: reach one with (:key args). A string key is converted to its keyword form on the way in."}
                   "description" {:type "string" :description "Short one-line goal for the workflow"}
                   "timeout_ms" {:type "integer" :description "Wall-clock timeout in ms (default 120000 = 2m, max 300000 = 5m; clamped to parent deadline)"}}
      :required ["script"]}}}
   {:type "function"
    :function
    {:name "beads_task"
     :description "Manage Git-native Beads DAG tasks (actions: list, ready, add, done) for multi-step dependency planning."
     :parameters
     {:type "object"
      :properties {"action" {:type "string" :description "One of: list, ready, add, done"}
                   "title" {:type "string" :description "Task title (for add)"}
                   "id" {:type "string" :description "Bead ID (for done)"}
                   "priority" {:type "string" :description "Priority p0..p3 (for add)"}
                   "witness" {:type "string" :description "Completion witness note (for done)"}}
      :required ["action"]}}}
   {:type "function"
    :function
    {:name "tg_userbot"
     :description "Telegram MTProto Userbot (embedded grammers sidecar, ADR 0139). Use ONLY for capabilities Telegram Bot API cannot do: enumerating forum topics (`topics`), listing dialogs (`dialogs`), reading/searching pre-join history (`history`, `search`), 2 GB downloads (`download`), or operator-approved 2 GB `upload`/`send`. Read-only actions run freely; mutating actions require operator approval; session access is mechanically locked."
     :parameters
     {:type "object"
      :properties {"action" {:type "string" :description "One of: whoami, dialogs, topics, history, search, download, upload, send"}
                   "chat" {:type "string" :description "Numeric chat/channel ID or @username (for topics, history, search, download, upload, send)"}
                   "query" {:type "string" :description "Search query (for search)"}
                   "msg_id" {:type "integer" :description "Message ID (for download)"}
                   "file_path" {:type "string" :description "Local file path to upload (for upload)"}
                   "out_path" {:type "string" :description "Destination file path (for download)"}
                   "caption" {:type "string" :description "Optional caption (for upload)"}
                   "topic_id" {:type "integer" :minimum 2 :maximum 2147483647
                               :description "Exact non-General forum topic ID (for upload or send). Required when targeting a specific topic."}
                   "text" {:type "string" :description "Message text (for send)"}
                   "limit" {:type "integer" :description "Max items to fetch (default 30-50, max 200)"}}
      :required ["action"]}}}
   {:type "function"
    :function
    {:name "generate_image"
     :description "Generate a custom image via the configured image generation model (default oai/gpt-image-2.6-sunburst) and optionally upload it directly to the active Telegram chat (ADR 0145)."
     :parameters
     {:type "object"
      :properties {"prompt" {:type "string" :description "Rich visual description of the image to generate"}
                   "model" {:type "string" :description "Optional image model ID (e.g. oai/gpt-image-2.6-sunburst, alitp/qwen-image-3.0-pro, mm/MiniMax-H3-Image-Highspeed)"}
                   "size" {:type "string" :description "Optional size such as 1024x1024 (default)"}
                   "caption" {:type "string" :description "Optional short Telegram caption"}
                   "send_to_telegram" {:type "boolean" :description "Upload directly to active Telegram chat (default true)"}}
      :required ["prompt"]}}}
   {:type "function"
    :function
    {:name "telegram_media"
     :description "Send a native Telegram GIF (`gif`) or built-in mood GIF (`shipped`, `all-green`, `bug-squashed`, `hammock`, `nope`, `spicy`) directly to the active chat/topic (ADR 0148)."
     :parameters
     {:type "object"
      :properties {"kind" {:type "string" :description "gif"}
                   "ref" {:type "string" :description "GIF URL, Telegram file_id, or local file path"}
                   "caption" {:type "string" :description "Optional caption"}
                   "mood" {:type "string" :description "Built-in mood key (shipped, all-green, bug-squashed, hammock, nope, spicy)"}}
      :required []}}}
   {:type "function"
    :function
    {:name "telegram_poll"
     :description "Send a native non-anonymous Telegram poll for quick architectural forks or taste calibration; votes automatically record into bb-agent.taste (ADR 0146)."
     :parameters
     {:type "object"
      :properties {"question" {:type "string" :description "Poll question (max 300 chars)"}
                   "options" {:type "array" :items {:type "string"} :description "2 to 10 concise answer options"}
                   "domain" {:type "string" :description "Optional taste domain (e.g. ui-style, architecture, voice)"}
                   "allows_multiple" {:type "boolean" :description "Allow multiple selections (default false)"}}
      :required ["question" "options"]}}}
   {:type "function"
    :function
    {:name "blackboard_ops"
     :description "Coordinate parallel workers via the CAS shared blackboard and TTL file leases (actions: status, put, lease, release)."
     :parameters
     {:type "object"
      :properties {"action" {:type "string" :description "One of: status, put, lease, release"}
                   "key" {:type "string" :description "Blackboard key (for put)"}
                   "value" {:type "string" :description "Value (for put)"}
                   "expected_version" {:type "integer" :description "CAS expected version (0 for new)"}
                   "resource" {:type "string" :description "Resource path (for lease/release)"}
                   "owner" {:type "string" :description "Worker owner ID"}
                   "mode" {:type "string" :description "Lease mode: exclusive or shared"}}
      :required ["action"]}}}
   {:type "function"
    :function
    {:name "run_recipe"
     :description "List, dry-run plan, or run typed automation recipes (actions: list, plan, run)."
     :parameters
     {:type "object"
      :properties {"action" {:type "string" :description "One of: list, plan, run"}
                   "id" {:type "string" :description "Recipe ID"}
                   "params" {:type "object" :description "Typed recipe parameters"}}
      :required ["action"]}}}
   {:type "function"
    :function
    {:name "episodic_memory"
     :description "Store or recall tiered Ebbinghaus-decayed episodic memories (actions: remember, recall, forget)."
     :parameters
     {:type "object"
      :properties {"action" {:type "string" :description "One of: remember, recall, forget"}
                   "text" {:type "string" :description "Fact or preference to remember (supports #tags)"}
                   "query" {:type "string" :description "Search query (for recall)"}
                   "id" {:type "string" :description "Memory ID (for forget)"}
                   "tier" {:type "string" :description "Tier: core, working, archival"}}
      :required ["action"]}}}
   {:type "function"
    :function
    {:name "taste_profile"
     :description "Manage learned operator taste rules (record, revise, compare, list, score, rank, pack, explain, audit, compliance, prune, sync, forget). Rank deterministically orders 2–8 candidate drafts against active or task-scoped rules (penalizing verbatim bad exemplars and breaking ties by matched prefer terms). Audit detects contradicting terms, same-domain redundant term sets, and unreachable rules. Compliance reports live post-turn reply adherence and top violated rules. Prune removes stale unpinned rules decayed below effective-confidence floor. Sync exports active rules and contrastive exemplars to brain/knowledge/learned-taste-profile.md. Compare dry-runs the same revision fields on 1–8 task queries and reports recall and context cost without saving. For an explicit correction, revise an active rule by ID without changing its domain, polarity or pin. Omitted fields stay unchanged; empty term lists or example strings clear those fields."
     :parameters
     {:type "object"
      :properties {"action" {:type "string" :description "One of: record, revise, compare, list, score, rank, pack, explain, audit, compliance, prune, sync, forget"}
                   "candidates" {:type "array" :minItems 2 :maxItems 8 :items {:type "string" :maxLength 8000} :description "For rank: 2–8 candidate output drafts to rank deterministically against learned taste rules"}
                   "rule" {:type "string" :description "Taste rule statement (for record, revise or compare)"}
                   "polarity" {:type "string" :description "prefer | avoid (for record)"}
                   "domain" {:type "string" :description "code | prose | ui | ops | general"}
                   "prefer_terms" {:type "array" :items {:type "string"} :description "Preferred terms/idioms"}
                   "avoid_terms" {:type "array" :items {:type "string"} :description "Avoided terms/anti-patterns"}
                   "recall_terms" {:type "array" :items {:type "string"} :maxItems 8 :description "Task words or phrases for record/revise/compare (e.g. 'release notes'). Nonempty cues replace inferred recall for unpinned rules; [] restores inferred recall. Scoped scoring uses the same recall cues."}
                   "require_terms" {:type "array" :items {:type "string"} :maxItems 8 :description "For record/revise/compare: every listed task word or phrase must occur for recall, even for pinned rules. [] clears this condition. Applies to scoped scoring, not unscoped scoring."}
                   "exclude_terms" {:type "array" :items {:type "string"} :maxItems 8 :description "For record/revise/compare: any listed task word or phrase vetoes recall, even for pinned rules. [] clears this condition. Applies to scoped scoring, not unscoped scoring."}
                   "good_example" {:type "string" :description "Positive exemplar snippet"}
                   "bad_example" {:type "string" :description "Negative exemplar snippet"}
                   "text" {:type "string" :description "Candidate output to score (for score)"}
                   "query" {:type "string" :description "Original task, not the candidate text. For pack, previews bounded context. For explain, shows what packed or why rules were skipped, without rule text and at most 20 decision rows. For score, restricts grading to recall-eligible rules and returns match reasons; omit for the full rubric. Blank queries are invalid for score."}
                   "queries" {:type "array" :minItems 1 :maxItems 8 :items {:type "string" :maxLength 2000} :description "For compare: representative tasks in order, including tasks where the draft rule should not pack. Rows use 1-based query indexes."}
                   "id" {:type "string" :description "Rule ID (required for revise, compare or forget; optional for explain to show only this rule's decision)"}
                   "pinned" {:type "boolean" :description "Pin high-priority taste rule"}}
      :required ["action"]}}}
   {:type "function"
    :function
    {:name "beads"
     :description "Repo-native task graph in .beads/tasks.edn (no daemon, no socket). Actions: add, ready, list, show, blocked, claim, renew, reclaim, complete, dep, waves, board, migrate. Use this for work that belongs to ONE repo — claim a bead before starting multi-step work, and complete it with a witness once verified. Cross-repo queues and semantic recall stay on the bankai_* tools."
     :parameters
     {:type "object"
      :properties {"action" {:type "string" :description "One of: add, ready, list, show, blocked, claim, renew, reclaim, complete, dep, waves, board, migrate"}
                   "repo" {:type "string" :description "Repo path (default: $THESEUS_BEADS_REPO, else the git root of the working directory)"}
                   "id" {:type "string" :description "Bead id, e.g. bd-57d4"}
                   "title" {:type "string" :description "Title (action=add)"}
                   "description" {:type "string" :description "Longer description (action=add)"}
                   "priority" {:type "string" :description "p0 | p1 | p2 | p3 (action=add)"}
                   "epic" {:type "string" :description "Epic/group name"}
                   "owner" {:type "string" :description "Owner (action=add or list filter)"}
                   "depends_on" {:type "array" :items {:type "string"} :description "Bead ids this bead depends on (action=add)"}
                   "labels" {:type "array" :items {:type "string"} :description "Labels (action=add)"}
                   "acceptance_criteria" {:type "array" :items {:type "string"} :description "Checkable criteria; closing without a witness is recorded as uncertain"}
                   "worker" {:type "string" :description "Worker identity for claim/renew (default: agent)"}
                   "ttl_min" {:type "integer" :description "Lease minutes for claim/renew"}
                   "witness" {:type "string" :description "Evidence recorded on complete"}
                   "status" {:type "string" :description "List filter: open | in-progress | done"}
                   "label" {:type "string" :description "List filter by label"}
                   "dep" {:type "string" :description "Dependency target (action=dep)"}
                   "max_parallel" {:type "integer" :description "Per-wave cap (action=waves)"}}
      :required ["action"]}}}
   ]))

(def definitions
  "Every tool definition advertised to the provider: the workspace and
   Theseus-specific tools, plus the Blood tool schemas owned by
   `bb-agent.tool.blood-schema` (`blood_bankai`, `blood_unison`), plus the
   session-scan schema (`blood_session_scan`), the brain-search schema
   (`blood_brain_search`), and the Tier-1 schemas (`blood_coords`,
   `blood_file_search`, `blood_shell_lexer`,
   `blood_unison_repl`)."
  (-> base-definitions
      (into blood-schema-definitions)
      (into [blood-session-scan-definition blood-brain-search-definition])
      (into blood-tier1-definitions)))

(def optional-tools
  "Capabilities that ship dormant: low-priority extras the owner opts into per
   deployment (owner directive 2026-11-12 — \"these new capabilities are low
   priority. they should be optional\"). They are absent from every provider
   prompt and refused at dispatch until config.edn opts in:

     :tools/enable-optional [\"web_search\" \"browser_read\" \"a2a_task\" \"blood_bankai\" \"blood_unison\" \"blood_session_scan\"]"
  (-> #{"web_search" "browser_read" "a2a_task"
        blood-session-scan-tool-name blood-brain-search-tool-name}
      (into blood-schema-tool-names)
      (into blood-tier1-tool-names)))

(def chat-bound-tools
  "Tools that only exist inside a specific chat binding. A headless CLI turn
   has no chat to send into, so advertising `telegram_send_file` there buys a
   failed call and nothing else. These are gated by the binding the turn
   carries, not by owner opt-in."
  #{"telegram_send_file"})

(defn chat-binding
  "The chat id this turn is bound to, or nil when it has none. Two shapes
   carry it: `:telegram/chat-id` (explicit) and `:telegram/send-context
   {:chat-id ...}` (the live session binding the dispatcher injects).
   `:delivery {:chat-id ...}` is deliberately NOT a binding — that is the
   operator's default delivery target, not this turn's chat."
  [cfg]
  (when (map? cfg)
    (or (get cfg :telegram/chat-id)
        (get-in cfg [:telegram/send-context :chat-id]))))

(defn chat-unbound?
  "True when `name` is a chat-bound tool and `cfg` carries no binding for it.
   A nil cfg is the registry default (the provider fallback), not a turn:
   there is no turn to gate, so the registry keeps the schema."
  [cfg name]
  (boolean
   (and (contains? chat-bound-tools (str name))
        (map? cfg)
        (let [id (chat-binding cfg)]
          (or (nil? id) (clojure.string/blank? (str id)))))))

(defn- enabled-set
  "Names cfg opted into. Supports `:all` / `\"all\"` to enable every optional
   tool (ADR 0316), or a collection of strings/keywords (:web_search ==
   \"web_search\"); nils and unknown names fall away — enabling is additive,
   never a source of new tools."
  [cfg]
  (let [v (get cfg :tools/enable-optional)]
    (if (or (= :all v) (= "all" v))
      optional-tools
      (->> v
           (filter identity)
           (map (fn [x] (if (keyword? x) (name x) (str x))))
           set))))

(def discover-tools-definition
  {:type "function"
   :function
   {:name "discover_tools"
    :description "Search deferred optional tools by keyword and unlock their full schemas for subsequent rounds in this turn."
    :parameters
    {:type "object"
     :properties {"query" {:type "string" :description "Keyword(s) describing the capability you need"}}
     :required ["query"]}}})

(defn- discovered-set [cfg]
  (->> (get cfg :tools/discovered)
       (filter identity)
       (map (fn [x] (if (keyword? x) (name x) (str x))))
       set))

(def core-lazy-tools
  "Core coding tools always advertised on turn 1 when `:tools/lazy? true` (ADR 0118, ADR 0123).
   Includes `repl_eval` and `clj_edit` so lazy mode never deadlocks `:repl-gate`."
  #{"read_file" "write_file" "edit_file" "clj_edit" "repl_eval"
    "search" "list_files" "shell" "git_status" "git_diff" "git_log"})

(def core-hybrid-tools
  "Direct workhorse set advertised alongside `discover_tools` in `:tools/mode :hybrid`
   (ADRs 0140, 0269, 0315). Includes `telegram_send_file`, which `chat-unbound?`
   automatically strips on headless CLI turns while keeping it direct in Telegram topics."
  #{"read_file" "write_file" "edit_file" "clj_edit" "search" "shell" "plan" "run_workflow" "telegram_send_file"})

(def core-codemode-tools
  "Minimal 2-tool set advertised alongside `discover_tools` in `:tools/mode :codemode` (ADR 0140)."
  #{"plan" "run_workflow"})

(def codemode-locked-tools
  "High-burn primitive tools that stay inside `run_workflow` (`t/*`) when
   `:tools/mode :codemode` is active, preventing `discover_tools` from
   jailbreaking back to raw single-command loops (ADR 0151).
   Opt-out via `:tools/codemode-allow-raw-shell? true`."
  #{"shell" "bb_eval"})

(defn codemode-locked?
  "True when `name` is locked behind `run_workflow` in `:codemode` for top-level
   turns (never inside `run_workflow`, where `:workflow/depth` > 0)."
  [cfg name]
  (and (= :codemode (:tools/mode cfg))
       (not (:tools/codemode-allow-raw-shell? cfg))
       (not (pos? (long (or (:workflow/depth cfg) 0))))
       (contains? codemode-locked-tools (str name))))

(def codemode-prompt-block wf-helpers/codemode-prompt-block)

(defn deferred-definitions
  "Tools deferred behind `discover_tools`: opted-in optional tools (under
   `:tools/defer-optional`), non-core tools under `:tools/lazy? true`, or
   non-mode tools under `:tools/mode :codemode`/`:hybrid`."
  [cfg]
  (let [enabled (enabled-set cfg)
        lazy? (boolean (:tools/lazy? cfg))
        mode (:tools/mode cfg)
        allowed-set (case mode
                      :codemode core-codemode-tools
                      :hybrid core-hybrid-tools
                      (when lazy? core-lazy-tools))]
    (filterv (fn [d]
               (let [n (get-in d [:function :name])]
                 (and (not (codemode-locked? cfg n))
                      (not (chat-unbound? cfg n))
                      (if (optional-tools n)
                        (contains? enabled n)
                        (boolean (and allowed-set (not (contains? allowed-set n))))))))
             definitions)))

(defn search-deferred-tools
  "Match deferred tool definitions by keyword tokens in name/description."
  [cfg query]
  (let [terms (->> (clojure.string/split (clojure.string/lower-case (str (or query "")))
                                         #"[^a-z0-9_]+")
                   (remove clojure.string/blank?)
                   vec)
        candidates (deferred-definitions cfg)]
    (if (empty? terms)
      candidates
      (filterv (fn [d]
                 (let [hay (clojure.string/lower-case
                            (str (get-in d [:function :name]) " "
                                 (get-in d [:function :description])))]
                   (some #(clojure.string/includes? hay %) terms)))
               candidates))))

(defn active-definitions
  "The tool list a turn advertises: `definitions` with dormant optional tools
   removed. Supports `:tools/mode` (`:classic` default, `:hybrid`, `:codemode`),
   `:tools/lazy?`, and `:tools/defer-optional`."
  [cfg]
  (let [enabled (enabled-set cfg)
        defer-opt? (boolean (:tools/defer-optional cfg))
        lazy? (boolean (:tools/lazy? cfg))
        mode (:tools/mode cfg)
        mode-set (case mode
                   :codemode core-codemode-tools
                   :hybrid core-hybrid-tools
                   nil)
        discovered (discovered-set cfg)
        base (into []
                   (remove (fn [d]
                             (let [n (get-in d [:function :name])]
                               (cond
                                 (chat-unbound? cfg n)
                                 true

                                 (codemode-locked? cfg n)
                                 true

                                 (optional-tools n)
                                 (or (not (contains? enabled n))
                                     (and (or defer-opt? lazy? mode-set)
                                          (not (contains? discovered n))))

                                 mode-set
                                 (and (not (contains? mode-set n))
                                      (not (contains? discovered n)))

                                 lazy?
                                 (and (not (contains? core-lazy-tools n))
                                      (not (contains? discovered n)))

                                 :else false))))
                   definitions)]
    (vec (sort-by #(get-in % [:function :name])
                  (if (and (or defer-opt? lazy? mode-set)
                           (seq (deferred-definitions cfg)))
                    (conj base discover-tools-definition)
                    base)))))

(defn dormant?
  "True when `name` is an optional tool cfg has NOT opted into (or is still
   deferred and not yet discovered). Refused at dispatch before execution."
  [cfg name]
  (boolean
   (and (optional-tools name)
        (or (not (contains? (enabled-set cfg) name))
            (and (:tools/defer-optional cfg)
                 (not (contains? (discovered-set cfg) name)))))))
