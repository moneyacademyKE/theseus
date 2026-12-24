(ns bb-agent.graph-runtime
  "Process-local dispatch counts. No arguments, results, timestamps or request IDs."
  (:require [bb-agent.version :as version]))

(defonce ^:dynamic *counts* (atom {}))
(def ^:private capacity 256)

(defn- identifier? [s]
  (and (string? s) (<= 1 (count s) 96) (re-matches #"[a-zA-Z0-9_.-]+" s)))

(def ^:private operations
  {"repo_map" #{"wiring" "architecture" "observations" "siblings" "callers" "callees" "impact" "tests"}
   "repl_eval" #{"eval" "reload" "test" "retest" "compare-tests" "inspect" "trace" "history" "status" "restart"}
   "clj_edit" #{"list_forms" "read_form" "replace_form" "insert_after" "insert_before" "delete_form" "tx"}
   "plan" #{"init" "start" "complete" "skip" "verify_all" "add_step" "status" "clear"}
   "skill_manage" #{"list" "read" "save" "delete"}
   "beads" #{"add" "ready" "list" "show" "blocked" "claim" "renew" "reclaim" "complete" "dep" "waves" "board"}
   "beads_task" #{"list" "ready" "add" "done"}
   "tg_userbot" #{"whoami" "dialogs" "topics" "history" "search" "download" "upload" "send"}
   "blackboard_ops" #{"status" "put" "lease" "release"}
   "run_recipe" #{"list" "plan" "run"}
   "episodic_memory" #{"remember" "recall" "forget"}
   "taste_profile" #{"record" "revise" "compare" "list" "score" "rank" "pack" "explain" "audit" "compliance" "prune" "sync" "forget"}})

(defn observe!
  "Record one actual dispatch using trusted registry identifiers only.
  Unknown implementations stay nil. Ignore invalid or excess new keys."
  [{:keys [tool implementation revision build operation outcome]}]
  (let [impl (when (or (string? implementation) (symbol? implementation))
               (str implementation))]
    (when (and (identifier? tool) (or (nil? revision) (identifier? revision))
               (or (nil? implementation)
                   (and impl (<= (count impl) 192)
                        (re-matches #"[a-zA-Z0-9_.-]+/[a-zA-Z0-9_.*!?+<>-]+" impl))))
      (let [k (cond-> {:event :tool-dispatched :tool tool :implementation impl :revision revision}
                (identifier? build) (assoc :build build)
                (#{:ok :error :denied :returned :threw} outcome) (assoc :outcome outcome)
                (contains? (operations tool) operation) (assoc :operation operation))]
        (swap! *counts* (fn [m]
                        (if (or (contains? m k) (< (count m) capacity))
                          (update m k (fnil inc 0)) m))))))
  nil)

(defn evidence
  ([] (evidence nil))
  ([tool]
   (->> @*counts*
        (keep (fn [[k n]] (when (or (nil? tool) (= tool (:tool k))) (assoc k :count n))))
        (sort-by (juxt :tool :revision :implementation :build :operation :outcome)) vec)))

(defn observations
  "Legacy dispatch totals, independent of outcome and operation."
  ([] (observations nil))
  ([tool]
   (->> (evidence tool)
        (group-by #(dissoc % :count :operation :outcome :build))
        (map (fn [[k rows]] (assoc k :count (reduce + (map :count rows)))))
        (sort-by (juxt :tool :revision :implementation)) vec)))

;; Only the launcher can supply a revision. Never infer it from the checkout.
(def ^:private revision
  (let [sha (System/getenv "THESEUS_BUILD_SHA")]
    (when (and sha (re-matches #"(?i)[0-9a-f]{40}(?:[0-9a-f]{24})?" sha)) sha)))

(defn invoke! [tool implementation args run]
  (let [record! (fn [outcome]
                  (try
                    (let [field (if (= tool "repo_map") :graph_op :action)
                          op (get args field (get args (name field)))]
                      (observe! {:tool tool :implementation implementation
                                 :revision revision :build version/v :outcome outcome
                                 :operation (if (simple-keyword? op) (name op) op)}))
                    (catch Exception _ nil)))
        result (try (run) (catch Throwable e (record! :threw) (throw e)))]
    (record! (case (:status result) :ok :ok :error :error :denied :denied :returned))
    result))
