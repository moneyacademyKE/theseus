(ns bb-agent.v173-search-speed-path-cache-and-gate-dedup-test
  "Red/Green tests for v1.73.0 (ADR 0089):
   1. search prunes .git and build/vendor subtrees at walk time while honoring :glob and explicit dir searches.
   2. protected-secret-path? cache stays isolated across rebound config/home.
   3. pre-tool-gate evaluates shell-lexer & ssrf guards once per blocked call (no duplicate evaluation)."
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.config :as config]
            [bb-agent.security :as security]
            [bb-agent.shell-lexer :as sl]
            [bb-agent.tool :as tool]
            [bb-agent.tool.path :as tpath]
            [clojure.test :refer [deftest is testing]]))

(deftest search-prunes-subtrees-and-honors-glob-and-explicit-dir-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v173-search-"})]
    (try
      (fs/create-dirs (fs/path tmp "src"))
      (fs/create-dirs (fs/path tmp ".git" "objects" "aa"))
      (fs/create-dirs (fs/path tmp "node_modules" "pkg"))
      (spit (str (fs/path tmp "src" "app.clj")) "(defn needle-v173 [] :ok)\n")
      (spit (str (fs/path tmp "src" "readme.md")) "needle-v173 in markdown\n")
      (spit (str (fs/path tmp ".git" "objects" "aa" "blob")) "needle-v173 in git\n")
      (spit (str (fs/path tmp "node_modules" "pkg" "index.js")) "needle-v173 in vendor\n")

      (testing "repo-root search finds src files and skips .git and node_modules"
        (let [r (tool/execute-tool-request {:tool/name "search"
                                            :tool/args {:path (str tmp) :query "needle-v173"}})
              paths (set (map :path (:matches r)))]
          (is (= :ok (:status r)))
          (is (= 2 (count paths)))
          (is (contains? paths (str (fs/path tmp "src" "app.clj"))))
          (is (contains? paths (str (fs/path tmp "src" "readme.md"))))))

      (testing "glob filter restricts to matching files"
        (let [r (tool/execute-tool-request {:tool/name "search"
                                            :tool/args {:path (str tmp) :query "needle-v173" :glob "*.clj"}})]
          (is (= :ok (:status r)))
          (is (= 1 (count (:matches r))))
          (is (= (str (fs/path tmp "src" "app.clj")) (:path (first (:matches r)))))))

      (testing "explicit search inside node_modules still works"
        (let [r (tool/execute-tool-request {:tool/name "search"
                                            :tool/args {:path (str (fs/path tmp "node_modules"))
                                                        :query "needle-v173"}})]
          (is (= :ok (:status r)))
          (is (= 1 (count (:matches r))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest protected-secret-path-cache-isolates-rebound-config-home-test
  (let [h1 (fs/create-temp-dir {:prefix "theseus-v173-h1-"})
        h2 (fs/create-temp-dir {:prefix "theseus-v173-h2-"})]
    (try
      (spit (str (fs/path h1 "config.edn")) "{}")
      (spit (str (fs/path h2 "config.edn")) "{}")
      (with-redefs [config/home (constantly (str h1))]
        (is (true? (tpath/protected-secret-path? (fs/path h1 "config.edn"))))
        (is (false? (tpath/protected-secret-path? (fs/path h2 "config.edn")))))
      (with-redefs [config/home (constantly (str h2))]
        (is (false? (tpath/protected-secret-path? (fs/path h1 "config.edn"))))
        (is (true? (tpath/protected-secret-path? (fs/path h2 "config.edn")))))
      (finally
        (fs/delete-tree h1)
        (fs/delete-tree h2)))))

(deftest pre-tool-gate-evaluates-guards-once-per-blocked-call-test
  (testing "shell-lexer/catastrophic-command? is called exactly once on a blocked shell command"
    (let [calls (atom 0)
          orig sl/catastrophic-command?]
      (with-redefs [sl/catastrophic-command? (fn [cmd] (swap! calls inc) (orig cmd))]
        (let [g (aw/pre-tool-gate {:tool/name "shell" :tool/args {:cmd "rm -rf /"}}
                                  {:hooks/enabled? false})]
          (is (true? (:blocked? g)))
          (is (= :shell-safety (:source g)))
          (is (= 1 @calls) "catastrophic-command? should only be evaluated once")))))

  (testing "security/check-url-ssrf is called exactly once on a blocked SSRF call"
    (let [calls (atom 0)
          orig security/check-url-ssrf]
      (with-redefs [security/check-url-ssrf (fn [& args] (swap! calls inc) (apply orig args))]
        (let [g (aw/pre-tool-gate {:tool/name "browser_read"
                                   :tool/args {:url "http://169.254.169.254/latest/meta-data/"}}
                                  {:hooks/enabled? false})]
          (is (true? (:blocked? g)))
          (is (= :ssrf-guard (:source g)))
          (is (= 1 @calls) "check-url-ssrf should only be evaluated once"))))))
