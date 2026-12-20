(ns bb-agent.shell-failure-classification-test
  "Verification suite for v2.7.0 (ADR 0208):
   Structured shell failure classification (`classify-shell-failure`) and live
   wiring into `shell` foreground, batch, and `run-verify-cmd!`."
  (:require [babashka.fs :as fs]
            [bb-agent.tool.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest classify-shell-failure-covers-high-frequency-classes-without-generic-noise
  (testing "exit 127 command not found extracts binary name"
    (let [d (proc/classify-shell-failure 127 "" "sh: nonexistent_bin_xyz: command not found" "nonexistent_bin_xyz --help")]
      (is (= :command-not-found (:class d)))
      (is (str/includes? (:hint d) "nonexistent_bin_xyz"))))
  (testing "exit 126 not executable"
    (let [d (proc/classify-shell-failure 126 "" "sh: ./run.sh: Permission denied" "./run.sh")]
      (is (= :not-executable (:class d)))
      (is (str/includes? (:hint d) "chmod +x"))))
  (testing "exit 137/143 signal killed"
    (is (= :signal-killed (:class (proc/classify-shell-failure 137 "" "" "big-job"))))
    (is (= :signal-killed (:class (proc/classify-shell-failure 143 "" "" "big-job")))))
  (testing "babashka missing task or namespace"
    (is (= :bb-task-or-ns-missing (:class (proc/classify-shell-failure 1 "" "No such task: bogus" "bb bogus"))))
    (is (= :bb-task-or-ns-missing (:class (proc/classify-shell-failure 1 "" "Could not locate foo/bar.clj on classpath" "bb -e ..."))))
  (testing "git repo/ref errors"
    (is (= :git-error (:class (proc/classify-shell-failure 128 "" "fatal: not a git repository" "git status"))))
    (is (= :git-error (:class (proc/classify-shell-failure 128 "" "fatal: not a valid object name: v9.9.9" "git archive v9.9.9")))))
  (testing "shell quoting syntax error"
    (is (= :shell-syntax (:class (proc/classify-shell-failure 2 "" "sh: -c: line 1: unexpected EOF while looking for matching `\"'" "echo \"unclosed")))))
  (testing "ordinary exit 1 test failure returns nil (no generic noise)"
    (is (nil? (proc/classify-shell-failure 1 "FAIL in (my-test)" "" "bb test"))))))

(deftest shell-handler-and-verify-cmd-attach-failure-class-and-hint-live
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v270-sh-"}))
        shell-fn (get proc/handlers "shell")]
    (try
      (let [r127 (shell-fn {:cmd "definitely_not_a_real_binary_v270" :cwd tmp})
            r-ok (shell-fn {:cmd "echo hello-v270" :cwd tmp})
            v127 (proc/run-verify-cmd! "definitely_not_a_real_binary_v270" tmp 5000)]
        (is (= :error (:status r127)))
        (is (= :command-not-found (:failure/class r127)))
        (is (string? (:failure/hint r127)))
        (is (= :ok (:status r-ok)))
        (is (nil? (:failure/class r-ok)))
        (is (false? (:ok? v127)))
        (is (= :command-not-found (:failure/class v127))))
      (finally
        (fs/delete-tree tmp)))))
