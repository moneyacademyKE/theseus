(ns bb-agent.tool-hints-classify-test
  "Regression tests for the two failure-classification misbugs caught in live
   session logs:
   1. an edit_file \"old_text not found\" failure classified as :timeout,
      because the matcher scanned the source snippet the tool quoted back;
   2. a write_file/edit_file \"Refused: invalid ... syntax\" failure
      classified as :permission-denied, because the bare \"refused:\" marker
      swallowed every refusal, syntax and edit-state ones included."
  (:require [bb-agent.tool-hints :as hints]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; --- the exact message shapes from the live logs -------------------------

(def edit-old-text-not-found
  (str "old_text not found in file (exact or trimmed-line match). "
       "Closest match near line 166:\n"
       "timeout? (assoc :timeout? true)\n"
       "(defn with-timeout? [m] (assoc m :timeout? true))\n"
       "Tip: do NOT resend the same old_text — re-read lines 156-176 or use start_line/end_line."))

(def edit-old-text-not-found-truncated
  "old_text not found ... Closest match near line 166: timeout? (assoc :timeout? true)")

(def write-edn-syntax-refusal
  "Refused: invalid EDN syntax in bb.edn: EOF while reading, line 3, column 1")

(def edit-clojure-syntax-refusal
  "Refused: invalid Clojure syntax after edit in src/bb_agent/x.clj: unclosed list")

(def edit-stale-file-refusal
  (str "Refused: file was modified externally since your last read_file "
       "(/Users/moe/theseus/theseus/src/bb_agent/x.clj). Re-read the file first before editing."))

(def write-not-read-refusal
  (str "Refused: existing file was not read in full this session (src/bb_agent/x.clj). "
       "Call read_file for the full file first, or use edit_file / append?=true."))

(def edit-binary-refusal
  "Refused: binary file cannot be text-edited: src/bb_agent/x.bin")

(def protected-secret-refusal
  "Refused: protected secret path: /Users/moe/theseus/config.edn")

(def ssrf-refusal
  "Refused: SSRF guard blocked a2a_task target (private/metadata address)")

(def permission-hint-phrase "do not retry the same path")

(defn- kind-of [message]
  (hints/classify-tool-failure message))

(defn- hint-of [message]
  (hints/next-step-hint (kind-of message)))

(defn- permission-advice?
  "True when this message's next-step carries the do-not-retry-the-path advice."
  [message]
  (let [hint (str (hint-of message))]
    (str/includes? (str/lower-case hint) permission-hint-phrase)))

(defn- snippet-message [snippet]
  (str "old_text not found in file. Closest match near line 3:\n"
       snippet
       "\nTip: re-read lines 1-20."))

(deftest logged-edit-miss-is-not-a-timeout
  (testing "the logged edit_file failure is a miss, not a timeout"
    (is (= :not-found (kind-of edit-old-text-not-found)))
    (is (not= :timeout (kind-of edit-old-text-not-found)))
    (is (= :not-found (kind-of edit-old-text-not-found-truncated))))
  (testing "the quoted snippet cannot choose the kind"
    (doseq [snippet ["403 Forbidden"
                     "HTTP 429 Too Many Requests"
                     "permission denied"
                     "Refused: protected secret path: config.edn"
                     "ETIMEDOUT"
                     "HTTP 401 unauthorized"]]
      (is (= :not-found (kind-of (snippet-message snippet))))))
  (testing "the trailing tip cannot choose the kind either"
    (is (= :not-found (kind-of (str "old_text not found in file (exact or trimmed-line match). "
                                    "Tip: re-read lines 401-420 or use start_line/end_line.")))))
  (testing "a real timeout still reads as a timeout"
    (is (= :timeout (kind-of "Command timed out after 5000ms")))
    (is (= :timeout (kind-of "ETIMEDOUT")))
    (is (= :timeout (kind-of "deadline exceeded")))))

(deftest logged-syntax-refusals-are-not-permission-denied
  (testing "the logged EDN syntax refusal is a syntax error"
    (is (= :syntax-error (kind-of write-edn-syntax-refusal)))
    (is (not= :permission-denied (kind-of write-edn-syntax-refusal))))
  (testing "the logged Clojure syntax refusal is a syntax error"
    (is (= :syntax-error (kind-of edit-clojure-syntax-refusal)))
    (is (not= :permission-denied (kind-of edit-clojure-syntax-refusal))))
  (testing "sibling validation refusals land in the same family"
    (is (= :syntax-error (kind-of "Refused: resulting file failed Clojure parse: unclosed list")))
    (is (= :syntax-error (kind-of "Refused: invalid git ref (must not start with '-' or contain shell chars): refs/heads/x")))
    (is (= :syntax-error (kind-of "Refused: invalid argument: n")))
    (is (= :syntax-error (kind-of "Syntax error compiling at (REPL:1:1)")))
    (is (= :syntax-error (kind-of "Invalid Clojure syntax in :form: unclosed list")))
    (is (= :syntax-error (kind-of "Source file has Clojure syntax error: EOF")))
    (is (= :syntax-error (kind-of "Refused: brain file write stripped required anchor(s): H1 heading (# Title)"))))
  (testing "no syntax refusal carries the do-not-retry-the-path advice"
    (doseq [m [write-edn-syntax-refusal
               edit-clojure-syntax-refusal
               "Refused: invalid git ref (must not start with '-' or contain shell chars): refs/heads/x"]]
      (is (not= :permission-denied (kind-of m)))
      (is (string? (hint-of m)))
      (is (not (permission-advice? m)))))
  (testing "a syntax refusal always gets a next step"
    (is (string? (hint-of write-edn-syntax-refusal)))
    (is (string? (hint-of edit-clojure-syntax-refusal)))))

(deftest edit-state-refusals-are-not-permission-denied
  (testing "a file changed under the model is a stale read, not an access refusal"
    (is (= :stale-file (kind-of edit-stale-file-refusal)))
    (is (not= :permission-denied (kind-of edit-stale-file-refusal))))
  (testing "a file never read in full is the same family"
    (is (= :stale-file (kind-of write-not-read-refusal)))
    (is (not= :permission-denied (kind-of write-not-read-refusal))))
  (testing "a binary file is unsupported input, not an access refusal"
    (is (= :unsupported-input (kind-of edit-binary-refusal)))
    (is (not= :permission-denied (kind-of edit-binary-refusal))))
  (testing "those refusals get their own advice, never the permission one"
    (doseq [m [edit-stale-file-refusal write-not-read-refusal edit-binary-refusal]]
      (is (string? (hint-of m)))
      (is (not (permission-advice? m))))))

(deftest genuine-permission-refusals-still-classify
  (testing "real access refusals keep the permission kind"
    (is (= :permission-denied (kind-of protected-secret-refusal)))
    (is (= :permission-denied (kind-of ssrf-refusal)))
    (is (= :permission-denied (kind-of "EACCES: permission denied")))
    (is (= :permission-denied (kind-of "HTTP 403 Forbidden")))
    (is (= :permission-denied (kind-of "operation not permitted")))
    (is (= :permission-denied (kind-of "write refused by protection tier (forbidden): /Users/moe/theseus/config.edn")))
    (is (= :permission-denied (kind-of "Refused: untrusted/tainted turns cannot author or modify skills"))))
  (testing "and they keep the permission advice"
    (is (permission-advice? protected-secret-refusal))
    (is (permission-advice? ssrf-refusal))))

(deftest unrecognised-refusals-are-not-guessed
  (testing "a refusal the classifier does not understand returns nil, not permission"
    (is (nil? (kind-of "Refused: something unexpected happened")))
    (is (nil? (hint-of "Refused: something unexpected happened"))))
  (testing "generic noise is still generic"
    (is (nil? (kind-of "something odd happened")))
    (is (nil? (kind-of "")))
    (is (nil? (kind-of nil)))))

(deftest unchanged-classification-behaviour
  (testing "the pre-existing kinds still classify the same way"
    (is (= :rate-limited (kind-of "HTTP 429 Too Many Requests")))
    (is (= :auth-expired (kind-of "HTTP 401 unauthorized token expired")))
    (is (= :timeout (kind-of "Command timed out after 5000ms")))
    (is (= :not-found (kind-of "File not found: /tmp/nope.txt")))
    (is (= :not-found (kind-of "ENOENT: no such file or directory")))
    (is (= :not-found (kind-of "404 not found"))))
  (testing "next-step hints exist for every kind and unknown kinds return nil"
    (doseq [k [:rate-limited :auth-expired :permission-denied :timeout :not-found
               :syntax-error :stale-file :unsupported-input]]
      (is (string? (hints/next-step-hint k))))
    (is (nil? (hints/next-step-hint :not-a-kind)))
    (is (nil? (hints/next-step-hint nil)))))

(deftest attach-next-step-carries-the-right-kind
  (testing "the logged edit miss attaches :not-found and a usable next step"
    (let [res (hints/attach-next-step
                {:tool/name "edit_file"}
                {:status :error :error/message edit-old-text-not-found})]
      (is (= :not-found (:failure/kind res)))
      (is (string? (:next-step res)))
      (is (not (permission-advice? edit-old-text-not-found)))
      (is (str/includes? (str/lower-case (str (:next-step res))) "re-read"))
      (is (not (str/includes? (str/lower-case (str (:next-step res))) "search or list"))
          "the file exists — telling the model to hunt for it is the wrong advice")))
  (testing "the logged syntax refusal attaches :syntax-error and a fix-and-retry step"
    (let [res (hints/attach-next-step
                {:tool/name "write_file"}
                {:status :error :error/message write-edn-syntax-refusal})]
      (is (= :syntax-error (:failure/kind res)))
      (is (string? (:next-step res)))
      (is (str/includes? (str/lower-case (str (:next-step res))) "retry"))
      (is (not (permission-advice? write-edn-syntax-refusal)))))
  (testing "the edit-state refusal attaches :stale-file and a re-read step"
    (let [res (hints/attach-next-step
                {:tool/name "edit_file"}
                {:status :error :error/message edit-stale-file-refusal})]
      (is (= :stale-file (:failure/kind res)))
      (is (str/includes? (str/lower-case (str (:next-step res))) "re-read"))))
  (testing "a genuine missing path still gets the generic not-found advice"
    (let [res (hints/attach-next-step
                {:tool/name "read_file"}
                {:status :error :error/message "File not found: /tmp/nope.txt"})]
      (is (= :not-found (:failure/kind res)))
      (is (str/includes? (str/lower-case (str (:next-step res))) "search or list"))))
  (testing "a quoted snippet mentioning old_text cannot hijack the advice"
    (let [msg (str "Command failed: 403 Forbidden. Closest match near line 4:\n"
                   "old_text not found in file\n")
          res (hints/attach-next-step {:tool/name "edit_file"}
                                      {:status :error :error/message msg})]
      (is (= :permission-denied (:failure/kind res)))
      (is (permission-advice? msg))
      (is (not (str/includes? (str/lower-case (str (:next-step res))) "anchor text")))))
  (testing "a shell timeout still gets the shell-specific advice"
    (let [res (hints/attach-next-step
                {:tool/name "shell" :tool/args {:cmd "find / -name x"}}
                {:status :error :error/message "Command timed out after 5000ms"})]
      (is (= :timeout (:failure/kind res)))
      (is (str/includes? (str (:next-step res)) "maxdepth")))))
