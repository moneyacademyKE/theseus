(ns bb-agent.session-lane-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [bb-agent.session-lane :as lane]
            [clojure.test :refer [deftest is testing]])
  (:import (java.util.concurrent CountDownLatch TimeUnit)))

(deftest different-sessions-run-in-parallel
  (testing "two different sessions execute concurrently on separate worker threads"
    (let [lanes (lane/make-lanes {:max-workers 4 :name-prefix "test-par"})
          entered (CountDownLatch. 2)]
      (try
        (let [fa (lane/submit! lanes "sess-a"
                               (fn []
                                 (.countDown entered)
                                 (.await entered 2 TimeUnit/SECONDS)))
              fb (lane/submit! lanes "sess-b"
                               (fn []
                                 (.countDown entered)
                                 (.await entered 2 TimeUnit/SECONDS)))]
          (is (true? (deref fa 3000 :timeout)) "sess-a must rendezvous with sess-b")
          (is (true? (deref fb 3000 :timeout)) "sess-b must rendezvous with sess-a"))
        (finally
          (lane/shutdown! lanes))))))

(deftest same-session-runs-strictly-fifo
  (testing "tasks for the same session execute strictly one at a time in FIFO order"
    (let [lanes (lane/make-lanes {:max-workers 4 :name-prefix "test-fifo"})
          active (atom 0)
          overlapped (atom false)
          log (atom [])]
      (try
        (let [mk (fn [n sleep-ms]
                   (lane/submit! lanes "sess-same"
                                 (fn []
                                   (when (> (swap! active inc) 1)
                                     (reset! overlapped true))
                                   (try
                                     (Thread/sleep (long sleep-ms))
                                     (swap! log conj n)
                                     (finally
                                       (swap! active dec))))))
              f1 (mk 1 40)
              f2 (mk 2 15)
              f3 (mk 3 5)]
          (deref f1 3000 :timeout)
          (deref f2 3000 :timeout)
          (deref f3 3000 :timeout))
        (is (false? @overlapped) "same-session tasks must never overlap")
        (is (= [1 2 3] @log) "same-session tasks must finish strictly FIFO")
        (finally
          (lane/shutdown! lanes))))))

(deftest concurrent-same-jvm-session-append-is-safe
  (testing "concurrent same-JVM threads appending to the same session never throw OverlappingFileLockException"
    (let [tmp (str (fs/create-temp-dir {:prefix "theseus-sess-lock-"}))]
      (try
        (with-redefs [config/home (constantly tmp)]
          (let [futs (mapv (fn [i]
                             (future
                               (session/append-turn! "shared-sid" {:idx i :assistant/final (str "r" i)})))
                           (range 8))]
            (doseq [f futs] @f)
            (let [turns (session/load-turns "shared-sid")]
              (is (= 8 (count turns)))
              (is (= (set (range 8)) (set (map :idx turns)))))))
        (finally
          (fs/delete-tree tmp))))))

(deftest active-count-tracks-running-lanes
  (testing "active-count reports live busy sessions and returns to 0 after drain"
    (let [lanes (lane/make-lanes {:max-workers 4 :name-prefix "test-cnt"})
          hold (CountDownLatch. 1)
          entered (CountDownLatch. 1)]
      (try
        (is (= 0 (lane/active-count lanes)))
        (let [f (lane/submit! lanes "s-busy"
                              (fn []
                                (.countDown entered)
                                (.await hold 2 TimeUnit/SECONDS)
                                :done))]
          (is (true? (.await entered 2 TimeUnit/SECONDS)))
          (is (= 1 (lane/active-count lanes)))
          (.countDown hold)
          (is (= :done (deref f 2000 :timeout)))
          ;; wait briefly for lane eviction
          (Thread/sleep 20)
          (is (= 0 (lane/active-count lanes))))
        (finally
          (lane/shutdown! lanes))))))

(deftest submit-returns-a-promise-not-the-future-task
  (testing "submit! hands back a promise that derefs to the unit's value"
    (let [lanes (lane/make-lanes {:max-workers 2 :name-prefix "test-promise"})]
      (try
        (let [p (lane/submit! lanes "s-promise" (fn [] 42))]
          (is (not= "java.util.concurrent.FutureTask" (.getName (class p)))
              "a FutureTask never derefs to the unit's value")
          (is (= 42 (deref p 3000 :timeout))))
        (finally
          (lane/shutdown! lanes))))))
