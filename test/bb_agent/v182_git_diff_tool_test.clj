(ns bb-agent.v182-git-diff-tool-test
  "ADR 0098 (v1.82.0): Native read-only git_diff tool — argv-safe, --no-ext-diff,
   staged/stat/path/ref support, flag-injection rejection, bounded output, and
   read-only mode wiring."
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [babashka.process :as p]
            [bb-agent.modes :as modes]
            [bb-agent.tool :as tool]
            [bb-agent.tool.common :as common]
            [bb-agent.tools :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- init-test-repo! [dir]
  (p/shell {:dir (str dir) :out :string :err :string} "git" "init" "-q")
  (p/shell {:dir (str dir) :out :string :err :string} "git" "config" "user.email" "t@example.com")
  (p/shell {:dir (str dir) :out :string :err :string} "git" "config" "user.name" "Test")
  (spit (str (fs/path dir "a.txt")) "alpha\nbeta\n")
  (spit (str (fs/path dir "b.txt")) "one\ntwo\n")
  (p/shell {:dir (str dir) :out :string :err :string} "git" "add" ".")
  (p/shell {:dir (str dir) :out :string :err :string} "git" "commit" "-q" "-m" "init"))

(deftest git-diff-unstaged-staged-stat-path-and-ref-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v182-gd-"})]
    (try
      (init-test-repo! tmp)
      (spit (str (fs/path tmp "a.txt")) "alpha\nBETA-STAGED\n")
      (p/shell {:dir (str tmp) :out :string :err :string} "git" "add" "a.txt")
      (spit (str (fs/path tmp "b.txt")) "one\nTWO-UNSTAGED\n")

      (testing "unstaged diff shows b.txt change"
        (let [r (tool/execute-tool-request {:tool/name "git_diff"
                                            :tool/args {:cwd (str tmp)}})]
          (is (= :ok (:status r)))
          (is (str/includes? (:stdout r) "+TWO-UNSTAGED"))
          (is (not (str/includes? (:stdout r) "+BETA-STAGED")))))

      (testing ":staged true shows staged a.txt change"
        (let [r (tool/execute-tool-request {:tool/name "git_diff"
                                            :tool/args {:cwd (str tmp) :staged true}})]
          (is (= :ok (:status r)))
          (is (str/includes? (:stdout r) "+BETA-STAGED"))
          (is (not (str/includes? (:stdout r) "+TWO-UNSTAGED")))))

      (testing ":stat true returns compact file summary"
        (let [r (tool/execute-tool-request {:tool/name "git_diff"
                                            :tool/args {:cwd (str tmp) :stat true}})]
          (is (= :ok (:status r)))
          (is (str/includes? (:stdout r) "b.txt"))))

      (testing ":path scopes diff to one file"
        (let [r (tool/execute-tool-request {:tool/name "git_diff"
                                            :tool/args {:cwd (str tmp) :path "a.txt"}})]
          (is (= :ok (:status r)))
          (is (str/blank? (:stdout r)))))

      (testing ":ref compares against commit range"
        (p/shell {:dir (str tmp) :out :string :err :string} "git" "commit" "-q" "-m" "second")
        (let [r (tool/execute-tool-request {:tool/name "git_diff"
                                            :tool/args {:cwd (str tmp) :ref "HEAD~1..HEAD"}})]
          (is (= :ok (:status r)))
          (is (str/includes? (:stdout r) "+BETA-STAGED"))))

      (testing "rejects flag injection in :ref"
        (doseq [bad ["--output=/tmp/pwn" "-p" "HEAD;rm -rf /" "HEAD $(id)"]]
          (let [r (tool/execute-tool-request {:tool/name "git_diff"
                                              :tool/args {:cwd (str tmp) :ref bad}})]
            (is (= :error (:status r)) (str bad " must be rejected"))
            (is (false? (:executed? r))))))

      (testing "bounds oversized output with :truncated? and :total-chars"
        (spit (str (fs/path tmp "big.txt")) (apply str (repeat 200 "line of diff content 0123456789\n")))
        (p/shell {:dir (str tmp) :out :string :err :string} "git" "add" "big.txt")
        (let [r (tool/execute-tool-request {:tool/name "git_diff"
                                            :tool/args {:cwd (str tmp) :staged true :max_chars 500}})]
          (is (= :ok (:status r)))
          (is (true? (:truncated? r)))
          (is (> (:total-chars r) 500))
          (is (<= (count (:stdout r)) 620))))
      (finally
        (platform/delete-tree-safe! tmp)))))

(deftest git-diff-wiring-schema-safe-auto-modes-and-aliases-test
  (let [by-name (into {} (map (fn [d] [(get-in d [:function :name]) (:function d)])
                              tools/definitions))]
    (is (contains? by-name "git_diff"))
    (is (contains? common/safe-auto-tools "git_diff"))
    (doseq [m [:architect :review :research]]
      (is (true? (modes/tool-allowed? m "git_diff"))
          (str "git_diff must be allowed in read-only mode " m)))
    (is (= "git_diff" (:tool/name (common/normalize-request {:tool/name "gitDiff" :tool/args {}}))))))
