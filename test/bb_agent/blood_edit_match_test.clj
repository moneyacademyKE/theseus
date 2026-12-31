(ns bb-agent.blood-edit-match-test
  (:require [bb-agent.blood-edit-match :as bem]
            [bb-agent.test-support :as sup]
            [bb-agent.tool.file-edit :as fe]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- clj-reference
  "Pure-Clojure reference matching `file-edit`'s `fuzzy-line-matches` + `nearest-line-hint`."
  [file-text needle-text]
  (let [file-lines (vec (str/split-lines file-text))
        needle-lines (vec (str/split-lines needle-text))
        hits (#'fe/fuzzy-line-matches file-lines needle-lines)
        nearest (when (empty? hits)
                  (:line (#'fe/nearest-line-hint file-lines needle-lines)))]
    {:hits hits :nearest-line nearest}))

(deftest resolve-lib-precedence-and-fallback-test
  (testing ":lib opt > env > default"
    (is (= "/opt/lib.dylib"
           (bem/resolve-lib {:lib "/opt/lib.dylib"} {bem/lib-env-var "/env/lib.dylib"})))
    (is (= "/env/lib.dylib"
           (bem/resolve-lib {} {bem/lib-env-var "/env/lib.dylib"})))
    (is (= bem/default-lib
           (bem/resolve-lib {} {}))))
  (testing ":no-ffi? or missing lib returns nil cleanly"
    (is (false? (bem/ffi-available? {:no-ffi? true})))
    (is (nil? (bem/fuzzy-match "a\nb\n" "a" {:no-ffi? true})))
    (is (nil? (bem/fuzzy-match "a\nb\n" "a" {:lib "/nonexistent/libblood_edit_match.dylib"})))))

(deftest ffi-parity-overflow-and-benchmark-test
  (sup/live (bem/ffi-available?)
    (let [core-src (slurp "src/bb_agent/core.clj")
          core-lines (vec (str/split-lines core-src))
          mid-idx (quot (count core-lines) 2)
          core-mid-block (->> (subvec core-lines mid-idx (min (count core-lines) (+ mid-idx 4)))
                              (map #(str "      " (str/trim %)))
                              (str/join "\n"))
          cases
          [["unique fuzzy hit with differing indentation"
            "(ns demo)\n  (defn foo [x]\n    (+ x 1))\n"
            "(defn foo [x]\n  (+ x 1))"]
           ["unique fuzzy hit with tabs and trailing spaces"
            "\talpha   \n\t\tbeta\t \n  gamma\n"
            "alpha\nbeta"]
           ["unique fuzzy hit at line 0"
            "  first-line\n  second-line\n  third-line\n"
            "first-line\nsecond-line"]
           ["unique fuzzy hit at end of file"
            "line-a\nline-b\n    line-c\n    line-d"
            "line-c\nline-d"]
           ["exact single-line hit"
            "one\ntwo\nthree\n"
            "two"]
           ["ambiguous multi-hit (2 occurrences)"
            "  alpha\n  beta\ngamma\n    alpha\n    beta\n"
            "alpha\nbeta"]
           ["ambiguous overlapping multi-hit (4 occurrences)"
            "x\nx\nx\nx\nx\n"
            "x\nx"]
           ["zero hits with nearest-line hint (high overlap)"
            "(ns app.core)\n(defn compute-total [items tax-rate]\n  (* items tax-rate))\n"
            "(defn compute-total [items discount]\n  (- items discount))"]
           ["zero hits at exact 0.4 threshold (2 of 5 tokens)"
            "alpha beta gamma\ndelta epsilon\n"
            "alpha beta one two three"]
           ["zero hits just below 0.4 threshold (1 of 3 tokens)"
            "alpha delta epsilon\n"
            "alpha beta gamma"]
           ["zero hits with zero shared tokens"
            "(ns app.core)\n(defn alpha [x] x)\n"
            "(defn completely different signature bar baz qux)"]
           ["tie-breaking picks first highest-scoring line"
            "foo bar baz\nfoo bar qux\nfoo bar zap\n"
            "foo bar nope"]
           ["case-insensitive token overlap"
            "  (defn- handle-http! [req/body ->res]\n    nil)\n"
            "  (DEFN- HANDLE-HTTP! [req/body other])"]
           ["punctuation token characters"
            "a/b c? d! e$ f* g+ h= i< j> k. l~ m: n-\n"
            "a/b c? d! e$ other-token"]
           ["single-character tokens ignored"
            "a b c d e\n"
            "a b c"]
           ["needle with leading blank lines uses first non-blank anchor"
            "one\ntwo\n(defn target-fn [arg1 arg2]\n  (+ arg1 arg2))\n"
            "\n   \n(defn target-fn [arg1 arg3]\n  (- arg1 arg3))"]
           ["CRLF file and CRLF needle"
            "  line1\r\n  line2\r\n  line3\r\n"
            "line1\r\nline2\r\n"]
           ["CRLF file and LF needle"
            "  line1\r\n  line2\r\n\r\n"
            "line1\nline2"]
           ["trailing blank lines and trailing newlines dropped"
            "alpha\nbeta\n\n\n"
            "alpha\nbeta\n\n"]
           ["empty file and empty needle"
            ""
            ""]
           ["newline-only needle"
            "a\nb\n"
            "\n"]
           ["whitespace-only needle"
            "a\nb\n"
            "   \n\t  "]
           ["needle longer than file"
            "only-one-line\n"
            "only-one-line\nsecond-line"]
           ["real core.clj unique fuzzy hit"
            core-src
            core-mid-block]
           ["real core.clj zero-hit with nearest-line hint"
            core-src
            "(defn run-agent-loop-nonexistent [cfg state prompt-msg]\n  nil)"]
           ["real core.clj zero-hit below 0.4 threshold"
            core-src
            "zzzz_unmatched_token_1 yyyy_unmatched_token_2 xxxx_unmatched_token_3"]]]
      (testing "exact parity across 26 cases including core.clj"
        (doseq [[label ftext ntext] cases]
          (is (= (clj-reference ftext ntext)
                 (bem/fuzzy-match ftext ntext))
              (str "parity mismatch on: " label))))
      (testing "overflow grow-and-retry (:capacity 16)"
        (let [many-hits (str/join "\n" (repeat 40 "dup-line"))
              expected (clj-reference many-hits "dup-line")
              got (bem/fuzzy-match many-hits "dup-line" {:capacity 16})]
          (is (= 40 (count (:hits got))))
          (is (= expected got))))
      (testing "benchmark FFI vs Clojure on src/bb_agent/core.clj"
        (let [miss-needle "(defn run-agent-loop-nonexistent [cfg state prompt-msg]\n  nil)"
              iters 10
              _ (bem/fuzzy-match core-src core-mid-block)
              _ (bem/fuzzy-match core-src miss-needle)
              t0 (System/nanoTime)
              _ (dotimes [_ iters]
                  (bem/fuzzy-match core-src core-mid-block)
                  (bem/fuzzy-match core-src miss-needle))
              ffi-ms (/ (- (System/nanoTime) t0) 1e6)
              t1 (System/nanoTime)
              _ (dotimes [_ iters]
                  (clj-reference core-src core-mid-block)
                  (clj-reference core-src miss-needle))
              clj-ms (/ (- (System/nanoTime) t1) 1e6)
              speedup (/ clj-ms (max 0.001 ffi-ms))]
          (println (format "blood_edit_match core.clj (%d lines, %d iters x 2 ops): FFI=%.2fms (%.3fms/op) vs CLJ=%.2fms (%.3fms/op) -> %.2fx speedup"
                           (count core-lines) iters ffi-ms (/ ffi-ms (* 2 iters))
                           clj-ms (/ clj-ms (* 2 iters)) speedup))
          (is (> speedup 1.5)))))))
