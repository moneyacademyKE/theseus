(ns bb-agent.v1110-rdd-bottlenecks-test
  (:require [babashka.fs :as fs]
            [bb-agent.repl :as repl]
            [bb-agent.repl-session :as repl-session]
            [bb-agent.tool :as tool]
            [bb-agent.tool.file :as tf]
            [bb-agent.tools :as tools]
            [clojure.test :refer [deftest is testing]]))

(deftest lazy-tools-always-advertises-repl-eval-and-clj-edit
  (testing "core-lazy-tools includes repl_eval and clj_edit so :tools/lazy? never deadlocks :repl-gate"
    (let [active (set (map #(get-in % [:function :name])
                           (tools/active-definitions {:tools/lazy? true})))]
      (is (contains? active "repl_eval"))
      (is (contains? active "clj_edit")))))

(deftest clj-edit-updates-read-stamp-and-evicts-only-target-file
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1110-ce-"}))
        f1 (fs/path tmp "a.clj")
        f2 (fs/path tmp "b.clj")
        sid "v1110-sid"
        cfg {:cwd tmp :session/id sid :approval/mode :auto-all :repl/enforce false}]
    (try
      (tf/clear-search-text-cache!)
      (spit (str f1) "(ns a)\n(defn f [x] x)\n")
      (spit (str f2) "(ns b)\n(def untouched 99)\n")
      ;; Populate search cache with both files
      ((get tf/handlers "search") {:path tmp :query "untouched"})
      (is (>= (:entries (tf/search-text-cache-stats)) 2))
      ;; Read f1 in session, then edit with clj_edit, then edit_file on f1 must NOT fail stale-read
      (is (= :ok (:status (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path "a.clj"}} cfg))))
      (is (= :ok (:status (tool/handle-tool-request {:tool/name "clj_edit"
                                                     :tool/args {:path "a.clj" :op "replace_form"
                                                                 :symbol "f" :form "(defn f [x] (inc x))"}}
                                                    cfg))))
      (testing "Search cache still retains untouched b.clj (single-file eviction, not full wipe)"
        (is (>= (:entries (tf/search-text-cache-stats)) 1)))
      (testing "Subsequent edit_file on a.clj succeeds without false externally-modified rejection"
        (let [ed (tool/handle-tool-request {:tool/name "edit_file"
                                            :tool/args {:path "a.clj"
                                                        :old_text "(inc x)"
                                                        :new_text "(+ x 2)"}}
                                           cfg)]
          (is (= :ok (:status ed)) (pr-str ed))))
      (finally
        (tf/clear-search-text-cache!)
        (fs/delete-tree tmp)))))

(deftest test-var-rejects-resolved-non-test-vars
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-test-var-"}))
        opts {:cwd tmp :session/id "test-var"}
        call #(repl/run-repl-tool! (merge opts %))
        run #(call {:action "test" :reload? false :var %})]
    (try
      (is (= :ok (:status (call {:action "eval"
                                 :code (str "(require '[clojure.string] '[clojure.test :as t]) "
                                            "(t/deftest hourly-probe (t/is (= 2 (inc 1))))")}))))
      (let [ordinary (run "clojure.string/join")
            missing (run "clojure.string/no-such-var")
            passing (run "user/hourly-probe")]
        (is (= [:error "var has no clojure.test test: clojure.string/join"]
               ((juxt :status :error/message) ordinary)))
        (is (= [:error "test var not found: clojure.string/no-such-var"]
               ((juxt :status :error/message) missing)))
        (is (= [:ok {:test 1 :pass 1 :fail 0 :error 0}]
               ((juxt :status :test/summary) passing))))
      (finally
        (repl-session/stop-server! tmp)
        (fs/delete-tree tmp)))))

(deftest write-file-reloads-live-repl-and-run-test-accepts-file-and-reloads-source-ns
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1110-wf-"}))
        sid "v1110-wf"
        src-file (fs/path tmp "src" "demo" "calc.clj")
        test-file (fs/path tmp "test" "demo" "calc_test.clj")
        cfg {:cwd tmp :session/id sid :approval/mode :auto-all :repl/enforce false}]
    (try
      (fs/create-dirs (fs/parent src-file))
      (fs/create-dirs (fs/parent test-file))
      (spit (str (fs/path tmp "bb.edn")) (pr-str {:paths ["src" "test"]}))
      (spit (str src-file) "(ns demo.calc)\n(defn dbl [x] (* 3 x))\n")
      (spit (str test-file) "(ns demo.calc-test (:require [clojure.test :refer [deftest is]] [demo.calc :as c]))\n(deftest dbl-test (is (= 8 (c/dbl 4))))\n")

      (testing "run-test! with :file pointing at source file discovers demo.calc-test and fails red"
        (let [r (repl/run-repl-tool! {:action "test" :file (str src-file) :cwd tmp :session/id sid})]
          (is (= :error (:status r)))
          (is (= "demo.calc-test" (:test/ns r)))
          (is (= 1 (get-in r [:test/summary :fail])))))

      (testing "write_file on Clojure file auto-reloads active REPL namespace"
        (is (= :ok (:status (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path "src/demo/calc.clj"}} cfg))))
        (let [w (tool/handle-tool-request {:tool/name "write_file"
                                           :tool/args {:path "src/demo/calc.clj"
                                                       :content "(ns demo.calc)\n(defn dbl [x] (* 2 x))\n"}}
                                          cfg)]
          (is (= :ok (:status w)) (pr-str w))
          (is (true? (:repl/reloaded? w)) (pr-str w))
          (is (= "demo.calc" (:repl/ns w)))))

      (testing "run-test! with :file now passes green"
        (let [r (repl/run-repl-tool! {:action "test" :file (str src-file) :cwd tmp :session/id sid})]
          (is (= :ok (:status r)) (pr-str r))
          (is (= 0 (get-in r [:test/summary :fail])))
          (is (= 1 (get-in r [:test/summary :pass])))))
      (finally
        (repl-session/stop-server! tmp)
        (fs/delete-tree tmp)))))

(deftest repl-gate-requires-substantive-rdd-action-not-status
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1110-gate-"}))
        f (fs/path tmp "x.clj")
        evals (atom 0)
        cfg {:cwd tmp :session/id "gate-s" :approval/mode :auto-all :repl/enforce true :repl/evals evals}]
    (try
      (spit (str f) "(ns x)\n(def a 1)\n")
      (is (= :ok (:status (tool/handle-tool-request {:tool/name "repl_eval" :tool/args {:action "status"}} cfg))))
      (is (= 0 @evals) "status must NOT increment :repl/evals or unlock :repl-gate")
      (let [blocked (tool/handle-tool-request {:tool/name "clj_edit"
                                               :tool/args {:path "x.clj" :op "replace_form"
                                                           :symbol "a" :form "(def a 2)"}}
                                              cfg)]
        (is (= :denied (:status blocked))))
      (is (= :ok (:status (tool/handle-tool-request {:tool/name "repl_eval" :tool/args {:code "(+ 1 1)"}} cfg))))
      (is (= 1 @evals))
      (let [ok (tool/handle-tool-request {:tool/name "clj_edit"
                                          :tool/args {:path "x.clj" :op "replace_form"
                                                      :symbol "a" :form "(def a 2)"}}
                                         cfg)]
        (is (= :ok (:status ok)) (pr-str ok)))
      (finally
        (repl-session/stop-server! tmp)
        (fs/delete-tree tmp)))))
