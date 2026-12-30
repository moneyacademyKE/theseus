(ns bb-agent.guards-and-traps-test
  (:require [bb-agent.core :as core]
            [bb-agent.workflow-helpers :as wf-helpers]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest both-mode-prompt-blocks-advertise-guards-and-traps
  (doseq [mode [:hybrid :codemode]]
    (testing (str "mode " mode)
      (let [blk (wf-helpers/codemode-prompt-block {:tools/mode mode})]
        (doseq [needle [":codemode-lock" ":mode-fence" ":shell-batch-gate"
                        ":repl-gate" "sh-many" "edit-many" "t/read-file"
                        "`discover_tools` cannot unlock" "denial is a receipt"]]
          (is (str/includes? blk needle)
              (str "missing " needle " in " mode " prompt block"))))))
  (is (nil? (wf-helpers/codemode-prompt-block {:tools/mode :classic}))))

(deftest recon-guard-advice-matches-active-mode
  (doseq [consumed [3 6 10]]
    (let [msg (core/recon-paralysis-nudge consumed "fix the seam" [{:tool/name "shell"}])]
      (is (str/includes? msg "edit-many"))
      (is (str/includes? msg "t/edit-file"))
      (is (str/includes? msg "Do not write scratch scripts to `/tmp`"))))) 

(deftest prompt-block-warns-tmp-path-trap
  (doseq [mode [:hybrid :codemode]]
    (let [blk (wf-helpers/codemode-prompt-block {:tools/mode mode})]
      (is (str/includes? blk "t/write-file"))
      (is (str/includes? blk "`/tmp` is denied as an unsafe path")))))
