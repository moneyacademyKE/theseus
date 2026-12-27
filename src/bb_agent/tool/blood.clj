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
            [bb-agent.blood-brain-search :as brain-search]
            [bb-agent.blood-session-scan :as session-scan]
            [bb-agent.blood-unison :as unison]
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
  (let [opts (run-opts args)]
    (case action
      "prime" (bankai/prime opts)
      "list" (bankai/list-tasks args)
      "ready" (bankai/ready opts)
      "pipeline" (bankai/pipeline opts)
      "formula-presets" (bankai/formula-presets opts)
      "branch-list" (bankai/branch-list opts)
      "show" (if-let [id (first-present args [:id :task :task/id])]
               (bankai/show id opts)
               (missing-arg "blood_bankai" action :id))
      "create" (if-let [title (first-present args [:title])]
                 (bankai/create! (assoc args :title title))
                 (missing-arg "blood_bankai" action :title))
      "snapshot" (if-let [nm (first-present args [:name :snapshot])]
                   (bankai/snapshot! nm opts)
                   (missing-arg "blood_bankai" action :name)))))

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
