(ns bb-agent.blood-sig-norm-test
  "Parity between the native Blood claimed-actions mask and the Clojure
   reference `bb-agent.action-receipts/claimed-actions`, plus a 500-call
   benchmark of the FFI round trip."
  (:require [bb-agent.action-receipts :as ar]
            [bb-agent.blood-sig-norm :as sig]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private corpus
  [["I sent the file." [:send]]
   ["I've emailed them." [:send]]
   ["I have messaged the team." [:send]]
   ["and posted the update." [:send]]
   ["I uploaded the archive." [:send]]
   ["i notified the operator" [:send]]
   ["I wrote the module." [:file]]
   ["I've written the tests." [:file]]
   ["I saved the receipt." [:file]]
   ["I edited plan.clj." [:file]]
   ["I downloaded the dylib." [:file]]
   ["I created and updated the ledger." [:file]]
   ["I deleted the stub." [:file]]
   ["I wrote the notes and sent the mail." [:send :file]]
   ["I sent the mail and wrote the notes." [:send :file]]
   ["I did not send it." []]
   ["I haven't saved anything." []]
   ["I couldn't upload it." []]
   ["I can't post that." []]
   ["I won't email them." []]
   ["I was unable to write it." []]
   ["I did not send it. I wrote the file." [:file]]
   ["the file was sent" []]
   ["sent the file" []]
   ["" []]
   ["I sending nothing" []]
   ["```\nI sent the file.\n```" []]
   ["done.\n```\nI wrote it.\n```\nI sent it." [:send]]
   ["```I wrote it.```I sent it." [:send]]
   ["ok. I sent it." [:send]]
   ["ok\n I sent it." [:send]]
   ["I unsent it." []]
   ["andrew sent it" []]
   ["I sentinel the thing" []]
   ["All four gates green. I committed and pushed the fix." []]
   ["Nobody asked, but I uploaded the deck." [:send]]
   ["I never wrote it." []]
   ["I sent it, and I also saved the log." [:send]]
   ["She sent it." []]
   ["I saved the receipt. I sent the mail." [:send :file]]
   ["I deleted the stub and I posted the notes." [:send :file]]
   ["I will send it tomorrow." []]])

(deftest native-library-is-installed
  (is (true? (sig/ffi-available?)) "libblood_sig_norm.dylib must be installed")
  (is (not= sig/unavailable (sig/mask-native "I sent it."))))

(deftest parity-with-the-clojure-reference
  (testing "every corpus row matches the shipped reference exactly"
    (doseq [[reply expected] corpus]
      (is (= (ar/claimed-actions-clj reply) expected)
          (str "clojure reference drifted on: " (pr-str reply)))
      (is (= (sig/claimed-actions-native reply) expected)
          (str "native mask drifted on: " (pr-str reply)))))
  (testing "native and reference agree on every row"
    (doseq [[reply _] corpus]
      (is (= (sig/claimed-actions-native reply) (ar/claimed-actions-clj reply))
          (str "parity break on: " (pr-str reply))))))

(deftest wired-claimed-actions-dispatches-to-native
  (is (>= (count corpus) 40) "parity corpus must stay at or above 40 rows")
  (doseq [[reply _] corpus]
    (is (= (ar/claimed-actions reply) (ar/claimed-actions-clj reply))
        (str "wired entry point drifted on: " (str/replace reply "\n" "\\n")))))

(deftest fallback-shape-when-the-library-is-missing
  (is (= sig/unavailable (sig/mask-native "I sent it." {:lib "/nonexistent/libblood_sig_norm.dylib"})))
  (is (= sig/unavailable (sig/claimed-actions-native "I sent it." {:lib "/nonexistent/x.dylib"})))
  (is (false? (sig/ffi-available? {:lib "/nonexistent/x.dylib"}))))

(deftest resolve-lib-precedence
  (is (= "/opt/x.dylib" (sig/resolve-lib {:lib "/opt/x.dylib"} {"BLOOD_SIG_NORM_LIB" "/env/x.dylib"})))
  (is (= "/env/x.dylib" (sig/resolve-lib {} {"BLOOD_SIG_NORM_LIB" "/env/x.dylib"})))
  (is (= sig/default-lib (sig/resolve-lib {} {}))))

(deftest benchmark-500-calls
  (let [reply "All gates green. I committed and pushed the fix, and I sent the report."
        n 500
        _ (dotimes [_ 50] (sig/mask-native reply))
        t0 (System/nanoTime)
        _ (dotimes [_ n] (sig/mask-native reply))
        native-us (/ (double (- (System/nanoTime) t0)) 1000.0)
        t1 (System/nanoTime)
        _ (dotimes [_ n] (ar/claimed-actions-clj reply))
        clj-us (/ (double (- (System/nanoTime) t1)) 1000.0)]
    (println (format "[bench] %d native calls = %.1f us (%.2f us/call); clojure = %.1f us (%.2f us/call); speedup %.2fx"
                     n native-us (/ native-us n) clj-us (/ clj-us n) (/ clj-us native-us)))
    (is (pos? native-us))
    (is (pos? clj-us))))
