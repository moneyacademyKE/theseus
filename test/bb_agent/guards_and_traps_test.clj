(ns bb-agent.guards-and-traps-test
  (:require [bb-agent.workflow-helpers :as wf-helpers]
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
