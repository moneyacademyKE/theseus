(ns bb-agent.tool-efficiency-test
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as wiring]
            [bb-agent.config :as config]
            [bb-agent.repl :as repl]
            [bb-agent.tool :as tool]
            [bb-agent.tool-efficiency :as eff]
            [bb-agent.tool.bb-eval :as bb-eval]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest tool-efficiency-detects-bb-eval-streak-shell-slicing-and-job-polling
  (let [sid "eff-test-1"]
    (eff/reset-session! sid)
    (is (nil? (eff/record-and-advise! sid "bb_eval" {:code "(+ 1 1)"} {:status :ok})))
    (is (nil? (eff/record-and-advise! sid "bb_eval" {:code "(+ 1 2)"} {:status :ok})))
    (let [h3 (eff/record-and-advise! sid "bb_eval" {:code "(+ 1 3)"} {:status :ok})]
      (is (string? h3))
      (is (str/includes? h3 "repl_eval")))
    ;; Using repl_eval resets the streak
    (is (nil? (eff/record-and-advise! sid "repl_eval" {:code "(+ 1 4)"} {:status :ok})))
    (is (nil? (eff/record-and-advise! sid "bb_eval" {:code "(+ 1 5)"} {:status :ok})))
    ;; Shell file slicing advisory
    (let [hs (eff/record-and-advise! sid "shell" {:cmd "sed -n 1,80p src/bb_agent/core.clj"} {:status :ok})
          _ (eff/reset-session! sid)
          hn (eff/record-and-advise! sid "shell" {:cmd "git status --short"} {:status :ok})]
      (is (string? hs))
      (is (str/includes? hs "read_file"))
      (is (nil? hn)))
    ;; job_output zero-wait running advisory
    (let [hj (eff/record-and-advise! sid "job_output" {:id "sh-1"} {:status :running})
          hw (eff/record-and-advise! sid "job_output" {:id "sh-1" :wait_ms 5000} {:status :running})]
      (is (string? hj))
      (is (str/includes? hj "wait_ms"))
      (is (nil? hw)))
    (eff/reset-session! sid)))

(deftest job-output-wait-ms-completes-short-background-job-in-one-call
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-waitms-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (let [cfg {:session/id "wait-1" :cwd tmp :approval/mode :auto-all :repl/enforce false}
              start (tool/handle-tool-request
                     {:tool/name "shell" :tool/args {:cmd "sleep 0.25 && echo done-fast" :background true}}
                     cfg)
              out (tool/handle-tool-request
                   {:tool/name "job_output" :tool/args {:id (:job/id start) :wait_ms 4000}}
                   cfg)]
          (is (= :running (:status start)))
          (is (= :done (:status out)))
          (is (= 0 (:exit/code out)))
          (is (str/includes? (str (:stdout out)) "done-fast"))
          (is (pos? (long (or (:waited_ms out) 0))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest bb-eval-surfaces-meaningful-stderr-in-error-message
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-bbeval-err-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (let [res (bb-eval/run-bb-eval! {:code "(/ 1 0)" :cwd tmp})]
          (is (= :error (:status res)))
          (is (str/includes? (str (:error/message res)) "Divide by zero"))))
      (finally
        (fs/delete-tree tmp)))))

(deftest repl-gate-allows-read-form-and-honors-successful-bb-eval
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-rgate-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (let [evals (atom 0)
              cfg {:session/id "rg-1" :cwd tmp :approval/mode :auto-all
                   :repl/enforce true :repl/evals evals}]
          (is (false? (repl/repl-gate-blocked? cfg "clj_edit" "src/a.clj" {:op "read_form"})))
          (is (true? (repl/repl-gate-blocked? cfg "write_file" "src/a.clj" {})))
          (let [r (tool/handle-tool-request {:tool/name "bb_eval" :tool/args {:code "(println :ok)"}} cfg)]
            (is (= :ok (:status r)))
            (is (= 1 @evals))
            (is (false? (repl/repl-gate-blocked? cfg "write_file" "src/a.clj" {}))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest autonomy-post-tool-pipeline-attaches-efficiency-hint-on-shell-slice
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-eff-pipe-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (let [res (wiring/post-tool-pipeline
                   {:tool/name "shell" :tool/args {:cmd "sed -n 1,50p src/bb_agent/core.clj"}}
                   {:status :ok :stdout "line 1" :exit/code 0}
                   {:session/id "pipe-eff" :cwd tmp :hooks/enabled? false})]
          (is (string? (:efficiency/hint res)))
          (is (str/includes? (:efficiency/hint res) "read_file"))))
      (finally
        (fs/delete-tree tmp)))))
