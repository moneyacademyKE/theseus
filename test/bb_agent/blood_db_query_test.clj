(ns bb-agent.blood-db-query-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-db :as bdb]
            [bb-agent.blood-db-ffi :as ffi]
            [bb-agent.blood-db-query :as bq]
            [bb-agent.config :as config]
            [bb-agent.memory :as memory]
            [bb-agent.semantic-memory :as sem]
            [bb-agent.session :as session]
            [bb-agent.test-support :as sup]
            [clojure.test :refer [deftest is testing]]))

(deftest pure-argv-builders-test
  (testing "context-args"
    (is (= ["--lock-timeout-ms" "5000" "context" "/tmp/a.bdb"
            "--text" "clojure" "--vector" "[0.1,0.2]" "--id" "mem/1"
            "--prefix" "mem/" "--limit" "5" "--hops" "1"
            "--direction" "both" "--relation" "relates_to"
            "--max-nodes" "10" "--max-edges" "20"
            "--where" "status!=retracted" "--where" "kind=curated"
            "--explain" "--branch" "w1"]
           (bq/context-args "/tmp/a.bdb"
                            {:text "clojure"
                             :vector [0.1 0.2]
                             :id "mem/1"
                             :prefix "mem/"
                             :limit 5
                             :hops 1
                             :direction :both
                             :relation :relates_to
                             :max-nodes 10
                             :max-edges 20
                             :where ["status!=retracted" "kind=curated"]
                             :explain? true
                             :branch "w1"})))
    (is (= ["--lock-timeout-ms" "5000" "context" "/tmp/a.bdb" "--text" "q" "--snapshot" "s1"]
           (bq/context-args "/tmp/a.bdb" {:text "q" :snapshot "s1" :branch "ignored"})))
    (is (= ["--lock-timeout-ms" "5000" "context" "/tmp/a.bdb" "--text" "q" "--at" "4"]
           (bq/context-args "/tmp/a.bdb" {:text "q" :at 4}))))

  (testing "search-args with --where and --explain"
    (is (= ["--lock-timeout-ms" "5000" "search" "/tmp/a.bdb" "--text" "babashka"
            "--limit" "8" "--prefix" "mem/"
            "--where" "status!=retracted" "--where" "conf=high"
            "--explain" "--at" "3"]
           (bq/search-args "/tmp/a.bdb" "babashka"
                           {:limit 8
                            :prefix "mem/"
                            :where ["status!=retracted" "conf=high"]
                            :explain? true
                            :at 3}))))

  (testing "blame-args"
    (is (= ["--lock-timeout-ms" "5000" "blame" "/tmp/a.bdb" "mem/m1" "--rev" "2" "--branch" "main"]
           (bq/blame-args "/tmp/a.bdb" "mem/m1" {:rev 2 :branch "main"})))
    (is (= ["--lock-timeout-ms" "5000" "blame" "/tmp/a.bdb" "mem/m1" "--commit" "7"]
           (bq/blame-args "/tmp/a.bdb" "mem/m1" {:commit 7}))))

  (testing "review-args"
    (is (= ["--lock-timeout-ms" "5000" "review" "/tmp/a.bdb" "agent-1"
            "--into" "main"
            "--protect" "mem/core/" "--protect" "config/"
            "--overlap-threshold" "0.8"
            "--no-dangling-edges"
            "--assert" "mem/:status!=broken"
            "--unique-relation" "supersedes"
            "--disjoint-relations" "supports,contradicts"
            "--eval-suite" "/tmp/suite.json"]
           (bq/review-args "/tmp/a.bdb" "agent-1"
                           {:into "main"
                            :protect ["mem/core/" "config/"]
                            :overlap-threshold 0.8
                            :no-dangling-edges? true
                            :asserts ["mem/:status!=broken"]
                            :unique-relations ["supersedes"]
                            :disjoint-relations [["supports" "contradicts"]]
                            :eval-suite "/tmp/suite.json"}))))

  (testing "guarded-merge-args"
    (is (= ["--lock-timeout-ms" "5000" "merge" "/tmp/a.bdb" "agent-1"
            "--branch" "main" "--json-fields" "--dry-run"
            "--no-dangling-edges"
            "--assert" "status!=broken"
            "--unique-relation" "owner"
            "--disjoint-relations" "a,b"
            "--eval-suite" "/tmp/eval.json"]
           (bq/guarded-merge-args "/tmp/a.bdb" "agent-1"
                                  {:branch "main"
                                   :json-fields? true
                                   :dry-run? true
                                   :no-dangling-edges? true
                                   :asserts ["status!=broken"]
                                   :unique-relations ["owner"]
                                   :disjoint-relations ["a,b"]
                                   :eval-suite "/tmp/eval.json"}))))

  (testing "export-parquet-args"
    (is (= ["--lock-timeout-ms" "5000" "export" "/tmp/a.bdb" "--format" "parquet"
            "--prefix" "mem/" "--snapshot" "snap-1"]
           (bq/export-parquet-args "/tmp/a.bdb" {:prefix "mem/" :snapshot "snap-1"})))
    (is (= ["--lock-timeout-ms" "5000" "export" "/tmp/a.bdb" "--format" "parquet" "--at" "5"]
           (bq/export-parquet-args "/tmp/a.bdb" {:at 5})))))

(deftest live-graph-rag-context-and-blame-test
  (sup/live (bdb/available?)
    (let [dir (fs/create-temp-dir {:prefix "theseus-bdb-query-test-"})
          db (str (fs/path dir "test.bdb"))
          parquet-out (str (fs/path dir "out" "mem.parquet"))]
      (try
        (is (:ok? (bdb/init! db)))
        (is (:ok? (bdb/put! db "mem/m1" {:id "m1" :text "clojure babashka repl" :kind "curated" :status "confirmed"})))
        (is (:ok? (bdb/put! db "mem/m2" {:id "m2" :text "neighbor graph target" :kind "raw" :status "held"})))
        (is (:ok? (bdb/put! db "mem/m3" {:id "m3" :text "clojure retracted note" :kind "raw" :status "retracted"})))
        ;; Add directed edge mem/m1 --relates_to--> mem/m2
        (is (:ok? (bdb/run-cmd! ["edge" db "add" "mem/m1" "relates_to" "mem/m2"])))

        (testing "1-hop Graph-RAG context! with --where and --explain"
          (let [res (bq/context! db {:text "clojure"
                                     :prefix "mem/"
                                     :hops 1
                                     :direction :out
                                     :relation "relates_to"
                                     :limit 5
                                     :max-nodes 10
                                     :where ["status!=retracted"]
                                     :explain? true})]
            (is (:ok? res) (pr-str res))
            (let [{:keys [seeds nodes edges]} (:data res)
                  seed-ids (set (map :id seeds))
                  node-ids (set (map :id nodes))]
              (is (contains? seed-ids "mem/m1"))
              (is (not (contains? seed-ids "mem/m3")))
              (is (some? (:explain (first seeds))))
              (is (contains? node-ids "mem/m1"))
              (is (contains? node-ids "mem/m2"))
              (is (= 1 (count edges))))))

        (testing "blame returns provenance for mem/m1"
          (let [res (bq/blame db "mem/m1")]
            (is (:ok? res) (pr-str res))
            (is (map? (:data res)))))

        (testing "context! and blame route through :ffi when available and fall back to :cli when :lib is missing"
          (sup/live "libblooddb.dylib" (ffi/available?)
            (let [ctx-ffi (bq/context! db {:text "clojure" :prefix "mem/" :limit 5})
                  blame-ffi (bq/blame db "mem/m1")]
              (is (:ok? ctx-ffi) (pr-str ctx-ffi))
              (is (= :ffi (:engine ctx-ffi)))
              (is (:ok? blame-ffi) (pr-str blame-ffi))
              (is (= :ffi (:engine blame-ffi)))))
          (let [ctx-cli (bq/context! db {:text "clojure" :prefix "mem/" :limit 5
                                         :lib "/nonexistent/libblooddb.dylib"})
                blame-cli (bq/blame db "mem/m1" {:lib "/nonexistent/libblooddb.dylib"})]
            (is (:ok? ctx-cli) (pr-str ctx-cli))
            (is (= :cli (:engine ctx-cli)))
            (is (:ok? blame-cli) (pr-str blame-cli))
            (is (= :cli (:engine blame-cli)))))

        (testing "export-parquet! writes non-empty parquet file"
          (let [res (bq/export-parquet! db parquet-out {:prefix "mem/"})]
            (is (:ok? res) (pr-str res))
            (is (pos? (:bytes res)))
            (is (fs/regular-file? parquet-out))))
        (finally
          (fs/delete-tree dir))))))

(deftest live-semantic-memory-single-call-context-test
  (sup/live (bdb/available?)
    (let [home (fs/create-temp-dir {:prefix "theseus-sem-ctx-test-"})
          get-doc-calls (atom 0)]
      (try
        (with-redefs [config/home (fn [] home)
                      config/load-config (fn [] {:semantic-memory {:enabled true :backend :blooddb}})]
          (session/save-turns! "sess-1" [{:user/input "blooddb graph rag context query"
                                          :assistant/final "single call replaces N+1 fetches"}])
          (session/save-turns! "sess-2" [{:user/input "unrelated gardening notes"
                                          :assistant/final "water tomatoes weekly"}])
          (sem/index-session! "sess-1")
          (sem/index-session! "sess-2")
          (with-redefs [bdb/get-doc (fn [& _]
                                      (swap! get-doc-calls inc)
                                      (throw (ex-info "N+1 get-doc should not be called" {})))]
            (let [hits (sem/semantic-search "blooddb graph rag")]
              (is (= 1 (count hits)))
              (is (= "sess-1" (:session/id (first hits))))
              (is (pos? (:score (first hits))))
              (is (zero? @get-doc-calls)))))
        (finally
          (fs/delete-tree home))))))

(deftest live-memory-search-context-and-blame-test
  (sup/live (bdb/available?)
    (let [home (fs/create-temp-dir {:prefix "theseus-mem-ctx-test-"})]
      (try
        (with-redefs [config/home (fn [] home)
                      config/load-config (fn [] {:memory/backend :blooddb})]
          (is (= :blooddb (memory/backend)))
          (let [m1 (memory/add-memory! "prefer babashka scripts over python" {:kind :curated :conf :high})
                m2 (memory/add-memory! "babashka scripts are fast to start" {:kind :raw :conf :low})
                _ (memory/add-memory! "retracted babashka rumor" {:kind :raw})]
            ;; Mark the 3rd memory as retracted/retired directly via save-memories!
            (let [updated (mapv (fn [e]
                                  (if (= "retracted babashka rumor" (:memory/text e))
                                    (assoc e :memory/status :retired)
                                    e))
                                (memory/load-memories))]
              (memory/save-memories! updated))
            (let [hits (memory/search-memories "babashka scripts" 5)]
              (is (= 2 (count hits)))
              ;; Curated + high confidence ranks before raw + low confidence
              (is (= (:memory/id m1) (:memory/id (first hits))))
              (is (= (:memory/id m2) (:memory/id (second hits))))
              (is (every? #(pos? (:memory/score % 0)) hits)))
            (let [b (memory/blame-memory (:memory/id m1))]
              (is (:ok? b) (pr-str b))
              (is (map? (:data b))))))
        (testing "blame-memory on non-blooddb backend returns unsupported-backend"
          (with-redefs [config/home (fn [] home)
                        config/load-config (fn [] {:memory/backend :edn})]
            (let [b (memory/blame-memory "m1")]
              (is (false? (:ok? b)))
              (is (= :unsupported-backend (:error b))))))
        (finally
          (fs/delete-tree home))))))
