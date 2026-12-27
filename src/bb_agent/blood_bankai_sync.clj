(ns bb-agent.blood-bankai-sync
  "Pure, idempotent Beads -> BloodBankai task migration helper.

  Three seams, and only the last one touches the binary:

    bead->bankai-spec  one Beads bead becomes one `blood-bankai/create!` arg map
    plan-sync          beads + existing tasks decide new vs. duplicate
    sync!              list-tasks, then create! whatever the plan says is new

  Duplication is decided on the normalized title OR the `bead:<id>` label, so a
  second run over an already-migrated store creates nothing. Nothing here reads
  `.beads/tasks.edn`: the caller owns that file."
  (:require [bb-agent.blood-bankai :as bk]
            [clojure.string :as str]))

(def label-prefix
  "Prefix of the label carrying the originating Beads id."
  "bead:")

;; --- pure helpers -----------------------------------------------------------

(defn- non-blank-str [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn normalize-title
  "Canonical title for comparison: trimmed, whitespace-collapsed, lower-cased."
  [title]
  (some-> title str (str/trim) (str/replace #"\s+" " ") str/lower-case))

(defn bead-label
  "The label that ties a BloodBankai task back to its Beads bead."
  [id]
  (when (some? id) (str label-prefix id)))

(def ^:private digit->int
  {"0" 0 "1" 1 "2" 2 "3" 3 "4" 4})

(defn priority->number
  "Map a Beads priority onto 0..4. Accepts keywords (:p0), strings (\"P2\") and
  numbers (2). Unknown or out-of-range values yield nil rather than a guess."
  [p]
  (let [s (cond
            (nil? p) nil
            (number? p) (str (int p))
            (keyword? p) (str/lower-case (name p))
            (string? p) (-> p str/trim str/lower-case)
            :else nil)
        s (when (and s (re-matches #"p?[0-4]" s)) (re-find #"[0-4]" s))]
    (get digit->int s)))

(def ^:private status-aliases
  {:open :open :todo :open :new :open :ready :open :pending :open
   :in-progress :in_progress :in_progress :in_progress :active :in_progress
   :claimed :in_progress :started :in_progress :doing :in_progress
   :blocked :blocked
   :done :done :complete :done :completed :done :closed :done :resolved :done})

(defn canonical-status
  "Canonical Beads status keyword (:open :in_progress :blocked :done).
  Unknown or absent statuses yield nil."
  [status]
  (let [k (cond (keyword? status) status
                 (string? status) (some-> status str/trim str/lower-case keyword)
                 :else nil)]
    (get status-aliases k)))

(defn- string-labels
  "Labels as a vector of strings, whatever shape the caller handed us."
  [labels]
  (cond
    (nil? labels) []
    (string? labels) (if (str/blank? labels) [] [labels])
    (sequential? labels) (->> labels (map str) (remove str/blank?) vec)
    :else []))

(defn- task-labels [task] (string-labels (:labels task)))

(defn- task-title [task] (or (:title task) (:name task)))

;; --- bead -> create! arg map ------------------------------------------------

(defn bead->bankai-spec
  "Map one Beads bead onto a `blood-bankai/create!` arg map.

  The originating bead id is preserved as the `bead:<id>` label and the bead
  status rides along as a `status:<canonical>` label, because the create verb
  has no status field of its own."
  [bead]
  (let [id (:id bead)
        title (non-blank-str (:title bead))
        description (non-blank-str (:description bead))
        priority (priority->number (:priority bead))
        status (canonical-status (:status bead))
        labels (cond-> []
                 (some? id) (conj (bead-label id))
                 (some? status) (conj (str "status:" (name status)))
                 true (into (string-labels (:labels bead))))]
    {:bead-id id
     :title title
     :description description
     :priority priority
     :status status
     :kind "task"
     :labels labels}))

;; --- planning ---------------------------------------------------------------

(defn plan-sync
  "Decide what to create for `beads` given the `existing-tasks` already in the
  store.

  A bead is skipped when an existing task shares its normalized title or
  carries its `bead:<id>` label. Duplicates inside `beads` itself are skipped
  the same way, so the plan stays idempotent.

  Returns {:to-create [...] :skipped [...] :existing-count n}. Skipped entries
  are {:bead-id :title :reason} maps."
  [beads existing-tasks]
  (let [beads (if (map? beads) [beads] (vec beads))
        existing (vec existing-tasks)
        existing-titles (into #{} (map (comp normalize-title task-title)) existing)
        existing-labels (into #{} (mapcat task-labels) existing)
        plan (reduce
              (fn [acc bead]
                (let [spec (bead->bankai-spec bead)
                      id (:bead-id spec)
                      title (:title spec)
                      title-key (normalize-title title)
                      label (bead-label id)]
                  (cond
                    (nil? id)
                    (update acc :skipped conj {:bead-id nil :title title :reason :missing-id})

                    (nil? title)
                    (update acc :skipped conj {:bead-id id :title nil :reason :missing-title})

                    (and label (contains? (:seen-labels acc) label))
                    (update acc :skipped conj {:bead-id id :title title :reason :duplicate-bead-label})

                    (and title-key (contains? (:seen-titles acc) title-key))
                    (update acc :skipped conj {:bead-id id :title title :reason :duplicate-title})

                    (and label (contains? existing-labels label))
                    (update acc :skipped conj {:bead-id id :title title :reason :duplicate-bead-label})

                    (and title-key (contains? existing-titles title-key))
                    (update acc :skipped conj {:bead-id id :title title :reason :duplicate-title})

                    :else (-> acc
                               (update :to-create conj spec)
                               (update :seen-labels (fnil conj #{}) label)
                               (update :seen-titles (fnil conj #{}) title-key)))))
              {:to-create [] :skipped [] :seen-labels #{} :seen-titles #{}}
              beads)]
    {:to-create (:to-create plan)
     :skipped (:skipped plan)
     :existing-count (count existing)}))

;; --- the one effectful seam -------------------------------------------------

(defn- tasks-from-data
  "The task list out of a `list-tasks` payload, or [] when the payload is not a
  task list."
  [data]
  (cond
    (and (map? data) (sequential? (:tasks data))) (vec (:tasks data))
    (sequential? data) (vec (filter map? data))
    :else []))

(defn- apply-plan!
  "Run a plan: create every planned task, or report the plan without touching
  the binary when `dry?` is true."
  [plan run-opts dry?]
  (if dry?
    {:ok? true :created [] :skipped (:skipped plan) :dry-run? true
     :error nil :planned (:to-create plan)}
    (let [results (mapv (fn [spec] (bk/create! (merge spec run-opts)))
                         (:to-create plan))
          created (->> results (filter :ok?) (mapv :data))
          failures (remove :ok? results)]
      {:ok? (empty? failures)
       :created created
       :skipped (:skipped plan)
       :dry-run? false
       :error (when (seq failures) :create-failed)
       :planned (:to-create plan)})))

(defn sync!
  "Create the BloodBankai tasks missing for `beads`.

  Opts: :dry-run? plan only and create nothing, :cwd working directory holding
  the store, :bin binary path, :existing-tasks pre-read task list (skips the
  list call entirely), plus anything `blood-bankai` accepts
  (:timeout :extra-env).

  Returns {:ok? bool :created [...] :skipped [...] :dry-run? bool
  :error nil-or-kw :planned [...]}. A missing binary is graceful: :ok? false
  with :error :binary-missing, nothing created, nothing thrown."
  [beads opts]
  (let [opts (or opts {})
        dry? (boolean (:dry-run? opts))
        run-opts (select-keys opts [:bin :cwd :timeout :extra-env])
        supplied (:existing-tasks opts)]
    (if (some? supplied)
      (apply-plan! (plan-sync beads supplied) run-opts dry?)
      (let [listed (bk/list-tasks run-opts)]
        (cond
          (= :binary-missing (:error listed))
          {:ok? false :created [] :skipped [] :dry-run? dry?
           :error :binary-missing :planned []}

          (not (:ok? listed))
          {:ok? false :created [] :skipped [] :dry-run? dry?
           :error :list-failed :planned []}

          :else
          (apply-plan! (plan-sync beads (tasks-from-data (:data listed))) run-opts dry?))))))
