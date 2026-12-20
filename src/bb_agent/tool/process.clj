(ns bb-agent.tool.process
  (:require [bb-agent.aci :as aci]
            [bb-agent.config :as config]
            [bb-agent.platform :as platform]
            [bb-agent.security :as security]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.path :as path]
            [bb-agent.tool.shell-jobs :as jobs]
            [bb-agent.tool.subprocess :as child]
            [cheshire.core :as json]
            [clojure.string :as str]))

;; The never-auto-run floor: these stay denied even under :auto-all.
;; Everything else runs according to the configured approval mode.
(def ^:private never-auto-shell-prefixes
  ["rm " "rm\t" "rm\n" "dd " "sudo " "chown "])

(def ^:private dangerous-cmd-re
  (re-pattern
   (str "(?:"
        "(?:^|[\\r\\n;&|`(]\\s*)"
        "|(?:\\b(?:command|env|nohup|exec|xargs|eval)\\s+(?:-[^\\s]+\\s+)*)"
        ")"
        "(?:(?:/[\\w.-]+)+/|\\\\)?(rm|dd|sudo|chown)\\b")))

(defn- strip-quoted-literals
  "Strip single-quoted strings and double-quoted literals while keeping
   shell command substitutions ($(...) and `...`) visible to the safety floor."
  [cmd]
  (-> (or cmd "")
      ;; Single-quoted strings never expand commands in POSIX sh.
      (str/replace #"'[^']*'" "''")
      ;; Double-quoted strings without command substitution ($( or `).
      (str/replace #"\"(?:[^\"\\$`]|\\.)*\"" "\"\"")))

(defn- never-auto-shell-command? [cmd]
  (let [trimmed (str/trim (or cmd ""))
        unquoted (str/trim (strip-quoted-literals trimmed))]
    (or (some #(str/starts-with? unquoted %) never-auto-shell-prefixes)
        (boolean (re-find dangerous-cmd-re unquoted)))))

(defn- checked-cwd [tool-name cwd]
  (if cwd
    (path/checked-read-path tool-name cwd)
    (path/checked-read-path tool-name (config/home))))

(defn sanitized-shell-env
  "Build the noninteractive, secret-scrubbed environment used by shell tools."
  [env-map]
  (child/sanitized-env env-map))

(def ^:private run-bounded-process! child/run-bounded!)
(def ^:private start-background-job! jobs/start!)
(def ^:private job-output! jobs/output!)
(def ^:private job-kill! jobs/kill!)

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

(defn classify-shell-failure
  "Pure: classify high-frequency shell exit codes and stderr/stdout signatures
   into {:class kw :hint str}, or nil for ordinary app/test exits (ADR 0208)."
  [exit-code stdout stderr cmd]
  (let [code (when (number? exit-code) (long exit-code))
        text (str (or stderr "") "\n" (or stdout ""))
        low (str/lower-case text)]
    (cond
      (or (= 127 code) (str/includes? low "command not found"))
      (let [bin (or (second (re-find #"(?i)(?:sh|zsh|bash):\s*(?:line \d+:\s*)?([^\s:]+):\s*command not found" text))
                    (first (str/split (str/trim (str (or cmd ""))) #"\s+")))]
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
          (str/includes? low "pathspec ") (and (= 128 code) (str/includes? (str/lower-case (str (or cmd ""))) "git")))
      {:class :git-error
       :hint (str "Git error (exit " (or code 128) "). Verify :cwd is the repo root, check 'git branch --show-current' / 'git status --short', or verify refs.")}

      (or (str/includes? low "syntax error near unexpected token") (str/includes? low "unexpected eof while looking for matching"))
      {:class :shell-syntax
       :hint (str "Shell syntax error (exit " (or code 2) "). Check unbalanced quotes/escaping; for Clojure prefer repl_eval or bb_eval.")}

      :else nil)))

(defn run-verify-cmd!
  "Safe inline verification runner used by compound `edit_file` `:verify_cmd` (ADR 0141)."
  [cmd cwd timeout-ms]
  (if (never-auto-shell-command? cmd)
    {:ok? false :exit/code -1 :error "Denied unsafe verify_cmd"}
    (let [cwd* (checked-cwd "edit_file" cwd)]
      (if (= :error (:status cwd*))
        {:ok? false :exit/code -1 :error (:error/message cwd*)}
        (let [r (run-bounded-process! (platform/shell-argv cmd)
                                      {:dir cwd* :timeout-ms (or timeout-ms 30000)})
              ok? (and (not (:timed-out? r)) (zero? (long (or (:exit/code r) 1))))
              fp (when-not ok? (extract-failure-footprint (:stdout r) (:stderr r)))
              diag (when (and (not ok?) (not (:timed-out? r)))
                     (classify-shell-failure (:exit/code r) (:stdout r) (:stderr r) cmd))]
          (cond-> {:ok? ok?
                   :exit/code (:exit/code r)
                   :stdout (str (or (:stdout r) ""))
                   :stderr (str (or (:stderr r) ""))}
            (:timed-out? r) (assoc :timed-out? true)
            (seq fp) (assoc :failure/footprint fp)
            diag (assoc :failure/class (:class diag) :failure/hint (:hint diag))))))))

(declare run-shell!)

(defn- run-shell-batch! [{:keys [commands cwd timeout-ms fail_fast]
                          :or {fail_fast true}}]
  (let [cmds (vec (take 12 (remove #(str/blank? (str (or % ""))) commands)))]
    (if (empty? cmds)
      (common/error-result "shell" "commands array must contain at least one command" {:executed? false})
      (loop [idx 0
             acc []]
        (if (>= idx (count cmds))
          (let [all-ok? (every? #(= :ok (:status %)) acc)]
            (if all-ok?
              (common/ok-result "shell" {:batch? true :count (count acc) :results acc})
              (common/error-result "shell" "One or more batch shell commands failed"
                                   {:batch? true :count (count acc) :results acc})))
          (let [c (nth cmds idx)
                r (run-shell! {:cmd c :cwd cwd :timeout-ms timeout-ms})
                row (merge {:cmd c
                            :exit/code (:exit/code r)
                            :stdout (str (or (:stdout r) ""))
                            :stderr (str (or (:stderr r) ""))}
                           (select-keys r [:status :executed? :timed-out? :timeout-ms
                                           :failure/footprint :failure/class :failure/hint :error/message]))
                acc* (conj acc row)]
            (if (and fail_fast (not= :ok (:status r)))
              (common/error-result "shell"
                                   (str "Batch shell failed at command #" (inc idx) ": " c)
                                   (cond-> {:batch? true
                                            :failed-at idx
                                            :count (count acc*)
                                            :results acc*}
                                     (:failure/footprint r) (assoc :failure/footprint (:failure/footprint r))
                                     (:failure/class r) (assoc :failure/class (:failure/class r) :failure/hint (:failure/hint r))))
              (recur (inc idx) acc*))))))))

(defn- run-shell! [{:keys [cmd commands cwd timeout-ms background] :as args}]
  (if (seq commands)
    (run-shell-batch! args)
    (if (never-auto-shell-command? cmd)
      (common/error-result "shell" "Denied unsafe shell command" {:cmd cmd :executed? false})
      (let [cwd* (checked-cwd "shell" cwd)]
        (if (= :error (:status cwd*))
          cwd*
          (if background
            (start-background-job! cmd cwd*)
            (let [r (run-bounded-process! (platform/shell-argv cmd)
                                          {:dir cwd* :timeout-ms timeout-ms})
                  body (assoc (select-keys r [:stdout :stderr :exit/code :timeout-ms])
                              :cwd (str cwd*))]
              (cond
                (:timed-out? r)
                (common/error-result "shell"
                                     (str "Timed out shell command after "
                                          (:timeout-ms r) "ms — do NOT retry the same "
                                          "foreground command or sleep-poll it. Long work "
                                          "belongs in the background: call shell with "
                                          "{:background true} (returns a job id immediately), "
                                          "then read it with job_output and stop it with job_kill.")
                                     (assoc body :timed-out? true))

                (zero? (:exit/code r))
                (common/ok-result "shell" body)

                :else
                (let [fp (extract-failure-footprint (:stdout r) (:stderr r))
                      diag (classify-shell-failure (:exit/code r) (:stdout r) (:stderr r) cmd)]
                  (common/error-result "shell" "Shell command failed"
                                       (cond-> body
                                         (seq fp) (assoc :failure/footprint fp)
                                         diag (assoc :failure/class (:class diag) :failure/hint (:hint diag)))))))))))))

(def ^:private safe-git-prefix
  "Read-only Git invocation prefix neutralizing GitSpawn repo-local hooks
   (core.fsmonitor, diff.external, core.pager, core.sshCommand, protocol.ext,
   core.hooksPath) without mutating .git/config (ADR 0108)."
  ["git"
   "-c" "core.fsmonitor=false"
   "-c" "core.pager=cat"
   "-c" "core.sshCommand=false"
   "-c" (str "core.hooksPath=" platform/null-device)
   "-c" "diff.external="
   "-c" "protocol.ext.allow=never"])

(defn- git-status! [{:keys [cwd]}]
  (let [cwd* (checked-cwd "git_status" cwd)]
    (if (= :error (:status cwd*))
      cwd*
      (let [r (run-bounded-process! (into safe-git-prefix ["status" "--short" "--branch"])
                                    {:dir (str cwd*) :timeout-ms common/default-shell-timeout-ms})]
        (common/ok-result "git_status"
                          {:stdout (str (or (:stdout r) ""))
                           :stderr (str (or (:stderr r) ""))
                           :exit/code (:exit/code r)
                           :cwd (str cwd*)})))))

(def ^:private default-git-diff-max-chars 16000)
(def ^:private min-git-diff-max-chars 500)
(def ^:private max-git-diff-max-chars 65536)

(def ^:private safe-git-ref-re #"^[A-Za-z0-9._/^~:@-]+$")

(defn- safe-git-ref? [ref]
  (and (string? ref)
       (not (str/blank? ref))
       (not (str/starts-with? ref "-"))
       (boolean (re-matches safe-git-ref-re ref))))

(defn- parse-diff-max-chars [raw]
  (cond
    (nil? raw) default-git-diff-max-chars
    (integer? raw) (-> (long raw) (max min-git-diff-max-chars) (min max-git-diff-max-chars))
    (string? raw) (if-let [n (parse-long (str/trim raw))]
                    (-> n (max min-git-diff-max-chars) (min max-git-diff-max-chars))
                    ::invalid)
    :else ::invalid))

(defn- git-diff!
  "Read-only, argv-safe git diff (--no-ext-diff --no-color) with optional
   :staged, :stat, :ref, :path, and bounded :max_chars (ADR 0098)."
  [{:keys [cwd staged stat path ref max_chars]}]
  (let [cwd* (checked-cwd "git_diff" cwd)
        cap (parse-diff-max-chars max_chars)
        ref-s (when (and (some? ref) (not (str/blank? (str ref)))) (str/trim (str ref)))
        path-s (when (and (some? path) (not (str/blank? (str path)))) (str/trim (str path)))]
    (cond
      (= :error (:status cwd*)) cwd*

      (= ::invalid cap)
      (common/error-result "git_diff" "max_chars must be an integer" {:executed? false})

      (and ref-s (not (safe-git-ref? ref-s)))
      (common/error-result "git_diff"
                           (str "Refused: invalid git ref (must not start with '-' or contain shell chars): " ref-s)
                           {:executed? false :ref ref-s})

      :else
      (let [argv (cond-> (into safe-git-prefix ["diff" "--no-ext-diff" "--no-color"])
                   staged (conj "--staged")
                   stat (conj "--stat")
                   ref-s (conj ref-s)
                   path-s (conj "--" path-s))
            r (run-bounded-process! argv {:dir (str cwd*) :timeout-ms common/default-shell-timeout-ms})
            raw-out (str (or (:stdout r) ""))
            total (count raw-out)
            {:keys [text truncated? offload-path]}
            (aci/bounded-with-offload!
             raw-out
             cap
             {:tag "git_diff"
              :label (str "... [truncated " (max 0 (- total cap)) " chars; narrow with :path or :stat true]")
              :strict-cap? true})
            body (cond-> {:stdout text
                          :stderr (str (or (:stderr r) ""))
                          :exit/code (:exit/code r)
                          :cwd (str cwd*)
                          :total-chars total}
                   truncated? (assoc :truncated? true)
                   offload-path (assoc :offload/path offload-path)
                   staged (assoc :staged true)
                   stat (assoc :stat true)
                   ref-s (assoc :ref ref-s)
                   path-s (assoc :path path-s))]
        (cond
          (:timed-out? r)
          (common/error-result "git_diff" "Timed out git_diff command" (assoc body :timed-out? true))

          (zero? (:exit/code r))
          (common/ok-result "git_diff" body)

          :else
          (common/error-result "git_diff" "git_diff failed" body))))))

(defn- parse-log-limit [raw]
  (cond
    (nil? raw) 10
    (integer? raw) (-> (long raw) (max 1) (min 50))
    (string? raw) (if-let [n (parse-long (str/trim raw))]
                    (-> n (max 1) (min 50))
                    ::invalid)
    :else ::invalid))

(defn- git-log!
  "Read-only, argv-safe git log (--no-color --no-ext-diff) with optional
   :limit (1..50, default 10), :oneline (default true), :stat, :ref, :path,
   and bounded :max_chars (ADR 0102)."
  [{:keys [cwd limit oneline stat path ref max_chars]
    :or {oneline true}}]
  (let [cwd* (checked-cwd "git_log" cwd)
        lim (parse-log-limit limit)
        cap (parse-diff-max-chars max_chars)
        ref-s (when (and (some? ref) (not (str/blank? (str ref)))) (str/trim (str ref)))
        path-s (when (and (some? path) (not (str/blank? (str path)))) (str/trim (str path)))]
    (cond
      (= :error (:status cwd*)) cwd*

      (= ::invalid lim)
      (common/error-result "git_log" "limit must be an integer (1-50)" {:executed? false})

      (= ::invalid cap)
      (common/error-result "git_log" "max_chars must be an integer" {:executed? false})

      (and ref-s (not (safe-git-ref? ref-s)))
      (common/error-result "git_log"
                           (str "Refused: invalid git ref (must not start with '-' or contain shell chars): " ref-s)
                           {:executed? false :ref ref-s})

      :else
      (let [argv (cond-> (into safe-git-prefix ["log" "--no-color" "--no-ext-diff" "-n" (str lim)])
                   oneline (conj "--oneline")
                   (not oneline) (conj "--format=%h %ad %an — %s" "--date=short")
                   stat (conj "--stat")
                   ref-s (conj ref-s)
                   path-s (conj "--" path-s))
            r (run-bounded-process! argv {:dir (str cwd*) :timeout-ms common/default-shell-timeout-ms})
            raw-out (str (or (:stdout r) ""))
            total (count raw-out)
            {:keys [text truncated? offload-path]}
            (aci/bounded-with-offload!
             raw-out
             cap
             {:tag "git_log"
              :label (str "... [truncated " (max 0 (- total cap)) " chars; narrow with :limit or :path]")
              :strict-cap? true})
            body (cond-> {:stdout text
                          :stderr (str (or (:stderr r) ""))
                          :exit/code (:exit/code r)
                          :cwd (str cwd*)
                          :limit lim
                          :total-chars total}
                   truncated? (assoc :truncated? true)
                   offload-path (assoc :offload/path offload-path)
                   stat (assoc :stat true)
                   ref-s (assoc :ref ref-s)
                   path-s (assoc :path path-s))]
        (cond
          (:timed-out? r)
          (common/error-result "git_log" "Timed out git_log command" (assoc body :timed-out? true))

          (zero? (:exit/code r))
          (common/ok-result "git_log" body)

          :else
          (common/error-result "git_log" "git_log failed" body))))))

(defn- parse-json-body [body]
  (try
    (json/parse-string body keyword)
    (catch Exception _
      nil)))

(defn browser-command
  "Return the configured browser CLI command vector for url, or nil if unset."
  [url]
  (when-let [command (System/getenv "THESEUS_BROWSER_CLI")]
    [command url]))

(defn- browser-cli! [{:keys [url timeout-ms]}]
  (if (str/blank? (or url ""))
    (common/error-result "browser_cli" "browser_cli requires :url" {:executed? false})
    (let [ssrf (security/check-url-ssrf-resolved (str/trim (str url)) {:fail-closed-on-dns-error? true})]
      (if-not (:allowed? ssrf)
        (common/error-result "browser_cli"
                             (str "SSRF guard blocked browser_cli URL: " (:detail ssrf))
                             {:url url :executed? false :reason (:reason ssrf)})
        (if-let [command (browser-command url)]
          (let [r (run-bounded-process! command {:timeout-ms timeout-ms})
                body {:url url
                      :stdout (:stdout r)
                      :stderr (:stderr r)
                      :exit/code (:exit/code r)
                      :timeout-ms (:timeout-ms r)}]
            (cond
              (:timed-out? r)
              (common/error-result "browser_cli"
                                   "Timed out browser_cli command"
                                   (assoc body :timed-out? true))

              (zero? (:exit/code r))
              (let [parsed (parse-json-body (:stdout r))]
                (common/ok-result "browser_cli"
                                  (assoc body :page (or parsed {:content (:stdout r)}))))

              :else
              (common/error-result "browser_cli" "browser_cli command failed" body)))
          (common/error-result "browser_cli"
                               "THESEUS_BROWSER_CLI is not configured"
                               {:url url :executed? false}))))))

(defn- document-read! [{:keys [path]}]
  (let [target (path/checked-read-path "document_read" path)]
    (cond
      (= :error (:status target)) target

      (path/protected-secret-path? target)
      (common/error-result "document_read"
                           (str "Refused: protected secret path: " path)
                           {:path path :executed? false})

      (path/file-too-large? target common/max-read-bytes)
      (common/error-result "document_read"
                           (str "File too large: " path)
                           {:path path :max/bytes common/max-read-bytes})

      (path/binary-file? target)
      (common/error-result "document_read"
                           (str "Refused: binary file (use shell tools like file/strings/hexdump): " path)
                           {:path path :executed? false :binary? true})

      :else
      (let [text (slurp (str target))
            total (count text)
            budget common/max-doc-chars
            ;; Output budgeting: the cut is DATA, not a fact the tool keeps to
            ;; itself. Before this change document_read returned exactly
            ;; max-doc-chars of a longer file with no marker of any kind, so a
            ;; 20000-char slice of a 635358-char file was indistinguishable from
            ;; the whole file — a false-clean payload, measured 2026-11-11 on
            ;; brain/improvements.md: keys back were :path and :text, and
            ;; nothing said the read had been cut.
            ;; Shape from ruslanudintsev-ai/agent-self-learning-core,
            ;; core/commands/base.py:261 _apply_output_budgets, which appends
            ;; "... [TRUNCATED {excess} chars by Output Budget. Use specific
            ;; query/slice] ..." and sets truncated plus _budget_notice with the
            ;; real total beside what was shown.
            ;; Two decisions are ours: the marker stays INSIDE the budget, since
            ;; a notice that pushed the payload past its own ceiling would defeat
            ;; the point; and the marker names a recovery command, because a
            ;; count alone tells the reader nothing it can act on. The excess
            ;; depends on the marker's own length, so the slice is solved by
            ;; bounded fixed-point iteration and asserted at or under budget by
            ;; a test rather than trusted.
            truncated? (> total budget)
            marker (fn [excess]
                     (str "\n... [TRUNCATED " excess " of " total " chars by the"
                          " document_read budget of " budget ". Read the rest:"
                          " shell sed -n 'A,Bp' " target "] ..."))
            kept (if truncated?
                   (loop [k (max 0 (- budget (count (marker 0)))) i 0]
                     (let [k2 (max 0 (- budget (count (marker (- total k)))))]
                       (if (or (= k2 k) (>= i 8)) k2 (recur k2 (inc i)))))
                   total)
            document {:path (str target)
                      :text (if truncated?
                              (str (subs text 0 kept) (marker (- total kept)))
                              text)
                      :total-chars total
                      :shown-chars kept
                      :truncated truncated?}]
        (common/ok-result "document_read"
                          {:path (str target)
                           :stdout (json/generate-string document)
                           :stderr ""
                           :exit/code 0
                           :document document})))))

(def handlers
  {"shell" run-shell!
   "job_output" job-output!
   "job_kill" job-kill!
   "git_status" git-status!
   "git_diff" git-diff!
   "git_log" git-log!
   "browser_cli" browser-cli!
   "document_read" document-read!})
