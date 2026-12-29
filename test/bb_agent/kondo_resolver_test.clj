(ns bb-agent.kondo-resolver-test
  "Worktree phantom-red contract.

  clj-kondo is installed at the repo root's `.tools/bin`, so any resolver
  anchored on `../.tools/bin` resolves only when the repo IS the cwd's parent:
  from `<repo>/.worktree/<name>` it missed and the graph suites died with
  `IOException: Cannot run program \"clj-kondo\"`. These tests pin the ancestor
  walk that fixes it, the precedence order, and the refusal message."
  (:require [babashka.fs :as fs]
            [bb-agent.kondo :as kondo]
            [clojure.test :refer [deftest is testing]]))

(deftest locate-prefers-kondo-bin-over-path
  (is (= "/explicit/clj-kondo"
         (kondo/locate {:kondo-bin "/explicit/clj-kondo"
                        :path-bin "/path/clj-kondo"
                        :cwd (fs/path "/repo")
                        :exists? #(contains? #{"/explicit/clj-kondo" "/path/clj-kondo"} %)
                        :app-dirs []}))))

(deftest locate-uses-path-when-env-missing
  (is (= "/path/clj-kondo"
         (kondo/locate {:path-bin "/path/clj-kondo"
                        :cwd (fs/path "/repo")
                        :exists? #(= % "/path/clj-kondo")
                        :app-dirs []}))))

(deftest locate-walks-ancestors-for-worktree-tools-bin
  (testing "cwd inside .worktree/<name> still finds the repo-root .tools"
    (let [tools "/repo/.tools/bin/clj-kondo"]
      (is (= tools
             (kondo/locate {:cwd (fs/path "/repo/.worktree/w1")
                            :exists? #(= % tools)
                            :app-dirs []}))))))

(deftest locate-prefers-the-nearest-ancestor
  (let [inner "/repo/.worktree/.tools/bin/clj-kondo"
        outer "/repo/.tools/bin/clj-kondo"]
    (is (= inner
           (kondo/locate {:cwd (fs/path "/repo/.worktree/w1")
                          :exists? #(contains? #{inner outer} %)
                          :app-dirs []})))))

(deftest locate-returns-nil-when-nothing-exists
  (is (nil? (kondo/locate {:cwd (fs/path "/repo/.worktree/w1")
                           :exists? (constantly false)
                           :app-dirs []}))))

(deftest locate-finds-a-real-file-in-a-real-worktree-layout
  (fs/with-temp-dir [tmp {}]
    (let [repo (fs/path tmp "repo")
          bin (fs/path repo ".tools" "bin" "clj-kondo")
          cwd (fs/path repo ".worktree" "w1")]
      (fs/create-dirs (fs/parent bin))
      (fs/create-dirs cwd)
      (spit (str bin) "#!/bin/sh\nexit 0\n")
      (fs/set-posix-file-permissions bin "rwxr-xr-x")
      (is (= (str bin)
             (kondo/locate {:cwd cwd :app-dirs []}))))))

(deftest bin-refusal-names-the-search
  (testing "the error text says where it looked, so a missing tool reads as a tool"
    (is (re-find #"\.tools/bin" kondo/searched-description))
    (is (re-find #"KONDO_BIN" kondo/searched-description))))
