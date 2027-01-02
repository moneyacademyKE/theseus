(ns bb-agent.blood-clj-delims-test
  "Parity, FFI, fallback, routing, and latency tests for the native Blood
   `blood-clj-delims` Clojure delimiter scanner."
  (:require [babashka.process :as p]
            [bb-agent.blood-clj-delims :as bcd]
            [bb-agent.clj-delims :as cd]
            [bb-agent.test-support :refer [live]]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-bin-and-lib-precedence-test
  (testing "CLI binary resolution precedence"
    (is (= "/opt/custom"
           (bcd/resolve-bin {:bin "/opt/custom"} {bcd/bin-env-var "/opt/env"})))
    (is (= "/opt/env"
           (bcd/resolve-bin {:bin "  "} {bcd/bin-env-var "/opt/env"})))
    (is (= (bcd/default-bin)
           (bcd/resolve-bin {} {bcd/bin-env-var "  "})))
    (let [info (bcd/resolve-info {:bin "/opt/custom"} {})]
      (is (= :opt (:source info)))
      (is (true? (:overridden? info)))))
  (testing "FFI shared library resolution precedence"
    (is (= "/opt/custom.dylib"
           (bcd/resolve-lib {:lib "/opt/custom.dylib"} {bcd/lib-env-var "/opt/env.dylib"})))
    (is (= "/opt/env.dylib"
           (bcd/resolve-lib {:lib "  "} {bcd/lib-env-var "/opt/env.dylib"})))
    (is (= bcd/default-lib
           (bcd/resolve-lib {} {bcd/lib-env-var "  "})))))

(deftest available-and-fallback-test
  (is (false? (bcd/available? {:bin "/nonexistent/blood-clj-delims"})))
  (is (boolean? (bcd/available?)))
  (is (false? (bcd/ffi-available? {:lib "/nonexistent/libblood_clj_delims.dylib"})))
  (is (boolean? (bcd/ffi-available?)))
  (is (nil? (bcd/diagnose-delimiters "(+ 1 2)" {:bin "/nonexistent/blood-clj-delims"})))
  (is (nil? (bcd/diagnose-delimiters "(+ 1 2)" {:lib "/nonexistent/libblood_clj_delims.dylib"
                                                :bin "/nonexistent/blood-clj-delims"})))
  (let [big (str (apply str (repeat 21000 " ")) "(+ 1 2))")]
    (with-redefs [bcd/ffi-available? (constantly false)
                  bcd/available? (constantly true)
                  bcd/diagnose-delimiters (constantly nil)]
      (let [r (cd/diagnose-delimiters big)]
        (is (false? (:ok? r)))
        (is (= :extra-close (:kind r)))
        (is (= \) (:delim r)))))))

(deftest routing-threshold-test
  (let [small "(defn f [x] (+ x 1))"
        large (str (apply str (repeat 20000 " ")) "(defn f [x] (+ x 1))")]
    (testing "CLI-only regime preserves 20 KB fast-path threshold"
      (let [calls (atom 0)]
        (with-redefs [bcd/ffi-available? (constantly false)
                      bcd/available? (constantly true)
                      bcd/diagnose-delimiters (fn [_] (swap! calls inc) {:ok? true})]
          (is (= {:ok? true} (cd/diagnose-delimiters small)))
          (is (= 0 @calls) "small sources (< 20,000 chars) must stay in-proc Babashka without FFI")
          (is (= {:ok? true} (cd/diagnose-delimiters large)))
          (is (= 1 @calls) "large sources (>= 20,000 chars) must delegate to blood-clj-delims"))))
    (testing "FFI regime bypasses 20 KB threshold for all non-empty inputs"
      (let [calls (atom 0)]
        (with-redefs [bcd/ffi-available? (constantly true)
                      bcd/available? (constantly false)
                      bcd/diagnose-delimiters (fn [_] (swap! calls inc) {:ok? true})]
          (is (= {:ok? true} (cd/diagnose-delimiters "")))
          (is (= 0 @calls) "empty input stays in-proc Babashka")
          (is (= {:ok? true} (cd/diagnose-delimiters small)))
          (is (= 1 @calls) "small non-empty source delegates directly to in-process FFI")
          (is (= {:ok? true} (cd/diagnose-delimiters large)))
          (is (= 2 @calls) "large source delegates directly to in-process FFI"))))))

(def ^:private parity-cases
  [["empty" ""]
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
   ["two-extra-closes-one-line" "(def a 1)))"]
   ["two-extra-closes-two-lines" "(def a 1)))\n(def b 2))"]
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
   ["utf8-in-comment-then-error" ";; em-dash — arrow →\n(def x \"—\" [1 2})"]])

(deftest exhaustive-ffi-parity-oracle-test
  (live (bcd/ffi-available?)
    (doseq [[label src] parity-cases]
      (testing (str "ffi/" label)
        (let [expected (cd/diagnose-delimiters-bb src)
              actual (bcd/diagnose-delimiters src)]
          (is (= expected actual)
              (str "FFI parity mismatch for " label
                   "\nexpected: " (pr-str expected)
                   "\nactual:   " (pr-str actual))))))
    (testing "FFI buffer growth retry when initial capacity is smaller than JSON"
      (let [src "(defn f [x] (+ x 1])"
            expected (cd/diagnose-delimiters-bb src)
            actual (bcd/diagnose-delimiters src {:capacity 4})]
        (is (= expected actual))))))

(deftest exhaustive-cli-parity-oracle-test
  (live (bcd/available?)
    (doseq [[label src] parity-cases]
      (testing (str "cli/" label)
        (let [expected (cd/diagnose-delimiters-bb src)
              actual (bcd/diagnose-delimiters src {:no-ffi? true})]
          (is (= expected actual)
              (str "CLI parity mismatch for " label
                   "\nexpected: " (pr-str expected)
                   "\nactual:   " (pr-str actual))))))))

(deftest real-core-clj-parity-test
  (live (bcd/ffi-available?)
    (let [src (slurp "src/bb_agent/core.clj")]
      (is (>= (count src) cd/fast-path-min-chars)
          "core.clj should exceed the 20,000 char fast-path threshold")
      (testing "unmodified core.clj (> 20 KB)"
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

(deftest ffi-names-every-fault-test
  (live (bcd/ffi-available?)
    (testing "the in-process FFI seam names every imbalance in one pass"
      (let [src "(def a 1))\n(def b 2))"
            d (cd/diagnose-delimiters src)]
        (is (false? (:ok? d)))
        (is (= :extra-close (:kind d)))
        (is (= 1 (:line d)))
        (is (= 10 (:col d)))
        (is (= 2 (count (:faults d)))
            (str "expected both faults, got: " (pr-str (:faults d))))
        (is (= [[1 10] [2 10]] (mapv (juxt :line :col) (:faults d)))
            "faults must arrive in source order")))))

(deftest cli-json-faults-array-test
  (live (bcd/available?)
    (testing "two-fault input: the full --json payload parses and names both imbalances in source order"
      (let [src "(def a 1)))"
            proc (p/process {:in src :out :string :err :string}
                            (bcd/resolve-bin {}) "--json" "-")
            res (deref proc 15000 ::timeout)
            m (json/parse-string (str/trim (:out res)) true)]
        (is (not= ::timeout res) "the CLI must answer inside the timeout")
        (is (= 2 (count (:faults m))) "both imbalances must be named in one pass")
        (is (= ["extra-close" "extra-close"] (mapv :kind (:faults m))))
        (is (= [1 1] (mapv :line (:faults m))) "faults must arrive in source order")
        (is (= [10 11] (mapv :col (:faults m))))
        (is (= 2 (:count m)))
        (is (= "extra-close" (:kind m)) "the first fault is still spliced at the top level")
        (is (= 1 (:line m)))
        (is (= 10 (:col m)))))
    (testing "single-fault input carries no faults key"
      (let [src "(def a 1))"
            proc (p/process {:in src :out :string :err :string}
                            (bcd/resolve-bin {}) "--json" "-")
            res (deref proc 15000 ::timeout)
            m (json/parse-string (str/trim (:out res)) true)]
        (is (not (contains? m :faults)))
        (is (not (contains? m :count)))))))

(deftest ffi-latency-benchmark-test
  (live (bcd/ffi-available?)
    (let [sample "(ns demo)\n(defn f [x]\n  (let [y \"—→…🚀\" z {:a [1 2 3]}]\n    (+ x 1)))\n"
          ;; Warm up library load + JIT
          _ (dotimes [_ 5] (bcd/diagnose-delimiters sample))
          iters 100
          t0 (System/nanoTime)]
      (dotimes [_ iters]
        (is (= {:ok? true} (bcd/diagnose-delimiters sample))))
      (let [elapsed-ms (/ (- (System/nanoTime) t0) 1e6)
            ms-per-call (/ elapsed-ms iters)]
        (is (< ms-per-call 10.0)
            (format "Expected in-process FFI < 10 ms/call, got %.3f ms/call (total %.2f ms for %d calls)"
                    ms-per-call elapsed-ms iters))))))
