(ns bb-agent.graph-architecture
  "Static production calls only. Shared contracts merit compatibility review, not a split."
  (:require [clojure.set :as set]))

(defn- origin [{:keys [kind file]}]
  (or kind (cond (re-find #"^src/" (str file)) :core
                 (re-find #"^modules/[^/]+/src/" (str file)) :module)))

(defn review [{:keys [defs edges calls]}]
  (let [kinds (update-vals defs origin)
        pairs (or calls (for [{:keys [kind from to]} edges :when (= kind :calls)] [from to]))
        production (for [[a b] pairs :when (and (#{:core :module} (kinds a))
                                                (#{:core :module} (kinds b)))] [a b])
        consumers (reduce (fn [m [a b]]
                            (let [file (:file (defs a))]
                              (if (= file (:file (defs b))) m
                                  (update m b (fnil conj #{}) file)))) {} production)]
    {:contract-review
     (->> consumers
          (keep (fn [[id files]]
                  (when (>= (count files) 2)
                    {:var id :classification :load-bearing-contract
                     :consumer-files (count files) :review :caller-compatibility})))
          (sort-by (juxt (comp - :consumer-files) :var)) vec)
     :core-to-module-calls
     (vec (sort (set (for [[a b] production
                           :when (and (= :core (kinds a)) (= :module (kinds b)))] [a b]))))}))

(defn drift [before after changed]
  (let [old (review before) new (review after)
        a (set (:core-to-module-calls old)) b (set (:core-to-module-calls new))
        contracts (into (sorted-map) (for [r (concat (:contract-review old) (:contract-review new))
                                           :when (changed (:var r))] [(:var r) r]))]
    {:contract-review (vec (vals contracts))
     :new-core-to-module-calls (vec (sort (set/difference b a)))
     :removed-core-to-module-calls (vec (sort (set/difference a b)))}))
