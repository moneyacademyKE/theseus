(ns bb-agent.blood-clj-delims-test
  "Parity, fallback, and fast-path threshold tests for the native Blood
   `blood-clj-delims` Clojure delimiter scanner."
  (:require [bb-agent.blood-clj-delims :as bcd]
            [bb-agent.clj-delims :as cd]
            [bb-agent.test-support :refer [live]]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-bin-precedence-test
  (is (= "/opt/custom"
         (bcd/resolve-bin {:bin "/opt/custom"} {bcd/bin-env-var "/opt/env"})))
  (is (= "/opt/env"
         (bcd/resolve-bin {:bin "  "} {bcd/bin-env-var "/opt/env"})))
  (is (= (bcd/default-bin)
         (bcd/resolve-bin {} {bcd/bin-env-var "  "})))
  (let [info (bcd/resolve-info {:bin "/opt/custom"} {})]
    (is (= :opt (:source info)))
    (is (true? (:overridden? info)))))

(deftest available-and-fallback-test
  (is (false? (bcd/available? {:bin "/nonexistent/blood-clj-delims"})))
  (is (boolean? (bcd/available?)))
  (is (nil? (bcd/diagnose-delimiters "(+ 1 2)" {:bin "/nonexistent/blood-clj-delims"})))
  (let [big (str (apply str (repeat 21000 " ")) "(+ 1 2))")]
    (with-redefs [bcd/available? (constantly true)
                  bcd/diagnose-delimiters (constantly nil)]
      (let [r (cd/diagnose-delimiters big)]
        (is (false? (:ok? r)))
        (is (= :extra-close (:kind r)))
        (is (= \) (:delim r)))))))

(deftest fast-path-threshold-routing-test
  (let [calls (atom 0)
        small "(defn f [x] (+ x 1))"
        large (str (apply str (repeat 20000 " ")) "(defn f [x] (+ x 1))")]
    (with-redefs [bcd/available? (constantly true)
                  bcd/diagnose-delimiters (fn [_] (swap! calls inc) {:ok? true})]
      (is (= {:ok? true} (cd/diagnose-delimiters small)))
      (is (= 0 @calls) "small sources (< 20,000 chars) must stay in-proc Babashka")
      (is (= {:ok? true} (cd/diagnose-delimiters large)))
      (is (= 1 @calls) "large sources (>= 20,000 chars) must delegate to blood-clj-delims"))))

(deftest exhaustive-parity-oracle-test
  (live (bcd/available?)
    (let [cases [["empty" ""]
                 ["valid-complex"
                  "(ns demo)\n;; unmatched ) ] } \" \\ in comment\n(defn f [x]\n  (let [m {:a [1 2 3]\n           :s \"unmatched ( [ {\\\"\\\\\"}]\n    [\\( \\) \\[ \\] \\{ \\} \\\" \\; \\\\]))\n"]
                 ["unclosed-string-single-line" "(def s \"hello world)"]
                 ["unclosed-string-multiline" "(def s \"hello\nworld)"]
                 ["unclosed-string-escaped-quote" "(def s \"hello \\\"world)"]
                 ["unclosed-paren" "(defn f [x]\n  (let [y (+ x 1)]\n    y)"]
                 ["unclosed-bracket" "(def v [1 2 3)"]
                 ["unclosed-brace" "(def m {:a 1 :b 2"]
                 ["extra-close-paren" "(defn f [x]\n  (+ x 1)))"]
                 ["extra-close-bracket" "  ]"]
                 ["extra-close-brace" "(+ 1 2)}"]
                 ["mismatch-paren-bracket" "(defn f [x] (+ x 1])"]
                 ["mismatch-bracket-brace" "(def v [1 2})"]
                 ["mismatch-brace-paren" "(def m {:a 1))"]
                 ["escaped-quotes-and-backslashes" "(def s \"a\\\"b\\\\\\\"c\\\\\")"]
                 ["backslash-newline-in-string" "(def s \"a\\\nb\") )"]
                 ["char-literals-all" "(def cs [\\( \\) \\\" \\; \\\\ \\a])"]
                 ["char-literal-backslash-newline" "\\\n)"]
                 ["trailing-backslash-top-level" "(+ 1 2)\\"]
                 ["trailing-backslash-in-string" "(def s \"abc\\"]
                 ["comments-with-delims" ";; ( [ { ) ] }\n(+ 1 2) ; ) ] }\n"]
                 ["utf8-multibyte-col-parity" "(def x \"—→…🚀\"))"]
                 ["utf8-in-comment-then-error" ";; em-dash — arrow →\n(def x \"—\" [1 2})"]]]
      (doseq [[label src] cases]
        (testing label
          (let [expected (cd/diagnose-delimiters-bb src)
                actual (bcd/diagnose-delimiters src)]
            (is (= expected actual)
                (str "parity mismatch for " label
                     "\nexpected: " (pr-str expected)
                     "\nactual:   " (pr-str actual)))))))))

(deftest real-core-clj-parity-test
  (live (bcd/available?)
    (let [src (slurp "src/bb_agent/core.clj")]
      (is (>= (count src) cd/fast-path-min-chars)
          "core.clj should exceed the 20,000 char fast-path threshold")
      (testing "unmodified core.clj"
        (is (= (cd/diagnose-delimiters-bb src)
               (bcd/diagnose-delimiters src)))
        (is (= (cd/diagnose-delimiters-bb src)
               (cd/diagnose-delimiters src))))
      (testing "mutated core.clj with injected delimiter faults"
        (doseq [[label mutated] [["extra-close" (str src "\n)")]
                                 ["unclosed-paren" (str src "\n(defn broken [x]")]
                                 ["mismatch" (str src "\n(defn broken [x})")]
                                 ["unclosed-string" (str src "\n(def s \"unterminated")]]]
          (testing label
            (is (= (cd/diagnose-delimiters-bb mutated)
                   (bcd/diagnose-delimiters mutated)))))))))
