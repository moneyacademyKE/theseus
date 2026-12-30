(ns bb-agent.guards-and-traps-test
  (:require [bb-agent.core :as core]
            [bb-agent.tool.path :as tpath]
            [bb-agent.workflow-helpers :as wf-helpers]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest both-mode-prompt-blocks-advertise-guards-and-traps
  (doseq [mode [:hybrid :codemode]]
    (testing (str "mode " mode)
      (let [blk (wf-helpers/codemode-prompt-block {:tools/mode mode})]
        (doseq [needle [":codemode-lock" ":mode-fence" ":shell-batch-gate"
                        ":repl-gate" "sh-many" "edit-many" "t/read-file"
                        "`discover_tools` cannot unlock" "denial is a receipt"
                        ":args" "edit_file" "sh-argv" "bb-cmd" "git-cmd"
                        "Workflow parse failed" "sandbox denies direct"]]
          (is (str/includes? blk needle)
              (str "missing " needle " in " mode " prompt block"))))))
  (is (nil? (wf-helpers/codemode-prompt-block {:tools/mode :classic}))))

(deftest recon-guard-advice-matches-active-mode
  (doseq [consumed [3 6 10]]
    (let [msg (core/recon-paralysis-nudge consumed "fix the seam" [{:tool/name "shell"}])]
      (is (str/includes? msg "edit-many"))
      (is (str/includes? msg "t/edit-file"))
      (is (str/includes? msg "Do not write scratch scripts to `/tmp`"))))) 

(deftest missing-path-error-names-working-edit-shape
  (doseq [[tool f] [["edit_file" bb-agent.tool.path/checked-write-path]
                    ["read_file" tpath/checked-read-path]
                    ["write_file" tpath/checked-write-path]]]
    (let [msg (:error/message (f tool nil))]
      (is (str/starts-with? msg (str tool " requires :path")))
      (is (str/includes? msg ":path"))
      (if (= "edit_file" tool)
        (do (is (str/includes? msg ":files"))
            (is (str/includes? msg "edit-many")))
        (is (str/includes? msg "run_workflow"))))))

(deftest prompt-block-warns-tmp-path-trap
  (doseq [mode [:hybrid :codemode]]
    (let [blk (wf-helpers/codemode-prompt-block {:tools/mode mode})]
      (is (str/includes? blk "t/write-file"))
      (is (str/includes? blk "`/tmp` is denied as an unsafe path")))))
