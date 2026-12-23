(ns bb-agent.graph-runtime
  "Process-local dispatch counts. No arguments, results, timestamps or request IDs.")

(defonce ^:dynamic *counts* (atom {}))
(def ^:private capacity 256)

(defn- identifier? [s]
  (and (string? s) (<= 1 (count s) 96) (re-matches #"[a-zA-Z0-9_.-]+" s)))

(defn observe!
  "Record one actual dispatch using trusted registry identifiers only.
  Unknown implementations stay nil. Ignore invalid or excess new keys."
  [{:keys [tool implementation revision]}]
  (let [impl (when (or (string? implementation) (symbol? implementation))
               (str implementation))]
    (when (and (identifier? tool) (or (nil? revision) (identifier? revision))
               (or (nil? implementation)
                   (and impl (<= (count impl) 192)
                        (re-matches #"[a-zA-Z0-9_.-]+/[a-zA-Z0-9_.*!?+<>-]+" impl))))
      (let [k {:event :tool-dispatched :tool tool :implementation impl :revision revision}]
        (swap! *counts* (fn [m]
                        (if (or (contains? m k) (< (count m) capacity))
                          (update m k (fnil inc 0)) m))))))
  nil)

(defn observations
  ([] (observations nil))
  ([tool]
   (->> @*counts*
        (keep (fn [[k n]] (when (or (nil? tool) (= tool (:tool k))) (assoc k :count n))))
        (sort-by (juxt :tool :revision :implementation)) vec)))
