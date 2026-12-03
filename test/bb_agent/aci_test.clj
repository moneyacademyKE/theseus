(ns bb-agent.aci-test
  "Red/green TDD suite for v1.12.0 Semantic Tool Output Compression & ACI Ergonomics (32 features)."
  (:require [bb-agent.aci :as aci]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest ansi-cr-rle-and-base64-cleanup
  (let [dirty "\u001b[31mFAIL\u001b[0m foo\nDownloading 10%\rDownloading 50%\rDownloading 100%\nline A\nline A\nline A\nline A\ndata:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==\n"
        cleaned (aci/clean-noise dirty)]
    (is (not (str/includes? cleaned "\u001b")))
    (is (not (str/includes? cleaned "Downloading 10%")))
    (is (str/includes? cleaned "Downloading 100%"))
    (is (str/includes? cleaned "repeated 4x"))
    (is (str/includes? cleaned "base64 redacted"))))

(deftest test-runner-distillers-keep-failures-verbatim-and-collapse-passing-noise
  (testing "clojure.test distiller"
    (let [raw (str (apply str (map #(str "\nTesting bb-agent.suite-" % "\n") (range 1 15)))
                   "\nFAIL in (broken-fn) (test.clj:12)\nexpected: (= 1 2)\n  actual: (not (= 1 2))\n"
                   "\nRan 40 tests containing 120 assertions.\n1 failures, 0 errors.\n")
          res (aci/compress-tool-output raw {:kind :clojure-test})]
      (is (str/includes? (:output res) "FAIL in (broken-fn)"))
      (is (str/includes? (:output res) "Ran 40 tests"))
      (is (< (:compressed-chars res) (:orig-chars res)))))
  (testing "node TAP, pytest, cargo, go distillers"
    (let [tap "# Subtest: a\nok 1 - a\n# Subtest: b\nok 2 - b\nnot ok 3 - broken\n1..3\n# pass 2\n# fail 1\n"
          py "test_a.py::t1 PASSED\ntest_a.py::t2 PASSED\nFAILED test_a.py::t3 - AssertionError\n2 passed, 1 failed\n"
          cargo "test a ... ok\ntest b ... ok\ntest c ... FAILED\ntest result: FAILED. 2 passed; 1 failed;\n"
          go "=== RUN T1\n--- PASS: T1\n--- FAIL: T2\nFAIL\tpkg/foo\n"]
      (is (str/includes? (:output (aci/compress-tool-output tap {:kind :node-tap})) "not ok 3"))
      (is (str/includes? (:output (aci/compress-tool-output py {:kind :pytest})) "FAILED test_a.py::t3"))
      (is (str/includes? (:output (aci/compress-tool-output cargo {:kind :cargo-test})) "test c ... FAILED"))
      (is (str/includes? (:output (aci/compress-tool-output go {:kind :go-test})) "--- FAIL: T2")))))

(deftest compiler-stacktrace-diff-json-and-window-compressors
  (let [trace (str "java.lang.RuntimeException: boom\n"
                   (apply str (repeat 8 "\tat clojure.lang.RestFn.invoke(RestFn.java:421)\n"))
                   "\tat bb_agent.core$run_turn_BANG_.invoke(core.clj:100)\n")
        comp-trace (aci/dedupe-stack-trace trace)]
    (is (str/includes? comp-trace "bb_agent.core"))
    (is (str/includes? comp-trace "x8")))
  (let [big-json (str "{\"items\":[" (str/join "," (range 200)) "],\"status\":\"ok\"}")
        j-out (aci/compress-json big-json 140)]
    (is (<= (count j-out) 180))
    (is (str/includes? j-out "\"items\"")))
  (let [win (aci/view-window "l1\nl2\nl3\nl4\nl5\nl6" 2 4)]
    (is (str/includes? win "2 | l2"))
    (is (str/includes? win "4 | l4"))
    (is (str/includes? win "lines 2..4 of 6"))))

(deftest exit-code-recovery-hints-and-hard-ceiling
  (is (str/includes? (aci/diagnose-exit 127 "bash: foo: not found") "PATH"))
  (is (str/includes? (aci/diagnose-exit 137 "Killed") "memory"))
  (is (str/includes? (aci/diagnose-exit 1 "Error: listen EADDRINUSE :::8787") "port"))
  (let [giant (apply str (repeat 20000 "abcdef\n"))
        res (aci/compress-tool-output giant {:max-chars 500})]
    (is (<= (count (:output res)) 540))
    (is (pos? (:ratio res)))))
