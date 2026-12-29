(ns bb-agent.blood-shell-lexer-test
  (:require [bb-agent.test-support :refer [live]]
            [bb-agent.blood-shell-lexer :as bsl]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-bin-precedence-test
  (is (= "/opt/custom"
         (bsl/resolve-bin {:bin "/opt/custom"} {bsl/bin-env-var "/opt/env"})))
  (is (= "/opt/env"
         (bsl/resolve-bin {:bin "  "} {bsl/bin-env-var "/opt/env"})))
  (is (= (bsl/default-bin)
         (bsl/resolve-bin {} {bsl/bin-env-var "  "}))))

(deftest available-test
  (is (false? (bsl/available? {:bin "/nonexistent/blood-shell-lexer"})))
  (is (boolean? (bsl/available?))))

(deftest no-fallback-returns-binary-missing-test
  (let [r (bsl/lex! "echo hello" {:bin "/nonexistent/bsl" :no-fallback? true})]
    (is (false? (:ok? r)))
    (is (= :blood (:engine r)))
    (is (= :binary-missing (:error r)))
    (is (str/includes? (bsl/format-summary r) "failed"))))

(deftest fallback-path-works-when-binary-missing-test
  (let [r (bsl/lex! "cat a.txt | grep foo > out.txt" {:bin "/nonexistent/bsl"})]
    (is (:ok? r))
    (is (= :babashka (:engine r)))
    (is (= 2 (get-in r [:data :segment_count])))
    (is (true? (get-in r [:data :has_pipe])))
    (is (true? (get-in r [:data :has_redirect])))
    (is (false? (get-in r [:data :has_subshell])))
    (is (false? (get-in r [:data :unterminated_quote])))
    (is (str/includes? (bsl/format-summary r) "[babashka]"))))

(deftest native-lex-simple-command-test
  (live (bsl/available?)
    (let [r (bsl/lex! "ls -la /tmp")]
      (is (:ok? r))
      (is (= :blood (:engine r)))
      (is (= 1 (get-in r [:data :segment_count])))
      (is (= "ls" (get-in r [:data :segments 0 :cmd])))
      (is (= ["ls" "-la" "/tmp"] (get-in r [:data :segments 0 :argv])))
      (is (false? (get-in r [:data :has_pipe])))
      (is (false? (get-in r [:data :has_redirect])))
      (is (false? (get-in r [:data :has_subshell])))
      (is (false? (get-in r [:data :has_background])))
      (is (false? (get-in r [:data :unterminated_quote])))
      (is (str/includes? (bsl/format-summary r) "[blood]")))))

(deftest native-lex-pipelines-and-chains-test
  (live (bsl/available?)
    (let [r (bsl/lex! "cat log.txt | grep ERROR && wc -l || echo 0; sleep 1 &")]
      (is (:ok? r))
      (is (= 5 (get-in r [:data :segment_count])))
      (is (= ["cat" "grep" "wc" "echo" "sleep"]
             (mapv :cmd (get-in r [:data :segments]))))
      (is (true? (get-in r [:data :has_pipe])))
      (is (true? (get-in r [:data :has_background]))))))

(deftest native-lex-quotes-and-escapes-test
  (live (bsl/available?)
    (let [r (bsl/lex! "echo 'a | b' \"hello \\\"world\\\"\" foo\\ bar")]
      (is (:ok? r))
      (is (= 1 (get-in r [:data :segment_count])))
      (is (false? (get-in r [:data :has_pipe])))
      (is (= ["echo" "a | b" "hello \"world\"" "foo bar"]
             (get-in r [:data :segments 0 :argv])))
      (is (false? (get-in r [:data :unterminated_quote]))))))

(deftest native-lex-redirects-test
  (live (bsl/available?)
    (let [r (bsl/lex! "grep warn < in.log >> out.log 2>&1")]
      (is (:ok? r))
      (is (true? (get-in r [:data :has_redirect])))
      (is (false? (get-in r [:data :has_background])))
      (is (= ["grep" "warn"] (get-in r [:data :segments 0 :argv])))
      (is (= ["in.log" "out.log" "2>&1"] (get-in r [:data :segments 0 :redirects]))))))

(deftest native-lex-subshells-test
  (live (bsl/available?)
    (testing "$(...) subshell"
      (let [r (bsl/lex! "echo $(whoami)")]
        (is (:ok? r))
        (is (true? (get-in r [:data :has_subshell])))))
    (testing "backtick subshell"
      (let [r (bsl/lex! "echo `uname -a`")]
        (is (:ok? r))
        (is (true? (get-in r [:data :has_subshell])))))
    (testing "single-quoted subshell syntax is literal"
      (let [r (bsl/lex! "echo '$(whoami)' '`date`'")]
        (is (:ok? r))
        (is (false? (get-in r [:data :has_subshell])))))))

(deftest native-lex-unterminated-quotes-test
  (live (bsl/available?)
    (doseq [cmd ["echo 'unterminated"
                 "echo \"unterminated"
                 "echo `unterminated"
                 "echo trailing\\"]]
      (let [r (bsl/lex! cmd)]
        (is (:ok? r) (str "expected ok receipt for: " cmd))
        (is (true? (get-in r [:data :unterminated_quote]))
            (str "expected unterminated_quote for: " cmd))))))
