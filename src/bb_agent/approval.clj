(ns bb-agent.approval
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [bb-agent.shell-lexer :as shell-lexer]
            [clojure.string :as str]))

(def ^:private empty-state {:pending {} :decisions {} :approve-rest #{}})

(def ^:private reversible-tools
  #{"read_file" "search" "list_files" "git_status" "git_diff" "git_log"
    "document_read" "repo_map" "read_session_turns" "discover_tools"
    "web_search" "browser_read"})

(defn classify-reversibility
  "Classify an action into :reversible | :costly-reversible | :irreversible
   (OpenCrabs Earned-Autonomy 3-class model, ADR 0118; lexer-backed shell
   classification in ADR 0120)."
  [tool-name args]
  (let [t (str (or tool-name ""))
        cmd (str (or (:cmd args) (:command args) ""))]
    (cond
      (contains? reversible-tools t) :reversible
      (or (contains? #{"telegram_send" "send_message" "delete_file"} t)
          (and (= "shell" t) (shell-lexer/irreversible-command? cmd)))
      :irreversible
      :else :costly-reversible)))

(defn hybrid-gate-decision
  "Hybrid reversibility x confidence gate (ADR 0118):
   - :reversible        -> :allow
   - :costly-reversible -> :allow iff autonomy-granted? AND confidence != :low
   - :irreversible      -> ALWAYS :confirm (never blanket-overridden)"
  [{:keys [tool-name args confidence autonomy-granted?]}]
  (let [cls (classify-reversibility tool-name args)]
    (case cls
      :reversible :allow
      :irreversible :confirm
      :costly-reversible (if (and autonomy-granted? (not= :low confidence))
                           :allow
                           :confirm))))

(defn approvals-file []
  (fs/path (config/home) "state" "approvals.edn"))

(defn- lock-file [path]
  (fs/path (fs/parent path) "approvals.edn.lock"))

(defn- atomic-mutate-state!
  "Apply (f state) -> {:state' state' :result r} under both the JVM lock and
   the companion FileChannel lock, writing atomically only when :state' changed."
  [f]
  (let [path (approvals-file)]
    (aio/atomic-mutate-edn! path (lock-file path) empty-state f)))

(defn load-state []
  (let [path (approvals-file)]
    (aio/with-file-lock (lock-file path)
      #(aio/read-edn-safe path empty-state))))

(defn save-state! [state]
  (atomic-mutate-state! (fn [_] {:state' state :result state})))

(defn- approval-id []
  (str (java.util.UUID/randomUUID)))

(defn create-pending! [session-id channel request]
  (let [id (approval-id)
        pending {:approval/id id
                 :session/id session-id
                 :channel channel
                 :tool/name (:tool/name request)
                 :tool/args (:tool/args request)
                 :created/at (str (java.time.Instant/now))}]
    (atomic-mutate-state!
     (fn [state]
       {:state' (assoc-in state [:pending id] pending)
        :result pending}))))

(defn resolve! [session-id decision]
  (atomic-mutate-state!
   (fn [state]
     ;; Compare across the encoding boundary: a record written before the
     ;; identity/encoding split may hold the filesystem-safe form, while the
     ;; caller now passes the raw id. same-session? is the one total comparison.
     (when-let [pending (->> (:pending state)
                             vals
                             (filter #(session/same-session? session-id (:session/id %)))
                             (sort-by :created/at)
                             first)]
       (let [id (:approval/id pending)
             state* (-> state
                        (assoc-in [:decisions id] decision)
                        (update :pending dissoc id)
                        (cond-> (= decision :approve-rest)
                          (update :approve-rest conj session-id)))]
         {:state' state*
          :result (assoc pending :approval/decision decision)})))))

(defn resolve-by-id!
  "Resolve one specific pending approval by id, but only when it belongs
   to the expected session. Returns the pending with its decision, or nil.
   Button callbacks bind to a single approval instead of FIFO order."
  [target-id session-id decision]
  (atomic-mutate-state!
   (fn [state]
     (let [pending (get-in state [:pending target-id])]
       (when (and pending (session/same-session? session-id (:session/id pending)))
         (let [state* (-> state
                          (assoc-in [:decisions target-id] decision)
                          (update :pending dissoc target-id)
                          (cond-> (= decision :approve-rest)
                            (update :approve-rest conj session-id)))]
           {:state' state*
            :result (assoc pending :approval/decision decision)}))))))

(defn reconcile-channel!
  "Startup reconciliation: drop orphaned :pending approvals for `channel`
   left behind by a previous process crash/restart (nobody is polling their
   decisions anymore). Returns the vector of pruned approval IDs."
  [channel]
  (atomic-mutate-state!
   (fn [state]
     (let [stale-ids (->> (:pending state)
                          vals
                          (filter #(= channel (:channel %)))
                          (mapv :approval/id))]
       (if (empty? stale-ids)
         {:state' state :result []}
         {:state' (update state :pending #(apply dissoc % stale-ids))
          :result stale-ids})))))

(defn- consume-decision! [id]
  (atomic-mutate-state!
   (fn [state]
     (when-let [decision (get-in state [:decisions id])]
       {:state' (update state :decisions dissoc id)
        :result decision}))))

(defn- approve-rest? [session-id]
  (contains? (:approve-rest (load-state)) session-id))

(defn waiting-approver [{:keys [session-id channel timeout-ms notify on-expire]}]
  (fn [request]
    (if (approve-rest? session-id)
      :approved
      (let [pending (create-pending! session-id channel request)
            deadline (+ (System/currentTimeMillis) (or timeout-ms 30000))
            sent (when notify
                   (try (notify pending)
                        (catch Exception e (recovered/report! :bb-agent.approval/waiting-approver e))))]
        (loop []
          (if-let [decision (consume-decision! (:approval/id pending))]
            (case decision
              :approve :approved
              :approve-rest :approved
              :deny :denied
              :denied)
            (if (< (System/currentTimeMillis) deadline)
              (do (Thread/sleep 200) (recur))
              (do (resolve-by-id! (:approval/id pending) session-id :expired)
                  (when on-expire
                    (try (on-expire pending sent)
                         (catch Exception e (recovered/report! :bb-agent.approval/waiting-approver e))))
                  :denied))))))))

(defn interactive-approver []
  (let [approve-rest-flag (atom false)]
    (fn [{:tool/keys [name args]}]
      (if @approve-rest-flag
        :approved
        (do
          (binding [*out* *err*]
            (println)
            (println (str "Tool request: " name))
            (println (pr-str args))
            (println "Approve? [y]es / [n]o / [a]pprove rest of turn:"))
          (let [answer (-> (read-line) (or "") str/lower-case str/trim)]
            (case answer
              ("y" "yes") :approved
              ("a" "all" "rest") (do (reset! approve-rest-flag true) :approved)
              :denied)))))))

(defn telegram-approval-reply [text]
  (case (-> (or text "") str/lower-case str/trim)
    ("/approve" "approve") :approve
    ("/approve-rest" "approve rest") :approve-rest
    ("/deny" "deny") :deny
    nil))

(defn approval-reply-text [resolved decision]
  (if resolved
    (case decision
      :approve "Approved pending tool."
      :approve-rest "Approved pending tool and the rest of this session."
      :deny "Denied pending tool."
      "Approval reply recorded.")
    "No pending tool approval for this chat."))
