(ns bb-agent.blood-redact-test
  (:require [bb-agent.blood-redact :as blood-redact]
            [bb-agent.redact :as redact]
            [bb-agent.test-support :as sup]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-lib-precedence-test
  (is (= "/custom/libblood_redact.dylib"
         (blood-redact/resolve-lib {:lib "/custom/libblood_redact.dylib"}
                                   {"BLOOD_REDACT_LIB" "/env/libblood_redact.dylib"})))
  (is (= "/env/libblood_redact.dylib"
         (blood-redact/resolve-lib {} {"BLOOD_REDACT_LIB" "/env/libblood_redact.dylib"})))
  (is (= blood-redact/default-lib
         (blood-redact/resolve-lib {} {})))
  (is (= blood-redact/default-lib
         (blood-redact/resolve-lib {:lib "   "} {"BLOOD_REDACT_LIB" ""})))
  (is (false? (blood-redact/available? {:lib "/nonexistent/libblood_redact.dylib"}))))

(deftest graceful-fallback-when-lib-missing-test
  (is (nil? (blood-redact/redact-string "sk-abcdefgh1234"
                                        {:lib "/nonexistent/libblood_redact.dylib"})))
  (with-redefs [blood-redact/available? (constantly false)]
    (is (= "token=<REDACTED-SECRET>"
           (redact/redact-secrets "token=sk-abcdefgh1234")))))

(def ^:private parity-corpus
  [;; Empty & clean
   ""
   "Normal clean output with no credentials or secrets whatsoever."
   ;; False-positive anchors (must remain untouched)
   "ask-me-anything about basic usage and the bearer of good news"
   "1234567:AAshort_only_seven_digits_before_colon"
   "12345678:AAtoo_short_tail"
   "sk-1234567"
   "sk-_invalid_first_char_12345678"
   "mysk-a1234567890"
   "ghp_tooshort12345"
   "github_pat_tooshort12345"
   "xoxz-12345678901234"
   "xoxb-short123"
   "AKIA1234567890abcdef"
   "AIzaTooShort1234567890"
   "eyJonlytwosegs.abcdefghij"
   "-----BEGIN lowercase PRIVATE KEY-----"
   "Bearer short_token_123"
   "Basic shortbase64=="
   "myBearer abcdefghijklmnopqrstuvwx"
   "myBasic YWJjZGVmZ2hpamtsbW5vcA=="
   ;; Pattern 0: Telegram bot token
   "bot=12345678:AAabcdefghijklmnopqrst"
   "bot=1234567890:AAabcdefghijklmnopqrstuvwx_09-z!"
   "12345678:AAaaaaaaaaaaaaaaaaaa12345678:AAbbbbbbbbbbbbbbbbbbbb"
   ;; Pattern 1: sk- API keys + pr-str escape boundaries
   "sk-a1234567"
   "key=sk-proj-AbCdEf0123456789_xyz end"
   "line1\\nsk-a123456789 line2\\tsk-b123456789 line3\\rsk-c123456789"
   ;; Pattern 2: ghp_
   "ghp_AbCdEf0123456789wxyz"
   "prefix_ghp_AbCdEf0123456789wxyz1234_suffix"
   ;; Pattern 3: github_pat_
   "github_pat_AbCdEf0123456789wxyz_99"
   ;; Pattern 4: xox[baprs]-
   "xoxb-1234567890 xoxa-abcdefghij xoxp-0123-45678 xoxr-aaaa-bbbbb xoxs-zzzz-yyyyy_tail"
   ;; Pattern 5: AKIA (exact 16 chars after AKIA; trailing chars preserved)
   "AKIA0123456789ABCDEF"
   "AKIA0123456789ABCDEFEXTRA"
   ;; Pattern 6: AIza
   "AIza0123456789abcdefGHIJKLMNOP_-"
   ;; Pattern 7: eyJ JWT (including failed eyJ before real eyJ)
   "eyJabcdefghij.klmnopqrst.uvwxyz0123"
   "eyJshort.nope eyJ0123456789.abcdefghij.ABCDEFGHIJ-_"
   ;; Pattern 8: Private key headers
   (str "-----" "BEGIN PRIVATE KEY" "-----")
   (str "-----" "BEGIN RSA PRIVATE KEY" "-----")
   (str "-----" "BEGIN EC PRIVATE KEY" "----- mid -----" "BEGIN OPENSSH PRIVATE KEY" "-----")
   (str "-----" "BEGIN RSA PRIVATE KEY PRIVATE KEY" "-----")
   ;; Pattern 9: Bearer (case-insensitive, \s+, escape lookbehind)
   "Authorization: Bearer abcdefghijklmnopqrst0123._-"
   "bEaReR\t\nabcdefghijklmnopqrstuvwx"
   "\\nBearer abcdefghijklmnopqrstuvwx \\NBearer abcdefghijklmnopqrstuvwx"
   ;; Pattern 10: Basic (case-insensitive, \s+, escape lookbehind)
   "Authorization: Basic YWJjZGVmZ2hpamtsbW5vcA=="
   "bAsIc   QWxhZGRpbjpvcGVuIHNlc2FtZQ=="
   "\\tBasic YWJjZGVmZ2hpamtsbW5vcA=="
   ;; Pattern-ordering overlaps (MUST match sequential reduce order byte-for-byte!)
   "Bearer eyJabcdefghij.klmnopqrst.uvwxyz0123"
   "Bearer sk-abcdefgh12345678901234"
   "Bearer ghp_12345678901234567890"
   "Bearer aaaaaaaaaaaaaaaaaaaa_ghp_12345678901234567890"
   ;; Unicode / UTF-8 surrounding secrets
   "こんにちは sk-a123456789 🚀 Bearer abcdefghijklmnopqrstuvwx café"
   "日本語のみクリーンテキスト🎉"])

(deftest live-native-parity-and-edge-cases-test
  (sup/live (blood-redact/available?)
    (testing "nil and empty string handling"
      (is (nil? (blood-redact/redact-string nil)))
      (is (identical? "" (blood-redact/redact-string ""))))

    (testing "clean strings and false-positive anchors return identical reference"
      (doseq [s ["Normal clean output with no credentials."
                 "ask-me-anything about basic usage and bearer of good news"
                 "日本語のみクリーンテキスト🎉"]]
        (is (identical? s (blood-redact/redact-string s))
            (str "expected identical reference for clean string: " s))))

    (testing "100% byte-for-byte parity across all 11 patterns, boundaries, overlaps, and UTF-8"
      (doseq [sample parity-corpus]
        (let [expected (redact/redact-patterns-clj sample)
              actual (blood-redact/redact-string sample)]
          (is (= expected actual)
              (str "parity mismatch for input: " (pr-str sample))))))

    (testing "output buffer growth retry when many short sk- keys expand >256 bytes"
      (let [many-sk (str/join " " (repeat 100 "sk-a1234567"))
            expected (redact/redact-patterns-clj many-sk)
            actual (blood-redact/redact-string many-sk)]
        (is (= expected actual))
        (is (> (count actual) (+ (count many-sk) 256)))))

    (testing "100 KB tool output benchmark: native Blood FFI vs pure-Clojure regex"
      (let [chunk (str "2026-12-31T18:00:00Z INFO request_id=abc123 path=/api/v1/items status=200 "
                       "latency_ms=12 payload={\"ok\":true,\"items\":[1,2,3,4,5]}\n")
            base-100k (apply str (repeat 800 chunk))
            dirty-100k (str (subs base-100k 0 50000)
                            " auth=\"Bearer abcdefghijklmnopqrstuvwx012345\" "
                            " key=sk-proj-AbCdEf0123456789 "
                            " gh=ghp_AbCdEf0123456789wxyz1234 "
                            (subs base-100k 50000))
            expected-dirty (redact/redact-patterns-clj dirty-100k)
            actual-dirty (blood-redact/redact-string dirty-100k)]
        (is (> (count dirty-100k) 100000))
        (is (= expected-dirty actual-dirty))
        ;; Warm up both paths
        (dotimes [_ 5]
          (blood-redact/redact-string dirty-100k)
          (redact/redact-patterns-clj dirty-100k))
        (let [iters 30
              t0 (System/nanoTime)
              _ (dotimes [_ iters] (blood-redact/redact-string dirty-100k))
              ffi-dirty-ms (/ (- (System/nanoTime) t0) 1e6)
              t1 (System/nanoTime)
              _ (dotimes [_ iters] (redact/redact-patterns-clj dirty-100k))
              clj-dirty-ms (/ (- (System/nanoTime) t1) 1e6)
              t2 (System/nanoTime)
              _ (dotimes [_ iters] (blood-redact/redact-string base-100k))
              ffi-clean-ms (/ (- (System/nanoTime) t2) 1e6)
              t3 (System/nanoTime)
              _ (dotimes [_ iters] (redact/redact-patterns-clj base-100k))
              clj-clean-ms (/ (- (System/nanoTime) t3) 1e6)]
          (println (format "blood_redact 100KB dirty (%dx): FFI=%.2fms (%.3fms/call) vs CLJ=%.2fms (%.3fms/call) -> %.2fx speedup"
                           iters ffi-dirty-ms (/ ffi-dirty-ms iters)
                           clj-dirty-ms (/ clj-dirty-ms iters)
                           (/ clj-dirty-ms (max 0.001 ffi-dirty-ms))))
          (println (format "blood_redact 100KB clean (%dx): FFI=%.2fms (%.3fms/call) vs CLJ=%.2fms (%.3fms/call) -> %.2fx"
                           iters ffi-clean-ms (/ ffi-clean-ms iters)
                           clj-clean-ms (/ clj-clean-ms iters)
                           (/ clj-clean-ms (max 0.001 ffi-clean-ms))))
          (is (pos? ffi-dirty-ms)))))))
