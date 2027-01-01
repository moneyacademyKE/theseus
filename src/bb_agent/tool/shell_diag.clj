(ns bb-agent.tool.shell-diag
  "Pure shell timeout policy and structured failure diagnostics (ADRs 0141, 0208, 0260)."
  (:require [clojure.string :as str]))

(def ^:private long-running-cmd-re
  #"(?i)(?:^|[;&|]\s*)(?:bb\s+(?:test|certify|binary|chaos|stress|e2e)\b|yt-dlp\b|ffmpeg\b|cargo\s+(?:build|test|clippy|check)\b|docker\s+build\b|gradle\b|mvn\b|git\s+(?:clone|push|fetch)\b|(?:[^\s]*/)?blood\b[^\n;&|]*\b(?:check|test|build|lint)\b|gleam\s+(?:build|test|check)\b|go\s+(?:build|test)\b|pytest\b)")

(def long-shell-timeout-ms 180000)

(defn smart-default-timeout-ms
  "When the caller omitted `:timeout-ms`, grant known long-running build,
   test, certification, or media commands 180s instead of killing them at
   the 60s default. Always returns `timeout-ms` unchanged when explicitly set."
  [cmd timeout-ms]
  (cond
    (some? timeout-ms) timeout-ms
    (and (string? cmd) (re-find long-running-cmd-re cmd)) long-shell-timeout-ms
    :else nil))

(defn extract-failure-footprint
  "Extract up to 12 high-signal failure lines (FAIL/ERROR/expected/actual/Exception/file:line)
   from shell stdout/stderr so the model pinpoints the root cause without follow-up slicing (ADR 0141)."
  [stdout stderr]
  (let [combined (str (or stderr "") "\n" (or stdout ""))
        lines (str/split-lines combined)
        pat #"(?i)(?:FAIL in|ERROR in|expected:|actual:|Exception|Error:|Syntax error|AssertionError|:\d+:\d+:|:\d+\)|exit code [1-9])"]
    (->> lines
         (map str/trim)
         (remove str/blank?)
         (filter #(re-find pat %))
         distinct
         (take 12)
         vec)))

(def ^:private grep-cmd-re
  #"(?i)(?:^|[;&|]\s*)(?:rg|grep|egrep|fgrep)\b")

(defn classify-shell-failure
  "Pure: classify high-frequency shell exit codes and stderr/stdout signatures
   into {:class kw :hint str}, or nil for ordinary app/test exits (ADRs 0208, 0260)."
  [exit-code stdout stderr cmd]
  (let [code (when (number? exit-code) (long exit-code))
        text (str (or stderr "") "\n" (or stdout ""))
        low (str/lower-case text)
        cmd-s (str (or cmd ""))]
    (cond
      (or (= 127 code) (str/includes? low "command not found"))
      (let [bin (or (second (re-find #"(?i)(?:sh|zsh|bash):\s*(?:line \d+:\s*)?([^\s:]+):\s*command not found" text))
                    (first (str/split (str/trim cmd-s) #"\s+")))]
        {:class :command-not-found
         :hint (str "Command '" (or bin "unknown") "' not found (exit 127). Check spelling, run 'which "
                    (or bin "cmd") "' / check PATH (/opt/homebrew/bin, ~/.local/bin), or prefix local scripts with './'.")})

      (or (= 126 code) (str/includes? low "exec format error")
          (and (str/includes? low "permission denied") (not (str/includes? low "publickey"))))
      {:class :not-executable
       :hint (str "Not executable / permission denied (exit " (or code 126)
                  "). Run 'chmod +x <file>', verify the shebang, or invoke via an explicit interpreter (e.g. 'bb <script>').")}

      (contains? #{137 143} code)
      {:class :signal-killed
       :hint (str "Process killed by signal (exit " code ", likely OOM or SIGKILL/SIGTERM). Narrow scope or run with {:background true}.")}

      (or (str/includes? low "no such task:") (str/includes? low "could not locate ") (str/includes? low "task not found"))
      {:class :bb-task-or-ns-missing
       :hint "Babashka task or namespace not found. Run 'bb tasks' or check bb.edn :paths and namespace hyphens vs underscores."}

      (or (str/includes? low "not a git repository") (str/includes? low "not a valid object name")
          (str/includes? low "pathspec ") (and (= 128 code) (str/includes? (str/lower-case cmd-s) "git")))
      {:class :git-error
       :hint (str "Git error (exit " (or code 128) "). Verify :cwd is the repo root, check 'git branch --show-current' / 'git status --short', or verify refs.")}

      (or (str/includes? low "syntax error near unexpected token") (str/includes? low "unexpected eof while looking for matching")
          (str/includes? low "error: unbalanced delimiter"))
      {:class :shell-syntax
       :hint (str "Shell syntax error (exit " (or code 2) "). Check unbalanced quotes/escaping and brackets in the `:script` string; for Clojure prefer repl_eval or bb_eval.")}

      (or (str/includes? low "no such file or directory")
          (str/includes? low "cannot access '")
          (str/includes? low "can't open file"))
      {:class :path-not-found
       :hint "Path not found in shell command. Verify :cwd, use absolute /Users/moe/... paths, or inspect the directory with list_files first."}

      (and (= 1 code)
           (str/blank? (str (or stderr "")))
           (boolean (re-find grep-cmd-re cmd-s)))
      {:class :grep-no-match
       :hint "grep/rg exited 1 meaning 0 matches (not a command error). Broaden the pattern or append '|| true' for exploratory probes."}

      :else nil)))

(defn failure-message
  "The model-facing message for a failed shell command.

   The bare 'Shell command failed' string named the symptom and never the
   remedy, so every shell failure cost a probe round to rediscover what the
   classifier already knew. Carry the class and its classified hint in the
   message itself; the prefix stays so the failure still buckets as a shell
   failure for the waste ruler."
  [exit-code diag]
  (let [cls (some-> diag :class name)
        hint (when (string? (:hint diag)) (not-empty (str (:hint diag))))]
    (str "Shell command failed"
         (when (number? exit-code) (str " (exit " exit-code ")"))
         (when cls (str ", class :" cls))
         (when hint (str ": " hint)))))