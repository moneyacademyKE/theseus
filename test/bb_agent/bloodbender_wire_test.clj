(ns bb-agent.bloodbender-wire-test
  "Tests for `bb blood:repl` -> `bloodbender` delegation and legacy fallback (ADR 0317)."
  (:require [bb-agent.test-support :refer [live]]
            [babashka.process :as p]
            [bb-agent.bloodbender :as bender]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest delegate-argv-shapes-test
  (is (= ["/bin/bbender"] (bender/delegate-argv "/bin/bbender" [])))
  (is (= ["/bin/bbender" "--version"] (bender/delegate-argv "/bin/bbender" ["--version"])))
  (is (= ["/bin/bbender" "-e" "1 + 2"] (bender/delegate-argv "/bin/bbender" ["-e" "1 + 2"])))
  (is (= ["/bin/bbender" "-e" "1 + 2"] (bender/delegate-argv "/bin/bbender" ["1 + 2"])))
  (is (= ["/bin/bbender" "-e" "1 + 2"] (bender/delegate-argv "/bin/bbender" ["--" "1" "+" "2"]))))

(deftest legacy-override-gates-delegation-test
  (is (false? (bender/legacy-override? {})))
  (is (true? (bender/legacy-override? {"BLOOD_REPL_LEGACY" "1"})))
  (is (true? (bender/legacy-override? {"BLOOD_REPL_HISTORY" "/tmp/h"})))
  (is (true? (bender/legacy-override? {"BLOOD_REPL_SESSION" "/tmp/s"})))
  (is (false? (bender/should-delegate? {:bin "/bin/sh"} {"BLOOD_REPL_LEGACY" "1"}))))

(deftest bb-blood-repl-delegates-live-when-bloodbender-installed-test
  (live (bender/available?)
    (testing "`bb blood:repl --version` delegates to bloodbender"
      (let [r (p/shell {:out :string :err :string :continue true} "bb" "blood:repl" "--version")]
        (is (= 0 (:exit r)))
        (is (str/includes? (:out r) "bloodbender"))))
    (testing "`bb blood:repl \"1 + 2\"` evaluates via bloodbender -e"
      (let [r (p/shell {:out :string :err :string :continue true} "bb" "blood:repl" "1 + 2")]
        (is (= 0 (:exit r)))
        (is (str/includes? (:out r) "3"))))))
