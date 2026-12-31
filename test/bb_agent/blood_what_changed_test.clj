(ns bb-agent.blood-what-changed-test
  (:require [bb-agent.blood-what-changed :as bwc]
            [bb-agent.test-support :as sup]
            [bb-agent.what-changed :as wc]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-lib-precedence-and-fallback-test
  (testing ":lib opt > env > default"
    (is (= "/opt/lib.dylib"
           (bwc/resolve-lib {:lib "/opt/lib.dylib"} {bwc/lib-env-var "/env/lib.dylib"})))
    (is (= "/env/lib.dylib"
           (bwc/resolve-lib {} {bwc/lib-env-var "/env/lib.dylib"})))
    (is (= bwc/default-lib
           (bwc/resolve-lib {} {}))))
  (testing ":no-ffi? or missing lib returns nil cleanly"
    (is (false? (bwc/ffi-available? {:no-ffi? true})))
    (is (nil? (bwc/outline {:lines ["- hello"]} {:no-ffi? true})))
    (is (nil? (bwc/outline {:lines ["- hello"]} {:lib "/nonexistent/libblood_what_changed.dylib"})))))

(deftest ffi-changelog-parity-overflow-and-benchmark-test
  (sup/live (bwc/ffi-available?)
    (let [rels (wc/read-releases "CHANGELOG.md")]
      (is (pos? (count rels)) "CHANGELOG.md must have releases")
      (testing "exact byte-for-byte parity across EVERY release in CHANGELOG.md"
        (let [mismatches (atom [])]
          (doseq [r rels]
            (let [expected (wc/outline-clj r)
                  got (bwc/outline r)]
              (when (not= expected got)
                (swap! mismatches conj {:version (:version r)
                                        :expected expected
                                        :got got}))))
          (when (seq @mismatches)
            (doseq [m (take 3 @mismatches)]
              (println "MISMATCH" (:version m))
              (println "  EXP:" (pr-str (:expected m)))
              (println "  GOT:" (pr-str (:got m)))))
          (println (format "blood_what_changed full CHANGELOG.md parity: %d releases, mismatches=%d"
                           (count rels) (count @mismatches)))
          (is (zero? (count @mismatches)))))
      (testing "overflow grow-and-retry (:capacity 16)"
        (let [big (first (sort-by #(count (:lines %)) > rels))
              got (bwc/outline big {:capacity 16})]
          (is (= (wc/outline-clj big) got))))
      (testing "benchmark FFI vs Clojure across all releases in CHANGELOG.md"
        (let [iters 5
              _ (doseq [r rels] (bwc/outline r))
              _ (doseq [r rels] (wc/outline-clj r))
              t0 (System/nanoTime)
              _ (dotimes [_ iters]
                  (doseq [r rels] (bwc/outline r)))
              ffi-ms (/ (- (System/nanoTime) t0) 1e6)
              t1 (System/nanoTime)
              _ (dotimes [_ iters]
                  (doseq [r rels] (wc/outline-clj r)))
              clj-ms (/ (- (System/nanoTime) t1) 1e6)
              speedup (/ clj-ms (max 0.001 ffi-ms))]
          (println (format "blood_what_changed (%d releases x %d iters): FFI=%.2fms (%.2fms/pass) vs CLJ=%.2fms (%.2fms/pass) -> %.2fx speedup"
                           (count rels) iters ffi-ms (/ ffi-ms iters) clj-ms (/ clj-ms iters) speedup))
          (is (pos? speedup)))))))
