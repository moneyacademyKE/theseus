(ns bb-agent.workspace-tool-schemas
  "Provider schemas for workspace files, command jobs, and Git inspection.")

(def definitions
  [{:type "function"
    :function
    {:name "read_file"
     :description "Read a text file or up to 12 files via `paths`. Each file page is capped at 2,000 lines and 64 KiB of content (including hashlines). Pass the returned pagination/next object as read_file arguments to continue. A preview of an oversized line has no edit anchor."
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
     :description "Write content to one file on disk OR batch-write up to 12 files in ONE call via `files: [{path, content}]` (subject to approval policy). Pass optional `verify_cmd` to run tests/checks once in cwd right after writing (saves follow-up shell round-trips)."
     :parameters
     {:type "object"
      :properties {"path" {:type "string" :description "File path to write (omit when using `files`)"}
                   "content" {:type "string" :description "File content. A single call carries only a few hundred lines: a larger payload is cut mid-stream by the provider and arrives as malformed JSON. Write the first chunk, then repeat with append?=true."}
                   "files" {:type "array" :description "Batch-write up to 12 files in ONE tool call: array of {path, content, append?, create-dirs?}; optional top-level verify_cmd runs once in cwd after all files succeed."}
                   "append?" {:type "boolean" :description "Append instead of overwrite"}
                   "create-dirs?" {:type "boolean" :description "Create parent directories"}
                   "verify_cmd" {:type "string" :description "Optional verification shell command run inline in cwd right after writing"}}
      :required []}}}
   {:type "function"
    :function
    {:name "edit_file"
     :description "Surgically edit one file (via path + old_text/new_text, hashlines, line range, or edits array) OR batch edit/create up to 12 files in ONE call via `files: [{path, old_text, new_text} | {path, content}]`, with an optional single `verify_cmd` run in the workspace root right after writing (timed separately as :verify/ms; keep verify_cmd fast and targeted). Use clj_edit for structural Clojure/EDN edits if delimiter imbalance occurs."
     :parameters
     {:type "object"
      :properties {"path" {:type "string" :description "Existing file path to edit (omit when using `files`)"}
                   "files" {:type "array" :description "Batch edit or create up to 12 files in ONE tool call: array of {path, old_text, new_text, edits?} OR {path, content} (to create/overwrite a new file); optional top-level verify_cmd runs once in cwd after all files succeed. Keep total new text to a few hundred lines - a bigger call is truncated mid-stream and rejected as malformed JSON"}
                   "start_anchor" {:type "string" :description "Hashline start anchor `<line>:<4-hex>` from read_file(hashlines=true)"}
                   "end_anchor" {:type "string" :description "Optional hashline end anchor `<line>:<4-hex>` (defaults to start_anchor)"}
                   "old_text" {:type "string" :description "Exact text to replace (for search-replace mode)"}
                   "new_text" {:type "string" :description "Replacement text"}
                   "replace_all" {:type "boolean" :description "Replace all exact occurrences (default false)"}
                   "start_line" {:type "integer" :description "1-based start line (inclusive, for line-range mode)"}
                   "end_line" {:type "integer" :description "1-based end line (inclusive, for line-range mode)"}
                   "edits" {:type "array" :description "Optional non-empty list of edit objects ({old_text, new_text, replace_all?} or {start_line, end_line, new_text}) applied atomically in one write"}
                   "preview" {:type "boolean" :description "Validate the edit and return a bounded before/after diff without writing, running verify_cmd or reloading. To apply, send the same edit without preview; the file is checked again."}
                   "verify_cmd" {:type "string" :description "Optional verification shell command run inline in the workspace root right after writing (saves a follow-up shell round-trip)"}}
      :required []}}}
   {:type "function"
    :function
    {:name "shell"
     :description "Run a shell command (or batch up to 12 sequential commands via `commands`) and return stdout/stderr + failure footprints. Never slice files with sed -n/head/tail (use read_file or clj_edit read_form). For >30s work, pass background=true and poll with job_output {id, wait_ms: 5000}."
     :parameters
     {:type "object"
      :properties {"cmd" {:type "string" :description "Single shell command to run"}
                   "commands" {:type "array" :description "Batch up to 12 sequential shell commands in one round-trip"}
                   "fail_fast" {:type "boolean" :description "Stop batch on first non-zero exit (default false: every command runs, failures reported per row)"}
                   "cwd" {:type "string" :description "Working directory (optional)"}
                   "timeout-ms" {:type "integer" :description "Timeout in milliseconds (optional)"}
                   "background" {:type "boolean" :description "Run detached and return a job id (default false). Poll with job_output, stop with job_kill."}}
      :required []}}}
   {:type "function"
    :function
    {:name "bb_eval"
     :description "Run Babashka (Clojure) code without shell quoting. Pass warm=true for sub-millisecond persistent per-session in-process SCI evaluation (preserves defs across calls); omit warm for a clean cold subprocess."
     :parameters
     {:type "object"
      :properties {"code" {:type "string" :description "Babashka code to run, exactly as you would write it in a .clj file"}
                   "warm" {:type "boolean" :description "Execute in the persistent per-session in-process SCI sandbox (<1ms, preserves bindings across calls; default false)"}
                   "reset" {:type "boolean" :description "Reset the session's warm SCI sandbox before evaluating (requires warm=true)"}
                   "cwd" {:type "string" :description "Working directory for the script (optional, defaults to the data home)"}
                   "timeout-ms" {:type "integer" :description "Timeout in milliseconds (optional, default 60000)"}}
      :required ["code"]}}}
   {:type "function"
    :function
    {:name "search"
     :description "Search a file or directory for a query string or regex (OR batch up to 12 parallel queries in ONE call via `queries`/`patterns`); returns matching lines with line numbers and optional surrounding context lines, or distinct file paths when files_only=true."
     :parameters
     {:type "object"
      :properties {"path" {:type "string" :description "File or directory path to search"}
                   "query" {:type "string" :description "Text or regex pattern to search for (omit when using `queries`/`patterns`)"}
                   "queries" {:type "array" :description "Batch up to 12 queries (strings or {query, path?, glob?, regex?, case_insensitive?, max_results?} objects) executed in parallel in one round-trip"}
                   "patterns" {:type "array" :description "Alias for `queries`: batch up to 12 search patterns in parallel"}
                   "regex" {:type "boolean" :description "Treat query as a regular expression (default false)"}
                   "glob" {:type "string" :description "Optional filename glob filter (e.g. \"*.clj\")"}
                   "context_lines" {:type "integer" :description "Optional surrounding lines before/after each match (0-10, default 0)"}
                   "case_insensitive" {:type "boolean" :description "Match case-insensitively for both literal and regex queries (default false)"}
                   "files_only" {:type "boolean" :description "Return only distinct matching file paths instead of line matches (default false)"}
                   "max_results" {:type "integer" :minimum 1 :maximum 50 :description "Results per page (default 50)"}
                   "offset" {:type "integer" :minimum 0 :description "Results to skip (default 0). If the response has next-offset, pass it here with the same search parameters to continue. Pages are stable while files are unchanged."}}
      :required []}}}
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
     :description "Read the current stdout/stderr of a background shell job started with shell {background: true}, plus its status (:running, :done with exit code, :killed, or :finished-no-exit-code). Recently completed/killed/reaped jobs (last 64) return cached final status + output instead of No such job. Pass wait_ms (e.g. 5000-15000) to wait for completion instead of tight-loop polling."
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
    {:name "session_search"
     :description "Search past Theseus conversation transcripts under state/sessions/*.edn (newest first, secret-redacted snippets). Use to recall prior fixes, commands, or decisions across sessions."
     :parameters
     {:type "object"
      :properties {"query" {:type "string" :description "Case-insensitive search phrase or terms"}
                   "session_prefix" {:type "string" :description "Optional session-id prefix filter (e.g. 'telegram-', 'cli-')"}
                   "role" {:type "string" :description "Optional role filter: user | assistant | any (default any)"}
                   "limit" {:type "integer" :description "Max matching turns to return (1..50, default 10)"}}
      :required ["query"]}}}
   {:type "function"
    :function
    {:name "skill_manage"
     :description "Create, update, read, list, or delete portable SKILL.md skills under <home>/skills/<name>/SKILL.md (taint- and prompt-injection-gated)."
     :parameters
     {:type "object"
      :properties {"action" {:type "string" :description "One of: list, read, save, delete"}
                   "name" {:type "string" :description "Skill slug (2-49 lowercase alphanumeric/hyphen chars)"}
                   "description" {:type "string" :description "Concise trigger description (for save, <=240 chars)"}
                   "body" {:type "string" :description "Markdown skill instructions (for save, <=12000 chars)"}}
      :required ["action"]}}}])
