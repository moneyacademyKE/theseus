(ns bb-agent.tool.blood
  "Tool handlers for the native Blood toolchain (`bloodbankai`, `bloodunison`).

  One job: turn a tool-request arg map into a delegating call on
  `bb-agent.blood-bankai` / `bb-agent.blood-unison` and return the uniform
  `bb-agent.tool.common` result shape. No argv is rebuilt here — each adapter
  owns its own argv builders, so the wire shape has exactly one definition.

  Every failure is a value: an unknown action, a missing required arg, an absent
  binary (`:error :binary-missing`) and a non-zero exit all come back as
  `common/error-result` rather than an exception.

  `blood_session_scan` and `blood_brain_search` are the odd ones out: neither
  has an action enum, and both delegate to an adapter rather than to a native
  binary argv."
  (:require [bb-agent.blood-bankai :as bankai]
            [bb-agent.blood-bankai-ops :as ops]
            [bb-agent.blood-brain-search :as brain-search]
            [bb-agent.blood-coords :as blood-coords]
            [bb-agent.blood-file-search :as blood-file-search]
            [bb-agent.blood-session-scan :as session-scan]
            [bb-agent.blood-shell-lexer :as blood-shell-lexer]
            [bb-agent.blood-unison :as unison]
            [bb-agent.blood-unison-repl :as unison-repl]
            [bb-agent.blood-unison-session :as unison-ses]
            [bb-agent.blood-usage-stats :as blood-usage-stats]
            [bb-agent.config :as config]
            [bb-agent.tool.blood-schema :as blood-schema]
            [bb-agent.tool.common :as common]
            [clojure.string :as str]))

(def bankai-actions
  "Actions `blood_bankai` accepts; each maps to one bloodbankai verb group."
  blood-schema/bankai-actions)

(def unison-actions
  "Actions `blood_unison` accepts; each maps to one bloodunison subcommand."
  blood-schema/unison-actions)

;; --- arg plumbing -----------------------------------------------------------

(defn- action-of
  "Normalize :action (string or keyword) to a canonical action string, or nil."
  [args]
  (let [a (or (:action args) (:command args) (get args "action"))]
    (cond
      (nil? a) nil
      (keyword? a) (name a)
      (string? a) (let [t (str/trim a)] (when (seq t) t))
      :else nil)))

(defn- first-present
  "First non-blank value among `ks` in `args`."
  [args ks]
  (some (fn [k]
          (let [v (get args k)]
            (when (and (some? v) (not (and (string? v) (str/blank? v))))
              v)))
        ks))

(defn- run-opts
  "The adapter run options carried by the tool args."
  [args]
  (select-keys args [:bin :timeout :cwd :extra-env]))

(defn- receipt-body [action r]
  {:action action
   :data (:data r)
   :exit (:exit r)
   :bin (:bin r)
   :out (str/trim (or (:out r) ""))
   :err (str/trim (or (:err r) ""))})

(defn- failure-message [tool action r]
  (cond
    (= :binary-missing (:error r))
    (str tool " binary not found" (when-let [b (:bin r)] (str ": " b))
         ". Set $BLOODBANKAI_BIN/$BLOODUNISON_BIN or install the native binary; the action did not run.")

    (:timeout? r)
    (str tool " action " action " timed out" (when-let [e (:err r)] (when (seq (str e)) (str ": " e))))

    (and (map? (:data r)) (:error (:data r)))
    (str tool " action " action " failed: " (:error (:data r)))

    (seq (str/trim (or (:err r) "")))
    (str tool " action " action " exited " (:exit r) ": " (str/trim (:err r)))

    :else
    (str tool " action " action " exited " (:exit r))))

(defn- receipt->result [tool action r]
  (let [body (receipt-body action r)]
    (if (:ok? r)
      (common/ok-result tool body)
      (common/error-result tool (failure-message tool action r)
                           (cond-> body
                             (= :binary-missing (:error r)) (assoc :executed? false
                                                                  :error :binary-missing)
                             (:timeout? r) (assoc :error :timeout
                                                  :executed? false))))))

(defn- unknown-action [tool action allowed]
  (common/error-result tool
                       (str "Unknown action " (pr-str action) " for " tool
                            ". Supported: " (str/join ", " (sort allowed)))
                       {:executed? false
                        :action action
                        :supported (vec (sort allowed))}))

(defn- missing-arg [tool action k]
  (common/error-result tool
                       (str tool " action " action " requires :" (name k))
                       {:executed? false :action action :missing k}))

;; --- blood_bankai -----------------------------------------------------------

(defn- bankai-dispatch
  "Validate args for the action and delegate to the adapter. Returns a receipt
  map or a ready-made error result."
  [action args]
  (let [opts (run-opts args)
        resolved (select-keys args [:label :labels :human? :status :assignee
                                    :limit :offset :compact :days :description
                                    :priority :title :query])
        id (first-present args [:id :task :task/id])
        filtered #(ops/filter-receipt (bankai/list-tasks (merge args resolved)) args)]
    (case action
      "prime" (bankai/prime opts)
      "prime-query" (ops/prime-query (merge args opts))
      "list" (filtered)
      "ready" (ops/filter-receipt (bankai/ready opts) args)
      "blocked" (ops/filter-receipt (bankai/blocked opts) args)
      "stale" (ops/filter-receipt (bankai/stale (merge args opts)) args)
      "count" (if (or (some? (:status args)) (some? (:assignee args)) (seq (ops/label-args (:labels args))))
                (let [r (ops/filter-receipt (bankai/list-tasks (merge args resolved))
                                            (assoc args :limit nil))]
                  (assoc r :data (when (sequential? (:data r)) {:count (count (:data r))})))
                (bankai/count-tasks opts))
      "pipeline" (bankai/pipeline opts)
      "formula-presets" (bankai/formula-presets opts)
      "branch-list" (bankai/branch-list opts)
      "wisp-list" (ops/wisp-list opts)
      ("doctor" "health" "setup-check") (ops/query-health action opts)
      "integration-report" (ops/query-health "integration-report" opts)
      ("show" "retrieve") (if id (bankai/show id opts) (missing-arg "blood_bankai" action :id))
      "claim" (if id (bankai/claim! id (assoc opts :agent (or (:assignee args) "opencrabs")))
                   (missing-arg "blood_bankai" action :id))
      "complete" (if id (bankai/complete! id opts) (missing-arg "blood_bankai" action :id))
      "update" (if id (bankai/update! (merge args resolved {:id id}))
                    (missing-arg "blood_bankai" action :id))
      ("add-dep" "add_dep") (if-let [dep (first-present args [:depends-on :depends_on :target])]
                  (if id (bankai/add-dep! (merge opts {:id id :depends-on dep}))
                       (missing-arg "blood_bankai" action :id))
                  (missing-arg "blood_bankai" action :depends-on))
      "history" (if id (bankai/history id opts) (missing-arg "blood_bankai" action :id))
      "dep-tree" (if id (ops/dep-tree id opts) (missing-arg "blood_bankai" action :id))
      "claim-next" (ops/claim-next! (assoc opts :labels (:labels args) :agent (:assignee args)))
      "search" (if-let [q (first-present args [:query :q])]
                 (bankai/search-tasks (merge opts {:query q :limit (:limit args)}))
                 (missing-arg "blood_bankai" action :query))
      "snapshot" (if-let [nm (first-present args [:name :snapshot])]
                   (bankai/snapshot! nm opts)
                   (missing-arg "blood_bankai" action :name))
      "create" (if-let [title (first-present args [:title])]
                 (bankai/create! (assoc args :title title))
                 (missing-arg "blood_bankai" action :title)))))

(defn run-blood-bankai-tool
  "Tool handler for `blood_bankai`. Delegates to `bb-agent.blood-bankai`.

  Args: :action (one of `bankai-actions`), plus action-specific fields
  (:title for create, :id for show, :name for snapshot, :label for list/ready)
  and run opts (:bin :timeout :cwd :extra-env). Always returns a
  `common/ok-result` or `common/error-result` — never throws."
  [args]
  (let [args (or args {})
        action (action-of args)]
    (try
      (cond
        (nil? action)
        (common/error-result "blood_bankai"
                             (str "blood_bankai requires :action. Supported: "
                                  (str/join ", " (sort bankai-actions)))
                             {:executed? false :missing :action})

        (not (contains? bankai-actions action))
        (unknown-action "blood_bankai" action bankai-actions)

        :else
        (let [r (bankai-dispatch action args)]
          (if (and (map? r) (contains? r :status)) r (receipt->result "blood_bankai" action r))))
      (catch Exception e
        (common/error-result "blood_bankai"
                             (str "blood_bankai action " action " failed: " (or (ex-message e) (str e)))
                             {:executed? false :action action})))))

;; --- blood_unison -----------------------------------------------------------

(defn- unison-dispatch [action args]
  (let [opts (run-opts args)
        expr (first-present args [:expr :expression :code])]
    (case action
      "version" (unison/version opts)
      "metrics" (if-let [nm (first-present args [:name :metric])]
                  (unison/metrics nm (str (or (:value args) "")) opts)
                  (unison/metrics opts))
      "eval" (if expr (unison/eval-expr expr opts) (missing-arg "blood_unison" action :expr))
      "type" (if expr (unison/type-expr expr opts) (missing-arg "blood_unison" action :expr))
      "hash" (if expr (unison/hash-expr expr opts) (missing-arg "blood_unison" action :expr))
      "format" (if expr (unison/format-expr expr opts) (missing-arg "blood_unison" action :expr))
      "lsp-diag" (if-let [f (first-present args [:file :path])]
                    (unison/lsp-diag f opts)
                    (missing-arg "blood_unison" action :file))
      "verify" (let [nm (first-present args [:name :item])
                     src (first-present args [:source :src])]
                 (cond
                   (nil? nm) (missing-arg "blood_unison" action :name)
                   (nil? src) (missing-arg "blood_unison" action :source)
                   :else (unison/verify nm src opts))))))

(defn run-blood-unison-tool
  "Tool handler for `blood_unison`. Delegates to `bb-agent.blood-unison`.

  Args: :action (one of `unison-actions`), plus :expr for eval/type/hash/format,
  :file for lsp-diag, :name/:source for verify, optional :name/:value for
  metrics, and run opts (:bin :timeout :cwd :extra-env). Always returns a
  `common/ok-result` or `common/error-result` — never throws."
  [args]
  (let [args (or args {})
        action (action-of args)]
    (try
      (cond
        (nil? action)
        (common/error-result "blood_unison"
                             (str "blood_unison requires :action. Supported: "
                                  (str/join ", " (sort unison-actions)))
                             {:executed? false :missing :action})

        (not (contains? unison-actions action))
        (unknown-action "blood_unison" action unison-actions)

        :else
        (let [r (unison-dispatch action args)]
          (if (and (map? r) (contains? r :status)) r (receipt->result "blood_unison" action r))))
      (catch Exception e
        (common/error-result "blood_unison"
                             (str "blood_unison action " action " failed: " (or (ex-message e) (str e)))
                             {:executed? false :action action})))))

;; --- handler map ------------------------------------------------------------

(def handlers
  "Registry entry shape used by the tool table: tool name -> handler var."
  {"blood_bankai" #'run-blood-bankai-tool
   "blood_unison" #'run-blood-unison-tool})

;; --- blood_session_scan -----------------------------------------------------

(def scan-tool-name
  "The name of the session-scan tool."
  blood-schema/session-scan-tool-name)

(defn default-scan-path
  "The session-log directory the scanner reads when the request names no
  `:path`: the Theseus data home's `state/sessions`."
  []
  (str (config/home) "/state/sessions"))

(defn- flag-on?
  "True when an argument carries a POSITIVE boolean flag.

  A model that spells the flag as text (`\"true\"`, `\"1\"`) means yes; one
  that spells it `\"false\"` means NO — even though every non-nil string is
  truthy in Clojure. Reading `\"false\"` as yes would INVERT the flag, which
  is the exact trap the argument heal in `bb-agent.tool.common` exists to
  close; this seam is not advertised yet, so the heal does not reach it."
  [v]
  (cond
    (true? v) true
    (string? v) (contains? #{"true" "1" "yes" "on"} (str/lower-case (str/trim v)))
    (number? v) (not (zero? v))
    :else false))

(defn- no-fallback?
  "True when the request asks the scan NOT to fall back to the pure Babashka
  scanner. The flag is read under every spelling a model may send."
  [args]
  (some (fn [k] (flag-on? (get args k)))
        [:no-fallback :no_fallback :no-fallback?]))

(defn- scan-opts
  "The adapter options the tool args carry: the binary, the timeout (the
  adapter calls it `:timeout-ms`; the tools' own spelling is `:timeout`), and
  the no-fallback flag — present only when it is on, so the adapter's own
  default holds."
  [args]
  (let [bin (:bin args)
        timeout (or (:timeout-ms args) (:timeout args))]
    (cond-> {}
      (some? bin) (assoc :bin bin)
      (some? timeout) (assoc :timeout-ms timeout)
      (no-fallback? args) (assoc :no-fallback? true))))

(defn- scan-error
  "A failed scan receipt as a `common/error-result`."
  [path r]
  (let [error (:error r)]
    (common/error-result scan-tool-name
                         (str "blood_session_scan failed: "
                              (or (:err r) (some-> error name) "unknown error"))
                         (cond-> {:path path
                                  :engine (:engine r)
                                  :error error}
                           (= :binary-missing error) (assoc :executed? false)))))

(defn run-blood-session-scan-tool
  "Tool handler for `blood_session_scan`. Delegates to
  `bb-agent.blood-session-scan/scan!`.

  Args: optional `:path` (a session `.edn` file or a directory of them;
  defaults to the Theseus session-log directory), optional `:no-fallback`
  (fail instead of degrading to the pure Babashka scanner), and the run opts
  the sibling tools take (`:bin`, `:timeout`). Always returns a
  `common/ok-result` or `common/error-result` — never throws."
  [args]
  (let [args (or args {})
        path (or (first-present args [:path]) (default-scan-path))]
    (try
      (let [r (session-scan/scan! path (scan-opts args))]
        (if (:ok? r)
          (common/ok-result scan-tool-name
                            {:path path
                             :engine (:engine r)
                             :data (:data r)
                             :summary (session-scan/format-summary r)})
          (scan-error path r)))
      (catch Exception e
        (common/error-result scan-tool-name
                             (str "blood_session_scan failed: " (or (ex-message e) (str e)))
                             {:executed? false :path path})))))

(def session-scan-handlers
  "Registry entry shape for the session-scan tool. It sits beside `handlers`
  rather than inside it, so the store tools' registry stays exactly the set
  their schemas advertise."
  {"blood_session_scan" #'run-blood-session-scan-tool})

;; --- blood_brain_search -----------------------------------------------------

(def brain-search-tool-name
  "The name of the brain-search tool."
  blood-schema/brain-search-tool-name)

(defn default-brain-dir
  "The directory the search reads when the request names no `:dir`: the
  Theseus data home's `brain`."
  []
  (str (config/home) "/brain"))

(defn- parse-limit
  "A positive integer `:limit` (number or numeric string), or nil."
  [v]
  (let [n (cond
            (number? v) (long v)
            (string? v) (try (Long/parseLong (str/trim v)) (catch Exception _ nil))
            :else nil)]
    (when (and n (pos? n)) n)))

(defn- brain-search-opts
  "The adapter options the tool args carry: the binary, the timeout (the
  adapter calls it `:timeout-ms`; the tools' own spelling is `:timeout`), the
  hit limit, and the no-fallback flag — each present only when the request
  named it, so the adapter's own defaults hold."
  [args]
  (let [bin (:bin args)
        timeout (or (:timeout-ms args) (:timeout args))
        limit (parse-limit (:limit args))]
    (cond-> {}
      (some? bin) (assoc :bin bin)
      (some? timeout) (assoc :timeout-ms timeout)
      (some? limit) (assoc :limit limit)
      (no-fallback? args) (assoc :no-fallback? true))))

(defn- brain-search-error
  "A failed search receipt as a `common/error-result`."
  [dir query r]
  (let [error (:error r)]
    (common/error-result brain-search-tool-name
                         (str "blood_brain_search failed: "
                              (or (:err r) (some-> error name) "unknown error"))
                         (cond-> {:dir dir
                                  :query query
                                  :engine (:engine r)
                                  :error error}
                           (= :binary-missing error) (assoc :executed? false)))))

(defn run-blood-brain-search-tool
  "Tool handler for `blood_brain_search`. Delegates to
  `bb-agent.blood-brain-search/search!`.

  Args: required `:query` (the terms to search for), optional `:dir` (a
  directory of markdown/text files; defaults to the Theseus brain directory),
  optional `:limit` (max ranked hits), optional `:no_fallback` (fail instead
  of degrading to the pure Babashka scan), and the run opts the sibling tools
  take (`:bin`, `:timeout`). Always returns a `common/ok-result` or
  `common/error-result` — never throws."
  [args]
  (let [args (or args {})
        query (first-present args [:query])
        dir (or (first-present args [:dir]) (default-brain-dir))]
    (try
      (if-not query
        (common/error-result brain-search-tool-name
                             "blood_brain_search requires :query"
                             {:executed? false :missing :query})
        (let [r (brain-search/search! dir query (brain-search-opts args))]
          (if (:ok? r)
            (common/ok-result brain-search-tool-name
                              {:query query
                               :dir dir
                               :engine (:engine r)
                               :data (:data r)
                               :summary (brain-search/format-results r)})
            (brain-search-error dir query r))))
      (catch Exception e
        (common/error-result brain-search-tool-name
                             (str "blood_brain_search failed: " (or (ex-message e) (str e)))
                             {:executed? false :dir dir :query query})))))

(def brain-search-handlers
  "Registry entry shape for the brain-search tool. Like the session-scan
  registry it sits beside `handlers` rather than inside it, so the store
  tools' registry stays exactly the set their schemas advertise."
  {"blood_brain_search" #'run-blood-brain-search-tool})

;; --- blood_coords -----------------------------------------------------------

(def coords-tool-name
  "The name of the coordinate-auditor tool."
  blood-schema/coords-tool-name)

(defn- coords-error
  [brain-dir repo-root r]
  (let [error (:error r)]
    (common/error-result coords-tool-name
                         (str "blood_coords failed: "
                              (or (:err r) (some-> error name) "unknown error"))
                         (cond-> {:brain-dir brain-dir
                                  :repo-root repo-root
                                  :engine (:engine r)
                                  :error error}
                           (= :binary-missing error) (assoc :executed? false)))))

(defn run-blood-coords-tool
  "Tool handler for `blood_coords`. Delegates to `bb-agent.blood-coords/audit!`.

  Args: required `:brain_dir` (or `:brain-dir`) and `:repo_root` (or
  `:repo-root`), plus optional `:no_fallback`, `:bin`, and `:timeout`.
  Always returns a `common/ok-result` or `common/error-result` — never throws."
  [args]
  (let [args (or args {})
        brain-dir (first-present args [:brain_dir :brain-dir])
        repo-root (first-present args [:repo_root :repo-root])]
    (try
      (cond
        (nil? brain-dir)
        (common/error-result coords-tool-name
                             "blood_coords requires :brain_dir"
                             {:executed? false :missing :brain_dir})

        (nil? repo-root)
        (common/error-result coords-tool-name
                             "blood_coords requires :repo_root"
                             {:executed? false :missing :repo_root})

        :else
        (let [r (blood-coords/audit! brain-dir repo-root (scan-opts args))]
          (if (:ok? r)
            (common/ok-result coords-tool-name
                              {:brain-dir brain-dir
                               :repo-root repo-root
                               :engine (:engine r)
                               :data (:data r)
                               :summary (blood-coords/format-report r)})
            (coords-error brain-dir repo-root r))))
      (catch Exception e
        (common/error-result coords-tool-name
                             (str "blood_coords failed: " (or (ex-message e) (str e)))
                             {:executed? false :brain-dir brain-dir :repo-root repo-root})))))

;; --- blood_file_search ------------------------------------------------------

(def file-search-tool-name
  "The name of the fast file-search tool."
  blood-schema/file-search-tool-name)

(defn- ignore-case?
  [args]
  (some (fn [k] (flag-on? (get args k)))
        [:ignore_case :ignore-case :ignore-case? :ignore_case?]))

(defn- file-search-opts
  [args]
  (let [ext (first-present args [:ext])
        limit (parse-limit (:limit args))]
    (cond-> (scan-opts args)
      (ignore-case? args) (assoc :ignore-case? true)
      (some? ext) (assoc :ext (str ext))
      (some? limit) (assoc :limit limit))))

(defn- file-search-error
  [dir pattern r]
  (let [error (:error r)]
    (common/error-result file-search-tool-name
                         (str "blood_file_search failed: "
                              (or (:err r) (some-> error name) "unknown error"))
                         (cond-> {:dir dir
                                  :pattern pattern
                                  :engine (:engine r)
                                  :error error}
                           (= :binary-missing error) (assoc :executed? false)))))

(defn run-blood-file-search-tool
  "Tool handler for `blood_file_search`. Delegates to
  `bb-agent.blood-file-search/search!`.

  Args: required `:dir` and `:pattern`, optional `:ignore_case`, `:ext`,
  `:limit`, `:no_fallback`, `:bin`, and `:timeout`. Always returns a
  `common/ok-result` or `common/error-result` — never throws."
  [args]
  (let [args (or args {})
        dir (first-present args [:dir])
        pattern (first-present args [:pattern])]
    (try
      (cond
        (nil? dir)
        (common/error-result file-search-tool-name
                             "blood_file_search requires :dir"
                             {:executed? false :missing :dir})

        (nil? pattern)
        (common/error-result file-search-tool-name
                             "blood_file_search requires :pattern"
                             {:executed? false :missing :pattern})

        :else
        (let [r (blood-file-search/search! dir pattern (file-search-opts args))]
          (if (:ok? r)
            (common/ok-result file-search-tool-name
                              {:dir dir
                               :pattern pattern
                               :engine (:engine r)
                               :data (:data r)
                               :summary (blood-file-search/format-results r)})
            (file-search-error dir pattern r))))
      (catch Exception e
        (common/error-result file-search-tool-name
                             (str "blood_file_search failed: " (or (ex-message e) (str e)))
                             {:executed? false :dir dir :pattern pattern})))))

;; --- blood_usage_stats ------------------------------------------------------

(def usage-stats-tool-name
  "The name of the usage-stats aggregation tool."
  blood-schema/usage-stats-tool-name)

(defn default-usage-path
  "The `usage.edn` file read when the request names no `:path`: the Theseus
  data home's `state/usage.edn`."
  []
  (str (config/home) "/state/usage.edn"))

(defn- usage-stats-error
  [path r]
  (let [error (:error r)]
    (common/error-result usage-stats-tool-name
                         (str "blood_usage_stats failed: "
                              (or (:err r) (some-> error name) "unknown error"))
                         (cond-> {:path path
                                  :engine (:engine r)
                                  :error error}
                           (= :binary-missing error) (assoc :executed? false)))))

(defn run-blood-usage-stats-tool
  "Tool handler for `blood_usage_stats`. Delegates to
  `bb-agent.blood-usage-stats/aggregate!`.

  Args: optional `:path` (defaults to Theseus `state/usage.edn`), optional
  `:no_fallback`, `:bin`, and `:timeout`. Always returns a `common/ok-result`
  or `common/error-result` — never throws."
  [args]
  (let [args (or args {})
        path (or (first-present args [:path]) (default-usage-path))]
    (try
      (let [r (blood-usage-stats/aggregate! path (scan-opts args))]
        (if (:ok? r)
          (common/ok-result usage-stats-tool-name
                            {:path path
                             :engine (:engine r)
                             :data (:data r)
                             :summary (blood-usage-stats/format-summary r)})
          (usage-stats-error path r)))
      (catch Exception e
        (common/error-result usage-stats-tool-name
                             (str "blood_usage_stats failed: " (or (ex-message e) (str e)))
                             {:executed? false :path path})))))

;; --- blood_shell_lexer ------------------------------------------------------

(def shell-lexer-tool-name
  "The name of the shell-lexer tool."
  blood-schema/shell-lexer-tool-name)

(defn- shell-lexer-error
  [command r]
  (let [error (:error r)]
    (common/error-result shell-lexer-tool-name
                         (str "blood_shell_lexer failed: "
                              (or (:err r) (some-> error name) "unknown error"))
                         (cond-> {:command command
                                  :engine (:engine r)
                                  :error error}
                           (= :binary-missing error) (assoc :executed? false)))))

(defn run-blood-shell-lexer-tool
  "Tool handler for `blood_shell_lexer`. Delegates to
  `bb-agent.blood-shell-lexer/lex!`.

  Args: required `:command` (or `:cmd`), plus optional `:no_fallback`, `:bin`,
  and `:timeout`. Always returns a `common/ok-result` or `common/error-result`
  — never throws."
  [args]
  (let [args (or args {})
        command (first-present args [:command :cmd])]
    (try
      (if-not command
        (common/error-result shell-lexer-tool-name
                             "blood_shell_lexer requires :command"
                             {:executed? false :missing :command})
        (let [r (blood-shell-lexer/lex! command (scan-opts args))]
          (if (:ok? r)
            (common/ok-result shell-lexer-tool-name
                              {:command command
                               :engine (:engine r)
                               :data (:data r)
                               :summary (blood-shell-lexer/format-summary r)})
            (shell-lexer-error command r))))
      (catch Exception e
        (common/error-result shell-lexer-tool-name
                             (str "blood_shell_lexer failed: " (or (ex-message e) (str e)))
                             {:executed? false :command command})))))

;; --- blood_unison_repl ------------------------------------------------------

(def unison-repl-tool-name
  "The name of the BloodUnison NDJSON REPL tool."
  blood-schema/unison-repl-tool-name)

(defn- normalize-unison-repl-lines
  [args]
  (let [raw-lines (or (:lines args) (get args "lines"))
        raw-code (first-present args [:code :expr])]
    (cond
      (and (sequential? raw-lines) (seq raw-lines))
      (->> raw-lines (map str) (remove str/blank?) vec)

      (string? raw-lines)
      (->> (str/split-lines raw-lines) (remove str/blank?) vec)

      (some? raw-code)
      (->> (str/split-lines (str raw-code)) (remove str/blank?) vec)

      :else [])))

(defn- unison-repl-opts
  [args]
  (let [bin (:bin args)
        timeout (or (:timeout_ms args) (:timeout-ms args) (:timeout args))
        dir (or (:dir args) (:cwd args))]
    (cond-> {}
      (some? bin) (assoc :bin bin)
      (some? timeout) (assoc :timeout-ms timeout)
      (some? dir) (assoc :dir dir))))

(defn- format-unison-repl-summary
  [results]
  (if (seq results)
    (str/join "\n"
              (map (fn [res]
                     (if (:ok res)
                       (let [out (str/trim (str (:output res)))
                             typ (str/trim (str (:type res)))]
                         (cond
                           (and (not (str/blank? out))
                                (= "eval" (:kind res))
                                (not (str/blank? typ)))
                           (str out " : " typ)

                           (not (str/blank? out))
                           out

                           :else "(ok)"))
                       (str "error: " (or (let [e (str/trim (str (:error res)))]
                                            (when-not (str/blank? e) e))
                                          "evaluation failed"))))
                   results))
    "(no output)"))

(defn- unison-repl-error
  [lines r]
  (let [error (:error r)]
    (common/error-result unison-repl-tool-name
                         (str "blood_unison_repl failed: "
                              (or (let [e (str/trim (str (:err r)))]
                                    (when-not (str/blank? e) e))
                                  (some-> error name)
                                  "unknown error"))
                         (cond-> {:lines lines
                                  :engine (:engine r)
                                  :exit (:exit r)
                                  :results (or (:results r) [])
                                  :error error}
                           (contains? #{:binary-missing :timeout} error)
                           (assoc :executed? false)))))

(defn run-blood-unison-repl-tool
  "Tool handler for `blood_unison_repl`. Delegates to
  `bb-agent.blood-unison-repl/eval-session!`.

  Args: `:lines` (vector of expression strings) or `:code` (single or
  newline-separated expression string), plus optional `:timeout_ms` (or
  `:timeout-ms`/`:timeout`) and `:bin`. Always returns a `common/ok-result` or
  `common/error-result` — never throws."
  [args]
  (let [args (or args {})
        lines (normalize-unison-repl-lines args)]
    (try
      (if (empty? lines)
        (common/error-result unison-repl-tool-name
                             "blood_unison_repl requires :lines or :code"
                             {:executed? false :missing :lines})
        (let [sticky? (boolean (first-present args [:sticky :sticky?]))
              r ((if sticky? unison-ses/eval! unison-repl/eval-session!)
                 lines (unison-repl-opts args))]
          (if (:ok? r)
            (common/ok-result unison-repl-tool-name
                              (cond-> {:engine (:engine r)
                                       :bin (:bin r)
                                       :results (:results r)
                                       :output (some-> (:results r) last :output)
                                       :err (:err r)
                                       :sticky? (boolean (:sticky? r))
                                       :summary (format-unison-repl-summary (:results r))}
                                (contains? r :exit) (assoc :exit (:exit r))
                                (contains? r :all-ok?) (assoc :all-ok? (:all-ok? r))
                                (contains? r :restarted?) (assoc :restarted? (:restarted? r))
                                (contains? r :poisoned?) (assoc :poisoned? (:poisoned? r))))
            (unison-repl-error lines r))))
      (catch Exception e
        (common/error-result unison-repl-tool-name
                             (str "blood_unison_repl failed: " (or (ex-message e) (str e)))
                             {:executed? false :lines lines})))))

(def tier1-handlers
  "Registry entries for the Tier-1 native Blood tools. Sits beside `handlers`
  so the store tools' registry stays exactly `blood_bankai` and
  `blood_unison`."
  {"blood_coords" #'run-blood-coords-tool
   "blood_file_search" #'run-blood-file-search-tool
   "blood_usage_stats" #'run-blood-usage-stats-tool
   "blood_shell_lexer" #'run-blood-shell-lexer-tool
   "blood_unison_repl" #'run-blood-unison-repl-tool})
