(ns bb-agent.repl-gate-test-exempt-test
  "Regression (Wave 13): `:repl-gate` must exempt Clojure files under `test/`
   while continuing to gate production `src/**/*.clj` writes."
  (:require [babashka.fs :as fs]
            [bb-agent.repl :as repl]
            [bb-agent.tool :as tool]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private test-paths
  ["test/bb_agent/unit_runner.clj"
   "test/bb_agent/repl_test.clj"
   "test/bb_agent/brand_new_test.clj"
   "test/helper.cljc"
   "test/app.cljs"
   "test/script.bb"
   "./test/bb_agent/repl_test.clj"
   "/Users/moe/theseus/theseus/test/bb_agent/repl_test.clj"
   "modules/social-video/test/social_video_test.clj"
   "test\\bb_agent\\repl_test.clj"])

(def ^:private prod-paths
  ["src/bb_agent/repl.clj"
   "src/bb_agent/repl.cljc"
   "src/app.cljs"
   "scripts/check.bb"
   "./src/bb_agent/core.clj"
   "/Users/moe/theseus/theseus/src/bb_agent/core.clj"
   "modules/social-video/src/social_video/core.clj"])

(deftest test-clojure-file?-recognizes-test-tree-paths
  (testing "every Clojure/Babashka path under a test/ directory is recognized"
    (doseq [p test-paths]
      (is (true? (repl/test-clojure-file? p)) (str "expected test-tree match: " p)))))

(deftest test-clojure-file?-rejects-lookalikes
  (testing "production source paths are never test files"
    (doseq [p prod-paths]
      (is (false? (repl/test-clojure-file? p)) (str "expected production path: " p))))
  (testing "a test/ segment must be a real path segment, not a substring"
    (is (false? (repl/test-clojure-file? "contest/foo.clj")))
    (is (false? (repl/test-clojure-file? "src/bb_agent/latest/foo.clj")))
    (is (false? (repl/test-clojure-file? "src/bb_agent/test_helper.clj")))
    (is (false? (repl/test-clojure-file? "src/bb_agent/test.clj")))
    (is (false? (repl/test-clojure-file? "foo_test.clj"))))
  (testing "non-Clojure files under test/ are not Clojure test files"
    (is (false? (repl/test-clojure-file? "test/fixtures/sample.edn")))
    (is (false? (repl/test-clojure-file? "test/README.md")))
    (is (false? (repl/test-clojure-file? nil)))
    (is (false? (repl/test-clojure-file? "")))))

(deftest repl-gate-exempts-test-clojure-files
  (let [cfg {:repl/enforce true :repl/evals (atom 0)}]
    (testing "all mutating file tools are unblocked for test-tree paths"
      (doseq [tool-name ["write_file" "edit_file" "clj_edit"]
              p test-paths]
        (is (false? (repl/repl-gate-blocked? cfg tool-name p {}))
            (str tool-name " on " p " must be exempt"))))
    (testing "exemption holds even with no eval counter at all"
      (is (false? (repl/repl-gate-blocked? {:repl/enforce true} "write_file"
                                           "test/bb_agent/unit_runner.clj" {}))))
    (testing "edit_file/clj_edit args shape (string-keyed op) stays exempt"
      (is (false? (repl/repl-gate-blocked? cfg "clj_edit" "test/bb_agent/unit_runner.clj"
                                           {"op" "replace_form"}))))))

(deftest repl-gate-still-blocks-production-src-paths
  (let [cfg {:repl/enforce true :repl/evals (atom 0)}]
    (testing "production Clojure writes stay gated before any repl_eval"
      (doseq [tool-name ["write_file" "edit_file" "clj_edit"]
              p prod-paths
              :let [args (if (= "clj_edit" tool-name) {:op "replace_form"} {})]]
        (is (true? (repl/repl-gate-blocked? cfg tool-name p args))
            (str tool-name " on " p " must stay gated"))))
    (testing "lookalike paths stay gated too"
      (is (true? (repl/repl-gate-blocked? cfg "write_file" "src/bb_agent/test_helper.clj" {})))
      (is (true? (repl/repl-gate-blocked? cfg "write_file" "contest/foo.clj" {})))
      (is (true? (repl/repl-gate-blocked? cfg "write_file" "foo_test.clj" {}))))
    (testing "a missing eval counter is treated as zero evals (still blocked)")
    (is (true? (repl/repl-gate-blocked? {:repl/enforce true} "write_file" "src/a.clj" {})))))

(deftest repl-gate-honors-enforce-flag-read-only-ops-and-counter
  (let [evals (atom 0)
        cfg {:repl/enforce true :repl/evals evals}]
    (testing ":repl/enforce false disables the gate everywhere"
      (is (false? (repl/repl-gate-blocked? (assoc cfg :repl/enforce false)
                                           "write_file" "src/a.clj" {}))))
    (testing "read-only clj_edit ops are never blocked on production files"
      (is (false? (repl/repl-gate-blocked? cfg "clj_edit" "src/a.clj" {:op "list_forms"})))
      (is (false? (repl/repl-gate-blocked? cfg "clj_edit" "src/a.clj" {:op "read_form"})))
      (is (false? (repl/repl-gate-blocked? cfg "clj_edit" "src/a.clj" {"op" "read_form"}))))
    (testing "read-only op on a test file is also unblocked"
      (is (false? (repl/repl-gate-blocked? cfg "clj_edit" "test/x_test.clj" {:op "list_forms"}))))
    (testing "one successful repl_eval releases production writes"
      (is (true? (repl/repl-gate-blocked? cfg "write_file" "src/a.clj" {})))
      (reset! evals 1)
      (is (false? (repl/repl-gate-blocked? cfg "write_file" "src/a.clj" {}))))
    (testing "non-Clojure paths are unaffected"
      (reset! evals 0)
      (is (false? (repl/repl-gate-blocked? cfg "write_file" "docs/notes.md" {})))
      (is (false? (repl/repl-gate-blocked? cfg "write_file" "config.edn" {}))))))

(deftest repl-gate-inspects-batched-edit-file-paths
  (let [cfg {:repl/enforce true :repl/evals (atom 0)}]
    (testing "batched edit_file {:files [...]} cannot bypass :repl-gate on a production .clj"
      (is (true? (repl/repl-gate-blocked? cfg "edit_file" nil
                                         {:files [{:path "docs/notes.md"}
                                                  {:path "src/bb_agent/repl.clj"}]}))))
    (testing "batched edit_file on non-production files stays unblocked"
      (is (false? (repl/repl-gate-blocked? cfg "edit_file" nil
                                          {:files [{:path "docs/notes.md"}
                                                   {:path "test/bb_agent/x_test.clj"}]}))))
    (testing "one repl_eval releases the batched production edit"
      (reset! (:repl/evals cfg) 1)
      (is (false? (repl/repl-gate-blocked? cfg "edit_file" nil
                                          {:files [{:path "src/bb_agent/repl.clj"}]}))))))

(deftest repl-gate-end-to-end-through-tool-handle-tool-request
  (let [dir (fs/create-temp-dir {:prefix "theseus-repl-gate-test-exempt-"})
        cfg {:approval/mode :auto-all
             :cwd (str dir)
             :repl/enforce true
             :repl/evals (atom 0)}]
    (try
      (fs/create-dirs (fs/path dir "test" "bb_agent"))
      (fs/create-dirs (fs/path dir "src"))

      (testing "brand-new test file is writable with zero repl_eval calls"
        (let [p (str (fs/path dir "test" "bb_agent" "brand_new_test.clj"))
              r (tool/handle-tool-request
                 {:tool/name "write_file"
                  :tool/args {:path p :content "(ns brand-new-test)\n"}}
                 cfg)]
          (is (= :ok (:status r)))
          (is (nil? (:denial/source r)))
          (is (fs/exists? p))))

      (testing "existing test/bb_agent/unit_runner.clj is editable with zero repl_eval calls"
        (let [p (str (fs/path dir "test" "bb_agent" "unit_runner.clj"))
              _ (spit p "(ns unit-runner)\n(def x 1)\n")
              r (tool/handle-tool-request
                 {:tool/name "edit_file"
                  :tool/args {:path p :old_text "(def x 1)" :new_text "(def x 2)"}}
                 cfg)]
          (is (= :ok (:status r)))
          (is (nil? (:denial/source r)))
          (is (fs/exists? p))
          (is (str/includes? (slurp p) "(def x 2)"))))

      (testing "relative test-tree path (resolved against cwd) is exempt"
        (let [r (tool/handle-tool-request
                 {:tool/name "write_file"
                  :tool/args {:path "test/bb_agent/relative_new_test.clj"
                              :content "(ns relative-new-test)\n"}}
                 cfg)]
          (is (= :ok (:status r)))
          (is (fs/exists? (fs/path dir "test" "bb_agent" "relative_new_test.clj")))))

      (testing "production src/ write is still denied by :repl-gate"
        (let [p (str (fs/path dir "src" "prod.clj"))
              r (tool/handle-tool-request
                 {:tool/name "write_file"
                  :tool/args {:path p :content "(ns prod)\n"}}
                 cfg)]
          (is (= :denied (:status r)))
          (is (= :repl-gate (:denial/source r)))
          (is (not (fs/exists? p)))))

      (testing "after one repl_eval, production src/ write succeeds"
        (let [ev (tool/handle-tool-request
                  {:tool/name "repl_eval" :tool/args {:code "(+ 1 1)"}}
                  cfg)
              p (str (fs/path dir "src" "prod.clj"))
              r (tool/handle-tool-request
                 {:tool/name "write_file"
                  :tool/args {:path p :content "(ns prod)\n"}}
                 cfg)]
          (is (= :ok (:status ev)))
          (is (= :ok (:status r)))
          (is (fs/exists? p))))
      (finally
        (fs/delete-tree dir)))))
