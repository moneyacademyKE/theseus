(ns bb-agent.blood-progress-guard-test
  "Parity between libblood_progress_guard.dylib and the pure Clojure references
   in bb-agent.progress-guard, plus a 500-call benchmark of the FFI round trip."
  (:require [bb-agent.blood-progress-guard :as bpg]
            [bb-agent.progress-guard :as pg]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private refusal-re
  #"(?i)(denied|refus|not permitted|forbid|unsafe|gate|requir|missing|unchanged|not found|no match|invalid|unclosed|unbalanced|stale|changed since|too large)")
(def ^:private verify-re
  #"(?i)\b(test|lint|certify|chaos|verify|anti-slop|check|build|doctor|blood:(?:scan|brain|graph|bench|watch))\b")
(defn- sig-clj [s]
  (-> (str s) str/lower-case
      (str/replace #"[\"'`][^\"'`\n]{0,120}[\"'`]" "\"~\"")
      (str/replace #"[\w.\-]+(?:/[\w.\-]+)+" "<path>")
      (str/replace #"\bline\s+\d+" "line #")
      (str/replace #":\d+(?::\d+)?" ":#")
      (str/replace #"\b\d{3,}\b" "#")
      (str/replace #"\s+" " ")
      str/trim
      (str/replace #"(.{90}).*" "$1")))
(defn- refusal-clj? [s] (boolean (re-find refusal-re (str s))))
(defn- verify-clj? [s] (boolean (re-find verify-re (str s))))
(def ^:private missing-lib "/nonexistent/libblood_progress_guard.dylib")

(def ^:private long-quote
  (str "unclosed 'quote with " (apply str (repeat 200 "x")) " and \"end\""))

(def ^:private refusal-corpus
  ["denied" "DENIED" "permission denied" "access Denied" "refus" "refused" "refusal"
   "not permitted" "forbid" "forbidden" "unsafe" "gate" "delimiter gate"
   "requir" "required" "missing" "unchanged" "not found" "no match"
   "invalid" "unclosed" "unbalanced" "stale" "changed since" "too large"
   "ok" "accepted" "valid" "found" "matched" "closed" "balanced" "updated"
   "present" "safe" "permit" "gatekeeper" "no changes" ""])

(def ^:private verify-corpus
  ["bb test" "bb test:bb-agent" "TEST" "bb lint" "bb certify" "bb chaos"
   "bb verify" "bb anti-slop" "bb check" "bb build" "bb doctor"
   "blood:scan" "blood:brain x" "blood:graph" "blood:bench" "blood:watch"
   "BLOOD:SCAN" "bb blood:scan src" "bb test | tail" "bb lint; echo done"
   "contest" "latest" "testing" "linting" "building" "doctorx"
   "blood:scanner" "blood:grapher" "echo hi" "git status" ""])

(def ^:private sig-corpus
  ["" "   " "boom" "  trimmed  " "a\tb\nc\r  d"
   "see \"a\" and 'b' and `c`"
   "see \"a\nb"
   (str "quote \"" (apply str (repeat 130 "q")) "\" end")
   long-quote
   "path /Users/moe/x.clj and a/b/c/d.clj"
   "a/b/c/d/e" "line 442 of 999" "line 42" "line 442:7"
   "at foo.clj:42:7" "see src/bb_agent/x.clj:12 and foo.clj:7"
   "123 1234 12 999999" "small 42 and 99"
   (apply str (repeat 120 "a"))
   (apply str (repeat 30 "0123456789"))
   "Error at /Users/moe/x.clj:42\n  at foo$bar.invoke(x.clj:12)"
   "java.lang.RuntimeException: unable to mkdir /Users/moe/.local/lib 2026-01-01T00:00:00Z"])

(def ^:private stacktrace
  (str/join "\n"
            ["Execution error (IOException) at java.nio.file.Files/newByteChannel (Files.java:3222)"
             "Unable to mkdir /Users/moe/.local/lib/libblood_progress_guard.dylib.new"
             "  at bb_agent.progress_guard$fn__6021.invokeStatic(progress_guard.clj:118)"
             "Caused by: java.nio.file.AccessDeniedException: /Users/moe/theseus/state/receipts/2026-01.jsonl"
             "request-id 9f8e7d6c-1234-5678-9abc-def012345678 elapsed 137ms"
             "https://status.internal.example/incidents/4421 payload 0x7ffeefbff5c1 bytes 1048576"
             "operator said 'ship it' to ops@corp.example and it@undomestcated.example.org"
             "  at clojure.core$eval.invokeStatic(core.clj:3857)"
             "  at babashka.main -main (main.clj:212)"]))

(deftest native-library-is-installed
  (is (true? (bpg/ffi-available?)) "libblood_progress_guard.dylib must be installed")
  (is (= bpg/bit-refusal (bpg/classify-mask-native "denied")))
  (is (= bpg/bit-verify (bpg/classify-mask-native "bb test")))
  (is (string? (bpg/error-sig-native "boom"))))

(deftest resolve-lib-precedence
  (is (= "/opt/x.dylib" (bpg/resolve-lib {:lib "/opt/x.dylib"} {"BLOOD_PROGRESS_GUARD_LIB" "/env/x.dylib"})))
  (is (= "/env/x.dylib" (bpg/resolve-lib {} {"BLOOD_PROGRESS_GUARD_LIB" "/env/x.dylib"})))
  (is (= bpg/default-lib (bpg/resolve-lib {} {})))
  (is (true? (bpg/ffi-available? {:lib bpg/default-lib})))
  (is (false? (bpg/ffi-available? {:lib "/nonexistent/libblood_progress_guard.dylib"}))))

(deftest refusal-parity-with-the-clojure-reference
  (is (>= (count refusal-corpus) 35))
  (doseq [s refusal-corpus]
    (is (= (refusal-clj? s) (bpg/refusal-message-native? s))
        (str "refusal parity break on: " (pr-str s)))
    (is (= (refusal-clj? s) (pg/refusal-message? s))
        (str "wired refusal drift on: " (pr-str s)))
    (is (= (refusal-clj? s)
           (not (pg/edit-succeeded? {:status :error :error/message s})))
        (str "edit-succeeded? drift on: " (pr-str s)))))

(deftest verify-shell-cmd-parity-with-the-clojure-reference
  (is (>= (count verify-corpus) 30))
  (doseq [s verify-corpus]
    (is (= (verify-clj? s) (bpg/verify-shell-cmd-native? s))
        (str "verify parity break on: " (pr-str s)))
    (is (= (verify-clj? s) (pg/verify-shell-cmd? s))
        (str "wired verify drift on: " (pr-str s)))
    (is (= (if (verify-clj? s) 1000 0)
           (:last-progress-ms
            (:tracker
             (pg/observe-round (pg/new-tracker 0)
                               [{:tool/name "shell" :tool/args {:cmd s}}]
                               [{:tool/name "shell" :status :ok}]
                               {:now-ms 1000}))))
        (str "verification-passed? drift on: " (pr-str s)))))

(deftest error-signature-parity-with-the-clojure-reference
  (is (>= (count sig-corpus) 20))
  (doseq [s (conj sig-corpus stacktrace)]
    (is (= (str "tool|" (sig-clj s))
           (str "tool|" (bpg/error-sig-native s)))
        (str "native error-sig drift on: " (pr-str (subs s 0 (min 60 (count s))))))
    (is (= (pg/error-signature-clj "tool" s) (pg/error-signature "tool" s))
        (str "wired error-signature drift on: " (pr-str (subs s 0 (min 60 (count s))))))))

(deftest non-ascii-abstains-and-falls-back
  (doseq [s ["caf\u00e9 error 42" "caf\u00e9 denied" "caf\u00e9 test" "bad \u00e9"]]
    (is (= bpg/abstain (bpg/classify-mask-native s)))
    (is (= bpg/abstain (bpg/refusal-message-native? s)))
    (is (= bpg/abstain (bpg/verify-shell-cmd-native? s)))
    (is (= bpg/abstain (bpg/error-sig-native s)))
    (is (= (refusal-clj? s) (pg/refusal-message? s)))
    (is (= (verify-clj? s) (pg/verify-shell-cmd? s)))
    (is (= (pg/error-signature-clj "shell" s) (pg/error-signature "shell" s)))))

(deftest missing-library-falls-back
  ;; No env mutation: `System/setenv` is not a Babashka host method. Two honest
  ;; doors instead — an explicit `{:lib ...}` opt, and `with-redefs` on the
  ;; resolved default. Neither can hit the bindings cache, because a path that
  ;; is not a regular file is never handed to `load-bindings!`.
  (let [opts {:lib missing-lib}]
    (is (= bpg/unavailable (bpg/classify-mask-native "denied" opts)))
    (is (= bpg/unavailable (bpg/refusal-message-native? "denied" opts)))
    (is (= bpg/unavailable (bpg/verify-shell-cmd-native? "bb test" opts)))
    (is (= bpg/unavailable (bpg/error-sig-native "boom" opts)))
    (is (false? (bpg/ffi-available? opts)))
    (with-redefs [bpg/default-lib missing-lib]
      (is (= missing-lib (bpg/resolve-lib {} {})))
      (is (false? (bpg/ffi-available?)))
      (is (= bpg/unavailable (bpg/classify-mask-native "denied")))
      (is (= bpg/unavailable (bpg/refusal-message-native? "denied")))
      (is (= bpg/unavailable (bpg/verify-shell-cmd-native? "bb test")))
      (is (= bpg/unavailable (bpg/error-sig-native "boom")))
      (is (= (refusal-clj? "denied") (pg/refusal-message? "denied")))
      (is (= (verify-clj? "bb test") (pg/verify-shell-cmd? "bb test")))
      (is (= (pg/error-signature-clj "shell" "boom")
             (pg/error-signature "shell" "boom"))))
    (is (true? (bpg/ffi-available?)) "rebind unwound; the installed library is back")))

(deftest capacity-16-overflow-grow-retry
  (let [s "a long message with /Users/moe/foo.clj:42:7 and 12345 plus \"quoted\" stuff "
        expected (pg/error-signature-clj "tool" s)]
    (is (> (count expected) 16) "fixture must overflow a 16-byte buffer")
    (is (= expected (str "tool|" (bpg/error-sig-native s {:capacity 16}))))
    (is (= expected (str "tool|" (bpg/error-sig-native s))))))

(defn- bench-us
  "Microseconds for `n` calls of `f`, after a 50-call warmup."
  [f n]
  (dotimes [_ 50] (f))
  (let [t0 (System/nanoTime)]
    (dotimes [_ n] (f))
    (/ (double (- (System/nanoTime) t0)) 1000.0)))

(deftest benchmark-500-calls
  (let [n 500
        short-msg "tool|clj_edit|denied: gate refused"
        refusal-str (str "denied " (apply str (repeat 1000 "x")))
        shell-str (str "bb test " (apply str (repeat 1000 "y")))
        ;; Non-matching payloads: no marker anywhere, so both kernels must walk
        ;; every byte. Early-match strings only measure the regex short circuit.
        refusal-miss (str (apply str (repeat 1280 "z")) " and then some tail text")
        shell-miss (str (apply str (repeat 1240 "q")) " and then some tail text")
        cases [["error-sig-short"
                #(pg/error-signature-clj "tool" short-msg)
                #(bpg/error-sig-native short-msg)]
               ["error-sig-500B"
                #(pg/error-signature-clj "tool" stacktrace)
                #(bpg/error-sig-native stacktrace)]
               ["refusal-1KB"
                #(refusal-clj? refusal-str)
                #(bpg/refusal-message-native? refusal-str)]
               ["shell-1KB"
                #(verify-clj? shell-str)
                #(bpg/verify-shell-cmd-native? shell-str)]
               ["refusal-1.3KB-full-scan"
                #(refusal-clj? refusal-miss)
                #(bpg/refusal-message-native? refusal-miss)]
               ["shell-1.25KB-full-scan"
                #(verify-clj? shell-miss)
                #(bpg/verify-shell-cmd-native? shell-miss)]]]
    (doseq [[label clj-fn native-fn] cases]
      (let [clj-us (bench-us clj-fn n)
            native-us (bench-us native-fn n)
            speedup (/ clj-us native-us)]
        (println (format "[bench:%s] clj=%.1f us native=%.1f us speedup=%.2fx"
                         label clj-us native-us speedup))
        (is (pos? clj-us))
        (is (pos? native-us))))))
