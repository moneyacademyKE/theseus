(ns bb-agent.runtime-limits-advertisement-test
  "Drift-guard tests ensuring the LLM tool schemas and Turn-0 prompt blocks
   accurately advertise enforced runtime caps (subagent, workflow, blood_file_search,
   job_output, repl_eval, and round-budget cliff)."
  (:require [bb-agent.subagent :as subagent]
            [bb-agent.tools :as tools]
            [bb-agent.workflow :as wf]
            [bb-agent.workflow-helpers :as wf-helpers]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- tool-def [name-str]
  (some #(when (= name-str (get-in % [:function :name])) (:function %))
        (tools/active-definitions {:tools/enable-optional :all})))

(deftest subagent-and-workflow-schemas-match-enforced-caps
  (let [sa (tool-def "spawn_subagent")
        wf-def (tool-def "run_workflow")
        sa-timeout (get-in sa [:parameters :properties "timeout_ms" :description])
        wf-timeout (get-in wf-def [:parameters :properties "timeout_ms" :description])]
    (is (str/includes? (:description sa) (str (quot subagent/default-timeout-ms 1000) "s")))
    (is (str/includes? (:description sa) (str (quot subagent/max-timeout-ms 1000) "s")))
    (is (str/includes? sa-timeout (str subagent/default-timeout-ms)))
    (is (str/includes? sa-timeout (str subagent/max-timeout-ms)))
    (is (str/includes? (:description wf-def) (str (quot wf/default-timeout-ms 1000) "s")))
    (is (str/includes? (:description wf-def) (str (quot wf/max-timeout-ms 1000) "s")))
    (is (str/includes? wf-timeout (str wf/default-timeout-ms)))
    (is (str/includes? wf-timeout (str wf/max-timeout-ms)))
    (is (not (str/includes? wf-timeout "600000"))
        "run_workflow schema must not advertise stale 600000ms ceiling")))

(deftest other-tool-schemas-advertise-limits-and-ergonomics
  (let [bfs (tool-def "blood_file_search")
        jo (tool-def "job_output")
        ed (tool-def "edit_file")
        re (tool-def "repl_eval")]
    (is (str/includes? (:description bfs) "1 MB"))
    (is (str/includes? (:description bfs) "limit + 1"))
    (is (str/includes? (:description jo) "last 64"))
    (is (str/includes? (:description ed) "clj_edit"))
    (is (str/includes? (:description ed) ":verify/ms"))
    (is (str/includes? (:description re) "never ns/ns"))))

(deftest hybrid-and-codemode-prompt-blocks-advertise-runtime-limits
  (doseq [mode [:hybrid :codemode]]
    (let [blk (wf-helpers/codemode-prompt-block {:tools/mode mode})]
      (is (string? blk))
      (is (str/includes? blk "300s"))
      (is (str/includes? blk "600s"))
      (is (str/includes? blk "120s"))
      (is (str/includes? blk "65%"))
      (is (str/includes? blk "1 MB"))))
  (is (nil? (wf-helpers/codemode-prompt-block {:tools/mode :classic}))))
