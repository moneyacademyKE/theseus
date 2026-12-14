(ns bb-agent.tool.process
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.aci :as aci]
            [bb-agent.config :as config]
            [bb-agent.platform :as platform]
            [bb-agent.security :as security]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.path :as path]
            [cheshire.core :as json]
            [clojure.edn :as edn]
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

(def ^:private stripped-secret-env-keys
  #{"OPENAI_API_KEY" "ANTHROPIC_API_KEY" "GEMINI_API_KEY" "GOOGLE_API_KEY"
    "OPENROUTER_API_KEY" "DEEPSEEK_API_KEY" "TELEGRAM_BOT_TOKEN"
    "AWS_SECRET_ACCESS_KEY" "AWS_SESSION_TOKEN"
    "THESEUS_WEB_PASSWORD" "THESEUS_AUTH_TOKEN"})

(def ^:private stripped-injection-env-keys
  "Dynamic-linker, shell-startup, and git-exec environment variables stripped
   before spawning child processes to prevent library/startup hijacking (ADR 0092)."
  #{"LD_PRELOAD" "LD_LIBRARY_PATH"
    "DYLD_INSERT_LIBRARIES" "DYLD_LIBRARY_PATH" "DYLD_FRAMEWORK_PATH" "DYLD_FORCE_FLAT_NAMESPACE"
    "BASH_ENV" "ENV" "CDPATH" "IFS" "PROMPT_COMMAND" "ZDOTDIR"
    "GIT_SSH_COMMAND" "GIT_PROXY_COMMAND" "GIT_ASKPASS" "SSH_ASKPASS"})

(defn- stripped-env-key? [k]
  (let [s (str (or k ""))
        u (str/upper-case s)]
    (or (contains? stripped-secret-env-keys u)
        (contains? stripped-injection-env-keys u)
        (= "DATABASE_URL" u)
        (boolean (re-find #"(?i)(?:_SECRET|_API_KEY|_TOKEN|_PASSWORD|_PRIVATE_KEY)$" s)))))

(def ^:private non-interactive-shell-env
  "Environment guards preventing interactive prompts, pagers, and TTY hangs
   in agent shell subprocesses (ADR 0068)."
  {"CI" "true"
   "GIT_TERMINAL_PROMPT" "0"
   "GIT_PAGER" "cat"
   "PAGER" "cat"
   "DEBIAN_FRONTEND" "noninteractive"
   "PIP_DISABLE_PIP_VERSION_CHECK" "1"})

(defn sanitized-shell-env
  "Strip daemon LLM/bot/cloud secret env vars and linker/startup hijack vars
   before spawning child shell processes while preserving PATH, HOME, LANG,
   TMPDIR, benign GIT_* vars, and injecting non-interactive guards."
  [env-map]
  (merge (into {}
               (remove (fn [[k _]] (stripped-env-key? k)))
               env-map)
         non-interactive-shell-env))

(def ^:private max-timeout-partial-chars 16384)

(defn- bounded-writer-str [^java.io.StringWriter sw]
  (:text (aci/bounded-with-offload!
          (.toString sw)
          max-timeout-partial-chars
          {:tag "shell_timeout"
           :label "[truncated partial output]"})))

(defn- run-bounded-process!
  "Spawn a non-interactive, secret-scrubbed child process with StringWriter sinks
   so partial stdout/stderr survive timeouts, and kill the full process tree with
   POSIX timeout exit code 124 if it exceeds timeout-ms."
  [cmd-vec {:keys [dir timeout-ms]}]
  (let [timeout (common/safe-timeout-ms timeout-ms)
        out-sw (java.io.StringWriter.)
        err-sw (java.io.StringWriter.)
        opts (cond-> {:in ""
                      :out out-sw
                      :err err-sw
                      :continue true
                      :env (platform/ensure-bb-exe-on-path (sanitized-shell-env (System/getenv)))}
               dir (assoc :dir (str dir)))
        proc (p/process cmd-vec opts)
        res (deref proc timeout ::timeout)]
    (if (= ::timeout res)
      (do
        (p/destroy-tree proc)
        (deref proc 200 nil)
        {:timed-out? true
         :exit/code 124
         :stdout (bounded-writer-str out-sw)
         :stderr (bounded-writer-str err-sw)
         :timeout-ms timeout})
      {:timed-out? false
       :exit/code (:exit res)
       :stdout (.toString out-sw)
       :stderr (.toString err-sw)
       :timeout-ms timeout})))

(def ^:private job-tail-chars 8000)

(defn- jobs-dir []
  (fs/path (config/home) "state" "shell-jobs"))

(defn- tail-file
  "Last `max-chars` characters of `path`, read from the end so a multi-gigabyte
   log never lands in memory whole."
  [path max-chars]
  (let [f (fs/file path)]
    (if-not (fs/exists? f)
      ""
      (try
        (with-open [raf (java.io.RandomAccessFile. f "r")]
          (let [len (.length raf)
                want (long (min len (* 8 (long max-chars))))]
            (if (zero? len)
              ""
              (do
                (.seek raf (- len want))
                (let [buf (byte-array want)]
                  (.readFully raf buf)
                  (let [s (String. buf "UTF-8")]
                    (if (> (count s) max-chars)
                      (str "...[truncated]\n" (subs s (- (count s) max-chars)))
                      s)))))))
        (catch Exception e
          (str "[unreadable log: " (or (ex-message e) (.getName (class e))) "]"))))))

(defn- process-alive? [pid]
  (try
    (boolean
     (and pid
          (some-> (java.lang.ProcessHandle/of (long pid))
                  (.orElse nil)
                  (.isAlive))))
    (catch Exception _ false)))

(defn- read-exit-code [job-dir]
  (let [f (fs/path job-dir "exit")]
    (when (fs/exists? f)
      (try
        (parse-long (str/trim (slurp (fs/file f))))
        (catch Exception _ nil)))))

(defn- job-dir-for [job-id]
  (let [s (str (or job-id ""))]
    (when (and (re-matches #"[A-Za-z0-9_-]+" s)
               (not (str/blank? s)))
      (fs/path (jobs-dir) s))))

(defn- job-record [job-dir]
  (let [f (fs/path job-dir "meta.edn")]
    (when (fs/exists? f)
      (try (edn/read-string (slurp (fs/file f)))
           (catch Exception _ nil)))))

(def ^:private job-retention-ms
  "Job directories older than this are pruned when a new job starts. Logs are
   the only unbounded thing a background job leaves behind, so the sweep lives
   on the write path rather than in a scheduler."
  (* 7 24 60 60 1000))

(defn- prune-old-jobs!
  "Best-effort: drop job directories older than `job-retention-ms`. Never throws
   — a failed sweep must not stop a job from starting."
  []
  (try
    (let [dir (jobs-dir)
          cutoff (- (System/currentTimeMillis) job-retention-ms)]
      (when (fs/exists? dir)
        (doseq [p (fs/list-dir dir)]
          (when (and (fs/directory? p)
                     (< (fs/file-time->millis (fs/last-modified-time p)) cutoff))
            (try (fs/delete-tree p)
                 (catch Exception _ nil))))))
    (catch Exception _ nil)))

(defn- start-background-job!
  "Spawn `cmd` detached and return a job handle immediately.

   The command runs from a generated script file, so quoting in the original
   command is never re-parsed by a shell layer. A sentinel file records the
   exit code, which is what makes `job_output` able to distinguish `:done`
   from `:running` without holding the process handle across turns."
  [cmd cwd]
  (try
    (prune-old-jobs!)
    (let [id (str "sh-" (System/currentTimeMillis) "-" (format "%04d" (rand-int 10000)))
          dir (fs/path (jobs-dir) id)
          _ (fs/create-dirs dir)
          out-path (str (fs/path dir "stdout.log"))
          err-path (str (fs/path dir "stderr.log"))
          exit-path (str (fs/path dir "exit"))
          run-path (str (fs/path dir "run.sh"))
          script (str "#!/bin/sh\n"
                      cmd "\n"
                      "__theseus_rc=$?\n"
                      "printf '%s' \"$__theseus_rc\" > '" exit-path "'\n"
                      "exit \"$__theseus_rc\"\n")
          _ (spit run-path script)
          proc (p/process ["sh" run-path]
                          {:in ""
                           :out (fs/file out-path)
                           :err (fs/file err-path)
                           :dir (str cwd)
                           :continue true
                           :env (sanitized-shell-env (System/getenv))})
          pid (try (some-> proc :proc (.pid)) (catch Exception _ nil))
          _ (spit (str (fs/path dir "meta.edn"))
                  (pr-str {:job/id id
                           :cmd cmd
                           :cwd (str cwd)
                           :pid pid
                           :started (str (java.time.Instant/now))
                           :stdout out-path
                           :stderr err-path}))]
      (common/ok-result "shell"
                        {:job/id id
                         :status :running
                         :pid pid
                         :cmd cmd
                         :cwd (str cwd)
                         :stdout out-path
                         :stderr err-path
                         :note "poll with job_output {id, wait_ms: 5000}, stop with job_kill {id}"}))
    (catch Exception e
      (common/error-result "shell"
                           (str "Could not start background job: "
                                (or (ex-message e) (.getName (class e))))
                           {:executed? false}))))

(defn- job-status [job-dir]
  (let [code (read-exit-code job-dir)
        rec (job-record job-dir)
        pid (:pid rec)
        killed? (fs/exists? (fs/path job-dir "killed"))]
    (cond
      killed? {:status :killed}
      (some? code) {:status :done :exit/code code}
      (process-alive? pid) {:status :running}
      :else {:status :finished-no-exit-code})))

(defn- job-output! [{:keys [id max_chars wait_ms]}]
  (if-let [dir (job-dir-for id)]
    (if-not (fs/exists? dir)
      (common/error-result "job_output" (str "No such job: " id) {:job/id id})
      (let [cap (long (or (when (integer? max_chars) max_chars)
                          (when (string? max_chars) (parse-long max_chars))
                          job-tail-chars))
            cap (max 500 (min 64000 cap))
            wait-budget (max 0 (min 30000 (long (or (when (integer? wait_ms) wait_ms)
                                                    (when (string? wait_ms) (parse-long wait_ms))
                                                    0))))
            t0 (System/currentTimeMillis)
            deadline (+ t0 wait-budget)
            st (loop [cur (job-status dir)]
                 (if (and (= :running (:status cur))
                          (< (System/currentTimeMillis) deadline))
                   (do (Thread/sleep (min 150 (max 10 (- deadline (System/currentTimeMillis)))))
                       (recur (job-status dir)))
                   cur))
            waited (- (System/currentTimeMillis) t0)]
        (common/ok-result "job_output"
                          (cond-> (merge {:job/id (str id)
                                          :stdout (tail-file (fs/path dir "stdout.log") cap)
                                          :stderr (tail-file (fs/path dir "stderr.log") cap)}
                                         st)
                            (pos? wait-budget) (assoc :waited_ms waited)))))
    (common/error-result "job_output" "job_output requires a valid :id" {:executed? false})))

(defn- job-kill! [{:keys [id]}]
  (if-let [dir (job-dir-for id)]
    (if-not (fs/exists? dir)
      (common/error-result "job_kill" (str "No such job: " id) {:job/id id})
      (let [rec (job-record dir)
            pid (:pid rec)
            killed?
            (try
              (if-let [ph (some-> (when pid (java.lang.ProcessHandle/of (long pid)))
                                  (.orElse nil))]
                (do (doseq [d (iterator-seq (.iterator (.descendants ph)))]
                      (try (.destroyForcibly d) (catch Exception _ nil)))
                    (try (.destroyForcibly ph) (catch Exception _ nil))
                    true)
                false)
              (catch Exception _ false))]
        (when killed?
          (try (spit (str (fs/path dir "killed")) (str (java.time.Instant/now)))
               (catch Exception _ nil)))
        (common/ok-result "job_kill"
                          {:job/id (str id)
                           :killed? killed?
                           :status (if killed? :killed :not-running)})))
    (common/error-result "job_kill" "job_kill requires a valid :id" {:executed? false})))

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
              fp (when-not ok? (extract-failure-footprint (:stdout r) (:stderr r)))]
          (cond-> {:ok? ok?
                   :exit/code (:exit/code r)
                   :stdout (str (or (:stdout r) ""))
                   :stderr (str (or (:stderr r) ""))}
            (:timed-out? r) (assoc :timed-out? true)
            (seq fp) (assoc :failure/footprint fp)))))))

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
                row (cond-> {:cmd c
                             :status (:status r)
                             :exit/code (:exit/code r)
                             :stdout (str (or (:stdout r) ""))
                             :stderr (str (or (:stderr r) ""))}
                      (:failure/footprint r) (assoc :failure/footprint (:failure/footprint r))
                      (:error/message r) (assoc :error/message (:error/message r)))
                acc* (conj acc row)]
            (if (and fail_fast (not= :ok (:status r)))
              (common/error-result "shell"
                                   (str "Batch shell failed at command #" (inc idx) ": " c)
                                   (cond-> {:batch? true
                                            :failed-at idx
                                            :count (count acc*)
                                            :results acc*}
                                     (:failure/footprint r) (assoc :failure/footprint (:failure/footprint r))))
              (recur (inc idx) acc*))))))))

(defn- run-shell! [{:keys [cmd commands cwd timeout-ms background] :as args}]
  (if (seq commands)
    (run-shell-batch! args)
    (if (never-auto-shell-command? cmd)
      (common/error-result "shell"
                           "Denied unsafe shell command"
                           {:cmd cmd
                            :executed? false})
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
                (let [fp (extract-failure-footprint (:stdout r) (:stderr r))]
                  (common/error-result "shell" "Shell command failed"
                                       (cond-> body
                                         (seq fp) (assoc :failure/footprint fp))))))))))))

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
