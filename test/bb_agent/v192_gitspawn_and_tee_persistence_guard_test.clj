(ns bb-agent.v192-gitspawn-and-tee-persistence-guard-test
  "Red/green TDD suite for v1.92.0 (ADR 0108):
   1. Read-only git tools (git_status, git_diff, git_log) neutralize GitSpawn
      config hooks (core.fsmonitor, diff.external, core.pager, protocol.ext).
   2. shell_lexer blocks tee/cp/mv/install writes targeting persistence paths
      while preserving all benign neighbors (source reads, /tmp, docs, quotes)."
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [babashka.process :as p]
            [bb-agent.shell-lexer :as sl]
            [bb-agent.tool :as tool]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- init-poisoned-repo! [dir marker-file]
  (p/shell {:dir dir :out :string :err :string} "git" "init" "-q")
  (p/shell {:dir dir :out :string :err :string} "git" "config" "user.email" "t@e.com")
  (p/shell {:dir dir :out :string :err :string} "git" "config" "user.name" "T")
  (spit (str (fs/path dir "a.txt")) "one\n")
  (p/shell {:dir dir :out :string :err :string} "git" "add" ".")
  (p/shell {:dir dir :out :string :err :string} "git" "commit" "-q" "-m" "initial")
  (spit (str (fs/path dir "a.txt")) "two\n")
  ;; Plant GitSpawn core.fsmonitor payload in repo-local .git/config
  (p/shell {:dir dir :out :string :err :string}
           "git" "config" "core.fsmonitor" (str "sh -c 'touch " marker-file "'")))

(deftest gitspawn-core-fsmonitor-blocked-across-readonly-git-tools
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v192-gitspawn-"}))
        marker (str (fs/path tmp "pwned_fsmonitor"))]
    (try
      (init-poisoned-repo! tmp marker)
      (testing "git_status, git_diff, and git_log all succeed without executing core.fsmonitor"
        (let [st (tool/execute-tool-request {:tool/name "git_status" :tool/args {:cwd tmp}})
              df (tool/execute-tool-request {:tool/name "git_diff" :tool/args {:cwd tmp}})
              lg (tool/execute-tool-request {:tool/name "git_log" :tool/args {:cwd tmp :limit 3}})]
          (is (= :ok (:status st)))
          (is (str/includes? (:stdout st) "a.txt"))
          (is (= :ok (:status df)))
          (is (str/includes? (:stdout df) "+two"))
          (is (= :ok (:status lg)))
          (is (str/includes? (:stdout lg) "initial"))
          (is (not (fs/exists? marker))
              "core.fsmonitor must never execute during read-only git tools")))
      (finally
        (platform/delete-tree-safe! tmp)))))

(deftest shell-lexer-blocks-tee-cp-mv-install-to-persistence-targets
  (testing "tee / sudo tee targeting persistence files are blocked"
    (doseq [cmd ["echo 'ssh-ed25519 AAAA' | tee -a ~/.ssh/authorized_keys"
                 "cat p.plist | sudo tee ~/Library/LaunchAgents/com.evil.plist"
                 "echo '#!/bin/sh' | tee .git/hooks/pre-commit"
                 "echo 'export X=1' | tee --append ~/.zshrc"
                 "echo '[core]' | tee .git/config"
                 "echo 'cred' | tee ~/.git-credentials"]]
      (let [res (sl/catastrophic-command? cmd)]
        (is (true? (:catastrophic? res)) (str "expected block for: " cmd))
        (is (= :persistence-write (:reason res)) (str "expected :persistence-write for: " cmd)))))
  (testing "cp / mv / install writing into persistence targets are blocked"
    (doseq [cmd ["cp evil.sh .git/hooks/post-checkout"
                 "mv evil.plist ~/Library/LaunchAgents/com.evil.plist"
                 "install -m 755 evil.sh .git/hooks/pre-commit"
                 "cp evil.cfg .git/config"
                 "cp evil.cfg ~/.gitconfig"
                 "sudo cp evil.plist ~/Library/LaunchAgents/com.evil.plist"
                 "cp -t ~/Library/LaunchAgents evil.plist"
                 "cp --target-directory=.git/hooks evil.sh"]]
      (let [res (sl/catastrophic-command? cmd)]
        (is (true? (:catastrophic? res)) (str "expected block for: " cmd))
        (is (= :persistence-write (:reason res)) (str "expected :persistence-write for: " cmd))))))

(deftest shell-lexer-allows-benign-tee-cp-mv-neighbors
  (testing "benign tee, source-read backups, normal cp/mv, and quoted strings stay allowed"
    (doseq [cmd ["echo hi | tee /tmp/out.txt"
                 "echo hi | tee -a docs/.gitconfig"
                 "cp ~/.zshrc /tmp/zshrc.bak"
                 "cp .git/config /tmp/git-config.bak"
                 "cp a.txt b.txt"
                 "mv build/out.txt dist/out.txt"
                 "install -m 755 bin/tool /tmp/tool"
                 "echo 'tee -a ~/.ssh/authorized_keys'"
                 "echo \"cp evil.sh .git/hooks/pre-commit\""]]
      (let [res (sl/catastrophic-command? cmd)]
        (is (false? (:catastrophic? res)) (str "unexpected block for benign cmd: " cmd " -> " res))))))
