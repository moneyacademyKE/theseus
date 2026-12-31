(ns bb-agent.dream-branch-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-db :as bdb]
            [bb-agent.config :as config]
            [bb-agent.dream :as dream]
            [bb-agent.dream-branch :as db]
            [bb-agent.test-support :as sup]
            [clojure.test :refer [deftest is testing]]))

(deftest pure-argv-builders-test
  (is (= ["--lock-timeout-ms" "5000" "branch" "/tmp/t.bdb" "drop" "dream-1"]
         (db/branch-drop-args "/tmp/t.bdb" "dream-1")))
  (is (= ["--lock-timeout-ms" "5000" "review" "/tmp/t.bdb" "dream-1"
          "--overlap-threshold" "0.85" "--no-dangling-edges"
          "--assert" "dream/:sessions>=0"]
         (db/review-args "/tmp/t.bdb" "dream-1"
                         {:overlap-threshold 0.85
                          :no-dangling-edges? true
                          :asserts ["dream/:sessions>=0"]})))
  (is (= ["--lock-timeout-ms" "5000" "merge" "/tmp/t.bdb" "dream-1"
          "--json-fields" "--no-dangling-edges" "--dry-run"
          "--assert" "dream/:a>0" "--assert" "dream/:b>=0"]
         (db/guarded-merge-args "/tmp/t.bdb" "dream-1"
                                {:json-fields? true
                                 :no-dangling-edges? true
                                 :dry-run? true
                                 :asserts ["dream/:a>0" "dream/:b>=0"]}))))

(deftest skipped-when-db-missing-test
  (let [res (db/with-dream-branch! "/tmp/nonexistent-theseus-dream-branch.bdb"
                                   {}
                                   (fn [_ _] (throw (ex-info "should not run" {}))))]
    (is (true? (:skipped? res)))
    (is (= :no-blooddb (:reason res)))))

(defn- branch-names [db-path]
  (set (map :name (get-in (bdb/branch-list db-path) [:data 0 :branches]))))

(deftest live-with-dream-branch-merge-test
  (sup/live (bdb/available?)
    (let [dir (fs/create-temp-dir {:prefix "theseus-dream-branch-merge-"})
          db-path (str (fs/path dir "test.bdb"))]
      (try
        (is (:ok? (bdb/init! db-path)))
        (let [res (db/with-dream-branch!
                    db-path
                    {:branch-name "dream-merge-1"}
                    (fn [p br]
                      (let [r (bdb/put! p "dream/latest"
                                        {:at_ms 1000 :sessions 2 :status "ok"}
                                        {:branch br})]
                        (is (:ok? r)))))]
          (is (true? (:ok? res)))
          (is (true? (:merged? res)))
          (is (= "dream-merge-1" (:branch res)))
          (is (= "CLEAN" (get-in res [:review :verdict])))
          (is (= 1 (get-in res [:merge :changes])))
          (is (not (contains? (branch-names db-path) "dream-merge-1")))
          (let [doc (bdb/get-doc db-path "dream/latest")]
            (is (:ok? doc))
            (is (= 2 (get-in doc [:data :sessions])))))
        (finally
          (fs/delete-tree dir))))))

(deftest live-with-dream-branch-dry-run-test
  (sup/live (bdb/available?)
    (let [dir (fs/create-temp-dir {:prefix "theseus-dream-branch-dry-"})
          db-path (str (fs/path dir "test.bdb"))]
      (try
        (is (:ok? (bdb/init! db-path)))
        (let [res (db/with-dream-branch!
                    db-path
                    {:branch-name "dream-dry-1" :dry-run? true}
                    (fn [p br]
                      (is (:ok? (bdb/put! p "dream/latest"
                                          {:at_ms 2000 :sessions 3}
                                          {:branch br})))))]
          (is (true? (:ok? res)))
          (is (true? (:dry-run? res)))
          (is (= "dream-dry-1" (:branch res)))
          (is (true? (get-in res [:merge-preview :dry_run])))
          (is (= 1 (get-in res [:merge-preview :changes])))
          (is (not (contains? (branch-names db-path) "dream-dry-1")))
          (is (false? (:ok? (bdb/get-doc db-path "dream/latest")))))
        (finally
          (fs/delete-tree dir))))))

(deftest live-with-dream-branch-assert-gate-rollback-test
  (sup/live (bdb/available?)
    (let [dir (fs/create-temp-dir {:prefix "theseus-dream-branch-gate-"})
          db-path (str (fs/path dir "test.bdb"))]
      (try
        (is (:ok? (bdb/init! db-path)))
        (let [res (db/with-dream-branch!
                    db-path
                    {:branch-name "dream-gate-1"
                     :asserts ["dream/:sessions>=10"]}
                    (fn [p br]
                      (is (:ok? (bdb/put! p "dream/latest"
                                          {:at_ms 3000 :sessions 2}
                                          {:branch br})))))]
          (is (false? (:ok? res)))
          (is (true? (:rolled-back? res)))
          (is (= "dream-gate-1" (:branch res)))
          (is (string? (:error res)))
          (is (not (contains? (branch-names db-path) "dream-gate-1")))
          (is (false? (:ok? (bdb/get-doc db-path "dream/latest")))))
        (finally
          (fs/delete-tree dir))))))

(deftest live-dream-wiring-with-blooddb-test
  (sup/live (bdb/available?)
    (let [home (str (fs/create-temp-dir {:prefix "theseus-dream-bdb-wire-"}))
          sdir (fs/path home "state" "sessions")
          db-path (str (fs/path home "state" "theseus.bdb"))]
      (try
        (fs/create-dirs sdir)
        (is (:ok? (bdb/init! db-path)))
        (with-redefs [config/home (constantly home)]
          (testing "dry-run dream! previews BloodDB branch and leaves main untouched"
            (let [dry (dream/dream! {:dry-run? true :now-ms 1700000001000})]
              (is (true? (get-in dry [:blooddb-branch :ok?])))
              (is (true? (get-in dry [:blooddb-branch :dry-run?])))
              (is (false? (:ok? (bdb/get-doc db-path "dream/latest"))))))
          (testing "live dream! records dream/latest and dream/<now> via isolated branch"
            (let [now 1700000002000
                  res (dream/dream! {:now-ms now})]
              (is (true? (get-in res [:blooddb-branch :ok?])))
              (is (true? (get-in res [:blooddb-branch :merged?])))
              (is (= now (get-in (bdb/get-doc db-path "dream/latest") [:data :at_ms])))
              (is (= now (get-in (bdb/get-doc db-path (str "dream/" now)) [:data :at_ms]))))))
        (finally
          (fs/delete-tree home))))))
