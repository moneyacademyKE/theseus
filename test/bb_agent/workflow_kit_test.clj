(ns bb-agent.workflow-kit-test
  "Absence gates for Code Mode workflow-kit seams (read-range, test-file)."
  (:require [babashka.fs :as fs]
            [bb-agent.workflow :as wf]
            [bb-agent.workflow-kit :as kit]
            [clojure.test :refer [deftest is testing]]))

(defn- capture-kit
  "Build the kit bindings with a recording call-tool-fn."
  []
  (let [seen (atom nil)]
    [(kit/build-kit-bindings {:cfg {:cwd "."}
                              :call-tool-fn (fn [tool-name tool-args]
                                              (reset! seen [tool-name tool-args])
                                              {:status :ok})
                              :parallel-fn (fn [xs f] (mapv f xs))
                              :inner-calls (atom [])
                              :check-delimiters-fn (fn [_] nil)})
     seen]))

(deftest read-range-hands-the-read-tool-snake-case-bounds
  (let [[kit seen] (capture-kit)
        read-range (get kit 'read-range)
        _ (read-range "src/bb_agent/workflow_kit.clj" 40 60)
        [tool-name tool-args] @seen]
    (is (= "read_file" tool-name))
    (is (= 40 (:start_line tool-args))
        "bounded read must pass snake_case :start_line")
    (is (= 60 (:end_line tool-args))
        "bounded read must pass snake_case :end_line")
    (is (nil? (:start-line tool-args))
        "kebab-case keys are ignored by read_file and return the whole file")))

(deftest read-range-coerces-bounds-to-longs
  (let [[kit seen] (capture-kit)
        read-range (get kit 'read-range)]
    (read-range "src/bb_agent/workflow_kit.clj" 1 80)
    (is (= 1 (:start_line (second @seen))))
    (is (= 80 (:end_line (second @seen))))))

(deftest test-file-inside-run-workflow-loads-temp-dir-not-on-classpath
  (testing "test-file escapes pinned SCI ctx, adds <cwd>/src & <cwd>/test to classpath, and passes"
    (let [tmp (fs/create-temp-dir {:prefix "wf-kit-test-file-"})
          tag (str "wfkit" (System/nanoTime))
          src-ns (str tag ".math")
          test-ns (str tag ".math-test")
          src-file (fs/path tmp "src" tag "math.clj")
          test-file (fs/path tmp "test" tag "math_test.clj")]
      (try
        (fs/create-dirs (fs/parent src-file))
        (fs/create-dirs (fs/parent test-file))
        (spit (str src-file)
              (str "(ns " src-ns ")\n"
                   "(defn add2 [x] (+ x 2))\n"))
        (spit (str test-file)
              (str "(ns " test-ns "\n"
                   "  (:require [clojure.test :refer [deftest is]]\n"
                   "            [" src-ns " :as m]))\n"
                   "(deftest add2-works\n"
                   "  (is (= 5 (m/add2 3))))\n"))
        (let [rel-path (str "test/" tag "/math_test.clj")
              res (wf/run-workflow!
                   {:script (str "(test-file " (pr-str rel-path) ")")
                    :description "absence gate for test-file host-ctx + classpath"}
                   {:cwd (str tmp)})]
          (is (= :ok (:status res)) (pr-str res))
          (is (= :ok (get-in res [:result :status])) (pr-str (:result res)))
          (is (= test-ns (get-in res [:result :ns])))
          (is (= 1 (get-in res [:result :test])))
          (is (= 1 (get-in res [:result :pass])))
          (is (= 0 (get-in res [:result :fail])))
          (is (= 0 (get-in res [:result :error]))))
        (finally
          (remove-ns (symbol test-ns))
          (remove-ns (symbol src-ns))
          (fs/delete-tree tmp)))))
  (testing "test-file falls back to load-file when require cannot locate an absolute test path"
    (let [tmp-cwd (fs/create-temp-dir {:prefix "wf-kit-cwd-"})
          tmp-ext (fs/create-temp-dir {:prefix "wf-kit-ext-"})
          tag (str "wfkitext" (System/nanoTime))
          test-ns (str tag ".fallback-test")
          test-file (fs/path tmp-ext "test" tag "fallback_test.clj")]
      (try
        (fs/create-dirs (fs/parent test-file))
        (spit (str test-file)
              (str "(ns " test-ns "\n"
                   "  (:require [clojure.test :refer [deftest is]]))\n"
                   "(deftest fallback-works\n"
                   "  (is (= 42 (* 6 7))))\n"))
        (let [res (wf/run-workflow!
                   {:script (str "(test-file " (pr-str (str test-file)) ")")
                    :description "absence gate for test-file load-file fallback"}
                   {:cwd (str tmp-cwd)})]
          (is (= :ok (:status res)) (pr-str res))
          (is (= :ok (get-in res [:result :status])) (pr-str (:result res)))
          (is (= test-ns (get-in res [:result :ns])))
          (is (= 1 (get-in res [:result :test])))
          (is (= 1 (get-in res [:result :pass])))
          (is (= 0 (get-in res [:result :fail])))
          (is (= 0 (get-in res [:result :error]))))
        (finally
          (remove-ns (symbol test-ns))
          (fs/delete-tree tmp-cwd)
          (fs/delete-tree tmp-ext))))))
