(ns bb-agent.self-heal-test
  "Red/green TDD tests for v1.29.0 Self-Healing Doctor Auto-Repair."
  (:require [babashka.fs :as fs]
            [bb-agent.blackboard :as bb]
            [bb-agent.config :as config]
            [bb-agent.self-heal :as heal]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-heal-test-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest dry-run-diagnoses-without-mutating-corrupt-edn-or-locks
  (let [home (tmp-dir "dry")]
    (with-redefs [config/home (constantly home)]
      (fs/create-dirs (fs/path home "state"))
      (let [corrupt-file (str (fs/path home "state" "review-queue.edn"))
            stale-lock (str (fs/path home "state" "old.lock"))]
        (spit corrupt-file "{unterminated")
        (spit stale-lock "12345")
        (fs/set-last-modified-time stale-lock 1000)
        (let [diag (heal/diagnose {:stale-lock-ms 60000 :now-ms 10000000})
              dry (heal/heal! {:stale-lock-ms 60000 :now-ms 10000000})]
          (is (= [corrupt-file] (:corrupt-edn diag)))
          (is (= [stale-lock] (:stale-locks diag)))
          (is (false? (:applied? dry)))
          (is (fs/regular-file? corrupt-file))
          (is (= "{unterminated" (slurp corrupt-file)))
          (is (fs/regular-file? stale-lock)))))))

(deftest apply-quarantines-corrupt-edn-sweeps-leases-and-cleans-stale-locks
  (let [home (tmp-dir "apply")]
    (with-redefs [config/home (constantly home)]
      (fs/create-dirs (fs/path home "state"))
      (bb/acquire-lease! "src/a.clj" "dead" {:ttl-ms 10 :now-ms 1000})
      (let [bad-file (str (fs/path home "state" "episodic.edn"))
            stale-lock (str (fs/path home "state" "stale.lock"))
            fresh-lock (str (fs/path home "state" "fresh.lock"))
            now (System/currentTimeMillis)]
        (spit bad-file "::corrupt")
        (spit stale-lock "pid")
        (spit fresh-lock "pid")
        (fs/set-last-modified-time stale-lock (- now 900000))
        (let [rep (heal/heal! {:apply? true :stale-lock-ms 60000 :now-ms now})]
          (is (true? (:applied? rep)))
          (is (= 1 (count (:quarantined rep))))
          (is (= [] (edn/read-string (slurp bad-file))))
          (is (not (fs/exists? stale-lock)))
          (is (fs/exists? fresh-lock))
          (is (>= (:swept-leases rep) 1))
          (is (fs/directory? (fs/path home "state" "recipe-runs")))
          (is (str/includes? (heal/format-heal-report rep) "Self-Heal")))))))
