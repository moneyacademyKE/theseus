(ns bb-agent.repl-retest-test
  "Verification suite for v2.4.0 (ADR 0205):
   Zero-arg `repl_eval` `action: \"retest\"` — narrows to failing vars after a
   red run, reloads edited source/test ns in-place, turns green, and supports
   `:all? true` full-selection confirmation."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.repl :as repl]
            [bb-agent.repl-retest :as rt]
            [bb-agent.repl-session :as rs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-retest-target-selects-failing-vars-or-full-selection
  (let [failing-entry {:test/run-id "run-1"
                       :test/rerun {:action "test" :reload? false :vars ["demo.m-test/b"]}
                       :test/selection {:ns "demo.m-test" :reload? true}}
        passing-entry {:test/run-id "run-2"
                       :test/selection {:ns "demo.m-test" :reload? false}}]
    (testing "narrows to failing vars by default and reloads"
      (let [t (rt/resolve-retest-target failing-entry {})]
        (is (= :failing-vars (:mode t)))
        (is (= "run-1" (:from-run-id t)))
        (is (= {:vars ["demo.m-test/b"] :reload? true} (:selector t)))))
    (testing ":all? true expands to full previous selection"
      (let [t (rt/resolve-retest-target failing-entry {:all? true})]
        (is (= :last-selection (:mode t)))
        (is (= {:ns "demo.m-test" :reload? true} (:selector t)))))
    (testing "green prior run falls back to :last-selection"
      (let [t (rt/resolve-retest-target passing-entry {:reload? false})]
        (is (= :last-selection (:mode t)))
        (is (= {:ns "demo.m-test" :reload? false} (:selector t)))))
    (testing "nil entry returns nil"
      (is (nil? (rt/resolve-retest-target nil {}))))))

(deftest repl-eval-retest-end-to-end-red-to-green-loop
  (let [home (str (fs/create-temp-dir {:prefix "theseus-v240-home-"}))
        ws (str (fs/create-temp-dir {:prefix "theseus-v240-ws-"}))
        sf (fs/path ws "src" "rtdemo" "calc.clj")
        tf (fs/path ws "test" "rtdemo" "calc_test.clj")
        sid "v240-retest-sess"]
    (try
      (fs/create-dirs (fs/parent sf))
      (fs/create-dirs (fs/parent tf))
      (spit (str (fs/path ws "bb.edn")) (pr-str {:paths ["src" "test"]}))
      (spit (str sf) "(ns rtdemo.calc)\n(defn ok [] 1)\n(defn broken [] 0)\n")
      (spit (str tf)
            (str "(ns rtdemo.calc-test (:require [clojure.test :refer [deftest is]] [rtdemo.calc :as c]))\n"
                 "(deftest ok-test (is (= 1 (c/ok))))\n"
                 "(deftest broken-test (is (= 42 (c/broken))))\n"))
      (with-redefs [config/home (constantly home)]
        (testing "retest before any prior run returns a clear error"
          (let [r0 (repl/run-repl-tool! {:action "retest" :cwd ws :session/id sid})]
            (is (= :error (:status r0)))))
        (testing "initial test run fails 1 of 2; zero-arg retest narrows to broken-test and turns green after edit"
          (let [r1 (repl/run-repl-tool! {:action "test" :ns "rtdemo.calc-test" :cwd ws :session/id sid})]
            (is (= :error (:status r1)))
            (is (= ["rtdemo.calc-test/broken-test"] (:test/failing-vars r1)))
            ;; Fix the broken function on disk
            (spit (str sf) "(ns rtdemo.calc)\n(defn ok [] 1)\n(defn broken [] 42)\n")
            ;; Zero-arg retest reloads rtdemo.calc + rtdemo.calc-test and runs ONLY broken-test!
            (let [r2 (repl/run-repl-tool! {:action "retest" :cwd ws :session/id sid})]
              (is (= :ok (:status r2)) (pr-str r2))
              (is (= :failing-vars (:retest/mode r2)))
              (is (= (:test/run-id r1) (:retest/from-run-id r2)))
              (is (= {:test 1 :pass 1 :fail 0 :error 0} (:test/summary r2)))
              ;; Second zero-arg retest after green falls back to :last-selection
              (let [r3 (repl/run-repl-tool! {:action "retest" :cwd ws :session/id sid})]
                (is (= :ok (:status r3)))
                (is (= :last-selection (:retest/mode r3))))))))
      (finally
        (rs/stop-server! ws)
        (fs/delete-tree ws)
        (fs/delete-tree home)))))

(deftest repl-eval-inspect-bench-returns-warmed-percentiles-and-rejects-bad-syntax
  (let [ws (str (fs/create-temp-dir {:prefix "theseus-v2120-bench-"}))
        sid "v2120-bench-sess"]
    (try
      (let [ok (repl/run-repl-tool! {:action "inspect" :kind "bench"
                                     :target "(reduce + (range 100))"
                                     :limit 15 :cwd ws :session/id sid})
            bad (repl/run-repl-tool! {:action "inspect" :kind "bench"
                                      :target "(unbalanced" :cwd ws :session/id sid})]
        (is (= :ok (:status ok)) (pr-str ok))
        (is (= 15 (:bench/iterations ok)))
        (is (= "4950" (:bench/sample-value ok)))
        (is (number? (:bench/p50-ms ok)))
        (is (<= (:bench/min-ms ok) (:bench/p50-ms ok) (:bench/p95-ms ok) (:bench/max-ms ok)))
        (is (= :error (:status bad))))
      (finally
        (rs/stop-server! ws)
        (fs/delete-tree ws)))))

(deftest repl-eval-inspect-callers-resolves-aliases-refers-and-ignores-comments
  (let [ws (str (fs/create-temp-dir {:prefix "theseus-v2160-callers-"}))]
    (try
      (fs/create-dirs (fs/path ws "src" "demo"))
      (spit (str (fs/path ws "src" "demo" "core.clj"))
            "(ns demo.core)\n(defn helper [x] (inc x))\n(defn entry [x] (helper x))\n")
      (spit (str (fs/path ws "src" "demo" "caller.clj"))
            "(ns demo.caller (:require [demo.core :as dc] [demo.other :as o]))\n;; dc/helper in comment\n(def s \"dc/helper in string\")\n(defn go [x] (+ (dc/helper x) (o/helper x)))\n")
      (spit (str (fs/path ws "src" "demo" "ref.clj"))
            "(ns demo.ref (:require [demo.core :refer [helper]]))\n(defn run [x] (helper x))\n")
      (let [ok (repl/run-repl-tool! {:action "inspect" :kind "callers"
                                     :target "demo.core/helper" :cwd ws :session/id "v2160-c"})
            bad (repl/run-repl-tool! {:action "inspect" :kind "callers"
                                      :target "unqualified-no-ns" :cwd ws :session/id "v2160-c"})]
        (is (= :ok (:status ok)) (pr-str ok))
        (is (= "demo.core/helper" (:callers/target ok)))
        (is (= 3 (:callers/count ok)))
        (is (= #{"src/demo/core.clj" "src/demo/caller.clj" "src/demo/ref.clj"}
               (set (map :file (:callers/sites ok)))))
        (is (= :error (:status bad))))
      (finally
        (fs/delete-tree ws)))))

(deftest repl-eval-test-failure-attaches-structural-diff-for-collections-only
  (let [ws (str (fs/create-temp-dir {:prefix "theseus-v2280-diff-"}))
        sid "v2280-diff-sess"]
    (try
      (fs/create-dirs (fs/path ws "test" "demo"))
      (spit (str (fs/path ws "bb.edn")) "{:paths [\"test\"]}\n")
      (spit (str (fs/path ws "test" "demo" "diff_test.clj"))
            (str "(ns demo.diff-test (:require [clojure.test :refer [deftest is]]))\n"
                 "(def wide-a {:pad-01 \"aaaaaaaaaaaaaaaaaaaa\" :pad-02 \"bbbbbbbbbbbbbbbbbbbb\"\n"
                 "             :pad-03 \"cccccccccccccccccccc\" :pad-04 \"dddddddddddddddddddd\"\n"
                 "             :nested {:status :ok :count 7}})\n"
                 "(def wide-b (assoc-in wide-a [:nested :status] :error))\n"
                 "(deftest map-diff-test (is (= wide-a wide-b)))\n"
                 "(deftest scalar-diff-test (is (= 1 2)))\n"
                 "(deftest pass-test (is (= wide-a wide-a)))\n"))
      (let [res-map (repl/run-repl-tool! {:action "test" :var "demo.diff-test/map-diff-test"
                                          :cwd ws :session/id sid})
            res-scalar (repl/run-repl-tool! {:action "test" :var "demo.diff-test/scalar-diff-test"
                                             :cwd ws :session/id sid})
            res-pass (repl/run-repl-tool! {:action "test" :var "demo.diff-test/pass-test"
                                           :cwd ws :session/id sid})
            d-map (first (:test/diagnostics res-map))
            d-scalar (first (:test/diagnostics res-scalar))]
        (is (= :error (:status res-map)))
        (is (map? (:diff d-map)) (pr-str d-map))
        (is (str/includes? (str (get-in d-map [:diff :only-in-expected])) ":ok"))
        (is (str/includes? (str (get-in d-map [:diff :only-in-actual])) ":error"))
        (is (= :error (:status res-scalar)))
        (is (nil? (:diff d-scalar)))
        (is (= :ok (:status res-pass)))
        (is (empty? (:test/diagnostics res-pass))))
      (finally
        (rs/stop-server! ws)
        (fs/delete-tree ws)))))
