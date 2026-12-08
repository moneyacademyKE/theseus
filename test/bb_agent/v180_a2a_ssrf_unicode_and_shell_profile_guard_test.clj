(ns bb-agent.v180-a2a-ssrf-unicode-and-shell-profile-guard-test
  "ADR 0096 (v1.80.0): a2a_task non-localhost SSRF + invisible-Unicode reply
   sanitization, and user-home shell profile write protection with full
   benign-neighbor false-positive coverage."
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [bb-agent.a2a-client :as a2a]
            [bb-agent.a2a-tool :as a2a-tool]
            [bb-agent.tool.path :as tpath]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest a2a-tool-blocks-non-localhost-ssrf-and-allows-local-bridge-test
  (let [called (atom [])]
    (with-redefs [a2a/run-task (fn [opts]
                                 (swap! called conj (:base-url opts))
                                 {:ok? true :task-id "t1" :text "ok\u200B\u202E café"})]
      (testing "blocks metadata, RFC1918, CGNAT, and IPv4-mapped IPv6 targets"
        (doseq [bad-url ["http://169.254.169.254/latest/meta-data"
                         "http://10.0.0.1:8080"
                         "http://192.168.1.5:9000"
                         "http://100.64.0.1:8080"
                         "http://[::ffff:169.254.169.254]"]]
          (let [res (a2a-tool/a2a-task {:url bad-url :text "ping"})]
            (is (= :error (:status res)) (str bad-url " must be blocked"))
            (is (false? (:executed? res)))))
        (is (empty? @called) "blocked SSRF URLs must never reach a2a/run-task"))

      (testing "allows local OpenCrabs bridge and public HTTPS endpoints, stripping invisible Unicode"
        (let [res (a2a-tool/a2a-task {:url "http://127.0.0.1:18790" :text "hello"})
              pub (a2a-tool/a2a-task {:url "https://example.com" :text "hello"})]
          (is (= :ok (:status res)))
          (is (= :ok (:status pub)))
          (is (= ["http://127.0.0.1:18790" "https://example.com"] @called))
          (is (not (str/includes? (:output res) "\u200B")))
          (is (not (str/includes? (:output res) "\u202E")))
          (is (str/includes? (:output res) "café")
              "normal UTF-8 text must be preserved"))))))

(deftest protected-write-path-blocks-home-shell-profiles-and-allows-repo-dotfiles-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v180-prof-"})]
    (try
      (testing "blocks writes to user-home shell startup/profile dotfiles"
        (doseq [p ["~/.bashrc" "~/.zshrc" "~/.bash_profile"
                   "~/.zprofile" "~/.profile" "~/.zshenv"]]
          (is (true? (tpath/protected-write-path? p))
              (str p " must be write-protected"))
          (is (false? (tpath/protected-secret-path? p))
              (str p " must remain readable via read_file"))))

      (testing "blocks symlink pointing to ~/.zshrc"
        (when (platform/symlinks-supported?)
          (let [uh (System/getProperty "user.home")
                link (fs/path tmp "innocent.sh")]
            (fs/create-sym-link link (fs/path uh ".zshrc"))
            (is (true? (tpath/protected-write-path? link))))))

      (testing "allows repo-local dotfiles and similarly named files without false positives"
        (doseq [p [(fs/path tmp "dotfiles" ".zshrc")
                   (fs/path tmp "docs" "bashrc.example")
                   (fs/path tmp "src" "profile.clj")
                   (fs/path tmp ".bashrc")]]
          (is (false? (tpath/protected-write-path? p))
              (str p " inside repo must remain writable"))))
      (finally
        (fs/delete-tree tmp)))))
