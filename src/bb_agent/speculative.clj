(ns bb-agent.speculative
  "Virtual-Thread Parallel `sci.core/fork` Speculative Universe Evaluator (ADR 0201).
   Exploits Babashka v1.13.232 + GraalVM 25.0.4 Substrate VM to fork N isolated,
   zero-side-effect Clojure universes in ~100 microseconds, execute competing
   candidate implementations in parallel on JDK 25 Virtual Threads, verify each
   against a deterministic `:verify` predicate, and return a ranked leaderboard
   before a single byte touches disk."
  (:require [clojure.edn :as edn]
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

(defn speculate!
  "Fork `base-ctx` (initialized with optional `:setup`) into N isolated SCI
   universes, evaluate `:candidates` in parallel on JDK 25 Virtual Threads,
   optionally test each against `:verify`, and return a ranked leaderboard."
  [{:keys [setup candidates verify timeout-ms]}]
  (let [cands (vec (map-indexed normalize-candidate (take max-candidates (or candidates []))))
        t-ms (long (min max-timeout-ms (max 100 (or timeout-ms default-timeout-ms))))]
    (cond
      (empty? cands)
      {:ok? false :action :speculate :error "speculate requires non-empty :candidates vector"}

      (some #(str/blank? (:code %)) cands)
      {:ok? false :action :speculate :error "every candidate must supply non-blank :code"}

      :else
      (let [t0 (System/nanoTime)
            base-ctx (safe-base-ctx)
            sandbox-ns (sci/create-ns 'spec.sandbox)
            setup-res (if (and (string? setup) (not (str/blank? setup)))
                        (try {:ok? true :ns (:ns (sci/eval-string+ base-ctx setup {:ns sandbox-ns}))}
                             (catch Throwable t {:ok? false :error (or (.getMessage t) (str (class t)))}))
                        {:ok? true :ns sandbox-ns})]
        (if-not (:ok? setup-res)
          {:ok? false :action :speculate :error (str "speculate :setup failed: " (:error setup-res))}
          (let [exec (Executors/newVirtualThreadPerTaskExecutor)
                branch-ns (:ns setup-res)]
            (try
              (let [futs (mapv (fn [c]
                                 [c (.submit exec ^Callable #(eval-branch base-ctx branch-ns c verify))])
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
                    winner (first (filter :verified? ranked))
                    total-us (quot (- (System/nanoTime) t0) 1000)]
                {:ok? true
                 :action :speculate
                 :winner (:id winner)
                 :winner-value (:value winner)
                 :verified-count (count (filter :verified? ranked))
                 :total-candidates (count ranked)
                 :total-ms (/ (double total-us) 1000.0)
                 :virtual-threads? (boolean (some :virtual-thread? ranked))
                 :runtime {:babashka (System/getProperty "babashka.version")
                           :java (System/getProperty "java.version")
                           :vm (System/getProperty "java.vm.name")}
                 :leaderboard ranked})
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
