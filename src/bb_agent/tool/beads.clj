(ns bb-agent.tool.beads
  "`beads` — the agent's native task plane.

   Calls bb-agent.beads data functions in-process against a repo's
   `.beads/tasks.edn`. No subprocess, no socket, no daemon: the task store is a
   file in the repo, and this tool is the same code path the `bb beads` CLI
   uses. Bankai remains the cross-repo queue and semantic recall; a task that
   belongs to one repo belongs here."
  (:require [bb-agent.beads :as beads]
            [bb-agent.canonical-roots :as roots]
            [bb-agent.tool.common :as common]
            [clojure.string :as string]))

(defn- arg
  "Read a param by snake_case (provider JSON) or kebab keyword (internal)."
  [args k]
  (or (get args k) (get args (keyword k))))

(defn- arg-list [args k]
  (let [v (arg args k)]
    (cond
      (nil? v) nil
      (sequential? v) (vec (remove (fn [x] (= "" (str x))) v))
      :else (vec (remove (fn [s] (string/blank? s))
                         (string/split (str v) #","))))))

(defn- ws
  "Repo for this call: explicit `repo`, else the session cwd that tool.clj
   injects for `beads`, else the resolver's own rule."
  [args]
  (beads/repo-root (or (arg args "repo") (:cwd args))))

(defn- brief [b]
  (select-keys b [:id :title :status :priority :epic :owner :depends-on]))

(defn- near-miss-ids
  "Bead ids in this repo that plausibly meant `id`.

   A bare \"no bead bd-14a1\" costs a round and teaches nothing: the caller
   usually mistyped one character or carried an id over from another repo.
   Naming the closest real ids makes the next call right the first time."
  [ws id]
  (let [target (string/lower-case (str id))
        store (try (beads/load-store ws) (catch Exception _ nil))
        ids (keys (:beads store))]
    (->> ids
         (map (fn [c] [c (roots/edit-distance target (string/lower-case (str c)))]))
         (filter (fn [[_ d]] (<= d (max 1 (quot (count target) 4)))))
         (sort-by second)
         (take 5)
         (mapv first))))

(defn- open-ids
  "The ids a caller could act on right now, capped so a refusal stays short."
  [ws]
  (let [store (try (beads/load-store ws) (catch Exception _ nil))]
    (->> (:beads store)
         (keep (fn [[k b]] (when (#{:open :in-progress} (:status b)) k)))
         (sort)
         (take 6)
         (vec))))

(defn- no-bead-error
  "The refusal that names the way out, in prose AND as data: `:candidates` for a plausible
   typo, `:open` for what this repo can act on. An id carried over from another repo matches
   nothing, so the open list is what turns a rejection into one corrected call instead of a
   whole round spent rediscovering the store."
  [ws id]
  (let [near (near-miss-ids ws id)
        open (open-ids ws)]
    (common/error-result "beads"
                         (str "no bead " id
                              (when (seq near)
                                (str ". Did you mean: " (string/join " | " near)))
                              (if (seq open)
                                (str ". Open: " (string/join " | " open))
                                ". This repo has no open bead; the list action shows every status."))
                         (cond-> {:id id}
                           (seq near) (assoc :candidates near)
                           (seq open) (assoc :open open)))))

(defn- add! [args]
  (let [title (str (arg args "title") "")]
    (if (string/blank? title)
      (common/error-result "beads" "add needs a title" {:executed? false})
      (let [b (beads/add-bead!
               (ws args)
               (cond-> {:title title}
                 (arg args "description") (assoc :description (str (arg args "description")))
                 (arg args "priority") (assoc :priority (beads/enum-keyword (arg args "priority")))
                 (arg args "epic") (assoc :epic (str (arg args "epic")))
                 (arg args "owner") (assoc :owner (str (arg args "owner")))
                 (arg-list args "depends_on") (assoc :depends-on (arg-list args "depends_on"))
                 (arg-list args "labels") (assoc :labels (arg-list args "labels"))
                 (arg-list args "acceptance_criteria")
                 (assoc :acceptance-criteria (arg-list args "acceptance_criteria"))))]
        (common/ok-result "beads" {:bead (brief b)})))))

(defn- claim! [args]
  (let [id (arg args "id") worker (or (arg args "worker") "agent")]
    (if (string/blank? (str id))
      (common/error-result "beads" "claim needs an id" {:executed? false})
      (if-let [b (beads/claim-bead! (ws args) id worker
                                    (cond-> {}
                                      (arg args "ttl_min")
                                      (assoc :ttl-ms (* 60 1000 (long (arg args "ttl_min"))))))]
        (common/ok-result "beads" {:bead (brief b) :lease-until-ms (:lease-until-ms b)})
        (common/error-result "beads"
                             (str id " is already claimed under a live lease, or is not open")
                             {:id id})))))

(defn- complete! [args]
  (let [id (arg args "id")
        ;; A structured witness (a map) is passed through as-is so a typed
        ;; :observed claim can close a bead; a plain string stays prose.
        witness (when-let [w (arg args "witness")]
                  (if (map? w) w {:note (str w)}))]
    (cond
      (string/blank? (str id))
      (common/error-result "beads" "complete needs an id" {:executed? false})

      (and (some? witness) (not (beads/valid-witness? witness)))
      (common/error-result "beads" "complete witness rejected: supply concrete verification evidence, not a placeholder"
                           {:id id :reason :placeholder-witness :executed? false})

      :else
      (if-let [b (beads/close-bead! (ws args) id witness)]
        (common/ok-result "beads" {:bead (brief b)
                                   :verification (:verification/status b)})
        (no-bead-error (ws args) id)))))

(defn- show! [args]
  (let [id (str (arg args "id"))
        b (get-in (beads/load-store (ws args)) [:beads id])]
    (if b
      (common/ok-result "beads" {:bead b
                                 :blocked (beads/blocked-reason (ws args) id)})
      (no-bead-error (ws args) id))))

(defn- ready! [args]
  (let [bs (beads/ready-queue (ws args))]
    (common/ok-result "beads" {:count (count bs) :beads (mapv brief bs)})))

(defn- blocked! [args]
  (let [ws* (ws args)
        rows (->> (beads/list-beads ws* {:status :open})
                  (keep (fn [b]
                          (let [{:keys [blocked? blocked-by]} (beads/blocked-reason ws* (:id b))]
                            (when blocked?
                              (assoc (brief b) :blocked-by blocked-by))))))]
    (common/ok-result "beads" {:count (count rows) :blocked (vec rows)})))

(defn- list! [args]
  (let [bs (beads/list-beads
            (ws args)
            (cond-> {}
              (arg args "status") (assoc :status (keyword (str (arg args "status"))))
              (arg args "epic") (assoc :epic (str (arg args "epic")))
              (arg args "label") (assoc :label (str (arg args "label")))
              (arg args "owner") (assoc :owner (str (arg args "owner")))))]
    (common/ok-result "beads" {:count (count bs) :beads (mapv brief bs)})))

(defn- dep! [args]
  (let [id (arg args "id") dep (arg args "dep")]
    (if (or (string/blank? (str id)) (string/blank? (str dep)))
      (common/error-result "beads" "dep needs id and dep" {:executed? false})
      (try
        (beads/add-dependency! (ws args) id dep)
        (common/ok-result "beads" {:linked [id dep]})
        (catch Exception e
          (common/error-result "beads" (or (ex-message e) "dependency refused") {}))))))

(defn- waves! [args]
  (let [{:keys [waves blocked]} (beads/plan-waves-report
                                 (ws args)
                                 (cond-> {}
                                   (arg args "max_parallel")
                                   (assoc :max-parallel (long (arg args "max_parallel")))))]
    (common/ok-result "beads" {:waves (mapv #(mapv :id %) waves)
                               :blocked (mapv :id blocked)})))

(defn- reclaim! [args]
  (common/ok-result "beads" {:reclaimed (vec (beads/reclaim-stale! (ws args)))}))

(defn- renew! [args]
  (let [id (arg args "id") worker (or (arg args "worker") "agent")]
    (if-let [b (beads/renew-lease! (ws args) id worker
                                   (cond-> {}
                                     (arg args "ttl_min")
                                     (assoc :ttl-ms (* 60 1000 (long (arg args "ttl_min"))))))]
      (common/ok-result "beads" {:bead (brief b) :lease-until-ms (:lease-until-ms b)})
      (common/error-result "beads" (str id " is not leased to " worker) {:id id}))))

(defn- board! [args]
  (common/ok-result "beads" {:board (beads/format-board (ws args))}))

(defn- migrate!
  "Re-render the ledger one bead per line and take git custody of the rewrite.
   Exposed as an action rather than left to the CLI, so an agent working in a repo
   that still holds a legacy blob has the same door a human does."
  [args]
  (let [r (beads/migrate-ledger! (ws args))]
    (if (= :refused (:phase r))
      (common/error-result "beads" (str "migrate refused: " (name (:reason r)))
                           {:path (:path r)})
      (common/ok-result "beads" (select-keys r [:phase :beads :lines :sha :path])))))

(def ^:private actions
  {"add" add! "ready" ready! "list" list! "show" show! "blocked" blocked!
   "claim" claim! "complete" complete! "renew" renew! "reclaim" reclaim!
   "dep" dep! "waves" waves! "board" board! "migrate" migrate!})

(defn beads-tool [args]
  (let [action (str (or (arg args "action") "board"))
        f (get actions action)]
    (if f
      (try
        (f args)
        (catch Exception e
          (common/error-result "beads"
                               (or (ex-message e) (.getName (class e)))
                               {:action action})))
      (common/error-result "beads"
                           (str "unknown action " action "; use one of "
                                (string/join ", " (sort (keys actions))))
                           {:executed? false}))))

(defn legacy-tool
  "The `beads_task` name, kept because it is advertised in `tools.clj` and is in
   `safe-auto-tools`. It delegates here rather than restating four of the twelve
   verbs: a model calling the old name with `claim` used to get \"unknown
   action\", which is the opposite of a task plane that needs no coaxing.

   Only the two spellings that differ are mapped: `done` -> `complete`,
   `workspace` -> `repo`."
  [args]
  (beads-tool
   (cond-> (or args {})
     (and (:workspace args) (nil? (:repo args))) (assoc :repo (:workspace args))
     (= "done" (str (:action args))) (assoc :action "complete"))))

(def handlers
  {"beads" beads-tool})
