(ns bb-agent.tool-payload-budget-test
  "Guard for the oversized-tool-call failure mode (bd-27ff).

  A tool call whose arguments carry a big blob is cut mid-stream by the
  provider's output ceiling. Two lies used to survive that: the byte count that
  actually arrived was thrown away, so the retry hint could only guess; and the
  schemas advertised `Full file content` / `up to 12 files in ONE tool call`,
  which is an invitation to build the exact payload that gets cut.

  These tests bind the hint to a measurement and bind the schemas to a budget."
  (:require [bb-agent.provider :as provider]
            [bb-agent.tool :as tool]
            [bb-agent.tools :as tools]
            [bb-agent.workspace-tool-schemas :as ws]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- call-with [name arguments]
  (provider/openai-tool-request {:function {:name name :arguments arguments}}))

(def ^:private cut-write
  "A write_file call truncated in the middle of its content string."
  "{\"path\": \"a.clj\", \"content\": \"abc\ndef")

(deftest truncated-arguments-stamp-the-arrived-size
  (testing "a call that does not parse carries the bytes that made it"
    (let [req (call-with "write_file" cut-write)]
      (is (:tool/args-malformed? req))
      (is (pos? (long (or (:tool/args-bytes req) 0))))
      (is (= (count cut-write) (:tool/args-bytes req))
          "the stamp is the received length, not a guess"))))

(deftest well-formed-arguments-carry-no-size-or-flag
  (testing "the happy path stays untouched"
    (let [req (call-with "write_file" "{\"path\": \"a.clj\"}")]
      (is (not (:tool/args-malformed? req)))
      (is (nil? (:tool/args-bytes req)))
      (is (= {:path "a.clj"} (:tool/args req))))))

(deftest blob-tool-hint-names-the-size-and-the-split
  (testing "every big-payload tool gets a measurable retry instruction"
    (doseq [name (sort tool/big-payload-tools)]
      (let [msg (tool/malformed-args-message
                 {:tool/name name :tool/args-bytes 21904})]
        (is (str/includes? msg "21904 bytes")
            (str name ": hint must echo the arrived size"))
        (is (re-find #"split it|first chunk" (str/lower-case msg))
            (str name ": hint must name the chunking strategy"))))))

(deftest non-blob-tool-hint-stays-terse
  (testing "a read_file call cannot be oversized; say only what is true"
    (let [msg (tool/malformed-args-message
                {:tool/name "read_file" :tool/args-bytes 4096})]
      (is (= "Malformed JSON in tool arguments - retry this tool call with valid JSON."
             msg))
      (is (not (str/includes? msg "bytes"))))))

(deftest unknown-size-falls-back-without-a-fake-number
  (testing "no byte stamp means no byte claim"
    (let [msg (tool/malformed-args-message {:tool/name "edit_file"})]
      (is (str/includes? msg "Malformed or truncated"))
      (is (not (re-find #"\(\d+ bytes" msg))))))

(defn- fn-body [d] (or (:function d) d))

(defn- schema-text [defs name]
  (when-let [d (some #(when (= name (:name (fn-body %))) %) defs)]
    (let [f (fn-body d)]
      (str (:description f) (pr-str (get-in f [:parameters :properties]))))))

(deftest write-and-edit-schemas-advertise-the-budget
  (testing "the advertised shape matches what the provider will deliver"
    (doseq [[defs name] [[ws/definitions "write_file"]
                         [ws/definitions "edit_file"]
                         [tools/definitions "write_file"]
                         [tools/definitions "edit_file"]
                         [tools/definitions "clj_edit"]
                         [tools/definitions "run_workflow"]]]
      (let [text (schema-text defs name)]
        (is (some? text) (str name ": schema present"))
        (is (re-find #"truncat|cut mid-stream" (str/lower-case text))
            (str name ": must warn that an oversized payload is cut"))
        (is (not (str/includes? text "Full file content"))
            (str name ": must not promise an unbounded blob"))))))

(deftest no-blob-schema-still-claims-unbounded-content
  (testing "absence gate: the old lie must not come back"
    (let [texts (keep #(when-let [n (:name (fn-body %))]
                         (when (contains? tool/big-payload-tools n)
                           (schema-text ws/definitions n)))
                       ws/definitions)]
      (is (seq texts))
      (is (every? #(not (str/includes? (or % "") "Full file content")) texts)))))
