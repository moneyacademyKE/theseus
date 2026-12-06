(ns bb-agent.v170-edit-noop-and-sse-cap-test
  "Red/Green tests for v1.70.0 (ADR 0086):
   1. edit_file rejects no-op edits (identical old_text/new_text or unchanged output) without touching disk.
   2. Web Deck /api/events enforces max-sse-clients cap with 503 + Retry-After before channel upgrade."
  (:require [babashka.fs :as fs]
            [bb-agent.tool :as tool]
            [bb-agent.web :as web]
            [bb-agent.web-auth :as auth]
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

(deftest web-deck-enforces-sse-connection-cap-with-503-test
  (let [sse-atom @#'web/sse-clients
        saved @sse-atom]
    (try
      (reset! sse-atom {:fake-ch-1 {:token "t1" :fp-sent nil}
                        :fake-ch-2 {:token "t2" :fp-sent nil}})
      (with-redefs [auth/session-live? (constantly true)
                    web/max-sse-clients 2]
        (let [res (web/app {:request-method :get
                            :uri "/api/events"
                            :headers {"authorization" "Bearer live-token"}})]
          (is (= 503 (:status res)))
          (is (= "5" (get-in res [:headers "Retry-After"])))
          (is (str/includes? (str (:body res)) "too-many-sse-clients"))))
      (finally
        (reset! sse-atom saved)))))
