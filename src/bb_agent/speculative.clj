(ns bb-agent.speculative
  "Virtual-Thread Parallel `sci.core/fork` Speculative Universe Evaluator (ADR 0201).
   Exploits Babashka v1.13.232 + GraalVM 25.0.4 Substrate VM to fork N isolated,
   zero-side-effect Clojure universes in ~100 microseconds, execute competing
   candidate implementations in parallel on JDK 25 Virtual Threads, verify each
   against a deterministic `:verify` predicate, and return a ranked leaderboard
   before a single byte touches disk."
  (:require [bb-agent.clj-load :as clj-load]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [sci.core :as sci])
  (:import [java.io StringWriter]
           [java.util.concurrent Callable Executors TimeUnit TimeoutException]))

(def ^:private max-candidates 16)
(def ^:private default-timeout-ms 5000)
(def ^:private max-timeout-ms 30000)

(defn- copy-public-ns [ns-sym]
  (require ns-sym)
  (into {} (for [[k v] (ns-publics ns-sym)
                 :when (and (bound? v) (not (:macro (meta v))))]
             [k @v])))

(defn- safe-base-ctx []
  (sci/init {:namespaces (into {} (map (fn [s] [s (copy-public-ns s)])
                                       '[clojure.string clojure.set clojure.walk clojure.edn clojure.math]))}))

(defn- normalize-candidate [idx item]
  (cond
    (string? item) {:id (str "cand-" (inc idx)) :code item}
    (map? item) {:id (str (or (:id item) (get item "id") (str "cand-" (inc idx))))
                 :code (str (or (:code item) (get item "code") ""))}
    :else {:id (str "cand-" (inc idx)) :code ""}))

(defn- clip-str [s n]
  (let [s (str (or s ""))]
    (if (> (count s) n) (str (subs s 0 n) "…") s)))

(defn- branch-ns-sym [idx]
  (symbol (str "spec.sandbox" idx)))

(defn- universe
  "One isolated evaluation universe: a fresh `sci/fork` of the shared `base-ctx` with `setup`
   evaluated *inside that fork*, in namespace `spec.sandbox<idx>`.

   The base ctx only carries immutable clojure.* bindings, so sharing it is safe. What must not be
   shared is `setup`: `sci/fork` copies var bindings, not the mutable values they point at, so a
   single setup evaluated on the shared ctx hands every candidate the same atom and one branch's
   side effect can satisfy another's `:verify`. Measured live: with `:setup (def n (atom 0))` and
   `:verify (= 1 @n)`, a candidate that never increments read back 1 and was ranked verified."
  [base-ctx setup idx]
  (let [forked (sci/fork base-ctx)
        sns (sci/create-ns (branch-ns-sym idx))]
    (if (and (string? setup) (not (str/blank? setup)))
      (try
        (let [res (sci/eval-string+ forked setup {:ns sns})]
          {:ok? true :ctx forked :ns (:ns res)})
        (catch Throwable t
          {:ok? false :ctx forked :ns sns
           :error (or (.getMessage t) (str (class t)))}))
      {:ok? true :ctx forked :ns sns})))

(defn- eval-branch [base-ctx sandbox-ns {:keys [id code]} verify-code]
  (let [t0 (System/nanoTime)
        forked (sci/fork base-ctx)
        fork-us (quot (- (System/nanoTime) t0) 1000)
        out-w (StringWriter.)
        err-w (StringWriter.)
        virt? (.isVirtual (Thread/currentThread))]
    (try
      (binding [*out* out-w *err* err-w]
        (let [{val :val ns1 :ns} (sci/eval-string+ forked code {:ns sandbox-ns})
              has-verify? (and (string? verify-code) (not (str/blank? verify-code)))
              v-res (if has-verify? (:val (sci/eval-string+ forked verify-code {:ns ns1})) true)
              verified? (boolean v-res)
              us (quot (- (System/nanoTime) t0) 1000)]
          {:id id
           :ok? true
           :verified? verified?
           :value (clip-str (pr-str val) 600)
           :verify-value (when has-verify? (clip-str (pr-str v-res) 200))
           :stdout (clip-str (str out-w) 400)
           :fork-us fork-us
           :us us
           :ms (/ (double us) 1000.0)
           :virtual-thread? virt?}))
      (catch Throwable t
        (let [us (quot (- (System/nanoTime) t0) 1000)]
          {:id id
           :ok? false
           :verified? false
           :error (clip-str (or (.getMessage t) (str (class t))) 400)
           :stdout (clip-str (str out-w) 400)
           :fork-us fork-us
           :us us
           :ms (/ (double us) 1000.0)
           :virtual-thread? virt?})))))

(defn- run-in-universe
  "Evaluate candidate `c` inside its own isolated universe (private fork of `base-ctx` with its own
   copy of `setup`), so its `:verify` can never observe a sibling's side effect. `idx` 0 is reserved
   for the pre-flight setup probe; candidates start at 1."
  [base-ctx setup idx c verify-code]
  (let [u (universe base-ctx setup idx)]
    (if-not (:ok? u)
      {:id (:id c)
       :ok? false
       :verified? false
       :error (clip-str (str "universe setup failed: " (:error u)) 400)
       :us 0
       :ms 0.0
       :virtual-thread? (.isVirtual (Thread/currentThread))}
      (eval-branch (:ctx u) (:ns u) c verify-code))))

(defn- report
  "Assemble the `speculate!` result map. `ranked` carries the leaderboard rows (the winner's
   annotated with `:reconfirmed?`), `confirmed?` is whether the winner survived its solo re-run,
   `runner-up-id` is non-nil when more than one candidate verified, and `total-ms` is wall clock."
  [ranked confirmed? runner-up-id total-ms]
  (let [verified (filter :verified? ranked)]
    {:ok? true
     :action :speculate
     :winner (:id (first verified))
     :winner-value (:value (first verified))
     :winner-confirmed? (boolean confirmed?)
     :verified-count (count verified)
     :selection-decisive? (and (boolean confirmed?) (= 1 (count verified)))
     :runner-up-id runner-up-id
     :total-candidates (count ranked)
     :total-ms (double total-ms)
     :virtual-threads? (boolean (some :virtual-thread? ranked))
     :runtime {:babashka (System/getProperty "babashka.version")
               :java (System/getProperty "java.version")
               :vm (System/getProperty "java.vm.name")}
     :leaderboard ranked}))

(defn speculate!
  "Fork `base-ctx` into N isolated SCI universes (each evaluating `:setup`
   privately), run `:candidates` in parallel on JDK 25 Virtual Threads,
   optionally test each against `:verify`, solo-reconfirm the winner in a
   fresh universe, and return a ranked leaderboard."
  [{:keys [setup candidates verify timeout-ms]}]
  (let [cands (vec (map-indexed normalize-candidate (take max-candidates (or candidates []))))
        t-ms (long (min max-timeout-ms (max 100 (or timeout-ms default-timeout-ms))))
        load-fault (first (keep (fn [c] (when-let [r (clj-load/reason (:code c))]
                                         (str (:id c) " will not load: " r)))
                               cands))
        setup-fault (when (and (string? setup) (not (str/blank? setup)))
                      (when-let [r (clj-load/reason setup)]
                        (str ":setup will not load: " r)))
        verify-fault (when (and (string? verify) (not (str/blank? verify)))
                       (when-let [r (clj-load/reason verify)]
                         (str ":verify will not load: " r)))]
    (cond
      (empty? cands)
      {:ok? false :action :speculate :error "speculate requires non-empty :candidates vector"}

      (some #(str/blank? (:code %)) cands)
      {:ok? false :action :speculate :error "every candidate must supply non-blank :code"}

      ;; Source that parses but cannot load is refused BEFORE any universe is
      ;; forked, so the caller learns WHY instead of a compile error that
      ;; repeats identically on every candidate (bd-6473 class).
      (some? load-fault)
      {:ok? false :action :speculate :error load-fault}

      (some? setup-fault)
      {:ok? false :action :speculate :error setup-fault}

      (some? verify-fault)
      {:ok? false :action :speculate :error verify-fault}

      :else
      (let [t0 (System/nanoTime)
            base-ctx (safe-base-ctx)
            setup-probe (universe base-ctx setup 0)]
        (if-not (:ok? setup-probe)
          {:ok? false :action :speculate :error (str "speculate :setup failed: " (:error setup-probe))}
          (let [exec (Executors/newVirtualThreadPerTaskExecutor)]
            (try
              (let [futs (mapv (fn [idx c]
                                 [c (.submit exec ^Callable #(run-in-universe base-ctx setup (inc idx) c verify))])
                               (range (count cands))
                               cands)
                    deadline (+ (System/nanoTime) (* t-ms 1000000))
                    results (mapv (fn [[c fut]]
                                    (let [rem-ns (max 1000000 (- deadline (System/nanoTime)))]
                                      (try
                                        (.get fut rem-ns TimeUnit/NANOSECONDS)
                                        (catch TimeoutException _
                                          (.cancel fut true)
                                          {:id (:id c) :ok? false :verified? false
                                           :error (str "branch timed out after " t-ms "ms")
                                           :us (* t-ms 1000) :ms (double t-ms) :virtual-thread? true})
                                        (catch Throwable t
                                          {:id (:id c) :ok? false :verified? false
                                           :error (or (.getMessage t) (str (class t)))
                                           :us 0 :ms 0.0 :virtual-thread? true}))))
                                  futs)
                    ranked (->> results
                                (sort-by (fn [r] [(if (:verified? r) 0 1)
                                                  (if (:ok? r) 0 1)
                                                  (long (or (:us r) Long/MAX_VALUE))]))
                                vec)
                    verified-rows (vec (filter :verified? ranked))
                    winner-row (first verified-rows)
                    runner-up-id (:id (second verified-rows))
                    winner-cand (when winner-row (first (filter #(= (:id %) (:id winner-row)) cands)))
                    reconfirm (when winner-cand
                                (run-in-universe base-ctx setup (inc (count cands)) winner-cand verify))
                    confirmed? (boolean (:verified? reconfirm))
                    ranked' (if winner-row
                              (mapv (fn [r]
                                      (if (= (:id r) (:id winner-row))
                                        (assoc r :reconfirmed? confirmed?)
                                        r))
                                    ranked)
                              ranked)
                    total-us (quot (- (System/nanoTime) t0) 1000)]
                (report ranked' confirmed? runner-up-id (/ (double total-us) 1000.0)))
              (finally
                (.shutdownNow exec)))))))))

(defn -main [& [edn-spec]]
  (let [spec (if edn-spec
               (edn/read-string edn-spec)
               {:setup "(defn target [n] (* n n))"
                :candidates [{:id "slow" :code "(defn f [n] (reduce + (repeat n n)))"}
                             {:id "fast" :code "(defn f [n] (* n n))"}
                             {:id "buggy" :code "(defn f [n] (+ n n))"}]
                :verify "(and (= 25 (f 5)) (= 100 (f 10)) (= (target 7) (f 7)))"})]
    (println (pr-str (speculate! spec)))))
