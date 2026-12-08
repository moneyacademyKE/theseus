(ns bb-agent.platform-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.atomic-io :as aio]
            [bb-agent.knowledge :as knowledge]
            [bb-agent.platform :as platform]
            [bb-agent.shell-lexer :as sl]
            [bb-agent.tool.path :as tpath]
            [bb-agent.tool.process :as tproc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest path-and-uri-normalization-test
  (testing "posix-slashes normalizes Windows backslashes without touching POSIX paths"
    (is (= "brain/approval-baseline.edn" (platform/posix-slashes "brain\\approval-baseline.edn")))
    (is (= "src/bb_agent/platform.clj" (platform/posix-slashes "src/bb_agent/platform.clj")))
    (is (nil? (platform/posix-slashes nil))))

  (testing "absolute-path-str? recognizes POSIX, Windows drive, and UNC paths"
    (is (true? (platform/absolute-path-str? "/tmp/a.clj")))
    (is (true? (platform/absolute-path-str? "C:\\Users\\moe\\a.clj")))
    (is (true? (platform/absolute-path-str? "C:/Users/moe/a.clj")))
    (is (true? (platform/absolute-path-str? "\\\\server\\share\\file.txt")))
    (is (false? (platform/absolute-path-str? "src/bb_agent/core.clj"))))

  (testing "file-uri->path parses both POSIX and Windows file:// URIs"
    (let [tmp (fs/create-temp-dir {:prefix "theseus-platform-uri-"})
          f (fs/path tmp "note.txt")]
      (try
        (spit (str f) "hello-uri")
        (let [p1 (platform/file-uri->path (str "file://" f))
              p2 (platform/file-uri->path (str (.toUri f)))]
          (is (some? p1))
          (is (some? p2))
          (is (= "hello-uri" (slurp (str p1))))
          (is (= "hello-uri" (slurp (str p2)))))
        (finally
          (platform/delete-tree-safe! tmp))))))

(deftest shell-and-process-primitives-test
  (testing "shell-argv and bash-argv produce executable argv on current OS"
    (let [argv (platform/shell-argv "echo win-ok")
          res (apply p/shell {:out :string :err :string :continue true} argv)]
      (is (vector? argv))
      (is (zero? (:exit res)))
      (is (str/includes? (:out res) "win-ok"))))

  (testing "resolve-cmd-vec maps sh/bash vectors on Windows and preserves others"
    (let [resolved (platform/resolve-cmd-vec ["sh" "-c" "echo resolved"])]
      (is (vector? resolved))
      (is (= 3 (count resolved)))
      (let [res (apply p/shell {:out :string :err :string :continue true} resolved)]
        (is (zero? (:exit res)))
        (is (str/includes? (:out res) "resolved"))))
    (is (= ["git" "status"] (platform/resolve-cmd-vec ["git" "status"]))))

  (testing "pid-alive? detects live current JVM process and rejects bogus PIDs"
    (let [me (.pid (java.lang.ProcessHandle/current))]
      (is (true? (platform/pid-alive? me)))
      (is (true? (platform/pid-alive? (str me))))
      (is (false? (platform/pid-alive? -1)))
      (is (false? (platform/pid-alive? nil)))
      (is (false? (platform/pid-alive? 999999999)))))

  (testing "shell-runtime-info reports structured OS and shell metadata"
    (let [info (platform/shell-runtime-info)]
      (is (string? (:os info)))
      (is (boolean? (:windows? info)))
      (is (boolean? (:posix-perms? info)))
      (is (boolean? (:symlinks? info))))))

(deftest windows-security-and-io-hardening-test
  (testing "knowledge/tier-of classifies Windows backslash paths identically to POSIX"
    (is (= :forbidden (knowledge/tier-of "brain\\approval-baseline.edn")))
    (is (= :strict (knowledge/tier-of "brain\\knowledge\\note.md")))
    (is (= :soft (knowledge/tier-of "state\\usage.edn")))
    (is (= :instrument (knowledge/tier-of "theseus\\src\\bb_agent\\knowledge.clj"))))

  (testing "tool.path expands Windows backslash tilde and protects PowerShell/Startup"
    (let [user-home (System/getProperty "user.home")]
      (is (true? (tpath/protected-write-path?
                  (fs/path user-home "Documents" "WindowsPowerShell" "Microsoft.PowerShell_profile.ps1"))))
      (is (true? (tpath/protected-write-path?
                  (fs/path user-home "Documents" "PowerShell" "Microsoft.PowerShell_profile.ps1"))))
      (is (true? (tpath/protected-write-path?
                  (fs/path user-home "AppData" "Roaming" "Microsoft" "Windows" "Start Menu" "Programs" "Startup" "evil.bat"))))
      (is (= (fs/path user-home "foo.txt") (tpath/checked-write-path "write_file" "~\\foo.txt")))))

  (testing "shell-lexer blocks Windows persistence writes"
    (let [r1 (sl/catastrophic-command? "echo evil > %USERPROFILE%/Documents/PowerShell/Microsoft.PowerShell_profile.ps1")
          r2 (sl/catastrophic-command? "echo evil > ~/.bashrc")]
      (is (true? (:catastrophic? r1)))
      (is (= :persistence-write (:reason r1)))
      (is (true? (:catastrophic? r2)))
      (is (= :persistence-write (:reason r2)))))

  (testing "sanitized-shell-env strips secrets case-insensitively"
    (let [env (tproc/sanitized-shell-env {"Path" "C:\\Windows"
                                          "openai_api_key" "sk-secret"
                                          "theseus_auth_token" "tok-123"
                                          "ld_preload" "/tmp/bad.so"})]
      (is (= "C:\\Windows" (get env "Path")))
      (is (nil? (get env "openai_api_key")))
      (is (nil? (get env "theseus_auth_token")))
      (is (nil? (get env "ld_preload")))))

  (testing "delete-tree-safe! deletes read-only files (e.g. .git/objects) cleanly"
    (let [tmp (fs/create-temp-dir {:prefix "theseus-platform-ro-"})
          ro (fs/path tmp "sub" "readonly.obj")]
      (fs/create-dirs (fs/parent ro))
      (spit (str ro) "immutable-object")
      (.setReadOnly (fs/file ro))
      (platform/delete-tree-safe! tmp)
      (is (not (fs/exists? tmp)))))

  (testing "atomic-io write-private-file! and write-atomic-file! overwrite cleanly"
    (let [tmp (fs/create-temp-dir {:prefix "theseus-platform-aio-"})
          f1 (fs/path tmp "priv.edn")
          f2 (fs/path tmp "atom.txt")]
      (try
        (aio/write-private-file! f1 "{:v 1}")
        (aio/write-private-file! f1 "{:v 2}")
        (aio/write-atomic-file! f2 "one")
        (aio/write-atomic-file! f2 "two")
        (is (= "{:v 2}" (slurp (str f1))))
        (is (= "two" (slurp (str f2))))
        (finally
          (platform/delete-tree-safe! tmp))))))
