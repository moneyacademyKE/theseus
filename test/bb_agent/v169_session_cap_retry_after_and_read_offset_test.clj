(ns bb-agent.v169-session-cap-retry-after-and-read-offset-test
  "Red/Green tests for v1.69.0 (ADR 0085):
   1. Web Deck FIFO active-session cap (max-active-sessions) & RFC 7231 Retry-After on 429 login.
   2. Cross-harness read_file :offset / :limit pagination support."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.tool :as tool]
            [bb-agent.web :as web]
            [bb-agent.web-auth :as auth]
            [clojure.test :refer [deftest is testing]]))

(deftest web-auth-fifo-session-cap-and-429-retry-after-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v169-auth-"})
        saved-sessions @auth/sessions]
    (try
      (with-redefs [config/home (constantly (str tmp))
                    auth/default-iterations 100
                    auth/max-active-sessions 3]
        (auth/reset-sessions!)
        (auth/reset-login-failures!)
        (auth/set-password! "v169-secret")
        (testing "minting more than max-active-sessions evicts oldest sessions FIFO"
          (let [tokens (mapv (fn [_]
                               (Thread/sleep 2)
                               (:token (auth/login! "v169-secret")))
                             (range 5))]
            (is (= 3 (count @auth/sessions)))
            (is (false? (auth/session-live? (nth tokens 0))) "oldest session evicted")
            (is (false? (auth/session-live? (nth tokens 1))) "second-oldest session evicted")
            (is (true? (auth/session-live? (nth tokens 2))))
            (is (true? (auth/session-live? (nth tokens 3))))
            (is (true? (auth/session-live? (nth tokens 4))))))

        (testing "429 locked login emits RFC 7231 Retry-After header"
          (auth/reset-login-failures!)
          (dotimes [_ 5]
            (web/app {:request-method :post
                      :uri "/api/login"
                      :body "{\"password\":\"wrong\"}"}))
          (let [locked (web/app {:request-method :post
                                 :uri "/api/login"
                                 :body "{\"password\":\"wrong\"}"})
                ra (get-in locked [:headers "Retry-After"])]
            (is (= 429 (:status locked)))
            (is (string? ra))
            (is (pos? (long (or (parse-long ra) 0)))))))
      (finally
        (reset! auth/sessions saved-sessions)
        (auth/reset-login-failures!)
        (fs/delete-tree tmp)))))

(deftest read-file-honors-offset-and-limit-pagination-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v169-read-"})
        f (fs/path tmp "lines.txt")
        content (apply str (map #(str "line-" % "\n") (range 1 21)))]
    (try
      (spit (str f) content)
      (testing ":offset + :limit slices exact 1-based line range"
        (let [res (tool/execute-tool-request
                   {:tool/name "read_file"
                    :tool/args {:path (str f) :offset 5 :limit 3}})]
          (is (= :ok (:status res)))
          (is (= 5 (:start-line res)))
          (is (= 7 (:end-line res)))
          (is (= "line-5\nline-6\nline-7" (:content res)))))

      (testing ":limit alone reads from line 1 through limit"
        (let [res (tool/execute-tool-request
                   {:tool/name "read_file"
                    :tool/args {:path (str f) :limit 4}})]
          (is (= :ok (:status res)))
          (is (= 1 (:start-line res)))
          (is (= 4 (:end-line res)))
          (is (= "line-1\nline-2\nline-3\nline-4" (:content res)))))

      (testing "explicit :start_line and :end_line take precedence over :offset / :limit"
        (let [res (tool/execute-tool-request
                   {:tool/name "read_file"
                    :tool/args {:path (str f) :start_line 2 :end_line 3 :offset 10 :limit 5}})]
          (is (= :ok (:status res)))
          (is (= 2 (:start-line res)))
          (is (= 3 (:end-line res)))
          (is (= "line-2\nline-3" (:content res)))))

      (testing "non-positive :limit or :offset returns an explicit error"
        (let [r1 (tool/execute-tool-request
                  {:tool/name "read_file" :tool/args {:path (str f) :limit 0}})
              r2 (tool/execute-tool-request
                  {:tool/name "read_file" :tool/args {:path (str f) :offset 0}})]
          (is (= :error (:status r1)))
          (is (= :error (:status r2)))))
      (finally
        (fs/delete-tree tmp)))))
