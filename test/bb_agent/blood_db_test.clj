(ns bb-agent.blood-db-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-db :as bdb]
            [bb-agent.config :as config]
            [bb-agent.memory :as memory]
            [bb-agent.semantic-memory :as sem]
            [bb-agent.session :as session]
            [bb-agent.test-support :as sup]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-bin-precedence-test
  (is (= "/custom/bin" (bdb/resolve-bin {:bin "/custom/bin"} {"BLOODDB_BIN" "/env/bin"})))
  (is (= "/env/bin" (bdb/resolve-bin {} {"BLOODDB_BIN" "/env/bin"})))
  (is (= bdb/default-bin (bdb/resolve-bin {} {}))))

(deftest pure-argv-builders-test
  (is (= ["--lock-timeout-ms" "5000" "init" "/tmp/a.bdb" "--format" "v2" "--memory"]
         (bdb/init-args "/tmp/a.bdb" {})))
  (is (= ["--lock-timeout-ms" "5000" "put" "/tmp/a.bdb" "mem/1" "{\"a\":1}" "--branch" "w1"]
         (bdb/put-args "/tmp/a.bdb" "mem/1" "{\"a\":1}" {:branch "w1"})))
  (is (= ["--lock-timeout-ms" "5000" "get" "/tmp/a.bdb" "mem/1" "--raw" "--snapshot" "s1"]
         (bdb/get-args "/tmp/a.bdb" "mem/1" {:snapshot "s1"})))
  (is (= ["--lock-timeout-ms" "5000" "scan" "/tmp/a.bdb" "--prefix" "mem/"]
         (bdb/scan-args "/tmp/a.bdb" {:prefix "mem/"})))
  (is (= ["--lock-timeout-ms" "5000" "search" "/tmp/a.bdb" "--text" "clojure" "--limit" "5" "--prefix" "summary/"]
         (bdb/search-args "/tmp/a.bdb" "clojure" {:prefix "summary/" :limit 5})))
  (is (= ["--lock-timeout-ms" "5000" "batch" "/tmp/a.bdb" "--atomic"]
         (bdb/batch-args "/tmp/a.bdb" {})))
  (is (= ["--lock-timeout-ms" "5000" "merge" "/tmp/a.bdb" "agent-1" "--json-fields" "--dry-run"]
         (bdb/merge-args "/tmp/a.bdb" "agent-1" {:json-fields? true :dry-run? true}))))

(deftest parse-ndjson-and-missing-bin-test
  (is (= [{:id "a" :rev 1} {:id "b" :rev 2}]
         (bdb/parse-ndjson "{\"id\":\"a\",\"rev\":1}\n{\"id\":\"b\",\"rev\":2}\n")))
  (let [r (bdb/run-cmd! ["verify" "/tmp/nope.bdb"] {:bin "/nonexistent/blooddb-missing"})]
    (is (false? (:ok? r)))
    (is (= :binary-missing (:error r)))))

(deftest live-blooddb-crud-branch-search-test
  (sup/live "blooddb binary" (bdb/available?)
    (let [dir (fs/create-temp-dir {:prefix "theseus-bdb-test-"})
          db (str (fs/path dir "test.bdb"))]
      (try
        (testing "init, put, get, scan, search, verify"
          (is (:ok? (bdb/init! db)))
          (is (:ok? (bdb/put! db "mem/m1" {:id "m1" :text "clojure babashka repl" :kind "curated"})))
          (let [g (bdb/get-doc db "mem/m1")]
            (is (:ok? g))
            (is (= "curated" (get-in g [:data :kind]))))
          (let [s (bdb/search db "babashka" {:prefix "mem/" :limit 5})]
            (is (:ok? s))
            (is (= "mem/m1" (get-in s [:data :hits 0 :id]))))
          (is (:ok? (bdb/verify db))))
        (testing "O(1) snapshot + writable branch + diff + merge"
          (is (:ok? (bdb/snapshot-create! db "snap-1")))
          (is (:ok? (bdb/branch-create! db "agent-1")))
          (is (:ok? (bdb/put! db "mem/m2" {:id "m2" :text "branch isolated edit" :kind "raw"} {:branch "agent-1"})))
          (is (= 1 (count (:data (bdb/scan db {:prefix "mem/"})))))
          (is (= 2 (count (:data (bdb/scan db {:prefix "mem/" :branch "agent-1"})))))
          (is (:ok? (bdb/merge! db "agent-1" {:json-fields? true})))
          (is (= 2 (count (:data (bdb/scan db {:prefix "mem/"}))))))
        (finally
          (fs/delete-tree dir))))))

(deftest live-memory-and-semantic-memory-blooddb-migration-test
  (sup/live "blooddb binary" (bdb/available?)
    (let [home (fs/create-temp-dir {:prefix "theseus-bdb-home-"})]
      (try
        (with-redefs [config/home (fn [] home)
                      config/load-config (fn [] {:memory/backend :edn
                                                 :semantic-memory {:enabled true :backend :edn}})]
          ;; Seed legacy EDN stores first
          (memory/add-memory! "prefer babashka over npm" {:kind :curated :conf :high})
          (memory/add-memory! "blooddb gives git-like branches" {:kind :raw})
          (session/save-turns! "sess-alpha" [{:user/input "how to migrate to blooddb"
                                              :assistant/final "use Format 2 with atomic batch"}])
          (sem/index-session! "sess-alpha")
          (is (= 2 (count (memory/load-memories))))
          (is (= 1 (count (sem/load-summaries))))
          ;; Migrate legacy EDN -> theseus.bdb
          (let [mig (bdb/migrate-legacy!)]
            (is (:ok? mig))
            (is (= 2 (:memories-imported mig)))
            (is (= 1 (:summaries-imported mig)))
            (is (true? (get-in mig [:verify :ok])))))
        ;; Now switch config to auto (nil backend -> auto-detects theseus.bdb!)
        (with-redefs [config/home (fn [] home)
                      config/load-config (fn [] {:semantic-memory {:enabled true}})]
          (is (= :blooddb (memory/backend)))
          (is (= :blooddb (sem/backend)))
          (let [mems (memory/load-memories)]
            (is (= 2 (count mems)))
            (is (= :curated (:memory/kind (first mems))))
            (is (= :high (:memory/conf (first mems)))))
          ;; Add a new memory directly through BloodDB backend
          (memory/add-memory! "verified native blooddb write" {:kind :curated})
          (is (= 3 (count (memory/load-memories))))
          ;; Semantic search via native BloodDB BM25
          (let [hits (sem/semantic-search "blooddb atomic batch")]
            (is (= 1 (count hits)))
            (is (= "sess-alpha" (:session/id (first hits)))))
          ;; Index another session directly into BloodDB
          (session/save-turns! "sess-beta" [{:user/input "telegram flow card pacing"
                                             :assistant/final "stepped up interval to 4000ms"}])
          (sem/index-session! "sess-beta")
          (is (= 2 (count (sem/load-summaries))))
          (let [hits (sem/semantic-search "telegram pacing")]
            (is (= "sess-beta" (:session/id (first hits))))))
        (finally
          (fs/delete-tree home))))))
