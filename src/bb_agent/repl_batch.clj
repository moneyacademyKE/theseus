(ns bb-agent.repl-batch
  "Batch orchestration for `repl_eval`: option inheritance and sequential
   `:codes` / `:batch` execution.

   Split out of bb-agent.repl under bd-366c so each module owns one concern
   and stays inside the 500 LOC ceiling without an exemption. The per-item
   handler is passed in as an argument, so this namespace never depends on
   bb-agent.repl and the cycle between the dispatcher and the batch runner
   disappears."
  (:require [bb-agent.tool.common :as common]))

(def ^:private max-batch-items 12)

(defn arg
  "Read key `k` from map `m`, falling back to its string form."
  [m k]
  (get m k (get m (name k))))

(defn opt-arg
  "Return the first present value among `ks` (checking keyword and string forms), or `default`."
  [m ks default]
  (loop [rem ks]
    (if-let [k (first rem)]
      (cond
        (contains? m k) (get m k)
        (contains? m (name k)) (get m (name k))
        :else (recur (next rem)))
      default)))

(defn inherit-batch-opts
  "Carry top-level `:cwd`, `:ns`, `:timeout-ms`, `:timeout_ms`, `:nrepl-port`,
   `:auto-start?`, and `:session/id` into a batch step without overriding values
   already present on `step`."
  [base step]
  (let [cleaned (dissoc step :codes "codes" :batch "batch" :fail_fast "fail_fast" :fail-fast "fail-fast")
        with-keys (reduce (fn [acc k]
                            (let [v (arg base k)]
                              (if (and (some? v) (nil? (arg acc k)))
                                (assoc acc k v)
                                acc)))
                          cleaned
                          [:cwd :ns :timeout-ms :timeout_ms :nrepl-port :auto-start?])]
    (if (and (contains? base :session/id) (not (contains? with-keys :session/id)))
      (assoc with-keys :session/id (:session/id base))
      with-keys)))

(defn run-repl-batch!
  "Execute a sequential batch of `:codes` (code strings) or `:batch` (action maps)
   through `handler` (the repl_eval tool handler), carrying top-level context
   and respecting `:fail_fast` (default `true`)."
  [handler mode items args]
  (let [n (count items)
        mode-name (name mode)]
    (cond
      (zero? n)
      (common/error-result "repl_eval"
                           (str "repl_eval :" mode-name " must not be empty")
                           {:batch? true :count 0 :all-ok? false :results []})

      (> n max-batch-items)
      (common/error-result "repl_eval"
                           (str "repl_eval :" mode-name " accepts at most " max-batch-items " items (got " n ")")
                           {:batch? true :count n :all-ok? false :results []})

      :else
      (let [fail-fast? (not= false (opt-arg args [:fail_fast :fail-fast] true))
            base (dissoc args :codes "codes" :batch "batch" :fail_fast "fail_fast" :fail-fast "fail-fast"
                         :code "code" :action "action")]
        (loop [idx 0
               rem items
               results []
               first-failed-idx nil
               first-err-msg nil]
          (if-let [item (first rem)]
            (let [step-res (case mode
                             :codes (if (string? item)
                                      (handler (inherit-batch-opts base {:action "eval" :code item}))
                                      (common/error-result "repl_eval"
                                                           (str "repl_eval :codes item at index " idx " must be a string")
                                                           {:index idx}))
                             :batch (if (map? item)
                                      (handler (inherit-batch-opts base item))
                                      (common/error-result "repl_eval"
                                                           (str "repl_eval :batch item at index " idx " must be a map")
                                                           {:index idx})))
                  err? (= :error (:status step-res))
                  results* (conj results step-res)
                  failed-idx* (if (and err? (nil? first-failed-idx)) idx first-failed-idx)
                  err-msg* (if (and err? (nil? first-err-msg))
                             (or (:error/message step-res) (str "Step " idx " failed"))
                             first-err-msg)]
              (if (and err? fail-fast?)
                (common/error-result "repl_eval"
                                     (str "repl_eval :" mode-name " failed at index " failed-idx* ": " err-msg*)
                                     {:batch? true
                                      :count (count results*)
                                      :all-ok? false
                                      :failed-index failed-idx*
                                      :results results*})
                (recur (inc idx) (next rem) results* failed-idx* err-msg*)))
            (if (some? first-failed-idx)
              (common/error-result "repl_eval"
                                   (str "repl_eval :" mode-name " failed at index " first-failed-idx ": " first-err-msg)
                                   {:batch? true
                                    :count (count results)
                                    :all-ok? false
                                    :failed-index first-failed-idx
                                    :results results})
              (common/ok-result "repl_eval"
                                {:batch? true
                                 :count (count results)
                                 :all-ok? true
                                 :results results}))))))))