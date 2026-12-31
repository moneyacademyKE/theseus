(ns bb-agent.blood-aci-test
  (:require [bb-agent.aci :as aci]
            [bb-agent.blood-aci :as blood-aci]
            [bb-agent.test-support :as sup]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-lib-precedence-test
  (is (= "/custom/libblood_aci.dylib"
         (blood-aci/resolve-lib {:lib "/custom/libblood_aci.dylib"}
                                {"BLOOD_ACI_LIB" "/env/libblood_aci.dylib"})))
  (is (= "/env/libblood_aci.dylib"
         (blood-aci/resolve-lib {} {"BLOOD_ACI_LIB" "/env/libblood_aci.dylib"})))
  (is (= blood-aci/default-lib
         (blood-aci/resolve-lib {} {})))
  (is (= blood-aci/default-lib
         (blood-aci/resolve-lib {:lib "   "} {"BLOOD_ACI_LIB" ""})))
  (is (false? (blood-aci/available? {:lib "/nonexistent/libblood_aci.dylib"}))))

(deftest graceful-fallback-when-lib-missing-test
  (is (nil? (blood-aci/strip-ansi "\u001b[31mred\u001b[0m"
                                  {:lib "/nonexistent/libblood_aci.dylib"})))
  (is (nil? (blood-aci/clean-noise "a\na\na"
                                   {:lib "/nonexistent/libblood_aci.dylib"})))
  (with-redefs [blood-aci/available? (constantly false)]
    (is (= "red" (aci/strip-ansi "\u001b[31mred\u001b[0m")))
    (is (= "a\n... (repeated 3x)" (aci/clean-noise "a\na\na\n")))))

(def ^:private b64-79 (apply str (repeat 79 "A")))
(def ^:private b64-80 (apply str (repeat 80 "A")))
(def ^:private b64-84 (str (apply str (repeat 82 "a")) "+/"))

(def ^:private parity-corpus
  [;; Empty & clean strings (no trailing newline)
   ""
   "Normal clean output with no ANSI, CR, base64, or repeats."
   "line 1\nline 2\nline 3"
   "line 1\nline 1\nline 2\nline 2"
   ;; Trailing newlines & blank lines
   "\n"
   "\n\n"
   "\r\n"
   "a\n"
   "a\n\n"
   "a\r\nb\r\n"
   "\na\n"
   "x\n\n\n\ny"
   "   \n   \n   \n   \nx"
   ;; ANSI OSC (BEL and ST), CSI (colors/cursor/private/intermediate), C0/DEL
   "\u001b[31mFAIL\u001b[0m foo"
   "\u001b[?25lhidden\u001b[?25h"
   "\u001b[1;32mgreen\u001b[0m\tkept-tab\rkept-cr\nkept-nl"
   "\u001b]0;Window Title\u0007after-bel"
   "\u001b]8;;https://example.com\u001b\\link\u001b]8;;\u001b\\"
   "\u001b]52;c;dGVzdA==\u0007clipboard"
   "\u001b]unterminated\u001b[31mred\u001b[0m"
   "\u001b\u001b]title\u0007[31mnested\u001b[0m"
   "\u001b[0 !pintermediate"
   "\u001b[incomplete"
   "null\u0000bel\u0007bs\u0008vt\u000bff\u000cso\u000eus\u001fdel\u007fend"
   ;; Carriage-return progress bars & edge cases
   "Downloading 10%\rDownloading 50%\rDownloading 100%"
   "a\rb\r   "
   "   \r   "
   "\r"
   "a\n\r"
   "\n\r"
   "x\n   \r   \ny"
   "a\n\n   \r   "
   "a\r\nb\r\r\nc"
   "a\n\n\r\n"
   ;; Base64 blobs (data URI + bare + boundary lengths + padding)
   (str "short=" b64-79 "==")
   (str "exact=" b64-80)
   (str "pad1=" b64-80 "=")
   (str "pad2=" b64-80 "==")
   (str "pad3=" b64-80 "===")
   (str "data:image/png;base64," b64-84 "==")
   (str "data:;base64," b64-80)
   (str "data:a\nb;base64," b64-80)
   (str "data:a data:b;base64," b64-80)
   (str "data:a; data:b;base64," b64-80)
   (str "hellodata:image/png;base64," b64-80 "==")
   (str "data:image/png;base64," b64-79)
   ;; RLE repeated lines (3+ non-blank collapsed, blank NOT collapsed, base64->RLE interaction)
   "dup\ndup"
   "dup\ndup\ndup"
   "dup\ndup\ndup\ndup\nother\nother\nother"
   "a\n\n\n\n\nb"
   " \n \n \n \nz"
   (str b64-80 "\n" b64-84 "\n" "data:image/png;base64," b64-80 "==")
   ;; Combined full pipeline
   (str "\u001b[31mFAIL\u001b[0m foo\n"
        "Downloading 10%\rDownloading 50%\rDownloading 100%\n"
        "line A\nline A\nline A\nline A\n"
        "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==\n")
   ;; Unicode / UTF-8
   "\u001b[32mこんにちは\u001b[0m 🚀\r進捗 100% 🎉\n日本語\n日本語\n日本語"
   "日本語のみクリーンテキスト🎉"])

(deftest live-native-parity-and-edge-cases-test
  (sup/live (blood-aci/available?)
    (testing "nil and empty string handling"
      (is (nil? (blood-aci/strip-ansi nil)))
      (is (nil? (blood-aci/clean-noise nil)))
      (is (identical? "" (blood-aci/strip-ansi "")))
      (is (identical? "" (blood-aci/clean-noise ""))))

    (testing "clean strings return identical reference (zero heap allocation)"
      (doseq [s ["Normal clean output with no ANSI or noise."
                 "line 1\nline 2\nline 3"
                 "日本語のみクリーンテキスト🎉"]]
        (is (identical? s (blood-aci/strip-ansi s))
            (str "strip-ansi should return identical ref: " s))
        (is (identical? s (blood-aci/clean-noise s))
            (str "clean-noise should return identical ref: " s))))

    (testing "100% byte-for-byte parity for strip-ansi and clean-noise"
      (doseq [sample parity-corpus]
        (is (= (aci/strip-ansi-clj sample) (blood-aci/strip-ansi sample))
            (str "strip-ansi parity mismatch for: " (pr-str sample)))
        (is (= (aci/clean-noise-clj sample) (blood-aci/clean-noise sample))
            (str "clean-noise parity mismatch for: " (pr-str sample)))))

    (testing "output buffer growth retry when RLE annotations expand >256 bytes"
      (let [expanding (str/join "\n"
                                (mapcat (fn [i]
                                          (let [s (str (char (+ 97 (mod i 26))) i)]
                                            [s s s]))
                                        (range 40)))
            expected (aci/clean-noise-clj expanding)
            actual (blood-aci/clean-noise expanding)]
        (is (= expected actual))
        (is (> (count actual) (+ (count expanding) 256)))))

    (testing "100 KB noisy log benchmark: native Blood FFI vs pure-Clojure"
      (let [noisy-block (str "\u001b[33mWARN\u001b[0m 2026-12-31T18:00:00Z worker=42 "
                             "step 10%\rstep 50%\rstep 100% done\n"
                             "\u001b]8;;https://example.com/trace\u0007trace\u001b]8;;\u0007 "
                             "payload=data:image/png;base64," b64-84 "==\n"
                             "retrying connection to upstream...\n"
                             "retrying connection to upstream...\n"
                             "retrying connection to upstream...\n"
                             "retrying connection to upstream...\n"
                             "2026-12-31T18:00:01Z INFO ok latency_ms=12\n")
            noisy-100k (apply str (repeat 320 noisy-block))
            clean-100k (str/join "\n"
                                 (map #(str "2026-12-31T18:00:00Z INFO req=" %
                                            " path=/api/v1/items status=200 latency_ms=12 payload={\"ok\":true}")
                                      (range 1100)))
            expected-noisy (aci/clean-noise-clj noisy-100k)
            actual-noisy (blood-aci/clean-noise noisy-100k)]
        (is (> (count noisy-100k) 100000))
        (is (> (count clean-100k) 100000))
        (is (= expected-noisy actual-noisy))
        (is (identical? clean-100k (blood-aci/clean-noise clean-100k)))
        ;; Warm up both paths
        (dotimes [_ 5]
          (blood-aci/clean-noise noisy-100k)
          (aci/clean-noise-clj noisy-100k))
        (let [iters 20
              t0 (System/nanoTime)
              _ (dotimes [_ iters] (blood-aci/clean-noise noisy-100k))
              ffi-noisy-ms (/ (- (System/nanoTime) t0) 1e6)
              t1 (System/nanoTime)
              _ (dotimes [_ iters] (aci/clean-noise-clj noisy-100k))
              clj-noisy-ms (/ (- (System/nanoTime) t1) 1e6)
              t2 (System/nanoTime)
              _ (dotimes [_ iters] (blood-aci/clean-noise clean-100k))
              ffi-clean-ms (/ (- (System/nanoTime) t2) 1e6)
              t3 (System/nanoTime)
              _ (dotimes [_ iters] (aci/clean-noise-clj clean-100k))
              clj-clean-ms (/ (- (System/nanoTime) t3) 1e6)]
          (println (format "blood_aci 100KB noisy (%dx): FFI=%.2fms (%.3fms/call) vs CLJ=%.2fms (%.3fms/call) -> %.2fx speedup"
                           iters ffi-noisy-ms (/ ffi-noisy-ms iters)
                           clj-noisy-ms (/ clj-noisy-ms iters)
                           (/ clj-noisy-ms (max 0.001 ffi-noisy-ms))))
          (println (format "blood_aci 100KB clean (%dx): FFI=%.2fms (%.3fms/call) vs CLJ=%.2fms (%.3fms/call) -> %.2fx speedup"
                           iters ffi-clean-ms (/ ffi-clean-ms iters)
                           clj-clean-ms (/ clj-clean-ms iters)
                           (/ clj-clean-ms (max 0.001 ffi-clean-ms))))
          (is (pos? ffi-noisy-ms)))))))
