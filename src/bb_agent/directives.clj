(ns bb-agent.directives
  "Pure Data Directives — Theseus house pattern for separating pure effect
   decisions from side-effect execution (Jido steal, v2.35.0, ADR 0236).

   Usage:
   1. Pure decision function returns a vector of directive maps:
      `[{:directive/op :fs/mkdir :path \"...\"}
        {:directive/op :fs/write-private :path \"...\" :content \"...\"}]`
   2. `plan-summary` previews counts & targets with zero side effects.
   3. `execute!` validates every `:directive/op` up front (fail-closed) and
      runs them in `:dry-run? true` (no-op) or `:dry-run? false` (with per-step
      timing & error receipts)."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]))

(defn valid-directive?
  "True when `d` is a map carrying a namespace-qualified keyword `:directive/op`."
  [d]
  (and (map? d)
       (qualified-keyword? (:directive/op d))))

(defn directive
  "Construct a pure directive map with qualified keyword `op` and optional `attrs`."
  ([op] (directive op {}))
  ([op attrs]
   (when-not (qualified-keyword? op)
     (throw (ex-info "Directive op must be a qualified keyword (e.g. :fs/mkdir)" {:op op})))
   (assoc (or attrs {}) :directive/op op)))

(defn validate-directives
  "Validate all `directives` against `handlers` map BEFORE any side effect runs.
   Returns `{:ok? true :count N}` or `{:ok? false :errors [...]}`."
  [directives handlers]
  (let [ds (vec (or directives []))
        errs (vec
              (keep-indexed
               (fn [i d]
                 (cond
                   (not (valid-directive? d))
                   {:idx i :reason :invalid-shape :directive d}

                   (not (fn? (get handlers (:directive/op d))))
                   {:idx i :reason :unknown-op :op (:directive/op d)}))
               ds))]
    (if (empty? errs)
      {:ok? true :count (count ds)}
      {:ok? false :errors errs})))

(defn plan-summary
  "Pure dry-run summary of `directives`: total count, counts by `:directive/op`,
   and distinct target paths."
  [directives]
  (let [ds (vec (or directives []))]
    {:count (count ds)
     :by-op (frequencies (map :directive/op ds))
     :paths (->> ds (keep :path) distinct vec)}))

(defn execute!
  "Validate and execute `directives` via `handlers` (`{:op/name (fn [d] ...)}`).
   - Fails closed if any directive has invalid shape or an unregistered `:directive/op`.
   - When `:dry-run? true`, performs ZERO side effects and returns planned receipts.
   - When `:stop-on-error? true` (default), halts on the first throwing handler."
  ([directives handlers] (execute! directives handlers {}))
  ([directives handlers {:keys [dry-run? stop-on-error?]
                         :or {dry-run? false stop-on-error? true}}]
   (let [ds (vec (or directives []))
         v (validate-directives ds handlers)]
     (if-not (:ok? v)
       {:ok? false :dry-run? (boolean dry-run?) :planned (count ds) :executed 0
        :validation-errors (:errors v) :results []}
       (if dry-run?
         {:ok? true :dry-run? true :planned (count ds) :executed 0
          :summary (plan-summary ds)
          :results (vec (map-indexed (fn [i d] {:idx i :op (:directive/op d) :dry-run? true :ok? true}) ds))}
         (loop [i 0 acc [] all-ok? true]
           (if (>= i (count ds))
             {:ok? all-ok? :dry-run? false :planned (count ds) :executed (count acc)
              :summary (plan-summary ds) :results acc}
             (let [d (nth ds i)
                   op (:directive/op d)
                   f (get handlers op)
                   t0 (System/nanoTime)
                   step (try
                          (let [res (f d)
                                ms (/ (double (- (System/nanoTime) t0)) 1e6)]
                            {:idx i :op op :ok? true :ms (/ (double (Math/round (* ms 1000.0))) 1000.0) :result res})
                          (catch Exception e
                            (let [ms (/ (double (- (System/nanoTime) t0)) 1e6)]
                              {:idx i :op op :ok? false :ms (/ (double (Math/round (* ms 1000.0))) 1000.0)
                               :error (or (ex-message e) (str e))})))]
               (if (and (not (:ok? step)) stop-on-error?)
                 {:ok? false :dry-run? false :planned (count ds) :executed (inc (count acc))
                  :halted-at i :summary (plan-summary ds) :results (conj acc step)}
                 (recur (inc i) (conj acc step) (and all-ok? (:ok? step))))))))))))

(defn default-fs-handlers
  "Standard `atomic-io` / `babashka.fs` directive handlers for Theseus subsystems."
  []
  {:fs/mkdir
   (fn [{:keys [path]}]
     (fs/create-dirs path)
     {:path (str path)})

   :fs/write-private
   (fn [{:keys [path content]}]
     (aio/write-private-file! path (str content))
     {:path (str path)})

   :fs/delete
   (fn [{:keys [path]}]
     (let [existed? (boolean (fs/exists? path))]
       (when existed? (fs/delete path))
       {:path (str path) :deleted? existed?}))

   :fs/quarantine-and-init
   (fn [{:keys [path backup content]}]
     (fs/move path backup {:replace-existing true})
     (aio/write-private-file! path (str content))
     {:file (str path) :backup (str backup)})})
