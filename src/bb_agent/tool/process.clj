(ns bb-agent.tool.process
  (:require [babashka.process :as p]
            [bb-agent.aci :as aci]
            [bb-agent.config :as config]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.path :as path]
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
  (let [s (str (or k ""))]
    (or (contains? stripped-secret-env-keys s)
        (contains? stripped-injection-env-keys s)
        (boolean (re-find #"(?i)(?:_SECRET|_API_KEY|_BOT_TOKEN|_PASSWORD)$" s)))))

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
                      :env (sanitized-shell-env (System/getenv))}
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

(defn- run-shell! [{:keys [cmd cwd timeout-ms]}]
  (if (never-auto-shell-command? cmd)
    (common/error-result "shell"
                         "Denied unsafe shell command"
                         {:cmd cmd
                          :executed? false})
    (let [cwd* (checked-cwd "shell" cwd)]
      (if (= :error (:status cwd*))
        cwd*
        (let [r (run-bounded-process! ["sh" "-c" cmd]
                                      {:dir cwd* :timeout-ms timeout-ms})
              body (assoc (select-keys r [:stdout :stderr :exit/code :timeout-ms])
                          :cwd (str cwd*))]
          (cond
            (:timed-out? r)
            (common/error-result "shell"
                                 "Timed out shell command"
                                 (assoc body :timed-out? true))

            (zero? (:exit/code r))
            (common/ok-result "shell" body)

            :else
            (common/error-result "shell" "Shell command failed" body)))))))

(def ^:private safe-git-prefix
  "Read-only Git invocation prefix neutralizing GitSpawn repo-local hooks
   (core.fsmonitor, diff.external, core.pager, core.sshCommand, protocol.ext,
   core.hooksPath) without mutating .git/config (ADR 0108)."
  ["git"
   "-c" "core.fsmonitor=false"
   "-c" "core.pager=cat"
   "-c" "core.sshCommand=false"
   "-c" "core.hooksPath=/dev/null"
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
                           {:url url :executed? false}))))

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
   "git_status" git-status!
   "git_diff" git-diff!
   "git_log" git-log!
   "browser_cli" browser-cli!
   "document_read" document-read!})
