(ns bb-agent.blood-bankai-ops
  "Derived operations over bb-agent.blood-bankai's uniform receipt map.

  Pure read filters, dependency closure, health queries, and query-driven
  priming all compose on `run-cmd!`: no new process seam, no new error shape."
  (:require [bb-agent.blood-bankai :as bankai]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def compact-keys [:id :title :status :priority :kind :assignee])

(defn clean-param
  "Trim a value, or nil when it is blank / a null sentinel / a placeholder."
  [v]
  (let [s (str/trim (or (str v) ""))]
    (when-not (or (empty? s)
                  (and (str/starts-with? s "{{") (str/ends-with? s "}}"))
                  (= s "null")
                  (= s "nil"))
      s)))

(defn label-args
  "Comma-separated labels -> repeated [\"--label\" l] pairs."
  [labels]
  (mapcat (fn [l] ["--label" l])
          (-> (or (clean-param labels) "")
              (str/split #",")
              (->> (map str/trim) (remove str/blank?)))))

(defn bounded-number
  "Return `s` as a decimal string within 0..maximum, else throw."
  [v default maximum]
  (let [s (or (clean-param v) default)]
    (when-not (and (re-matches #"[0-9]+" s) (<= (bigint s) maximum))
      (throw (ex-info (str "Expected integer 0.." maximum) {})))
    s))

(defn read-args
  "CLI flags accepted by bloodbankai list/ready/blocked: only --label."
  [params]
  (vec (label-args (:labels params))))

(defn- with-data [receipt data]
  (assoc receipt
         :data data
         :out (if (string? data) data (json/generate-string data))))

(defn filter-receipt
  "Apply status/assignee/limit/offset/compact to a `list`/`ready` receipt whose
  :data is a vector of task maps. Non-vector receipts pass through unchanged."
  [receipt {:keys [status assignee limit offset compact]}]
  (if (sequential? (:data receipt))
    (let [rows (->> (:data receipt)
                    (filter #(or (nil? (clean-param status))
                                 (= (clean-param status) (:status %))))
                    (filter #(or (nil? (clean-param assignee))
                                 (= (clean-param assignee) (:assignee %))))
                    (drop (if (clean-param offset)
                            (Long/parseLong (bounded-number offset "0" Long/MAX_VALUE))
                            0))
                    (take (if (clean-param limit)
                            (Long/parseLong (bounded-number limit "50" 1000))
                            Long/MAX_VALUE))
                    vec)
          data (if (= "true" (clean-param compact))
                 (mapv #(select-keys % compact-keys) rows)
                 rows)]
      (with-data receipt data))
    receipt))

(defn- direct-deps [by-id task seen]
  (->> (:relationships task)
       (map :target_id)
       (distinct)
       (mapv (fn [id]
               (if (or (= id (:id task)) (contains? seen id))
                 {:id id}
                 (let [child (get by-id id)]
                   (if child
                     (merge (select-keys child [:id :title])
                            {:depends_on (direct-deps by-id child (conj seen id))})
                     {:id id})))))))

(defn dep-tree
  "Dependency closure for `id` as a receipt, derived from the store's
  relationships."
  [id opts]
  (let [all (bankai/list-tasks opts)]
    (if-not (:ok? all)
      all
      (let [by-id (into {} (map (juxt :id identity))
                        (if (sequential? (:data all)) (:data all) []))
            task (or (get by-id id)
                     (let [s (bankai/show id opts)]
                       (when (map? (:data s)) (:data s))))]
        (if (nil? task)
          {:ok? false :exit 1 :out "{\"error\":\"No such task\"}"
           :data {:error (str "No such task: " id)} :err "" :bin (:bin all)}
          (with-data all
                     (merge (select-keys task [:id :title])
                            {:depends_on (direct-deps by-id task #{id})})))))))

(defn claim-next!
  "Claim the first ready task, optionally restricted to one label."
  [opts]
  (let [lbl (first (label-args (:labels opts)))
        ready (bankai/ready (cond-> opts lbl (assoc :label lbl)))]
    (if-not (:ok? ready)
      ready
      (let [first-id (:id (first (if (sequential? (:data ready)) (:data ready) [])))]
        (if first-id
          (bankai/claim! first-id (assoc opts :agent (:agent opts)))
          {:ok? false :exit 1 :out "{\"error\":\"No ready task to claim\"}"
           :data {:error "No ready task to claim"} :err "" :bin (:bin ready)})))))

(defn query-health
  "Health/diagnostic receipt for doctor, health, setup-check, version, and
  integration-report. Propagates binary-missing/timeout/error from analytics."
  [action opts]
  (let [stats (bankai/run-cmd! ["analytics"] opts)]
    (if-not (:ok? stats)
      stats
      (let [setup-ok (and (= action "setup-check")
                          (fs/exists? (fs/path (bankai/default-cwd opts)
                                               ".bankai" "tasks.bdb")))
            ok {:healthy true
                :backend "bloodbankai"
                :binary (:bin stats)
                :setup_ok setup-ok
                :analytics (:data stats)}
            ok (if (= action "integration-report")
                 (assoc ok :count (:data (bankai/count-tasks opts)))
                 ok)]
        (with-data stats {:ok ok})))))

(defn wisp-list [opts]
  (bankai/run-cmd! ["wisp" "list"] opts))

(defn prime-query
  "With :query, BM25 search enriched with each hit's title/status/priority.
  Without :query, the one-screen briefing."
  [opts]
  (if-let [q (clean-param (:query opts))]
    (let [limit (when (clean-param (:limit opts))
                  (bounded-number (:limit opts) "10" 100))
          hits (bankai/search-tasks (assoc opts :query q :limit limit))]
      (if-not (:ok? hits)
        hits
        (let [rows (if (sequential? (:data hits)) (:data hits) [])]
          (with-data hits
                     (mapv (fn [hit]
                             (let [s (bankai/show (:id hit) opts)
                                   task (if (map? (:data s)) (:data s) {})]
                               (merge (select-keys task [:id :title :status :priority])
                                      {:score (:score hit)})))
                           rows)))))
    (bankai/prime opts)))
