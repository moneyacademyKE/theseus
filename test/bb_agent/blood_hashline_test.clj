(ns bb-agent.blood-hashline-test
  (:require [bb-agent.blood-hashline :as bhl]
            [bb-agent.hashline :as hl]
            [bb-agent.test-support :as sup]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-lib-precedence-and-fallback-test
  (testing ":lib opt > env > default"
    (is (= "/opt/lib.dylib"
           (bhl/resolve-lib {:lib "/opt/lib.dylib"} {bhl/lib-env-var "/env/lib.dylib"})))
    (is (= "/env/lib.dylib"
           (bhl/resolve-lib {} {bhl/lib-env-var "/env/lib.dylib"})))
    (is (= bhl/default-lib
           (bhl/resolve-lib {} {}))))
  (testing ":no-ffi? or missing lib returns nil cleanly"
    (is (false? (bhl/ffi-available? {:no-ffi? true})))
    (is (nil? (bhl/annotate-lines "abc" 1 {:no-ffi? true})))
    (is (nil? (bhl/annotate-lines "abc" 1 {:lib "/nonexistent/libblood_hashline.dylib"})))))

(deftest ffi-parity-overflow-and-benchmark-test
  (sup/live (bhl/ffi-available?)
    (let [cases [["" 1]
                 ["\n" 1]
                 ["\r\n\r\n" 1]
                 ["abc" 1]
                 ["  abc  \n" 1]
                 ["abc\r\n\r\n" 10]
                 ["\nabc" 1]
                 ["   " 0]
                 ["abc\ndef\n" 5]
                 ["aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" 1]
                 ["abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq" 1]
                 ["0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef" 1]
                 ["abcdefghbcdefghicdefghijdefghijkefghijklfghijklmghijklmnhijklmnoijklmnopjklmnopqklmnopqrlmnopqrsmnopqrstnopqrstu" 1]
                 ["(ns foo)\n  (defn bar [x]\n    (+ x 1))\n" 42]
                 ["héllo wörld 🚀\n  café — résumé\n" 7]]]
      (testing "exact byte-for-byte parity on synthetic cases"
        (doseq [[txt start-ln] cases]
          (is (= (hl/annotate-lines-clj txt start-ln)
                 (bhl/annotate-lines txt start-ln))
              (str "mismatch for start-line=" start-ln " len=" (count txt)))))
      (testing "overflow grow-and-retry (:capacity 16)"
        (let [sample "alpha\nbeta\ngamma\ndelta\nepsilon\n"]
          (is (= (hl/annotate-lines-clj sample 1)
                 (bhl/annotate-lines sample 1 {:capacity 16})))))
      (testing "exact parity and speedup on src/bb_agent/core.clj"
        (let [core-src (slurp "src/bb_agent/core.clj")
              clj-out (hl/annotate-lines-clj core-src 1)
              ffi-out (bhl/annotate-lines core-src 1)]
          (is (= clj-out ffi-out))
          (dotimes [_ 2]
            (bhl/annotate-lines core-src 1)
            (hl/annotate-lines-clj core-src 1))
          (let [iters 5
                time-batch (fn [f]
                             (let [t0 (System/nanoTime)]
                               (dotimes [_ iters] (f))
                               (/ (- (System/nanoTime) t0) 1e6)))
                ;; best-of-3 per side: one timed batch is sensitive to scheduler
                ;; noise and to a cold dylib page-in, which made this gate flaky
                ;; under the full suite while byte-for-byte parity held.
                ;; The parity assertions above are untouched.
                ffi-ms (apply min (repeatedly 3 (fn [] (time-batch (fn [] (bhl/annotate-lines core-src 1))))))
                clj-ms (apply min (repeatedly 3 (fn [] (time-batch (fn [] (hl/annotate-lines-clj core-src 1))))))
                speedup (/ clj-ms (max 0.001 ffi-ms))]
            (println (format "blood_hashline core.clj (%dx): FFI=%.2fms (%.3fms/call) vs CLJ=%.2fms (%.3fms/call) -> %.2fx speedup"
                             iters ffi-ms (/ ffi-ms iters) clj-ms (/ clj-ms iters) speedup))
            (is (> speedup 2.0))))))))
