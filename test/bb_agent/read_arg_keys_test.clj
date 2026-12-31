(ns bb-agent.read-arg-keys-test
  "Absence gate: read_file must reject an argument key it does not read.

   Measured defect: read-file! destructures known keys and drops the rest,
   so {:path f :start-line 2 :end-line 3} returned the WHOLE file with
   :status :ok - a bounded read silently degrading to an unbounded one.
   Same family as the search max_results and edit_file path-alias bugs
   fixed in 7ac00fe."
  (:require [babashka.fs :as fs]
            [bb-agent.certification :as cert]
            [bb-agent.tool.file :as file]
            [bb-agent.tool.file-io :as fio]
            [bb-agent.tool.file-write :as fw]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- fixture [dir]
  (let [f (str (fs/path dir "five.txt"))]
    (spit f "l1\nl2\nl3\nl4\nl5\n")
    f))

(deftest kebab-bounds-error-instead-of-returning-the-file
  (fs/with-temp-dir [d {}]
    (let [f (fixture d)
          r ((get file/handlers "read_file") {:path f :start-line 2 :end-line 3})]
      (testing "mis-keyed bounds are rejected, not dropped"
        (is (= :error (:status r))))
      (testing "the error names both unknown keys"
        (is (str/includes? (str (:error/message r)) ":start-line"))
        (is (str/includes? (str (:error/message r)) ":end-line")))
      (testing "no file content leaks through the error"
        (is (nil? (:content r)))
        (is (false? (:executed? r)))))))

(deftest unknown-key-in-batch-item-errors
  (fs/with-temp-dir [d {}]
    (let [f (fixture d)
          r ((get file/handlers "read_file") {:paths [{:path f :start-line 2}]})]
      (is (= :error (:status r)))
      (is (str/includes? (str (:error/message r)) ":start-line")))))

(deftest snake-case-bounds-still-bound
  (fs/with-temp-dir [d {}]
    (let [f (fixture d)
          r ((get file/handlers "read_file") {:path f :start_line 2 :end_line 3})]
      (is (= :ok (:status r)))
      (is (= "l2\nl3" (:content r)))
      (is (= 2 (:start-line r)))
      (is (= 3 (:end-line r))))))

(deftest dispatcher-injected-keys-pass-clean
  (fs/with-temp-dir [d {}]
    (let [f (fixture d)
          r ((get file/handlers "read_file") {:path f :session/id "s-1" :cwd (str d)})]
      (is (= :ok (:status r)))
      (is (= "l1\nl2\nl3\nl4\nl5\n" (:content r))))))

(deftest plain-read-is-unchanged
  (fs/with-temp-dir [d {}]
    (let [f (fixture d)
          r ((get file/handlers "read_file") {:path f})]
      (is (= :ok (:status r)))
      (is (= "l1\nl2\nl3\nl4\nl5\n" (:content r))))))

(deftest guard-lives-in-the-handler-not-the-dispatcher
  (testing "read-file! itself rejects an unknown bound, so no caller can bypass it"
    (fs/with-temp-dir [d {}]
      (let [f (fixture d)
            r (fio/read-file! {:path f :start-line 1 :end-line 2})]
        (is (= :error (:status r)))
        (is (nil? (:content r)))))))

(deftest guard-does-not-mask-the-handler
  (testing "the guard delegates to read-file! untouched when args are clean"
    (is (= (fio/read-file! {:path "nope.txt"})
           ((get file/handlers "read_file") {:path "nope.txt"})))))

(deftest write-side-lives-in-its-own-module
  (testing "the bd-366c shave holds: file-io no longer owns write_file"
    (is (not (contains? (set (keys (ns-publics 'bb-agent.tool.file-io))) 'write-file!)))
    (is (fn? fw/write-file!))
    (is (= fw/write-file! (get file/handlers "write_file"))))
  (testing "file-io carries no LOC exemption once the write half is gone"
    (is (not (contains? cert/loc-ceiling-exemptions
                        "src/bb_agent/tool/file_io.clj")))))
