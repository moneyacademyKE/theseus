(ns bb-agent.session-search-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.session-search :as ss]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest session-search-finds-redacted-excerpts-newest-first-and-handles-corrupt-and-large
  (let [home (str (fs/create-temp-dir {:prefix "theseus-v2170-ss-"}))
        sdir (fs/path home "state" "sessions")]
    (try
      (fs/create-dirs sdir)
      (spit (str (fs/path sdir "telegram-100.edn"))
            (pr-str [{:user/input "Fix the deployment with token sk-1234567890abcdefghij123456"
                      :assistant/final "Deployed the release cleanly."}]))
      (spit (str (fs/path sdir "cli-200.edn"))
            (pr-str [{:user/input "Run babashka deployment check"
                      :assistant/final "All checks green."}]))
      (spit (str (fs/path sdir "corrupt-300.edn")) "{not valid deployment edn")
      (with-redefs [config/home (constantly home)]
        (testing "finds secret-redacted matches across sessions and skips corrupt files safely"
          (let [res (ss/search-sessions "deployment" {})]
            (is (= 2 (:count res)))
            (is (= 1 (:skipped-corrupt res)))
            (is (every? #(not (str/includes? (:snippet %) "sk-1234567890")) (:hits res)))))
        (testing "session_prefix and role filtering narrow results cleanly"
          (let [res (ss/search-sessions "deployment" {:session-prefix "telegram-" :role "user"})]
            (is (= 1 (:count res)))
            (is (= "telegram-100" (:session/id (first (:hits res)))))
            (is (= :user (:role (first (:hits res)))))))
        (testing "native tool handler returns ok result and rejects blank query"
          (let [ok (ss/handle-tool {:query "babashka"})
                bad (ss/handle-tool {:query "   "})]
            (is (= :ok (:status ok)))
            (is (= 1 (:count ok)))
            (is (str/includes? (:output ok) "cli-200#0"))
            (is (= :error (:status bad)))))
        (testing "max-file-bytes skips mega-files without OOM"
          (let [res (ss/search-sessions "deployment" {:max-file-bytes 10})]
            (is (= 0 (:count res)))
            (is (= 3 (:skipped-large res))))))
      (finally
        (fs/delete-tree home)))))
