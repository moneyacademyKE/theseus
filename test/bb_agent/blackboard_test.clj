(ns bb-agent.blackboard-test
  "Red/green TDD tests for v1.27.0 Swarm Blackboard, TTL Leases & Verified Handoffs."
  (:require [babashka.fs :as fs]
            [bb-agent.blackboard :as bb]
            [bb-agent.config :as config]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-bb-test-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest cas-blackboard-rejects-stale-versions-and-increments-atomically
  (let [home (tmp-dir "cas")]
    (with-redefs [config/home (constantly home)]
      (let [r1 (bb/cas-put! "architecture" {:step 1} 0 "worker-a")
            stale (bb/cas-put! "architecture" {:step 99} 0 "worker-b")
            r2 (bb/cas-put! "architecture" {:step 2} 1 "worker-b")]
        (is (true? (:ok? r1)))
        (is (= 1 (:version r1)))
        (is (false? (:ok? stale)))
        (is (= :version-conflict (:error stale)))
        (is (= 1 (:current-version stale)))
        (is (true? (:ok? r2)))
        (is (= 2 (:version (bb/bb-get "architecture"))))))))

(deftest ttl-leases-handle-exclusive-shared-expiry-and-deadlocks
  (let [home (tmp-dir "lease")]
    (with-redefs [config/home (constantly home)]
      (testing "exclusive lease blocks second owner until released or expired"
        (let [l1 (bb/acquire-lease! "src/core.clj" "w1" {:mode :exclusive :ttl-ms 60000})
              blocked (bb/acquire-lease! "src/core.clj" "w2" {:mode :exclusive :ttl-ms 60000})
              rel (bb/release-lease! "src/core.clj" "w1")
              l2 (bb/acquire-lease! "src/core.clj" "w2" {:mode :exclusive :ttl-ms 60000})]
          (is (true? (:ok? l1)))
          (is (false? (:ok? blocked)))
          (is (= "w1" (first (:holders blocked))))
          (is (true? (:ok? rel)))
          (is (true? (:ok? l2)))))
      (testing "expired lease sweeps automatically so crashed worker never deadlocks"
        (let [now 1000000
              _ (bb/acquire-lease! "src/stale.clj" "dead-worker" {:mode :exclusive :ttl-ms 50 :now-ms now})
              still-locked (bb/acquire-lease! "src/stale.clj" "w3" {:mode :exclusive :now-ms (+ now 20)})
              acquired (bb/acquire-lease! "src/stale.clj" "w3" {:mode :exclusive :now-ms (+ now 200)})]
          (is (false? (:ok? still-locked)))
          (is (true? (:ok? acquired)))))
      (testing "wait-edge deadlock detector catches cyclic waits"
        (let [cycles (bb/detect-wait-cycles [{:waiter "w1" :holder "w2"}
                                            {:waiter "w2" :holder "w1"}])]
          (is (seq cycles)))))))

(deftest manifest-verified-handoffs-and-agent-mail
  (let [home (tmp-dir "handoff")
        ws (tmp-dir "ws")
        target (str ws "/module.clj")]
    (spit target "(def x 1)\n")
    (with-redefs [config/home (constantly home)]
      (let [h (bb/create-handoff! {:from "coder" :to "tester" :workspace ws :files ["module.clj"] :summary "Added x"})
            ok (bb/accept-handoff! (:id h) ws)
            _ (spit target "(def x 2)\n")
            drifted (bb/accept-handoff! (:id h) ws)]
        (is (true? (:ok? ok)))
        (is (false? (:ok? drifted)))
        (is (= ["module.clj"] (:drifted-files drifted))))
      (let [m (bb/post-mail! "coder" "tester" "Run integration suite")]
        (is (= 1 (count (bb/poll-mail "tester"))))
        (bb/ack-mail! (:id m))
        (is (empty? (bb/poll-mail "tester")))
        (is (str/includes? (bb/format-blackboard-status) "Blackboard"))))))
