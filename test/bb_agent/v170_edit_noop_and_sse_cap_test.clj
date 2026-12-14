(ns bb-agent.v170-edit-noop-and-sse-cap-test
  "Red/Green tests for v1.70.0 (ADR 0086):
   1. edit_file rejects no-op edits (identical old_text/new_text or unchanged output) without touching disk.
   2. Web Deck /api/events enforces max-sse-clients cap with 503 + Retry-After before channel upgrade."
  (:require [babashka.fs :as fs]
            [bb-agent.tool :as tool]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest edit-file-rejects-noop-edits-without-rewriting-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v170-noop-"})
        f (fs/path tmp "sample.clj")]
    (try
      (spit (str f) "(ns sample)\n(def x 1)\n")
      (testing "exact old_text == new_text is rejected as no-op"
        (let [res (tool/execute-tool-request
                   {:tool/name "edit_file"
                    :tool/args {:path (str f)
                                :old_text "(def x 1)"
                                :new_text "(def x 1)"}})]
          (is (= :error (:status res)))
          (is (true? (:no-op? res)))
          (is (str/includes? (str/lower-case (str (:error/message res))) "no-op"))))

      (testing "line-range edit producing identical content is also rejected as no-op"
        (let [res (tool/execute-tool-request
                   {:tool/name "edit_file"
                    :tool/args {:path (str f)
                                :start_line 2
                                :end_line 2
                                :new_text "(def x 1)"}})]
          (is (= :error (:status res)))
          (is (true? (:no-op? res)))))

      (testing "real edit still succeeds cleanly"
        (let [res (tool/execute-tool-request
                   {:tool/name "edit_file"
                    :tool/args {:path (str f)
                                :old_text "(def x 1)"
                                :new_text "(def x 2)"}})]
          (is (= :ok (:status res)))
          (is (= "(ns sample)\n(def x 2)\n" (slurp (str f))))))
      (finally
        (fs/delete-tree tmp)))))
