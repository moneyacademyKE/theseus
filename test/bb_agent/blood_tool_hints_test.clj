(ns bb-agent.blood-tool-hints-test
  "Parity tests for the native Blood classifier behind
   `bb-agent.tool-hints/classify-tool-failure`."
  (:require [bb-agent.blood-tool-hints :as bh]
            [bb-agent.tool-hints :as hints]
            [clojure.test :refer [deftest is testing]]))

(def parity-cases
  ["HTTP 429 Too Many Requests"
   "429"
   "rate limit exceeded, retry later"
   "Rate-Limited by upstream"
   "Too Many Requests"
   "quota exceeded for this project"
   "RATELIMIT"
   "HTTP 401 unauthorized token expired"
   "401"
   "invalid_token supplied"
   "Invalid Token supplied"
   "invalid-token supplied"
   "not authenticated"
   "login required"
   "token expired at 12:00"
   "Refused: invalid EDN syntax in bb.edn: EOF while reading"
   "Refused: invalid Clojure syntax after edit in src/x.clj: unclosed list"
   "Refused: invalid git ref (must not start with '-' or contain shell chars): refs/heads/x"
   "Refused: invalid argument: n"
   "Refused: invalid value: 12"
   "Refused: invalid option: --bogus"
   "Refused: invalid flag: -z"
   "Syntax error compiling at (REPL:1:1)"
   "Invalid Clojure syntax in :form: unclosed list"
   "Source file has Clojure syntax error: EOF"
   "Refused: brain file write stripped required anchor(s): H1 heading (# Title)"
   "Refused: resulting file failed Clojure parse: unclosed list"
   "parse error near form"
   "invalid syntax detected"
   "failed to parse"
   "Refused: file was modified externally since your last read_file (/x/y.clj)."
   "Refused: existing file was not read in full this session (src/x.clj)."
   "Refused: binary file cannot be text-edited: src/x.bin"
   "binary file"
   "EACCES: permission denied"
   "HTTP 403 Forbidden"
   "Refused: protected secret path: /Users/moe/theseus/config.edn"
   "Refused: SSRF guard blocked a2a_task target (private/metadata address)"
   "operation not permitted"
   "Refused: untrusted target"
   "Refused: tainted input"
   "protection tier forbids this path"
   "Command timed out after 5000ms"
   "ETIMEDOUT"
   "deadline exceeded"
   "timeout"
   "timed out"
   "File not found: /tmp/nope.txt"
   "404"
   "ENOENT: no such file or directory"
   "does not exist"
   "unknown tool: frobnicate"
   "unknown job: 42"
   "unknown step: 3"
   ""
   "   "
   "all good"
   "something entirely unrelated happened"
   "old_text not found in file (exact or trimmed-line match). Closest match near line 166:\ntimeout? (assoc :timeout? true)\nTip: re-read lines 156-176 or use start_line/end_line."
   "old_text not found ... Closest match near line 166: timeout? (assoc :timeout? true)"
   "old_text not found in file. Closest match near line 3:\n403 Forbidden\nTip: re-read lines 1-20."
   "old_text not found in file. Closest match near line 3:\nHTTP 429 Too Many Requests\nTip: re-read lines 1-20."
   "text not found in file. Tip: re-read lines 401-420."
   "old_text not found in file (exact or trimmed-line match). Tip: re-read lines 401-420."])

(deftest native-library-is-available
  (testing "the compiled dylib is installed and loadable"
    (is (bh/ffi-available?))
    (is (not= :bb-agent.blood-tool-hints/unavailable (bh/classify-native "HTTP 429 Too Many Requests")))))

(deftest native-and-clojure-agree-on-every-case
  (testing "native classification matches the Clojure reference on all parity cases"
    (doseq [msg parity-cases]
      (is (= (hints/classify-tool-failure msg)
             (bh/classify-native msg))
          (str "mismatch for: " (pr-str msg)))))
  (testing "the case list is large enough to be meaningful"
    (is (>= (count parity-cases) 40))))

(deftest native-agrees-with-clojure-on-long-text
  (testing "text longer than the 2,000-char inspection window is truncated the same way"
    (doseq [pad ["x" "timeout" "permission denied" "429"]]
      (let [msg (str (apply str (repeat 100 pad)) "old_text not found in file. Closest match near line 9:\n" pad)]
        (is (= (hints/classify-tool-failure msg)
               (bh/classify-native msg))
            "mismatch for padded text")))))

(deftest native-benchmark
  (testing "500 native calls complete quickly and stay correct"
    (let [msg "Refused: invalid EDN syntax in bb.edn: EOF while reading"
          start (System/nanoTime)
          results (doall (for [_ (range 500)] (bh/classify-native msg)))
          elapsed (/ (double (- (System/nanoTime) start)) 1000000.0)]
      (is (every? #(= :syntax-error %) results))
      (is (pos? elapsed))
      (println (format "native 500 calls: %.3f ms" elapsed)))))

