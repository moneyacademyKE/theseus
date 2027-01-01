(ns bb-agent.blood-prefetch-tokens-test
  "Parity gate for the native `blood_prefetch_tokens` cdylib against the pure
   Babashka token scanners in `bb-agent.prefetch`."
  (:require [bb-agent.blood-prefetch-tokens :as native]
            [bb-agent.prefetch :as prefetch]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private clj-tokens
  "Pure-Babashka reference door. Never consults the native library."
  #'bb-agent.prefetch/extract-prompt-tokens-clj)

(def ^:private wired-tokens
  "Production door: native FFI first, Clojure fallback on abstention."
  #'bb-agent.prefetch/extract-prompt-tokens)

(def ^:private parity-prompts
  "One representative prompt per token family, delimiter class, and boundary."
  ["Read src/bb_agent/prefetch.clj and test/bb_agent/ then bb-agent.prefetch/extract-prompt-paths SEC-TODO now"
   "http://x.com/a.clj and ../evil.clj fixme FIXME hack XXX"
   "config.edn, main.rs; Cargo.toml .github/workflows/ci.yaml"
   "TODO FIXME HACK XXX SEC-TODO PERF-TODO AVERYLONGPREFIX-TODO"
   "a.bb-agent.prefetch/x b/Bb_Agent.Foo/c"
   "no tokens here at all"
   ""
   "src/" "test/" "docs/GAP_ANALYSIS.md and AGENTS.md"
   "src/bb_agent/ src/bb_agent/tool/ scripts/deploy/"
   "x  src/a.clj  y"
   "src/a.clj src/a.clj"
   "trailing src/a.clj."
   "(src/a.clj) [test/b.clj] {src/c.clj} \"src/d.clj\" 'src/e.clj'"
   "src/a.clj, src/b.clj; src/c.clj! src/d.clj? src/e.clj:"
   "`src/a.clj` and 'src/b.clj' and (src/c.clj"
   "src/a.clj\ntest/b.clj\rdocs/c.md"
   "src//a.clj a/.b.clj ../x.clj ./y.clj"
   "1.clj 2.md a-b_c.cljc"
   "a.clj.blood src/a.blood"
   "src/a.CLJ src/a.cljx src/a.cljsrc/b.clj"
   "x.clj .clj"
   "src/a.clj#tail src/a.clj#tail.md"
   "bb-agent.blood-prefetch-tokens/extract-prompt-tokens"
   "ns foo.bar and foo.bar.baz and bb-agent.prefetch"
   "bb-agent/x foo.bar/x foo.bar-baz/quux a.b/c/d"
   "a.b/c/d/e foo.bar/baz!?"
   "src/a.clj#tag and foo.bar/baz+qux<>-!"
   "fix src/x.clj FIXME then test/y_test.clj TODO end HACK mid XXX tail"
   "TODOsrc/a.clj FIXMEsrc/b.clj"
   "A-TODO B-TODO C-TODO D-TODO E-TODO"
   "AAAAAAAA-TODO AAAAAAAAA-TODO X-TODO AB-TODO-CD"
   "TODO. !TODO \tFIXME   HACK  "
   "PERF-TODO;SEC-TODO:FIXME,HACK"
   "mark TODO and src/x.rs and scripts/deploy/ done"
   "perf-todo and bug-fixme are not markers"
   "TODO_x TODO-y TODOz"
   "src/bb_agent/prefetch.clj src/bb_agent/blood_prefetch_tokens.clj"
   "symbols: bb-agent.prefetch/extract-prompt-paths, bb-agent.code-graph/query"
   "https://example.com/x.clj http://a.b/c.md"])

(deftest clj-door-is-the-reference
  (is (map? (clj-tokens "src/a.clj TODO"))))

(deftest native-matches-reference-on-every-prompt
  (doseq [p parity-prompts]
    (let [want (clj-tokens p)
          got (native/extract-prompt-tokens p)]
      (is (map? got) (str "native abstained on: " (pr-str p)))
      (is (= want got) (str "parity mismatch on: " (pr-str p))))))

(deftest wired-door-matches-reference
  (doseq [p parity-prompts]
    (is (= (clj-tokens p) (wired-tokens p))
        (str "wired door diverged on: " (pr-str p)))))

(deftest markers-are-capped-at-four
  (let [p "SEC-TODO PERF-TODO FIXME HACK XXX A-TODO B-TODO"
        {:keys [markers]} (native/extract-prompt-tokens p)]
    (is (= 4 (count markers)))
    (is (= (:markers (clj-tokens p)) markers)))
  (is (= [] (:markers (native/extract-prompt-tokens "perf-todo bug-fixme")))))

(deftest non-ascii-abstains-cleanly
  (testing "non-ASCII bytes make the native door abstain, Clojure door serves"
    (is (= native/unavailable
           (native/extract-prompt-tokens "unicode café src/a.clj")))
    (is (= (clj-tokens "unicode café src/a.clj")
           (wired-tokens "unicode café src/a.clj")))
    (is (seq (:paths (wired-tokens "unicode café src/a.clj"))))))

(deftest capacity-triggers-grow-and-retry
  (testing "a 16-byte output buffer forces the grow-and-retry loop"
    (let [p "src/a.clj src/b.clj src/c.clj src/d.clj TODO FIXME"
          got (native/extract-prompt-tokens p {:capacity 16})]
      (is (map? got))
      (is (= (clj-tokens p) got)))))

(deftest missing-library-yields-unavailable
  (is (identical? native/unavailable
                  (native/extract-prompt-tokens "src/a.clj" {:lib "/nonexistent/lib.so"})))
  (is (false? (native/ffi-available? {:no-ffi? true}))))

(deftest ^:benchmark short-prompt-500-calls
  (let [p "Read src/bb_agent/prefetch.clj and bb-agent.prefetch/extract-prompt-paths SEC-TODO"
        n 500
        t0 (System/nanoTime)]
    (dotimes [_ n] (native/extract-prompt-tokens p))
    (let [native-ms (/ (- (System/nanoTime) t0) 1e6)
          t1 (System/nanoTime)]
      (dotimes [_ n] (clj-tokens p))
      (let [clj-ms (/ (- (System/nanoTime) t1) 1e6)]
        (is (pos? native-ms))
        (is (pos? clj-ms))
        (is (= (clj-tokens p) (native/extract-prompt-tokens p)))))))

(deftest ^:benchmark large-prompt-500-calls
  (let [p (str/join " " (repeat 40 (str/join " " parity-prompts)))
        n 500
        t0 (System/nanoTime)]
    (is (< 9000 (count p)) (str "expected a ~10KB prompt, got " (count p) " chars"))
    (dotimes [_ n] (native/extract-prompt-tokens p))
    (let [native-ms (/ (- (System/nanoTime) t0) 1e6)
          t1 (System/nanoTime)]
      (dotimes [_ n] (clj-tokens p))
      (let [clj-ms (/ (- (System/nanoTime) t1) 1e6)]
        (is (pos? native-ms))
        (is (pos? clj-ms))
        (is (= (clj-tokens p) (native/extract-prompt-tokens p)))))))
