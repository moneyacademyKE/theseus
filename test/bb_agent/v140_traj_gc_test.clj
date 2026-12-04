(ns bb-agent.v140-traj-gc-test
  "Red/Green TDD tests for v1.40.0 (ADR 0056):
   1. Golden-preserving trajectory TTL GC in eval_harness & self_heal"
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.eval-harness :as eh]
            [bb-agent.self-heal :as heal]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-v140-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest eval-trajectory-ttl-gc-preserves-golden-and-integrates-with-self-heal
  (let [home (tmp-dir "trajgc")
        day-ms (* 24 3600 1000)
        now (* 60 day-ms)]
    (with-redefs [config/home (constantly home)]
      (let [old-r (eh/save-trajectory! (eh/new-trajectory "turn-old" {:model "m"}))
            golden-r (eh/save-trajectory! (eh/new-trajectory "turn-pinned" {:golden? true}))
            fresh-r (eh/save-trajectory! (eh/new-trajectory "turn-fresh" {:model "m"}))]
        (fs/set-last-modified-time (:path old-r) (- now (* 45 day-ms)))
        (fs/set-last-modified-time (:path golden-r) (- now (* 45 day-ms)))
        (fs/set-last-modified-time (:path fresh-r) (- now (* 5 day-ms)))
        (testing "dry-run reports 1 expired non-golden trajectory without deleting"
          (let [dry (eh/prune-trajectories! {:apply? false :now-ms now})
                diag (heal/diagnose {:now-ms now})]
            (is (= 1 (:expired dry)))
            (is (= 0 (:pruned dry)))
            (is (= 1 (:stale-trajectories diag)))
            (is (fs/exists? (:path old-r)))))
        (testing "self_heal/heal! deletes only expired non-golden trajectory and keeps golden & fresh"
          (let [rep (heal/heal! {:apply? true :now-ms now})]
            (is (= 1 (:pruned-trajectories rep)))
            (is (not (fs/exists? (:path old-r))))
            (is (fs/exists? (:path golden-r)))
            (is (fs/exists? (:path fresh-r)))))))))
