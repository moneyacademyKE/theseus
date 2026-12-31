(ns bb-agent.blood-marrow-wire-test
  "Tests for `bb blood:repl` -> `bloodunison marrow` delegation and legacy fallback."
  (:require [babashka.process :as p]
            [bb-agent.blood-marrow :as marrow]
            [bb-agent.test-support :as sup]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-bin-precedence-test
  (testing "(:bin opts) beats env vars and defaults"
    (is (= "/opt/custom/bloodunison"
           (marrow/resolve-bin {:bin "/opt/custom/bloodunison"}
                               {"BLOOD_MARROW_BIN" "/env/marrow"
                                "BLOODUNISON_BIN" "/env/unison"}))))
  (testing "$BLOOD_MARROW_BIN beats $BLOODUNISON_BIN"
    (is (= "/env/marrow"
           (marrow/resolve-bin {}
                               {"BLOOD_MARROW_BIN" "/env/marrow"
                                "BLOODUNISON_BIN" "/env/unison"}))))
  (testing "$BLOODUNISON_BIN is used when $BLOOD_MARROW_BIN is absent or blank"
    (is (= "/env/unison"
           (marrow/resolve-bin {}
                               {"BLOOD_MARROW_BIN" "   "
                                "BLOODUNISON_BIN" "/env/unison"}))))
  (testing "default-bin points at ~/.local/bin/bloodunison"
    (is (str/ends-with? (marrow/default-bin) "/.local/bin/bloodunison"))))

(deftest delegate-argv-shapes-test
  (is (= ["/bin/bu" "marrow"] (marrow/delegate-argv "/bin/bu" [])))
  (is (= ["/bin/bu" "marrow"] (marrow/delegate-argv "/bin/bu" ["--"])))
  (is (= ["/bin/bu" "marrow" "--version"] (marrow/delegate-argv "/bin/bu" ["--version"])))
  (is (= ["/bin/bu" "marrow" "--help"] (marrow/delegate-argv "/bin/bu" ["--help"])))
  (is (= ["/bin/bu" "marrow" "--json" "-e" "1 + 2"]
         (marrow/delegate-argv "/bin/bu" ["--json" "-e" "1 + 2"])))
  (is (= ["/bin/bu" "marrow" "-e" "1 + 2"] (marrow/delegate-argv "/bin/bu" ["-e" "1 + 2"])))
  (is (= ["/bin/bu" "marrow" "-e" "1 + 2"] (marrow/delegate-argv "/bin/bu" ["1 + 2"])))
  (is (= ["/bin/bu" "marrow" "-e" "1 + 2"] (marrow/delegate-argv "/bin/bu" ["--" "1" "+" "2"]))))

(deftest legacy-override-and-should-delegate-test
  (is (false? (marrow/legacy-override? {})))
  (is (false? (marrow/legacy-override? {"BLOOD_REPL_LEGACY" "  "})))
  (is (true? (marrow/legacy-override? {"BLOOD_REPL_LEGACY" "1"})))
  (is (true? (marrow/legacy-override? {"BLOOD_REPL_HISTORY" "/tmp/h"})))
  (is (true? (marrow/legacy-override? {"BLOOD_REPL_SESSION" "/tmp/s"})))
  (is (true? (marrow/should-delegate? {:bin "/bin/sh"} {})))
  (is (false? (marrow/should-delegate? {:bin "/bin/sh"} {"BLOOD_REPL_LEGACY" "1"})))
  (is (false? (marrow/should-delegate? {:bin "/bin/sh"} {"BLOOD_REPL_HISTORY" "/tmp/h"})))
  (is (false? (marrow/should-delegate? {:bin "/bin/sh"} {"BLOOD_REPL_SESSION" "/tmp/s"})))
  (is (false? (marrow/should-delegate? {:bin "/nonexistent/bloodunison"} {}))))

(deftest bb-edn-blood-repl-wiring-test
  (let [src (slurp "bb.edn")]
    (is (str/includes? src "[bb-agent.blood-marrow :as marrow]"))
    (is (str/includes? src "(marrow/should-delegate?)"))
    (is (str/includes? src "(marrow/exec! args)"))
    (is (not (str/includes? src "bb-agent.bloodbender")))))

(deftest bb-blood-repl-delegates-live-when-bloodunison-installed-test
  (sup/live (marrow/available?)
    (testing "`bb blood:repl` delegates to `bloodunison marrow` on stdin"
      (let [r (p/shell {:in "1 + 2\n" :out :string :err :string :continue true}
                       "bb" "blood:repl")]
        (is (= 0 (:exit r)))
        (is (str/includes? (:out r) "marrow>"))
        (is (str/includes? (:out r) "3"))))))
