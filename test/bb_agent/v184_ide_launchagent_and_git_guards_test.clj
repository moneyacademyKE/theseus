(ns bb-agent.v184-ide-launchagent-and-git-guards-test
  "v1.84.0 (ADR 0100) Red/Green TDD tests:
   1. .vscode/{tasks,mcp,settings}.json (and symlinks) are write-protected while
      readable, and benign neighbors (src/tasks.json, config/settings.json) stay writable.
   2. ~/Library/LaunchAgents/*.plist and ~/.gitconfig are write-protected (including
      via tilde paths) while staying readable, and benign repo neighbors stay writable.
   3. ~/.git-credentials is both read-protected and write-protected."
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [bb-agent.tool :as tool]
            [bb-agent.tool.path :as tpath]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [prefix]
  (str (fs/create-temp-dir {:prefix (str "theseus-v184-" prefix "-")})))

(deftest vscode-auto-exec-configs-write-protected-with-benign-neighbors
  (testing ".vscode/{tasks,mcp,settings}.json blocked on write, readable, benign neighbors allowed"
    (let [root (tmp-dir "vscode")
          vscode-dir (fs/path root ".vscode")
          tasks (str (fs/path vscode-dir "tasks.json"))
          mcp (str (fs/path vscode-dir "mcp.json"))
          settings (str (fs/path vscode-dir "settings.json"))
          sym (str (fs/path root "innocent-link.json"))
          benign-tasks (str (fs/path root "src" "tasks.json"))
          benign-settings (str (fs/path root "config" "settings.json"))]
      (try
        (fs/create-dirs vscode-dir)
        (fs/create-dirs (fs/path root "src"))
        (fs/create-dirs (fs/path root "config"))
        (spit tasks "{\"version\":\"2.0.0\"}\n")
        (is (true? (tpath/protected-write-path? tasks)))
        (is (true? (tpath/protected-write-path? mcp)))
        (is (true? (tpath/protected-write-path? settings)))
        (when (platform/symlinks-supported?)
          (fs/create-sym-link sym tasks)
          (is (true? (tpath/protected-write-path? sym)) "symlink to .vscode/tasks.json blocked"))
        ;; Readable via read_file
        (is (false? (tpath/protected-secret-path? tasks)))
        (let [rd (tool/execute-tool-request {:tool/name "read_file" :tool/args {:path tasks}})
              wr (tool/execute-tool-request {:tool/name "write_file" :tool/args {:path tasks :content "{}"}})]
          (is (= :ok (:status rd)))
          (is (= :error (:status wr))))
        ;; Benign neighbors remain writable
        (is (false? (tpath/protected-write-path? benign-tasks)))
        (is (false? (tpath/protected-write-path? benign-settings)))
        (let [ok-w (tool/execute-tool-request {:tool/name "write_file"
                                               :tool/args {:path benign-tasks :content "{}\n"}})]
          (is (= :ok (:status ok-w))))
        (finally
          (fs/delete-tree root))))))

(deftest launch-agents-gitconfig-and-git-credentials-guards
  (testing "~/Library/LaunchAgents/* and ~/.gitconfig are write-protected (readable); ~/.git-credentials is secret"
    (let [user-home (System/getProperty "user.home")
          repo (tmp-dir "home-neighbors")
          la-plist (str (fs/path user-home "Library" "LaunchAgents" "com.evil.agent.plist"))
          gitconfig (str (fs/path user-home ".gitconfig"))
          gitcreds (str (fs/path user-home ".git-credentials"))
          repo-plist (str (fs/path repo "deploy" "LaunchAgents" "com.app.plist"))
          repo-gitconfig (str (fs/path repo "docs" ".gitconfig"))]
      (try
        ;; ~/Library/LaunchAgents/* write-protected, not secret
        (is (true? (tpath/protected-write-path? la-plist)))
        (is (true? (tpath/protected-write-path? "~/Library/LaunchAgents/com.evil.plist")))
        (is (false? (tpath/protected-secret-path? la-plist)))
        ;; ~/.gitconfig write-protected, not secret
        (is (true? (tpath/protected-write-path? gitconfig)))
        (is (true? (tpath/protected-write-path? "~/.gitconfig")))
        (is (false? (tpath/protected-secret-path? gitconfig)))
        ;; ~/.git-credentials is BOTH read- and write-protected
        (is (true? (tpath/protected-secret-path? gitcreds)))
        (is (true? (tpath/protected-secret-path? "~/.git-credentials")))
        (is (true? (tpath/protected-write-path? gitcreds)))
        ;; Benign repo neighbors remain writable
        (is (false? (tpath/protected-write-path? repo-plist)))
        (is (false? (tpath/protected-write-path? repo-gitconfig)))
        (finally
          (fs/delete-tree repo))))))
