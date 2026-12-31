(ns bb-agent.blood-db-prefetch-codemode-test
  "Tests for BloodDB Code Mode helpers (`blooddb-context!`, `blooddb-blame`,
  `codegraph-context!`) and BloodDB CodeGraph fallback in `bb-agent.prefetch`."
  (:require [babashka.fs :as fs]
            [bb-agent.blood-codemode :as cm]
            [bb-agent.blood-db :as blood-db]
            [bb-agent.blood-db-codegraph :as bdb-cg]
            [bb-agent.blood-db-query :as bdb-q]
            [bb-agent.code-graph :as code-graph]
            [bb-agent.prefetch :as prefetch]
            [bb-agent.test-support :refer [live]]
            [clojure.test :refer [deftest is testing]]))

(deftest codemode-exposes-blooddb-helpers-test
  (let [m (cm/bindings-map)]
    (testing "bindings-map exposes blooddb-context!, blooddb-blame, codegraph-context!"
      (doseq [sym '[blooddb-context! blooddb-blame codegraph-context!]]
        (is (contains? m sym) (str "missing binding " sym))
        (is (fn? (get m sym)) (str sym " should be a fn"))
        (is (re-find (re-pattern (java.util.regex.Pattern/quote (name sym)))
                     cm/helpers-doc)
            (str "helpers-doc missing " sym)))))
  (testing "delegation and graceful failure wrapping"
    (with-redefs [blood-db/default-db-path (fn [] "/tmp/default.bdb")
                  bdb-q/context! (fn [db opts] {:ok? true :db db :opts opts})
                  bdb-q/blame (fn [db id opts] {:ok? true :db db :id id :opts opts})
                  bdb-cg/query-context! (fn [db q opts] {:ok? true :db db :q q :opts opts})]
      (is (= {:ok? true :db "/tmp/default.bdb" :opts {:text "hi"}}
             (cm/blooddb-context! {:text "hi"})))
      (is (= {:ok? true :db "/tmp/default.bdb" :id "mem/1" :opts {}}
             (cm/blooddb-blame "mem/1")))
      (is (= {:ok? true :db "/tmp/default.bdb" :q "foo/bar" :opts {}}
             (cm/codegraph-context! "foo/bar"))))
    (with-redefs [bdb-cg/query-context! (fn [_ _ _] (throw (ex-info "boom" {})))]
      (let [r (cm/codegraph-context! "/tmp/x.bdb" "foo/bar" {})]
        (is (false? (:ok? r)))
        (is (= :exception (:error r)))))))

(deftest codegraph-context-live-against-temp-bdb-test
  (live (blood-db/available?)
    (let [tmp (fs/create-temp-dir {:prefix "theseus-bdb-cg-cm-"})
          db-path (str (fs/path tmp "sample.bdb"))
          sample-graph {:defs {'demo.alpha/entry {:file "src/demo/alpha.clj" :row 1 :end 5}
                               'demo.beta/helper {:file "src/demo/beta.clj" :row 1 :end 4}
                               'demo.alpha-test/entry-test {:file "test/demo/alpha_test.clj" :row 1 :end 6}}
                        :out {'demo.alpha/entry #{'demo.beta/helper}
                              'demo.alpha-test/entry-test #{'demo.alpha/entry}}}]
      (try
        (let [sync-res (bdb-cg/sync-graph! (str tmp) db-path {:graph sample-graph})]
          (is (:ok? sync-res) (str "sync failed: " (pr-str sync-res)))
          (let [ctx (cm/codegraph-context! db-path "demo.alpha/entry")]
            (is (:ok? ctx) (str "query failed: " (pr-str ctx)))
            (is (some #{"demo.alpha/entry"} (:vars ctx)))
            (is (some #{"src/demo/alpha.clj"} (:affected ctx)))))
        (finally
          (fs/delete-tree tmp))))))

(deftest prefetch-falls-back-to-blooddb-codegraph-when-code-graph-unavailable-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-prefetch-bdb-"})]
    (try
      (fs/create-dirs (fs/path tmp "src" "demo"))
      (fs/create-dirs (fs/path tmp "test" "demo"))
      (spit (str (fs/path tmp "src" "demo" "alpha.clj"))
            "(ns demo.alpha)\n(defn entry [] 42)\n")
      (spit (str (fs/path tmp "test" "demo" "alpha_test.clj"))
            "(ns demo.alpha-test)\n(defn entry-test [] :ok)\n")
      (with-redefs [code-graph/query (fn [& _] (throw (ex-info "code-graph unavailable" {})))
                    code-graph/index (fn [& _] (throw (ex-info "code-graph unavailable" {})))
                    bdb-cg/query-context!
                    (fn [_q]
                      {:ok? true
                       :engine :ffi
                       :vars ["demo.alpha/entry"]
                       :callers ["demo.alpha-test/entry-test"]
                       :callees ["demo.beta/helper"]
                       :affected ["src/demo/alpha.clj" "test/demo/alpha_test.clj"]
                       :edges 2})]
        (let [paths (prefetch/extract-prompt-paths "Check demo.alpha/entry please" (str tmp))
              block (prefetch/prefetch-block "Check demo.alpha/entry please" (str tmp))]
          (is (some #{"src/demo/alpha.clj"} paths))
          (is (some #{"test/demo/alpha_test.clj"} paths))
          (is (string? block))
          (is (re-find #"CodeGraph impact \(BloodDB\)" block))
          (is (re-find #"CodeGraph affected tests \(Turn-0, BloodDB\)" block))
          (is (re-find #"test/demo/alpha_test\.clj" block))))
      (finally
        (fs/delete-tree tmp)))))
