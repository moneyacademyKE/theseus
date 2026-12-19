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

(deftest live-test-discovery-to-focused-verdict
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-test-discovery-"}))
        cfg {:cwd tmp :session/id "discovery" :approval/mode :auto-all
             :outbox-root (str (fs/path tmp "outbox"))}
        call #(tool/handle-tool-request {:tool/name "repl_eval" :tool/args %} cfg)
        target {:target "inventory.demo-test"}
        discover #(call (merge {:action "inspect" :kind "tests"} %))
        calls #(-> (call {:code "@inventory.demo-test/calls"}) :value parse-long)
        focused ["inventory.demo-test/a-fast" "inventory.demo-test/m-fast"]]
    (try
      (fs/create-dirs (fs/path tmp "inventory"))
      (spit (str (fs/path tmp "bb.edn")) "{:paths [\".\"]}")
      (spit (str (fs/path tmp "inventory/demo_test.clj"))
            (str "(ns inventory.demo-test (:require [clojure.test :as t]))\n"
                 "(def calls (atom 0))\n"
                 "(t/use-fixtures :each (fn [f] (swap! calls inc) (f)))\n"
                 "(t/deftest z-other (swap! calls inc) (t/is true))\n"
                 "(t/deftest a-fast (swap! calls inc) (t/is true))\n"
                 "(t/deftest m-fast (swap! calls inc) (t/is true))\n"
                 "(defn fast-helper [] nil)\n"))
      (let [all (discover target)
            page (discover {:file "inventory/demo_test.clj" :query "FAST" :limit 1})
            none (discover (assoc target :query "missing"))
            missing (discover {:target "inventory.missing"})
            exact (discover (assoc target :query "FAST"))]
        (is (= [:ok 3 3 (conj focused "inventory.demo-test/z-other") false]
               ((juxt :status :test/count :test/matches :test/vars :test/truncated?) all)))
        (is (= [:ok 3 2 [(first focused)] true nil]
               ((juxt :status :test/count :test/matches :test/vars :test/truncated? :test/run) page)))
        (is (= [:ok 3 0 [] false nil]
               ((juxt :status :test/count :test/matches :test/vars :test/truncated? :test/run) none)))
        (is (= :error (:status missing)))
        (is (nil? (:test/run missing)))
        (is (= :error (:status (discover (assoc target :limit 33)))))
        (is (= :error (:status (discover (assoc target :file "inventory/demo_test.clj")))))
        (is (= 0 (calls)))
        (is (= {:action "test" :vars focused :reload? false} (:test/run exact)))
        (when-let [args (:test/run exact)]
          ;; A reload would replace the live counter and erase the sentinel.
          (is (= :ok (:status (call {:code "(reset! inventory.demo-test/calls 10)"}))))
          (let [verdict (call args)]
            (is (= [:ok {:test 2 :pass 2 :fail 0 :error 0}]
                   ((juxt :status :test/summary) verdict)))
            (is (string? (:test/run-id verdict)))
            (is (= 14 (calls))))))
      (finally
        (repl-session/stop-server! tmp)
        (fs/delete-tree tmp)))))

(deftest live-test-diagnostics-survive-noisy-output
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-test-diagnostics-"}))
        cfg {:cwd tmp :session/id "test-diagnostics" :approval/mode :auto-all
             :outbox-root (str (fs/path tmp "outbox"))}
        call #(tool/handle-tool-request {:tool/name "repl_eval" :tool/args %} cfg)
        run #(call (merge {:action "test" :reload? false} %))]
    (try
      (is (= :ok (:status (call {:code (str "(require '[clojure.test :as t]) "
                                           "(defn loud [] (println (apply str (repeat 20000 \"x\")))) "
                                           "(t/deftest green (loud) (t/is true)) "
                                           "(t/deftest mismatch (loud) (t/testing \"outer\" (t/testing \"inner\" (t/is (= 2 (+ 1 2)) \"sum\")))) "
                                           "(t/deftest throws (loud) (throw (ex-info \"late exception\" {})))")}))))
      (doseq [[selector verdict] [[{:var "user/green"} [:ok 1 1 0 0]]
                                  [{:var "user/mismatch"} [:error 1 0 1 0]]
                                  [{:var "user/throws"} [:error 1 0 0 1]]
                                  [{:vars ["user/mismatch" "green" "throws"]} [:error 3 1 1 1]]
                                  [{:ns "user"} [:error 3 1 1 1]]]]
        (testing (pr-str selector)
          (let [r (run selector)]
            (is (= verdict (into [(:status r)] (map (:test/summary r {}) [:test :pass :fail :error]))))
            (is (<= 1 (count (:output r)) 16000))
            (is (re-find #"truncated" (or (:output r) "")))
            (when (= :error (first verdict))
              (is (map? (:test/rerun r)))))))
      (let [failure (first (:test/diagnostics (run {:var "user/mismatch"})))
            error (first (:test/diagnostics (run {:var "user/throws"})))]
        (is (= {:type :fail :var "user/mismatch" :context "(\"outer\" \"inner\")"
                :message "sum" :expected "(= 2 (+ 1 2))" :actual "(not (= 2 3))"}
               (dissoc failure :line)))
        (is (= [:error "user/throws"] ((juxt :type :var) error)))
        (is (re-find #"late exception" (:actual error ""))))
      (is (= :ok (:status (call {:code "(t/deftest many (dotimes [_ 7] (t/is false (apply str (repeat 500 (char 0))))))"}))))
      (let [r (run {:var "user/many"})]
        (is (= 7 (get-in r [:test/summary :fail])))
        (is (= 4 (count (:test/diagnostics r))))
        (is (true? (:test/diagnostics-truncated? r)))
        (is (= ["user/many"] (:test/failing-vars r))))
      (let [suffix (apply str (repeat 550 "z"))
            defs (apply str (for [i (range 32)]
                              (str "(t/deftest long" i suffix " (t/is false)) ")))]
        (is (= :ok (:status (call {:code defs}))))
        (let [r (run {:ns "user"})]
          (is (= {:test 36 :pass 1 :fail 40 :error 1} (:test/summary r)))
          (is (false? (:test/failures-complete? r)))
          (is (nil? (:test/rerun r)))))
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

(deftest compare-retained-test-runs-without-reexecution
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-test-compare-"}))
        cfg {:cwd tmp :session/id "test-compare" :approval/mode :auto-all
             :outbox-root (str (fs/path tmp "outbox"))}
        call #(tool/handle-tool-request {:tool/name "repl_eval" :tool/args %} cfg)]
    (try
      (is (= :ok (:status (call {:code (str "(require '[clojure.test :as t]) "
                                           "(def phase (atom :before)) (def hits (atom 0)) "
                                           "(defn check [expected] (swap! hits inc) (t/is (not= expected @phase))) "
                                           "(t/deftest a (check :before)) (t/deftest b (check :after)) "
                                           "(t/deftest c (check :never)) (t/deftest d (check @phase))")}))))
      (let [selection {:action "test" :vars ["user/a" "b" "c" "d"] :reload? false}
            before (call selection)
            _ (call {:code "(reset! phase :after)"})
            after (call {:action "test" :run-id (:test/run-id before)})
            args {:action "compare-tests" :before-id (:test/run-id before) :after-id (:test/run-id after)}
            delta (call args)]
        (is (= {:test 4 :pass 2 :fail 2 :error 0} (:test/summary before) (:test/summary after)))
        (is (= {:status :ok :test/compared 4 :test/recovered ["user/a"]
                :test/newly-failing ["user/b"] :test/still-passing ["user/c"] :test/still-failing ["user/d"]}
               (select-keys delta [:status :test/compared :test/recovered :test/newly-failing
                                   :test/still-passing :test/still-failing])))
        (is (= "8" (:value (call {:code "@hits"}))))
        (let [foreign (tool/handle-tool-request {:tool/name "repl_eval" :tool/args args}
                                                (assoc cfg :session/id "another-session"))
              different (call (assoc selection :vars ["user/b" "a" "c" "d"]))]
          (is (re-find #"workspace and session" (or (:error/message foreign) "")))
          (is (re-find #"identical explicit" (or (:error/message (call (assoc args :after-id (:test/run-id different)))) ""))))
        (call {:code (str "(t/use-fixtures :each (fn [f] (when-not (= 1 (swap! hits inc)) (f)))) "
                          "(reset! hits 0)")})
        (let [skipped (call selection)]
          (is (= 3 (get-in skipped [:test/summary :test])))
          (is (re-find #"complete selection" (or (:error/message (call (assoc args :after-id (:test/run-id skipped)))) "")))))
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
