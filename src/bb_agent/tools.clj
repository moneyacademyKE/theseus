(ns bb-agent.tools
  "Tool definitions advertised to LLM providers (OpenAI function-calling
  format). One source of truth: the provider sends these verbatim, the
  handlers in bb-agent.tool.* execute them, and policy predicates see the
  same names."
  (:require [clojure.string]))

(def definitions
  [{:type "function"
    :function
    {:name "read_file"
     :description "Read a text file (or batch up to 12 files via `paths`) from disk with optional 1-based inclusive line ranges and hashlines=true."
     :parameters
     {:type "object"
      :properties {"path" {:type "string" :description "Single file path to read"}
                   "paths" {:type "array" :description "Batch read up to 12 files in one call: array of paths or {path, start_line?, end_line?, hashlines?} objects"}
                   "start_line" {:type "integer" :description "Optional 1-based starting line (inclusive)"}
                   "end_line" {:type "integer" :description "Optional 1-based ending line (inclusive)"}
                   "hashlines" {:type "boolean" :description "Annotate lines with <line>:<4-hex>| anchors for drift-safe editing"}}
      :required []}}}
   {:type "function"
    :function
    {:name "write_file"
     :description "Write content to a file on disk (subject to approval policy)."
     :parameters
     {:type "object"
      :properties {"path" {:type "string" :description "File path to write"}
                   "content" {:type "string" :description "Full file content"}
                   "append?" {:type "boolean" :description "Append instead of overwrite"}
                   "create-dirs?" {:type "boolean" :description "Create parent directories"}}
      :required ["path" "content"]}}}
   {:type "function"
    :function
    {:name "edit_file"
     :description "Surgically edit an existing file via content-addressable hashline anchors (start_anchor/end_anchor/new_text), exact/fuzzy search-and-replace (old_text/new_text), 1-based inclusive line range (start_line/end_line/new_text), or an atomic multi-edit batch (`edits` array applied sequentially in memory; all-or-nothing on error). Prefer this over write_file when modifying existing files."
     :parameters
     {:type "object"
      :properties {"path" {:type "string" :description "Existing file path to edit"}
                   "start_anchor" {:type "string" :description "Hashline start anchor `<line>:<4-hex>` from read_file(hashlines=true)"}
                   "end_anchor" {:type "string" :description "Optional hashline end anchor `<line>:<4-hex>` (defaults to start_anchor)"}
                   "old_text" {:type "string" :description "Exact text to replace (for search-replace mode)"}
                   "new_text" {:type "string" :description "Replacement text"}
                   "replace_all" {:type "boolean" :description "Replace all exact occurrences (default false)"}
                   "start_line" {:type "integer" :description "1-based start line (inclusive, for line-range mode)"}
                   "end_line" {:type "integer" :description "1-based end line (inclusive, for line-range mode)"}
                   "edits" {:type "array" :description "Optional non-empty list of edit objects ({old_text, new_text, replace_all?} or {start_line, end_line, new_text}) applied atomically in one write"}
                   "verify_cmd" {:type "string" :description "Optional verification shell command run inline right after writing (saves a follow-up shell round-trip)"}}
      :required ["path"]}}}
   {:type "function"
    :function
    {:name "shell"
     :description "Run a shell command (or batch up to 12 sequential commands via `commands`) and return stdout/stderr + failure footprints. Never slice files with sed -n/head/tail (use read_file or clj_edit read_form). For >30s work, pass background=true and poll with job_output {id, wait_ms: 5000}."
     :parameters
     {:type "object"
      :properties {"cmd" {:type "string" :description "Single shell command to run"}
                   "commands" {:type "array" :description "Batch up to 12 sequential shell commands in one round-trip"}
                   "fail_fast" {:type "boolean" :description "Stop batch on first non-zero exit (default true)"}
                   "cwd" {:type "string" :description "Working directory (optional)"}
                   "timeout-ms" {:type "integer" :description "Timeout in milliseconds (optional)"}
                   "background" {:type "boolean" :description "Run detached and return a job id (default false). Poll with job_output, stop with job_kill."}}
      :required []}}}
   {:type "function"
    :function
    {:name "bb_eval"
     :description "Run a ONE-SHOT Babashka (Clojure) script in a cold stateless process (no shell quoting). For iterative multi-step Clojure exploration/testing, prefer repl_eval instead so namespaces and vars stay loaded across calls."
     :parameters
     {:type "object"
      :properties {"code" {:type "string" :description "Babashka code to run, exactly as you would write it in a .clj file"}
                   "cwd" {:type "string" :description "Working directory for the script (optional, defaults to the data home)"}
                   "timeout-ms" {:type "integer" :description "Timeout in milliseconds (optional, default 60000)"}}
      :required ["code"]}}}
   {:type "function"
    :function
    {:name "search"
     :description "Search a file or directory for a query string or regex; returns matching lines with line numbers and optional surrounding context lines, or distinct file paths when files_only=true."
     :parameters
     {:type "object"
      :properties {"path" {:type "string" :description "File or directory path to search"}
                   "query" {:type "string" :description "Text or regex pattern to search for"}
                   "regex" {:type "boolean" :description "Treat query as a regular expression (default false)"}
                   "glob" {:type "string" :description "Optional filename glob filter (e.g. \"*.clj\")"}
                   "context_lines" {:type "integer" :description "Optional surrounding lines before/after each match (0-10, default 0)"}
                   "case_insensitive" {:type "boolean" :description "Match case-insensitively for both literal and regex queries (default false)"}
                   "files_only" {:type "boolean" :description "Return only distinct matching file paths instead of line matches (default false)"}}
      :required ["path" "query"]}}}
   {:type "function"
    :function
    {:name "list_files"
     :description "List files under a directory with automatic .git/vendor pruning, secret filtering, bounded depth (default 3), and optional glob filter. Prefer over shell ls/find."
     :parameters
     {:type "object"
      :properties {"path" {:type "string" :description "Directory path to list (default \".\")"}
                   "glob" {:type "string" :description "Optional filename glob filter (e.g. \"*.clj\", \"src/**/*.js\")"}
                   "max_depth" {:type "integer" :description "Maximum traversal depth (1-20, default 3)"}
                   "max_results" {:type "integer" :description "Maximum files to return (1-500, default 100)"}}
      :required []}}}
   {:type "function"
    :function
    {:name "job_output"
     :description "Read the current stdout/stderr of a background shell job started with shell {background: true}, plus its status (:running, :done with exit code, or :finished-no-exit-code). Pass wait_ms (e.g. 5000-15000) to wait for completion instead of tight-loop polling."
     :parameters
     {:type "object"
      :properties {"id" {:type "string" :description "Job id returned by shell {background: true}"}
                   "max_chars" {:type "integer" :description "Tail size in characters per stream (default 8000, max 64000)"}
                   "wait_ms" {:type "integer" :description "Optional ms to wait (0-30000) for a running job to finish before returning (recommended: 5000)"}}
      :required ["id"]}}}
   {:type "function"
    :function
    {:name "job_kill"
     :description "Terminate a background shell job and its whole process tree."
     :parameters
     {:type "object"
      :properties {"id" {:type "string" :description "Job id returned by shell {background: true}"}}
      :required ["id"]}}}
   {:type "function"
    :function
    {:name "git_status"
     :description "Return git status (porcelain) for a directory."
     :parameters
     {:type "object"
      :properties {"cwd" {:type "string" :description "Repository directory (optional)"}}
      :required []}}}
   {:type "function"
    :function
    {:name "git_diff"
     :description "Inspect read-only git diffs (--no-ext-diff --no-color) with optional staged, stat summary, ref/range, single-path scoping, and bounded output. Available in read-only review/architect modes."
     :parameters
     {:type "object"
      :properties {"cwd" {:type "string" :description "Repository directory (optional)"}
                   "staged" {:type "boolean" :description "Show staged (--staged) diff instead of working tree (default false)"}
                   "stat" {:type "boolean" :description "Show compact --stat file summary (default false)"}
                   "ref" {:type "string" :description "Optional commit ref or range (e.g. HEAD~1 or main..HEAD)"}
                   "path" {:type "string" :description "Optional file or directory path to scope the diff"}
                   "max_chars" {:type "integer" :description "Maximum output characters (500-65536, default 16000)"}}
      :required []}}}
   {:type "function"
    :function
    {:name "git_log"
     :description "Inspect read-only git commit history (--no-color --no-ext-diff) with bounded count (:limit 1-50, default 10), compact oneline or author/date format, optional --stat, ref/range, single-path scoping, and bounded output. Available in read-only review/architect/research modes."
     :parameters
     {:type "object"
      :properties {"cwd" {:type "string" :description "Repository directory (optional)"}
                   "limit" {:type "integer" :description "Maximum commits to return (1-50, default 10)"}
                   "oneline" {:type "boolean" :description "Compact --oneline format (default true); false includes date and author"}
                   "stat" {:type "boolean" :description "Include --stat per-commit file summary (default false)"}
                   "ref" {:type "string" :description "Optional commit ref or range (e.g. HEAD~5..HEAD)"}
                   "path" {:type "string" :description "Optional file or directory path to scope history"}
                   "max_chars" {:type "integer" :description "Maximum output characters (500-65536, default 16000)"}}
      :required []}}}
   {:type "function"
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
     :description "Read a verbatim inclusive range of earlier turns [from..to] from the current session on disk (use the [Turns A-B] provenance tags in compacted summaries to drill down). Max 10 turns per call."
     :parameters
     {:type "object"
      :properties {"from" {:type "integer" :description "0-based starting turn index (inclusive)"}
                   "to" {:type "integer" :description "0-based ending turn index (inclusive)"}}
      :required ["from" "to"]}}}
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
     :description "Build a structural PageRank-ranked repository symbol & dependency map within a character budget, OR pass a single file path (or :file) for an instant line-numbered symbol outline (public + private) with optional paired test discovery (:include_tests true)."
     :parameters
     {:type "object"
      :properties {"path" {:type "string" :description "Root directory to map, or a single file path for an instant line-numbered symbol outline (default '.')"}
                   "file" {:type "string" :description "Optional file path relative to :path for single-file symbol outline"}
                   "include_tests" {:type "boolean" :description "When outlining a file, also discover paired test files via find-related-tests (default false)"}
                   "query" {:type "string" :description "Optional search terms to boost matching files/symbols (directory mode)"}
                   "budget_chars" {:type "integer" :description "Character budget for compact map or outline output (default 6000)"}}
      :required []}}}
   {:type "function"
    :function
    {:name "repl_eval"
     :description "Full persistent Clojure/Babashka REPL (auto-connects to .nrepl-port or manages a sticky per-workspace `bb nrepl-server` session preserving *1/*2/*e/def/in-ns, and journals successful expressions). Actions: eval (default), reload (require :reload), test (live clojure.test/test-var or run-tests in ms), inspect (doc/source/dir/apropos/meta/last-error via Throwable->map), taps, clear-taps, history (search saved REPL journal), status, restart."
     :parameters
     {:type "object"
      :properties {"action" {:type "string" :description "One of: eval (default), reload, test, inspect, taps, clear-taps, history, status, restart"}
                   "code" {:type "string" :description "Clojure expression(s) to evaluate (for action=eval)"}
                   "ns" {:type "string" :description "Namespace symbol (for eval, reload, test, inspect)"}
                   "var" {:type "string" :description "Test var name or ns/var (for action=test)"}
                   "file" {:type "string" :description "Source or test Clojure file path (for action=reload or action=test; auto-discovers namespace / *-test)"}
                   "all?" {:type "boolean" :description "Use :reload-all instead of :reload (for action=reload, default false)"}
                   "kind" {:type "string" :description "Introspection kind for action=inspect: doc, source, dir, ns-vars (ghost-state inventory), sample (bounded live value/atom deref), macroexpand-1, macroexpand, apropos, meta, last-error"}
                   "target" {:type "string" :description "Symbol or pattern to inspect (for action=inspect)"}
                   "query" {:type "string" :description "Optional case-insensitive substring filter (for action=history)"}
                   "limit" {:type "integer" :description "Max entries to return (for action=taps or action=history, default 20)"}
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
      :properties {"path" {:type "string" :description "Path to a Clojure/Babashka file (.clj/.cljc/.cljs/.bb)"}
                   "op" {:type "string" :description "One of: list_forms (default), read_form, replace_form, insert_after, insert_before, delete_form"}
                   "symbol" {:type "string" :description "Target top-level form symbol name (required for mutating ops)"}
                   "form" {:type "string" :description "Valid Clojure form text (for replace_form, insert_after, insert_before)"}
                   "occurrence" {:type "integer" :description "Optional 1-based occurrence index when multiple top-level forms share :symbol"}
                   "reload?" {:type "boolean" :description "Auto-reload namespace in active REPL after edit (default true)"}}
      :required ["path"]}}}
   {:type "function"
    :function
    {:name "plan"
     :description "Manage the structured session plan (actions: init, start, complete, skip, add_step, status, clear). Supports step dependencies (depends_on), per-step verify_cmd + rollback_on_fail, whole-plan verify_all_cmd, and live Telegram checklist cards."
     :parameters
     {:type "object"
      :properties {"action" {:type "string" :description "One of: init, start, complete, skip, add_step, status, clear"}
                   "title" {:type "string" :description "Plan title (for init) or new step title (for add_step)"}
                   "steps" {:type "array" :description "Ordered step titles (strings) or objects ({title, depends_on}) (for init)"}
                   "step" {:type "integer" :description "1-based step index (for start/complete/skip)"}
                   "depends_on" {:type "array" :items {:type "integer"} :description "Optional 1-based prerequisite step indices (for add_step)"}
                   "verify_cmd" {:type "string" :description "Optional shell verification command (exit 0 required to mark step done)"}
                   "verify_all_cmd" {:type "string" :description "Optional whole-plan shell verification command required before archiving (for init)"}
                   "rollback_on_fail" {:type "boolean" :description "Auto-rollback workspace to the step's shadow checkpoint if verify_cmd fails (default false)"}
                   "reason" {:type "string" :description "Optional skip reason (for skip)"}
                   "note" {:type "string" :description "Optional completion note"}}
      :required ["action"]}}}
   {:type "function"
    :function
    {:name "spawn_subagent"
     :description "Run a focused child agent turn in-process with optional detached git worktree isolation (worktree=true) and inherited security taint. Subject to approval policy."
     :parameters
     {:type "object"
      :properties {"prompt" {:type "string" :description "Clear task brief for the subagent"}
                   "role" {:type "string" :description "Optional talk-grounded archetype or legacy role preset: hammock-architect (architect), repl-scientist (tester), scientific-debugger, component-architect, spec-auditor (reviewer), dependency-steward (release-manager), dataflow-optimizer, first-principles-scout (researcher), security-auditor"}
                   "worktree" {:type "boolean" :description "Isolate execution in a temporary detached git worktree (default false)"}
                   "max_rounds" {:type "integer" :description "Optional max tool rounds (1-12, default 8)"}}
      :required ["prompt"]}}}
   {:type "function"
    :function
    {:name "run_workflow"
     :description "Execute a sandboxed Babashka/Clojure Code Mode workflow script with injected primitives: (call-tool name args), (agent prompt opts), (make-agent sys-prompt opts), (parallel items f), (pipeline items f), (trajectory opts), (phase name), (log & xs), and args. Use for fan-out/fan-in over many files, multi-step tool chaining without flooding context, or staged multi-agent pipelines."
     :parameters
     {:type "object"
      :properties {"script" {:type "string" :description "Clojure/Babashka workflow script body"}
                   "args" {:type "object" :description "Optional map exposed as `args` inside the script"}
                   "description" {:type "string" :description "Short one-line goal for the workflow"}
                   "timeout_ms" {:type "integer" :description "Wall-clock timeout in ms (default 120000, max 600000)"}}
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
     :description "Record, list, score outputs against, pack, or forget learned operator taste rules (actions: record, list, score, pack, forget)."
     :parameters
     {:type "object"
      :properties {"action" {:type "string" :description "One of: record, list, score, pack, forget"}
                   "rule" {:type "string" :description "Taste rule statement (for record)"}
                   "polarity" {:type "string" :description "prefer | avoid (for record)"}
                   "domain" {:type "string" :description "code | prose | ui | ops | general"}
                   "prefer_terms" {:type "array" :items {:type "string"} :description "Preferred terms/idioms"}
                   "avoid_terms" {:type "array" :items {:type "string"} :description "Avoided terms/anti-patterns"}
                   "good_example" {:type "string" :description "Positive exemplar snippet"}
                   "bad_example" {:type "string" :description "Negative exemplar snippet"}
                   "text" {:type "string" :description "Candidate output to score (for score)"}
                   "query" {:type "string" :description "Task query to preview recalled rule IDs, match reasons, and bounded context (for pack)"}
                   "id" {:type "string" :description "Rule ID (for forget)"}
                   "pinned" {:type "boolean" :description "Pin high-priority taste rule"}}
      :required ["action"]}}}
   {:type "function"
    :function
    {:name "beads"
     :description "Repo-native task graph in .beads/tasks.edn (no daemon, no socket). Actions: add, ready, list, show, blocked, claim, renew, reclaim, complete, dep, waves, board. Use this for work that belongs to ONE repo — claim a bead before starting multi-step work, and complete it with a witness once verified. Cross-repo queues and semantic recall stay on the bankai_* tools."
     :parameters
     {:type "object"
      :properties {"action" {:type "string" :description "One of: add, ready, list, show, blocked, claim, renew, reclaim, complete, dep, waves, board"}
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
   ])

(def optional-tools
  "Capabilities that ship dormant: low-priority extras the owner opts into per
   deployment (owner directive 2026-11-12 — \"these new capabilities are low
   priority. they should be optional\"). They are absent from every provider
   prompt and refused at dispatch until config.edn opts in:

     :tools/enable-optional [\"web_search\" \"browser_read\" \"a2a_task\"]"
  #{"web_search" "browser_read" "a2a_task"})

(defn- enabled-set
  "Names cfg opted into. Strings and keywords both work (:web_search ==
   \"web_search\"); nils and unknown names fall away — enabling is additive,
   never a source of new tools."
  [cfg]
  (->> (get cfg :tools/enable-optional)
       (filter identity)
       (map (fn [x] (if (keyword? x) (name x) (str x))))
       set))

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
  "Compact 6-tool set advertised alongside `discover_tools` in `:tools/mode :hybrid` (ADR 0140)."
  #{"read_file" "write_file" "edit_file" "shell" "plan" "run_workflow"})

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

(defn codemode-prompt-block
  "Compact Code Mode SDK cheat-sheet injected into the system prompt when
   `:tools/mode` is `:codemode` or `:hybrid`, or nil in `:classic` mode."
  [cfg]
  (when (#{:codemode :hybrid} (:tools/mode cfg))
    (str "## CODE MODE TOOLCALLS (`:tools/mode " (name (:tools/mode cfg)) "`)\n"
         "Use `run_workflow` to batch multi-step reads, searches, loops, and parallel fan-outs in ONE round using the auto-generated `t/*` Clojure SDK:\n"
         "- `(t/list)` / `(t/search \"git\")` / `(t/help \"read_file\")` — inspect any tool schema on demand.\n"
         "- `(t/read-file {:path \"bb.edn\"})`, `(t/search {:pattern \"foo\"})`, `(t/tg-userbot {:action \"whoami\"})` — snake_case -> kebab-case.\n"
         "- `(t/ok! (t/read-file {:path \"bb.edn\"}))` or `(call-tool! \"read_file\" {:path \"bb.edn\"})` — unwrap `:output`/`:data` or fail fast.\n"
         "- `(parallel files #(t/ok! (t/read-file {:path %})))` — bounded concurrent fan-out; filter/summarize before returning so intermediate data never bloats context.")))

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
