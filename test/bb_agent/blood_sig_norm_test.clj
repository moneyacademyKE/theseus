(ns bb-agent.blood-sig-norm-test
  "Parity between the native Blood claimed-actions mask and the Clojure
   reference `bb-agent.action-receipts/claimed-actions`, plus a 500-call
   benchmark of the FFI round trip."
  (:require [babashka.ffi :as ffi]
            [bb-agent.action-receipts :as ar]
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

;; ---------------------------------------------------------------------------
;; wave 16: `blood_sig_normalize` — native kernel vs Clojure reference
;; ---------------------------------------------------------------------------

(def norm-corpus
  [""
   "   "
   "Timeout ERROR"
   "5"
   "1 2 3 4 5"
   "line 442 of 999"
   "1a2"
   "x9y"
   "42.7"
   "123abc"
   "see HTTP://Example.com/a for info"
   "got https://x.io/p?q=1 mailed bob@corp.co now"
   "link https://"
   "http://"
   "user_name@x.com"
   "a.b%c+d-e@x.com"
   "a@b.cd"
   "a@b.c"
   "a@b.co.uk"
   "id abc123de-1234-5678-9abc-def012345678 end"
   "say \"hello\" now"
   "a 'x\ny' b"
   "x \"a\tby\" z"
   "it's fine"
   "no quote here"
   "/tmp/x.png"
   "/a/b,/c/d"
   "at /etc/hosts: boom"
   "/a//b"
   "/a/b/"
   "a/b/c"
   "addr 0xdeadbeef 42"
   "deadbeefdead"
   "deadbeef"
   "0xabcdef012345f"
   "abcdef012345f"
   "abcdef012345_x"
   "0x123456789"
   "0xdeadbeefg"
   "Error at /home/moe/x.clj:42\n  at foo$bar.invoke(x.clj:12)"
   "java.lang.RuntimeException: unable to mkdir /Users/moe/.local/lib 2026-01-01T00:00:00Z"
   "ERR refused https://api.example.com:8443/v2/items (c0ffee00-dead-beef-0123-456789abcdef) ops@corp.example in 250ms for \"retry budget\" after 3 tries at 0x00007fff3e2a"
   "\t\n  leading and trailing   \r  "])

(def ^:private trace
  (str/join "\n"
            ["Execution error (IOException) at java.nio.file.Files/newByteChannel (Files.java:3222)"
             "Unable to mkdir /Users/moe/.local/lib/libblood_sig_norm.dylib.new"
             "  at bb_agent.action_receipts$fn__6021.invokeStatic(action_receipts.clj:118)"
             "  at bb_agent.action-receipts/append-receipt invoke (action_receipts.clj:104)"
             "Caused by: java.nio.file.AccessDeniedException: /Users/moe/theseus/state/receipts/2026-01.jsonl"
             "request-id 9f8e7d6c-1234-5678-9abc-def012345678 elapsed 137ms"
             "https://status.internal.example/incidents/4421 payload 0x7ffeefbff5c1 bytes 1048576"
             "operator said 'ship it' to ops@corp.example and it@undomestcated.example.org"
             "  at clojure.core$eval.invokeStatic(core.clj:3857)"
             "  at babashka.main -main (main.clj:212)"]))

(deftest normalize-parity-with-the-clojure-reference
  (is (>= (count norm-corpus) 30) "parity corpus must stay at or above 30 cases")
  (doseq [s norm-corpus]
    (is (= (sig/normalize-native s) (ar/normalize-signature-text-clj s))
        (str "native normalizer drifted on: " (pr-str s))))
  (is (= (sig/normalize-native trace) (ar/normalize-signature-text-clj trace))
      "native normalizer drifted on the realistic multi-line stack trace"))

(deftest wired-normalizer-dispatches-to-native
  (is (string? (sig/normalize-native trace)) "library must export blood_sig_normalize")
  (doseq [s (conj norm-corpus trace)]
    (is (= (ar/normalize-signature-text s) (ar/normalize-signature-text-clj s))
        (str "wired entry point drifted on: " (pr-str s)))))

(deftest normalizer-is-idempotent-and-pii-free
  (let [one (ar/normalize-signature-text trace)
        two (ar/normalize-signature-text one)]
    (is (= one two) (str "normalization is not a fixed point: " one))
    (is (not (re-find #"ops@|9f8e7d6c|/Users/moe|status\.internal" one))
        (str "PII survived normalization: " one))))

(deftest non-ascii-abstains-and-falls-back
  (let [s "caf\u00e9 error 42 /tmp/x"]
    (is (= sig/unavailable (sig/normalize-native s))
        "non-ASCII input must abstain, never guess")
    (is (= (ar/normalize-signature-text s) (ar/normalize-signature-text-clj s))
        "wired entry point must fall back to the reference on abstention")))

(deftest capacity-16-overflow-and-grow-retry
  (let [s "1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18"
        expected (ar/normalize-signature-text-clj s)]
    (is (> (count expected) (count s)) "fixture must expand past its input length")
    (is (> (count expected) 16) "fixture must overflow a 16-byte buffer")
    (let [lib (ffi/load-library sig/default-lib)
          enter (ffi/cfn lib "blood_thread_enter" [] :int32)
          leave (ffi/cfn lib "blood_thread_leave" [] :void)
          nz (ffi/cfn lib "blood_sig_normalize"
                      [:pointer :uint64 :pointer :uint64] :uint64)
          ^bytes bs (.getBytes s "UTF-8")
          n (long (alength bs))]
      (is (zero? (enter)))
      (try
        (with-open [arena (ffi/confined-arena)]
          (let [in (ffi/alloc arena n)
                small (ffi/alloc arena 16)]
            (ffi/write-array in :byte bs)
            (let [rc (long (nz in n small 16))]
              (is (= (count expected) rc)
                  "overflow must still report the exact needed length")
              (is (> rc 16))
              (let [big (ffi/alloc arena rc)]
                (is (= rc (long (nz in n big rc))))
                (is (= expected (String. (ffi/read-array big :byte (int rc)) "UTF-8")))))))
        (finally (leave))))))

(deftest native-normalizer-shape-is-documented
  (is (pos? (sig/mask-native "I sent the file.")) "mask kernel still live")
  (is (= "<path>" (sig/normalize-native "/a/b/")))
  (is (= "<n>" (sig/normalize-native "5")))
  (is (= "" (sig/normalize-native "")))
  (is (= sig/unavailable (sig/normalize-native "x" {:lib "/nonexistent/x.dylib"}))))

(deftest benchmark-500-normalize-calls
  (let [n 500
        timed (fn [label f]
                (dotimes [_ 50] (f))
                (let [t0 (System/nanoTime)]
                  (dotimes [_ n] (f))
                  (let [us (/ (double (- (System/nanoTime) t0)) 1000.0)]
                    (println (format "[bench:%s] %d calls = %.1f us (%.3f us/call)"
                                     label n us (/ us n)))
                    us)))]
    (doseq [[label text] [["short" "Timeout ERROR: connection refused 42"]
                          ["trace" trace]]]
      (let [native (timed label #(sig/normalize-native text))
            clj (timed (str label "-clj") #(ar/normalize-signature-text-clj text))]
        (is (pos? native))
        (is (pos? clj))
        (println (format "[bench:%s] speedup %.2fx (native %.3f us/call vs clojure %.3f us/call)"
                         label (/ clj native) (/ native n) (/ clj n)))))))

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
