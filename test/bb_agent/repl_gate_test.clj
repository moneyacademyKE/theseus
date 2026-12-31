(ns bb-agent.repl-gate-test
  "Absence-gated tests for `:repl-gate` ergonomics:
   - Scratch/probe Clojure file exemption (`/tmp`, `/private/tmp`, `state/tmp`,
     `scratch`, `scripts/probe*.{clj,cljc,cljs,bb}`)
   - Production `src/` and mixed batched `edit_file {:files [...]}` remain gated
   - Exact unlock hint in `tool/handle-tool-request` `:repl-gate` denial reason
   - `run_workflow` inner calls (`repl_eval`, `bb_eval`, `run-ns-tests`,
     `verify-changed!`) and verification `:result` maps increment `:repl/evals`"
  (:require [babashka.fs :as fs]
            [bb-agent.repl :as repl]
            [bb-agent.tool :as tool]
            [bb-agent.workflow :as workflow]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private expected-unlock-hint
  "Call repl_eval {:code \"...\"} (or inside run_workflow: (t/repl-eval {:code \"...\"})) to verify your hypothesis, then retry.")

(def ^:private scratch-and-probe-paths
  ["/tmp/lsp_probe.bb"
   "/private/tmp/check.clj"
   "state/tmp/foo.clj"
   "/Users/moe/theseus/theseus/state/tmp/foo.clj"
   "scratch/exp.bb"
   "/Users/moe/theseus/theseus/scratch/nested/exp.cljc"
   "scripts/probe.cljs"
   "/Users/moe/bloodbender/scripts/probe-type-str.clj"
   "state\\tmp\\win_probe.bb"
   "scratch\\win_exp.clj"])

(def ^:private gated-prod-and-lookalike-paths
  ["src/foo/bar.clj"
   "src/bb_agent/repl.clj"
   "src/bb_agent/scratch.clj"
   "scripts/check.bb"
   "scripts/myprobe.clj"
   "myscratch/exp.bb"
   "mystate/tmp/foo.clj"
   "/Users/moe/tmp/not_system_tmp.clj"
   "scripts/probe/nested.clj"])

(deftest scratch-or-probe-clojure-file?-matches-and-rejects-test
  (testing "scratch and probe Clojure/Babashka paths are recognized"
    (doseq [p scratch-and-probe-paths]
      (is (true? (repl/scratch-or-probe-clojure-file? p))
          (str "expected scratch/probe exemption: " p))))
  (testing "production files and lookalikes are not exempted"
    (doseq [p gated-prod-and-lookalike-paths]
      (is (false? (repl/scratch-or-probe-clojure-file? p))
          (str "expected NOT scratch/probe: " p))))
  (testing "non-Clojure files in scratch/tmp paths are ignored"
    (is (false? (repl/scratch-or-probe-clojure-file? "/tmp/notes.md")))
    (is (false? (repl/scratch-or-probe-clojure-file? "scratch/data.edn")))
    (is (false? (repl/scratch-or-probe-clojure-file? "scripts/probe.py")))
    (is (false? (repl/scratch-or-probe-clojure-file? nil)))
    (is (false? (repl/scratch-or-probe-clojure-file? "")))))

(deftest repl-gate-exempts-scratch-and-probe-files-test
  (let [cfg {:repl/enforce true :repl/evals (atom 0)}]
    (doseq [tool-name ["write_file" "edit_file" "clj_edit"]
            p scratch-and-probe-paths]
      (is (false? (repl/repl-gate-blocked? cfg tool-name p {}))
          (str tool-name " on " p " must be exempt from :repl-gate")))))

(deftest repl-gate-keeps-prod-and-mixed-batched-edits-gated-test
  (let [cfg {:repl/enforce true :repl/evals (atom 0)}]
    (testing "production src/foo/bar.clj and lookalikes stay gated"
      (doseq [p gated-prod-and-lookalike-paths]
        (is (true? (repl/repl-gate-blocked? cfg "write_file" p {}))
            (str "expected gated: " p))))
    (testing "mixed batched edit_file {:files [...]} stays gated"
      (is (true? (repl/repl-gate-blocked? cfg "edit_file" nil
                                         {:files [{:path "/tmp/ok.bb"}
                                                  {:path "src/foo/bar.clj"}]}))))
    (testing "batched edit_file with top-level exempt path cannot bypass :repl-gate on src/"
      (is (true? (repl/repl-gate-blocked? cfg "edit_file" "/tmp/ok.bb"
                                         {:files [{:path "/tmp/ok.bb"}
                                                  {:path "src/foo/bar.clj"}]}))))
    (testing "batched edit_file containing only exempt files is unblocked"
      (is (false? (repl/repl-gate-blocked? cfg "edit_file" nil
                                          {:files [{:path "/tmp/ok.bb"}
                                                   {:path "scratch/exp.clj"}
                                                   {:path "test/foo_test.clj"}]}))))))

(deftest repl-gate-denial-reason-contains-unlock-hint-test
  (let [dir (fs/create-temp-dir {:prefix "theseus-repl-gate-hint-"})
        cfg {:approval/mode :auto-all
             :cwd (str dir)
             :repl/enforce true
             :repl/evals (atom 0)}]
    (try
      (let [p (str (fs/path dir "src" "foo" "bar.clj"))
            r (tool/handle-tool-request
               {:tool/name "write_file"
                :tool/args {:path p :content "(ns foo.bar)\n"}}
               cfg)]
        (is (= :denied (:status r)))
        (is (= :repl-gate (:denial/source r)))
        (is (str/includes? (str (:denial/reason r)) expected-unlock-hint)
            (str "denial reason missing unlock hint: " (pr-str (:denial/reason r)))))
      (finally
        (fs/delete-tree dir)))))

(deftest run-workflow-inner-calls-increment-repl-evals-test
  (testing "passing inner calls increment :repl/evals for all recognized tools"
    (doseq [nm ["repl_eval" "bb_eval" "run-ns-tests" "verify-changed!"]]
      (let [evals (atom 0)
            cfg {:approval/mode :auto-all :repl/enforce true :repl/evals evals}]
        (with-redefs [workflow/run-workflow!
                      (fn [_args _cfg]
                        {:tool/name "run_workflow"
                         :status :ok
                         :executed? true
                         :workflow/inner-calls [{:tool/name nm :status :ok}]})]
          (let [r (tool/handle-tool-request
                   {:tool/name "run_workflow" :tool/args {:script "1"}}
                   cfg)]
            (is (= :ok (:status r)))
            (is (= 1 @evals)
                (str "passing inner call " nm " must increment :repl/evals")))))))
  (testing "failing inner calls do not increment :repl/evals"
    (doseq [nm ["repl_eval" "bb_eval" "run-ns-tests" "verify-changed!"]]
      (let [evals (atom 0)
            cfg {:approval/mode :auto-all :repl/enforce true :repl/evals evals}]
        (with-redefs [workflow/run-workflow!
                      (fn [_args _cfg]
                        {:tool/name "run_workflow"
                         :status :ok
                         :executed? true
                         :workflow/inner-calls [{:tool/name nm :status :error}]})]
          (let [r (tool/handle-tool-request
                   {:tool/name "run_workflow" :tool/args {:script "1"}}
                   cfg)]
            (is (= :ok (:status r)))
            (is (= 0 @evals)
                (str "failing inner call " nm " must NOT increment :repl/evals")))))))
  (testing "verify-changed!-shaped :result map increments :repl/evals"
    (let [evals (atom 0)
          cfg {:approval/mode :auto-all :repl/enforce true :repl/evals evals}]
      (with-redefs [workflow/run-workflow!
                    (fn [_args _cfg]
                      {:tool/name "run_workflow"
                       :status :ok
                       :executed? true
                       :result {:tests {:status :ok} :lint {:status :ok} :ok? true}
                       :workflow/inner-calls []})]
        (let [r (tool/handle-tool-request
                 {:tool/name "run_workflow" :tool/args {:script "1"}}
                 cfg)]
          (is (= :ok (:status r)))
          (is (= 1 @evals)))))))
