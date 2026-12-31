(ns bb-agent.blood-brace-delims-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-brace-delims :as bbd]
            [bb-agent.test-support :as sup]
            [bb-agent.tool.file-edit :as file-edit]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-lib-precedence-test
  (is (= "BLOOD_BRACE_DELIMS_LIB" bbd/lib-env-var))
  (is (= "/custom/libblood_brace_delims.dylib"
         (bbd/resolve-lib {:lib "/custom/libblood_brace_delims.dylib"}
                          {"BLOOD_BRACE_DELIMS_LIB" "/env/libblood_brace_delims.dylib"})))
  (is (= "/env/libblood_brace_delims.dylib"
         (bbd/resolve-lib {} {"BLOOD_BRACE_DELIMS_LIB" "/env/libblood_brace_delims.dylib"})))
  (is (= bbd/default-lib
         (bbd/resolve-lib {} {})))
  (is (= bbd/default-lib
         (bbd/resolve-lib {:lib "   "} {"BLOOD_BRACE_DELIMS_LIB" ""})))
  (is (false? (bbd/ffi-available? {:lib "/nonexistent/libblood_brace_delims.dylib"}))))

(deftest graceful-fallback-when-lib-missing-test
  (is (nil? (bbd/delimiter-balance "fn main() {}"
                                   {:lib "/nonexistent/libblood_brace_delims.dylib"})))
  (with-redefs [bbd/ffi-available? (constantly false)]
    (is (= {:ok? true} (file-edit/delimiter-balance "fn main() { let x = [1, (2)]; }")))
    (is (= {:ok? false :unclosed \{ :line 1} (file-edit/delimiter-balance "fn main() {")))
    (is (= {:ok? false :unexpected \) :line 2} (file-edit/delimiter-balance "a\n)")))))

(def ^:private parity-corpus
  [;; Empty, nil, whitespace
   nil
   ""
   "   \t\r\n  \n"
   ;; Balanced code & nesting
   "fn main() { let x = [1, (2 + 3)]; }"
   "({[({[]})]})"
   "a / b * c"
   ;; Line comments
   "// unclosed ( [ {"
   "// unclosed ( [ {\nfn ok() {}"
   "fn ok() {} // trailing ) ] }"
   "// /* block start inside line comment\nfn ok() {}"
   "\"// not a comment\" (1)"
   ;; Block comments
   "/* unclosed ( [ { */ fn ok() {}"
   "/* line1 (\nline2 [\nline3 { */ fn ok() {}"
   "/* * / still comment ( */ fn ok() {}"
   "/* unclosed block comment ("
   "/* multiline\ncomment\n*/\n)"
   "\"/* not a block comment\" (1)"
   ;; Double-quoted strings & escapes
   "let s = \"\\\"([{\"; fn ok() {}"
   "let s = \"\\\\\"; fn ok() {}"
   "let s = \"a\\\nb\";\n)"
   "let s = \"line1\n(\nline3\";\nfn f() {\n  return 1;\n}"
   "let s = \"unclosed string with trailing backslash\\"
   "let s = \"single ' inside double (\"; fn ok() {}"
   ;; Single-quoted strings & escapes
   "let c = '\\'([{'; fn ok() {}"
   "let c = '\\\\'; fn ok() {}"
   "let c = 'a\\\nb';\n]"
   "let c = 'line1\n{\nline3';\n}"
   "let c = 'unclosed squote with trailing backslash\\"
   "let c = 'double \" inside single ['; fn ok() {}"
   ;; Unclosed delimiters
   "("
   "line1\nfn a() {\n  let v = (1 + 2\n"
   "[\n  {\n    (\n"
   "fn f() {\n  let x = [1, 2];\n"
   ;; Unexpected closing delimiters
   ")"
   "]"
   "}"
   "a\nb\n)"
   "({]}"
   "fn main() {\n  let x = [1, 2;\n}\n"
   ;; Unicode & multi-byte UTF-8
   "let msg = \"日本語🎉 café résumé (\"; fn ok() {}"
   "let esc = \"\\é\\🎉\";\nfn ok() {}"
   "// 日本語コメント (\n/* 絵文字 🎉 */\nlet x = \"café\";\n}"
   ;; Deep nesting: within stack fast-path & beyond 4096 spill threshold
   (str (apply str (repeat 500 "(")) (apply str (repeat 500 ")")))
   (str (apply str (repeat 500 "(")) (apply str (repeat 499 ")")))
   (str (apply str (repeat 4200 "{")) (apply str (repeat 4200 "}")))
   (str (apply str (repeat 4200 "{")) (apply str (repeat 4199 "}")))])

(def ^:private real-blood-files
  ["/Users/moe/blood-anti-slop/main.blood"
   "/Users/moe/blood-rsi-evidence/main.blood"
   "/Users/moe/blood-brace-delims/main.blood"])

(deftest live-native-parity-and-benchmark-test
  (sup/live (bbd/ffi-available?)
    (testing "100% parity across 40+ synthetic edge cases"
      (is (>= (count parity-corpus) 30))
      (doseq [sample parity-corpus]
        (let [expected (file-edit/delimiter-balance-clj sample)
              via-fe (file-edit/delimiter-balance sample)
              via-bbd (bbd/delimiter-balance sample)
              label (if (string? sample)
                      (pr-str (subs sample 0 (min 80 (count sample))))
                      (pr-str sample))]
          (is (= expected via-fe) (str "file-edit/delimiter-balance mismatch for: " label))
          (is (= expected via-bbd) (str "blood-brace-delims/delimiter-balance mismatch for: " label)))))

    (testing "100% parity on real .blood files (balanced + mutated unbalanced)"
      (doseq [p real-blood-files
              :when (fs/regular-file? p)]
        (let [src (slurp p)
              unclosed (str src "\nfn broken() {\n")
              unexpected (str src "\n}\n")]
          (is (= (file-edit/delimiter-balance-clj src) (file-edit/delimiter-balance src))
              (str "real file mismatch: " p))
          (is (= (file-edit/delimiter-balance-clj unclosed) (file-edit/delimiter-balance unclosed))
              (str "mutated unclosed mismatch: " p))
          (is (= (file-edit/delimiter-balance-clj unexpected) (file-edit/delimiter-balance unexpected))
              (str "mutated unexpected mismatch: " p)))))

    (testing "Benchmark on ~30KB real .blood file: native Blood FFI vs pure-Clojure"
      (let [bench-path (first (filter fs/regular-file? real-blood-files))]
        (is (some? bench-path))
        (let [src (slurp bench-path)
              bytes-len (alength (.getBytes src "UTF-8"))]
          (is (> bytes-len 25000))
          (is (= (file-edit/delimiter-balance-clj src) (file-edit/delimiter-balance src)))
          ;; Warm up both paths
          (dotimes [_ 5]
            (file-edit/delimiter-balance src)
            (file-edit/delimiter-balance-clj src))
          (let [iters 30
                t0 (System/nanoTime)
                _ (dotimes [_ iters] (file-edit/delimiter-balance src))
                ffi-ms (/ (- (System/nanoTime) t0) 1e6)
                t1 (System/nanoTime)
                _ (dotimes [_ iters] (file-edit/delimiter-balance-clj src))
                clj-ms (/ (- (System/nanoTime) t1) 1e6)]
            (println (format "blood_brace_delims %s (%d bytes, %dx): FFI=%.2fms (%.3fms/call) vs CLJ=%.2fms (%.3fms/call) -> %.2fx speedup"
                             (fs/file-name bench-path) bytes-len iters
                             ffi-ms (/ ffi-ms iters)
                             clj-ms (/ clj-ms iters)
                             (/ clj-ms (max 0.001 ffi-ms))))
            (is (pos? ffi-ms))))))))
