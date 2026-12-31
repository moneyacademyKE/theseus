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

(deftest resolve-lib-precedence-test
  (is (= "/opt/custom.dylib"
         (bsl/resolve-lib {:lib "/opt/custom.dylib"} {bsl/lib-env-var "/opt/env.dylib"})))
  (is (= "/opt/env.dylib"
         (bsl/resolve-lib {:lib "  "} {bsl/lib-env-var "/opt/env.dylib"})))
  (is (= bsl/default-lib
         (bsl/resolve-lib {} {bsl/lib-env-var "  "}))))

(deftest available-test
  (is (false? (bsl/available? {:bin "/nonexistent/blood-shell-lexer"})))
  (is (boolean? (bsl/available?)))
  (is (false? (bsl/ffi-available? {:lib "/nonexistent/libblood_shell_lexer.dylib"})))
  (is (boolean? (bsl/ffi-available?))))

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

(deftest live-ffi-parity-and-latency-test
  (live (and (bsl/ffi-available?) (bsl/available?))
    (let [cases ["cat log.txt | grep ERROR && wc -l || echo 0; sleep 1 &"
                 "grep warn < in.log >> out.log 2>&1"
                 "echo 'a | b' \"hello \\\"world\\\"\" foo\\ bar"
                 "echo $(whoami) | tee out.txt"
                 "echo '$(whoami)' '`date`'"
                 "echo 'unterminated"]]
      (testing "FFI transport active and exact parity with CLI binary"
        (doseq [cmd cases]
          (let [ffi-r (bsl/lex! cmd)
                cli-r (bsl/lex! cmd {:lib "/nonexistent/libblood_shell_lexer.dylib"})]
            (is (:ok? ffi-r))
            (is (= :blood (:engine ffi-r)))
            (is (= :ffi (:transport ffi-r)))
            (is (:ok? cli-r))
            (is (= :blood (:engine cli-r)))
            (is (= :cli (:transport cli-r)))
            (is (= (:data cli-r) (:data ffi-r))
                (str "FFI/CLI parity mismatch for: " cmd)))))
      (testing "FFI buffer growth retry on small initial capacity"
        (let [cmd (first cases)
              r (bsl/lex! cmd {:capacity 16})
              cli-r (bsl/lex! cmd {:lib "/nonexistent/libblood_shell_lexer.dylib"})]
          (is (:ok? r))
          (is (= :ffi (:transport r)))
          (is (= (:data cli-r) (:data r)))))
      (testing "FFI parity with Babashka fallback on core flags"
        (let [cmd "cat a.txt | grep foo > out.txt"
              ffi-r (bsl/lex! cmd)
              bb-r (bsl/lex! cmd {:bin "/nonexistent/bsl"})]
          (is (= :babashka (:engine bb-r)))
          (doseq [k [:segment_count :has_pipe :has_redirect :has_subshell :has_background :unterminated_quote]]
            (is (= (get-in bb-r [:data k]) (get-in ffi-r [:data k]))
                (str "FFI/Babashka flag mismatch on " k)))))
      (testing "100x FFI calls latency"
        (let [cmd "cat log.txt | grep ERROR && wc -l > out.txt 2>&1"
              _ (bsl/lex! cmd)
              t0 (System/nanoTime)
              _ (dotimes [_ 100]
                  (let [r (bsl/lex! cmd)]
                    (assert (and (:ok? r) (= :ffi (:transport r))))))
              elapsed-ms (/ (- (System/nanoTime) t0) 1e6)]
          (is (< elapsed-ms 5000.0)
              (str "100x FFI calls unexpectedly slow: " elapsed-ms " ms")))))))
