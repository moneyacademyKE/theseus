(ns bb-agent.goal.log-test
  "Totality tests for the on-disk EDN reader.

  The bug class these pin down (2026-12-13, follow-up to a5c98fa): reporting
  surfaces read EDN with a bare `(edn/read-string (slurp f))`. A half-written
  file -- a truncated ledger, a bundle interrupted mid-write -- then threw
  `EOF while reading` from a path whose entire job is to *report* on the run.

  The worst instance is `read-iterations`, which `halt-bundle!` calls, which
  `halt-result!` calls from inside `run!`'s own catch block: the safety net
  threw while catching, so a crashed run produced no halt receipt at all and
  the bundle never reached disk. A reader that can throw is a reader that can
  lose the evidence."
  (:require [babashka.fs :as fs]
            [bb-agent.goal.core :as core]
            [bb-agent.goal.log :as log]
            [clojure.test :refer [deftest is testing]]))

(defn- with-dir [f]
  (let [d (str (fs/create-temp-dir {:prefix "goal-log-"}))]
    (try (f d) (finally (fs/delete-tree d)))))

(deftest read-edn-is-total
  (with-dir
    (fn [d]
      (testing "a well-formed file reads back as its value"
        (spit (str d "/ok.edn") "{:event :act :iteration 0}")
        (is (= {:event :act :iteration 0} (log/read-edn (str d "/ok.edn")))))
      (testing "a truncated file is nil, not an exception"
        (spit (str d "/cut.edn") "{:event :act :itera")
        (is (nil? (log/read-edn (str d "/cut.edn")))))
      (testing "an empty file is nil"
        (spit (str d "/empty.edn") "")
        (is (nil? (log/read-edn (str d "/empty.edn")))))
      (testing "an absent file is nil"
        (is (nil? (log/read-edn (str d "/nope.edn")))))
      (testing "a directory is nil, not an IOException"
        (fs/create-dirs (str d "/adir.edn"))
        (is (nil? (log/read-edn (str d "/adir.edn"))))
        (fs/delete-tree (str d "/adir.edn")))
      (testing "valid EDN that is not a map still reads; the caller decides"
        (spit (str d "/vec.edn") "[:not :a :map]")
        (is (= [:not :a :map] (log/read-edn (str d "/vec.edn"))))))))

(deftest read-iterations-survives-a-truncated-ledger
  (testing "a torn ledger drops out of the stream instead of killing the read"
    (with-dir
      (fn [d]
        (log/iteration! d 0 {:event :act :progressed? true :exit 0})
        (spit (str d "/iter-001.edn") "{:event :act :itera")
        (log/iteration! d 2 {:event :done :world {:tests-ok "pass"}})
        (let [iters (log/read-iterations d 20)]
          (is (vector? iters))
          (is (= 2 (count iters)) "the two readable ledgers survive")
          (is (= [0 2] (mapv :iteration iters)))
          (is (every? map? iters)))))))

(deftest halt-bundle-survives-a-truncated-ledger
  (testing "the halt path must produce a bundle even when a ledger is torn"
    (with-dir
      (fn [d]
        (log/iteration! d 0 {:event :act :progressed? true :exit 0})
        (spit (str d "/iter-001.edn") "{:event :halt :reason :sta")
        (let [bundle (log/halt-bundle! d {:type :halt :reason :error :world {}})]
          (is (map? bundle))
          (is (= :error (:reason bundle)))
          (is (= 1 (count (:iterations bundle))))
          (is (fs/exists? (str d "/halt-bundle.edn"))
              "the bundle reached disk despite the torn ledger"))))))


;; ---------- the halt chain: a torn ledger must not break the halt path ----------

(deftest the-halt-chain-survives-a-torn-ledger
  (testing "halt-result! runs inside run!'s own catch block; if it throws, a
            handled failure becomes an unhandled one and no receipt is written"
    (let [dir (str (fs/create-temp-dir {:prefix "goal-haltchain-"}))]
      (try
        (fs/create-dirs (str dir "/logs"))
        (spit (str dir "/logs/iter-000.edn") "{:event :act :itera")
        (is (= :halt (:status (#'core/halt-result!
                               {:workdir dir :log-dir (str dir "/logs") :name "probe"}
                               0 {:type :halt :reason :error :world {}}))))
        (is (fs/exists? (str dir "/logs/halt-bundle.edn"))
            "the receipt still lands even though the ledger was unreadable")
        (finally (fs/delete-tree dir))))))

(deftest halt-result-renders-a-missing-reason
  (testing "a halt with no reason must not throw while naming itself"
    (let [dir (str (fs/create-temp-dir {:prefix "goal-haltnil-"}))]
      (try
        (fs/create-dirs (str dir "/logs"))
        (doseq [action [{:type :halt :reason nil :world {}}
                        {:type :halt :world {}}
                        {:type :halt :reason "string-reason" :world {}}]]
          (is (= :halt (:status (#'core/halt-result!
                                 {:workdir dir :log-dir (str dir "/logs") :name "probe"}
                                 0 action)))))
        (finally (fs/delete-tree dir))))))
