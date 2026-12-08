(ns bb-agent.v186-git-log-tool-test
  "v1.86.0 (ADR 0102) Red/Green TDD tests:
   1. Native read-only git_log returns bounded commit history (oneline, detailed,
      stat, path-scoped, ref-scoped, truncated) and blocks git flag injection.
   2. git_log is advertised in tools/definitions, auto-approved, aliased (gitLog),
      allowed in :review/:architect/:research modes, and marked read-only in doom_loop."
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [babashka.process :as p]
            [bb-agent.doom-loop :as doom]
            [bb-agent.modes :as modes]
            [bb-agent.tool :as tool]
            [bb-agent.tool.common :as common]
            [bb-agent.tools :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- init-repo! []
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v186-glog-"}))]
    (p/shell {:dir tmp :out :string :err :string} "git" "init" "-q")
    (p/shell {:dir tmp :out :string :err :string} "git" "config" "user.email" "test@example.com")
    (p/shell {:dir tmp :out :string :err :string} "git" "config" "user.name" "Test Author")
    (spit (str (fs/path tmp "a.txt")) "first\n")
    (p/shell {:dir tmp :out :string :err :string} "git" "add" ".")
    (p/shell {:dir tmp :out :string :err :string} "git" "commit" "-q" "-m" "feat: initial a.txt")
    (spit (str (fs/path tmp "b.txt")) "second\n")
    (p/shell {:dir tmp :out :string :err :string} "git" "add" ".")
    (p/shell {:dir tmp :out :string :err :string} "git" "commit" "-q" "-m" "fix: add b.txt")
    (spit (str (fs/path tmp "a.txt")) "third\n")
    (p/shell {:dir tmp :out :string :err :string} "git" "add" ".")
    (p/shell {:dir tmp :out :string :err :string} "git" "commit" "-q" "-m" "chore: update a.txt")
    tmp))

(deftest git-log-reads-history-scopes-path-bounds-output-and-blocks-flag-injection
  (testing "oneline, limit, detailed format, stat, path scoping, truncation, and flag-injection refusal"
    (let [repo (init-repo!)]
      (try
        (let [r-default (tool/execute-tool-request {:tool/name "git_log" :tool/args {:cwd repo}})
              r-limit (tool/execute-tool-request {:tool/name "git_log" :tool/args {:cwd repo :limit 1}})
              r-detail (tool/execute-tool-request {:tool/name "git_log" :tool/args {:cwd repo :oneline false :limit 2}})
              r-stat (tool/execute-tool-request {:tool/name "git_log" :tool/args {:cwd repo :stat true :limit 1}})
              r-path (tool/execute-tool-request {:tool/name "git_log" :tool/args {:cwd repo :path "b.txt"}})
              r-ref (tool/execute-tool-request {:tool/name "git_log" :tool/args {:cwd repo :ref "HEAD~1"}})
              r-bad-ref (tool/execute-tool-request {:tool/name "git_log" :tool/args {:cwd repo :ref "--format=%x"}})
              r-bad-lim (tool/execute-tool-request {:tool/name "git_log" :tool/args {:cwd repo :limit "nope"}})]
          (is (= :ok (:status r-default)))
          (is (str/includes? (:stdout r-default) "chore: update a.txt"))
          (is (str/includes? (:stdout r-default) "feat: initial a.txt"))
          (is (= :ok (:status r-limit)))
          (is (= 1 (count (str/split-lines (str/trim (:stdout r-limit))))))
          (is (= :ok (:status r-detail)))
          (is (str/includes? (:stdout r-detail) "Test Author"))
          (is (= :ok (:status r-stat)))
          (is (str/includes? (:stdout r-stat) "a.txt"))
          (is (= :ok (:status r-path)))
          (is (str/includes? (:stdout r-path) "fix: add b.txt"))
          (is (not (str/includes? (:stdout r-path) "chore: update a.txt")))
          (is (= :ok (:status r-ref)))
          (is (not (str/includes? (:stdout r-ref) "chore: update a.txt")))
          (is (= :error (:status r-bad-ref)))
          (is (false? (:executed? r-bad-ref)))
          (is (= :error (:status r-bad-lim)))
          (is (false? (:executed? r-bad-lim))))
        ;; Truncation check with small max_chars on verbose stat log
        (let [long-msg (apply str (repeat 80 "0123456789"))
              _ (spit (str (fs/path repo "a.txt")) "fourth\n")
              _ (p/shell {:dir repo :out :string :err :string} "git" "add" ".")
              _ (p/shell {:dir repo :out :string :err :string} "git" "commit" "-q" "-m" long-msg)
              r-trunc (tool/execute-tool-request {:tool/name "git_log"
                                                  :tool/args {:cwd repo :max_chars 500}})]
          (is (= :ok (:status r-trunc)))
          (is (true? (:truncated? r-trunc)))
          (is (> (:total-chars r-trunc) 500)))
        (finally
          (platform/delete-tree-safe! repo))))))

(deftest git-log-wired-into-tools-modes-aliases-and-doom-loop
  (testing "advertised schema, auto-approval, alias, read-only modes, and doom-loop classification"
    (let [tool-names (set (map #(get-in % [:function :name]) tools/definitions))]
      (is (contains? tool-names "git_log"))
      (is (contains? common/safe-auto-tools "git_log"))
      (is (= "git_log" (common/resolve-tool-name "gitLog")))
      (is (true? (modes/tool-allowed? :review "git_log")))
      (is (true? (modes/tool-allowed? :architect "git_log")))
      (is (true? (modes/tool-allowed? :research "git_log")))
      (is (contains? doom/read-only-tools "git_log")))))
