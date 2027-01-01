(ns bb-agent.warm-eval
  "Persistent In-Process SCI Sandbox for `bb_eval` (ADR 0201 / Cutting-Room Gem #5).
   Eliminates ~45ms cold subprocess spawn overhead on sequential `bb_eval` chains
   (2,368 sequential pairs measured in production) by keeping an isolated per-session
   SCI context warm in memory, executing inside a bounded JDK 25 Virtual Thread."
  (:require [bb-agent.clj-load :as clj-load]
            [sci.core :as sci])
  (:import [java.io StringWriter]
           [java.util.concurrent Callable Executors TimeUnit TimeoutException]))

(def ^:private max-sessions 16)
(def ^:private default-timeout-ms 15000)

;; {session-id {:ctx sci-ctx :ns sci-ns :last-used-ms long :evals long}}
(defonce ^:private sessions (atom {}))

(defn- copy-public-ns [ns-sym]
  (require ns-sym)
  (into {} (for [[k v] (ns-publics ns-sym)
                 :when (and (bound? v) (not (:macro (meta v))))]
             [k @v])))

(defn- fresh-ctx []
  (let [base-ns (into {} (map (fn [s] [s (copy-public-ns s)])
                              '[clojure.string clojure.set clojure.walk clojure.edn
                                clojure.math cheshire.core babashka.fs]))
        ctx (sci/init {:namespaces (assoc base-ns 'clojure.core {'slurp slurp 'spit spit})})]
    {:ctx ctx :ns (sci/create-ns 'warm.sandbox) :last-used-ms (System/currentTimeMillis) :evals 0}))

(defn- prune-sessions [m]
  (if (<= (count m) max-sessions)
    m
    (->> m
         (sort-by (fn [[_ v]] (- (long (or (:last-used-ms v) 0)))))
         (take max-sessions)
         (into {}))))

(defn reset-session!
  "Clear a session's persistent warm SCI context."
  [session-id]
  (swap! sessions dissoc (str (or session-id "default")))
  {:ok? true :reset? true})

(declare eval-warm*)

(defn- load-gate
  "The load-shape fault in `code`, or nil. Source that parses but cannot load is
   refused BEFORE sci evaluates a form, so the caller learns WHY instead of a
   downstream compile error that repeats identically on every retry. An
   UNPARSEABLE source yields nil here: that verdict belongs to the reader."
  [code]
  (when-let [r (clj-load/reason (str (or code "")))]
    (str "Clojure will not load: " r)))

(defn eval-warm!
  "Evaluate `code` inside the persistent per-session SCI sandbox on a JDK 25
   Virtual Thread with bounded timeout. Preserves `def`s and helper functions
   across calls in the same session.

   Refuses source that parses but cannot load, before SCI ever sees it."
  [opts]
  (if-let [lr (load-gate (:code opts))]
    {:ok? false :warm? true :error lr :exit/code 1 :us 0 :ms 0.0 :stdout "" :stderr ""}
    (eval-warm* opts)))

(defn- eval-warm*
  [{:keys [session-id code timeout-ms reset?]}]
  (let [sid (str (or session-id "default"))
        t-ms (long (min 60000 (max 100 (or timeout-ms default-timeout-ms))))]
    (when reset? (reset-session! sid))
    (let [entry (or (get @sessions sid)
                    (let [e (fresh-ctx)]
                      (swap! sessions #(prune-sessions (assoc % sid e)))
                      e))
          t0 (System/nanoTime)
          exec (Executors/newVirtualThreadPerTaskExecutor)]
      (try
        (let [fut (.submit exec
                           ^Callable
                           (fn []
                             (let [out-w (StringWriter.)
                                   err-w (StringWriter.)]
                               (try
                                 (binding [*out* out-w *err* err-w]
                                   (let [{:keys [val ns]} (sci/eval-string+ (:ctx entry) code
                                                                            (when (:ns entry) {:ns (:ns entry)}))
                                         us (quot (- (System/nanoTime) t0) 1000)]
                                     {:ok? true
                                      :val val
                                      :ns ns
                                      :stdout (str out-w)
                                      :stderr (str err-w)
                                      :us us
                                      :ms (/ (double us) 1000.0)
                                      :virtual-thread? (.isVirtual (Thread/currentThread))}))
                                 (catch Throwable t
                                   (let [us (quot (- (System/nanoTime) t0) 1000)]
                                     {:ok? false
                                      :error (or (.getMessage t) (str (class t)))
                                      :stdout (str out-w)
                                      :stderr (str err-w)
                                      :us us
                                      :ms (/ (double us) 1000.0)}))))))
              res (try
                    (.get fut t-ms TimeUnit/MILLISECONDS)
                    (catch TimeoutException _
                      (.cancel fut true)
                      {:ok? false :timed-out? true
                       :error (str "warm bb_eval timed out after " t-ms "ms")
                       :us (* t-ms 1000) :ms (double t-ms)}))]
          (if (:ok? res)
            (let [eval-n (inc (long (or (:evals entry) 0)))]
              (swap! sessions assoc sid (assoc entry
                                               :ns (:ns res)
                                               :last-used-ms (System/currentTimeMillis)
                                               :evals eval-n))
              {:ok? true
               :warm? true
               :eval-count eval-n
               :value (pr-str (:val res))
               :stdout (:stdout res)
               :stderr (:stderr res)
               :exit/code 0
               :us (:us res)
               :ms (:ms res)
               :virtual-thread? (:virtual-thread? res)})
            {:ok? false
             :warm? true
             :error (:error res)
             :stdout (str (:stdout res))
             :stderr (str (:stderr res))
             :exit/code (if (:timed-out? res) 124 1)
             :us (:us res)
             :ms (:ms res)}))
        (finally
          (.shutdownNow exec))))))
