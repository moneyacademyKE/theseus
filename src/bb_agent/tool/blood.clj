(ns bb-agent.tool.blood
  "Tool handlers for the native Blood toolchain (`bloodbankai`, `bloodunison`).

  One job: turn a tool-request arg map into a delegating call on
  `bb-agent.blood-bankai` / `bb-agent.blood-unison` and return the uniform
  `bb-agent.tool.common` result shape. No argv is rebuilt here — each adapter
  owns its own argv builders, so the wire shape has exactly one definition.

  Every failure is a value: an unknown action, a missing required arg, an absent
  binary (`:error :binary-missing`) and a non-zero exit all come back as
  `common/error-result` rather than an exception"
  (:require [bb-agent.blood-bankai :as bankai]
            [bb-agent.blood-unison :as unison]
            [bb-agent.tool.common :as common]
            [clojure.string :as str]))

(def bankai-actions
  "Actions `blood_bankai` accepts; each maps to one bloodbankai verb group."
  #{"prime" "list" "ready" "show" "create" "pipeline" "formula-presets" "snapshot" "branch-list"})

(def unison-actions
  "Actions `blood_unison` accepts; each maps to one bloodunison subcommand."
  #{"version" "eval" "type" "hash" "format" "lsp-diag" "verify" "metrics"})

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
