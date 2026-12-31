(ns bb-agent.session-lane
  "Per-session serialized execution over a bounded daemon thread pool.

  Different sessions run in parallel (up to :max-workers); tasks for the
  same session key run strictly FIFO one at a time. Idle session keys are
  evicted as soon as their queue drains so long-running daemons never leak
  per-session state."
  (:import (clojure.lang PersistentQueue)
           (java.util.concurrent Executors ThreadFactory)
           (java.util.concurrent.atomic AtomicLong)))

(defn make-lanes
  "Create a per-session lane dispatcher backed by a bounded daemon pool."
  [{:keys [max-workers name-prefix]
    :or {max-workers 8 name-prefix "theseus-lane"}}]
  (let [n (max 1 (int max-workers))
        seq-num (AtomicLong. 0)
        pool (Executors/newFixedThreadPool
              n
              (reify ThreadFactory
                (newThread [_ runnable]
                  (doto (Thread. runnable (str name-prefix "-" (.incrementAndGet seq-num)))
                    (.setDaemon true)))))]
    {:pool pool
     :state (atom {})}))

(defn- take-next! [state-atom session-key]
  (let [picked (volatile! nil)]
    (swap! state-atom
           (fn [m]
             (let [q (get-in m [session-key :queue] PersistentQueue/EMPTY)]
               (if (empty? q)
                 (do (vreset! picked nil)
                     (dissoc m session-key))
                 (do (vreset! picked (peek q))
                     (assoc-in m [session-key :queue] (pop q)))))))
    @picked))

(defn- drain-session! [{:keys [state]} session-key]
  (loop []
    (when-let [[f p] (take-next! state session-key)]
      (try
        (deliver p (f))
        (catch Throwable t
          (deliver p t)))
      (recur))))

(defn rejection?
  "True for pool-rejection throwables (or a wrapper around one). Babashka
   cannot import java.util.concurrent.RejectedExecutionException, so this
   matches by class name up the superclass chain."
  [t]
  (loop [c (class t) depth 0]
    (when (and c (<= depth 4))
      (if (= "java.util.concurrent.RejectedExecutionException" (.getName c))
        true
        (recur (.getSuperclass c) (inc depth))))))

(defn- reject-lane!
  "Deliver every queued promise on `session-key` with `ex` and drop the lane
   entry. A dead pool can never drain, so leaving `:running?` set would strand
   every later submit! for that session behind a queue no thread will read."
  [state-atom session-key ex]
  (let [queued (volatile! nil)]
    (swap! state-atom
           (fn [m]
             (vreset! queued (get-in m [session-key :queue] PersistentQueue/EMPTY))
             (dissoc m session-key)))
    (doseq [[_ p] @queued]
      (when (not (realized? p))
        (deliver p ex)))))

(defn submit!
  "Enqueue zero-arg thunk `f` on `session-key`'s FIFO lane. Returns a
  promise delivered with `(f)`'s return value (or Throwable on failure).
  A terminated pool never throws out of here: the rejection is delivered on
  the promise, which is the caller's only portable failure channel."
  [{:keys [pool state] :as lanes} session-key f]
  (let [k (or session-key "default")
        p (promise)
        should-start? (volatile! false)]
    (swap! state
           (fn [m]
             (let [entry (get m k)
                   q (conj (or (:queue entry) PersistentQueue/EMPTY) [f p])]
               (if (:running? entry)
                 (do (vreset! should-start? false)
                     (assoc-in m [k :queue] q))
                 (do (vreset! should-start? true)
                     (assoc m k {:running? true :queue q}))))))
    (if-not @should-start?
      p
      (try
        (.submit ^java.util.concurrent.ExecutorService pool
                 ^Runnable (fn [] (drain-session! lanes k)))
        ;; .submit hands back the FutureTask. The caller wants the promise:
        ;; it is the only channel that carries the unit's value (or the
        ;; rejection) portably. Returning the FutureTask made every deref
        ;; time out, which is what broke the parallel-lane and chaos probes.
        p
        (catch Throwable ex
          (if (rejection? ex)
            (do (reject-lane! state k ex) p) (throw ex)))))))

(defn active-count
  "Number of session lanes currently active."
  [{:keys [state]}]
  (count @state))

(defn shutdown!
  "Interrupt and shut down the underlying worker pool."
  [{:keys [pool]}]
  (when pool (.shutdownNow ^java.util.concurrent.ExecutorService pool)))
