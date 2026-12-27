(ns bb-agent.blood-verify-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-unison :as bu]
            [bb-agent.blood-verify :as bv]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def missing-bin "/nonexistent/bloodunison-not-here")

;; ---------------------------------------------------------------------------
;; parse-diag-lines
;; ---------------------------------------------------------------------------

(deftest parse-diag-lines-structured-test
  (testing "a located diagnostic becomes line/col/message with the raw kept"
    (is (= [{:line 0 :col 4
             :message "Extra tokens after expression"
             :raw "/tmp/probe.blood:0:4: Extra tokens after expression"}]
           (bv/parse-diag-lines
            "/tmp/probe.blood:0:4: Extra tokens after expression\n"))))
  (testing "a leading severity token is stripped from :message, preserved in :raw"
    (is (= [{:line 3 :col 1 :message "unused binding"
             :raw "/tmp/x.blood:3:1: warning: unused binding"}]
           (bv/parse-diag-lines "/tmp/x.blood:3:1: warning: unused binding"))))
  (testing "a location without a file still parses"
    (is (= [{:line 12 :col 3 :message "something odd" :raw "12:3: something odd"}]
           (bv/parse-diag-lines "12:3: something odd"))))
  (testing "a message containing colons keeps its whole tail"
    (let [[d] (bv/parse-diag-lines "/a.blood:1:2: expected u64: found str")]
      (is (= 1 (:line d)))
      (is (= 2 (:col d)))
      (is (= "expected u64: found str" (:message d))))))

(deftest parse-diag-lines-plain-test
  (testing "a plain prose line keeps text with nil location"
    (is (= [{:line nil :col nil :message "boom" :raw "boom"}]
           (bv/parse-diag-lines "boom"))))
  (testing "plain lines still get severity stripped"
    (is (= [{:line nil :col nil :message "type mismatch"
             :raw "error: type mismatch"}]
           (bv/parse-diag-lines "error: type mismatch"))))
  (testing "a multi-line plain block yields one map per line"
    (is (= ["first" "second"]
           (mapv :message (bv/parse-diag-lines "first\nsecond"))))))

(deftest parse-diag-lines-mixed-and-empty-test
  (testing "mixed structured and plain lines keep order"
    (let [ds (bv/parse-diag-lines
              "preamble\n/a.blood:2:1: real diag\n\n  \ntrailer")]
      (is (= 3 (count ds)))
      (is (= [nil 2 nil] (mapv :line ds)))
      (is (= ["preamble" "real diag" "trailer"] (mapv :message ds)))))
  (testing "empty shapes never throw"
    (is (= [] (bv/parse-diag-lines nil)))
    (is (= [] (bv/parse-diag-lines "")))
    (is (= [] (bv/parse-diag-lines "\n\n  \n")))
    (is (= [] (bv/parse-diag-lines []))))
  (testing "a seq of lines is accepted"
    (is (= ["a" "b"] (mapv :message (bv/parse-diag-lines ["a" "b"]))))))

;; ---------------------------------------------------------------------------
;; Missing-binary graceful degradation (real binary path, no mocks)
;; ---------------------------------------------------------------------------

(deftest missing-binary-graceful-test
  (testing "content-hash degrades to a plain failure map"
    (let [r (bv/content-hash "(+ 1 2)" {:bin missing-bin})]
      (is (= false (:ok? r)))
      (is (nil? (:hash r)))
      (is (string? (:err r)))
      (is (str/includes? (:err r) "binary not available"))))
  (testing "lsp-check-file! degrades without diagnostics or a clean claim"
    (let [r (bv/lsp-check-file! "/tmp/does-not-matter.blood" {:bin missing-bin})]
      (is (= false (:ok? r)))
      (is (= :binary-missing (:error r)))
      (is (= [] (:diagnostics r)))
      (is (false? (:clean? r)))))
  (testing "verify-snippet! degrades with the requested name preserved"
    (let [r (bv/verify-snippet! "add" "pub fn add() -> u64 { 1 }" {:bin missing-bin})]
      (is (= false (:ok? r)))
      (is (= "add" (:name r)))
      (is (= "" (:out r)))
      (is (string? (:err r)))
      (is (str/includes? (:err r) "binary not available")))))

;; ---------------------------------------------------------------------------
;; Mocked bu receipts
;; ---------------------------------------------------------------------------

(deftest content-hash-mocked-test
  (testing "success trims the hash and clears :err"
    (with-redefs [bu/hash-expr (fn [_ _] {:ok? true :exit 0
                                          :out "  ce6d0ad2d5f5b7069  \n" :err ""})]
      (is (= {:ok? true :hash "ce6d0ad2d5f5b7069" :err ""}
             (bv/content-hash "(+ 1 2)")))))
  (testing "a non-zero exit reports the stderr text"
    (with-redefs [bu/hash-expr (fn [_ _] {:ok? false :exit 2 :out "" :err "boom"})]
      (let [r (bv/content-hash "x")]
        (is (= false (:ok? r)))
        (is (nil? (:hash r)))
        (is (= "boom" (:err r))))))
  (testing "ok? but blank output is a failure, not a hash"
    (with-redefs [bu/hash-expr (fn [_ _] {:ok? true :exit 0 :out "   " :err ""})]
      (let [r (bv/content-hash "x")]
        (is (= false (:ok? r)))
        (is (nil? (:hash r)))
        (is (str/includes? (:err r) "empty hash")))))
  (testing "a timeout is named, not swallowed"
    (with-redefs [bu/hash-expr (fn [_ _] {:ok? false :error :timeout :exit nil
                                          :out "" :err ""})]
      (is (= "bloodunison timed out" (:err (bv/content-hash "x")))))))

(deftest lsp-check-file!-mocked-test
  (testing "diagnostics are attached and :clean? is false"
    (with-redefs [bu/lsp-diag (fn [_ _] {:ok? true :exit 0
                                         :out "/a.blood:0:4: Extra tokens after expression\n"
                                         :err ""})]
      (let [r (bv/lsp-check-file! "/a.blood")]
        (is (= true (:ok? r)))
        (is (= [{:line 0 :col 4 :message "Extra tokens after expression"
                 :raw "/a.blood:0:4: Extra tokens after expression"}]
               (:diagnostics r)))
        (is (false? (:clean? r))))))
  (testing "no output means clean"
    (with-redefs [bu/lsp-diag (fn [_ _] {:ok? true :exit 0 :out "" :err ""})]
      (let [r (bv/lsp-check-file! "/a.blood")]
        (is (= [] (:diagnostics r)))
        (is (true? (:clean? r))))))
  (testing "stderr is folded in only when the binary actually ran"
    (with-redefs [bu/lsp-diag (fn [_ _] {:ok? false :exit 1 :out "" :err "thread panicked"})]
      (is (= ["thread panicked"] (mapv :message (:diagnostics (bv/lsp-check-file! "/a.blood"))))))
    (with-redefs [bu/lsp-diag (fn [_ _] {:ok? false :error :binary-missing :exit nil
                                         :out "" :err ""})]
      (is (= [] (:diagnostics (bv/lsp-check-file! "/a.blood"))))))
  (testing "a failed run is never claimed clean"
    (with-redefs [bu/lsp-diag (fn [_ _] {:ok? false :exit 3 :out "" :err "nope"})]
      (is (false? (:clean? (bv/lsp-check-file! "/a.blood")))))))

(deftest verify-snippet!-mocked-test
  (testing "success passes through out and preserves the name"
    (with-redefs [bu/verify (fn [_ _ _] {:ok? true :exit 0 :out "verified add\n" :err ""})]
      (is (= {:ok? true :name "add" :out "verified add" :err ""}
             (bv/verify-snippet! "add" "src")))))
  (testing "the observed stdout failure line is a verdict even on exit 0"
    (with-redefs [bu/verify (fn [_ _ _] {:ok? true :exit 0
                                         :out "error: verify: parse failed: Extra tokens after expression\n"
                                         :err ""})]
      (let [r (bv/verify-snippet! "add" "src")]
        (is (= false (:ok? r)))
        (is (= "add" (:name r)))
        (is (str/includes? (:err r) "parse failed"))
        (is (not (str/blank? (:out r)))))))
  (testing "a non-zero exit falls back to the receipt error"
    (with-redefs [bu/verify (fn [_ _ _] {:ok? false :exit 4 :out "" :err "segfault"})]
      (is (= {:ok? false :name "add" :out "" :err "segfault"}
             (bv/verify-snippet! "add" "src")))))
  (testing "a missing binary yields a named reason, not a nil"
    (with-redefs [bu/verify (fn [_ _ _] {:ok? false :error :binary-missing :exit nil
                                         :out "" :err "" :bin "/nope"})]
      (is (= "bloodunison binary not available (/nope)"
             (:err (bv/verify-snippet! "add" "src")))))))

;; ---------------------------------------------------------------------------
;; Live (skipped cleanly when the binary is absent)
;; ---------------------------------------------------------------------------

(defn- temp-blood-file [content]
  (let [f (fs/create-temp-file {:prefix "bv-smoke" :suffix ".blood"})]
    (spit (str f) content)
    (str f)))

(deftest ^{:live? true} live-verify-test
  (if (bu/available?)
    (do
      (testing "content-hash returns a 64-hex digest"
        (let [r (bv/content-hash "(+ 1 2)")]
          (is (true? (:ok? r)))
          (is (re-matches #"[0-9a-f]{64}" (:hash r)))
          (is (= "" (:err r)))))
      (testing "lsp-check-file! attaches a diagnostics vector"
        (let [r (bv/lsp-check-file! (temp-blood-file
                                     "pub fn add(a: u64, b: u64) -> u64 { a + b }\n"))]
          (is (contains? r :ok?))
          (is (vector? (:diagnostics r)))
          (is (boolean? (:clean? r)))))
      (testing "verify-snippet! returns the documented shape"
        (let [r (bv/verify-snippet! "add"
                                    "pub fn add(a: u64, b: u64) -> u64 { a + b }")]
          (is (contains? r :ok?))
          (is (boolean? (:ok? r)))
          (is (= "add" (:name r)))
          (is (string? (:out r)))
          (is (string? (:err r))))))
    (is true "bloodunison absent: live checks skipped")))
