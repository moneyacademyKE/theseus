(ns bb-agent.session-search-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.session-search :as ss]
            [clojure.edn :as edn]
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

(deftest session-compaction-archives-gz-and-retains-newest-tail-turns
  (let [home (str (fs/create-temp-dir {:prefix "theseus-v2230-cmp-"}))
        sdir (fs/path home "state" "sessions")
        big (fs/path sdir "telegram-big.edn")
        turns (mapv (fn [i] {:turn/index i :user/input (str "turn-" i " " (apply str (repeat 20 "x")))}) (range 10))]
    (try
      (fs/create-dirs sdir)
      (spit (str big) (pr-str turns))
      (with-redefs [config/home (constantly home)]
        (let [dry (ss/compact-sessions! {:max-file-bytes 100 :keep-turns 3 :dry-run? true})]
          (is (= 1 (:candidates dry)))
          (is (= 0 (:compacted dry)))
          (is (< (:bytes-after dry) (:bytes-before dry))))
        (let [live (ss/compact-sessions! {:max-file-bytes 100 :keep-turns 3 :now-ms 12345})
              remaining (edn/read-string (slurp (str big)))]
          (is (= 1 (:compacted live)))
          (is (= 1 (count (:archives live))))
          (is (fs/regular-file? (first (:archives live))))
          (is (= 3 (count remaining)))
          (is (= [7 8 9] (mapv :turn/index remaining)))))
      (finally
        (fs/delete-tree home)))))

(deftest session-teleport-exports-verifies-sha256-and-imports-cleanly
  (let [home1 (str (fs/create-temp-dir {:prefix "theseus-v2270-h1-"}))
        home2 (str (fs/create-temp-dir {:prefix "theseus-v2270-h2-"}))
        bundle (str (fs/path home1 "teleport.edn.gz"))]
    (try
      (fs/create-dirs (fs/path home1 "state" "sessions"))
      (fs/create-dirs (fs/path home1 "state" "session-metadata"))
      (spit (str (fs/path home1 "state" "sessions" "tg-alpha.edn"))
            (pr-str [{:user/input "Deploy with sk-1234567890abcdefghij123456"
                      :assistant/final "Done."}]))
      (spit (str (fs/path home1 "state" "session-metadata" "tg-alpha.edn"))
            (pr-str {:session/id "tg-alpha" :cwd "/tmp/ws" :model "gpt-5"}))
      (let [exp (with-redefs [config/home (constantly home1)]
                  (ss/export-session! "tg-alpha" bundle))]
        (is (true? (:ok? exp)))
        (is (= 1 (:turns exp)))
        (is (fs/regular-file? bundle))
        (with-redefs [config/home (constantly home2)]
          (let [imp (ss/import-session! bundle {:as-id "tg-beta"})
                turns (edn/read-string (slurp (str (fs/path home2 "state" "sessions" "tg-beta.edn"))))
                meta* (edn/read-string (slurp (str (fs/path home2 "state" "session-metadata" "tg-beta.edn"))))
                dup (ss/import-session! bundle {:as-id "tg-beta"})]
            (is (true? (:ok? imp)))
            (is (= "tg-beta" (:session/id imp)))
            (is (= "tg-beta" (:session/id meta*)))
            (is (= "/tmp/ws" (:cwd meta*)))
            (is (not (str/includes? (:user/input (first turns)) "sk-1234567890")))
            (is (false? (:ok? dup)))
            (is (= :already-exists (:reason dup))))))
      (finally
        (fs/delete-tree home1)
        (fs/delete-tree home2)))))
