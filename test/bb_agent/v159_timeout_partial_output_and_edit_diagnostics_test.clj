(ns bb-agent.v159-timeout-partial-output-and-edit-diagnostics-test
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.tool.file :as tfile]
            [bb-agent.tool.process :as tproc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest shell-timeout-preserves-partial-output-and-sets-exit-124-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v159-sh-"})
        shell-fn (get tproc/handlers "shell")]
    (try
      (testing "Timed-out shell command preserves partial stdout/stderr and returns exit/code 124"
        (let [res (shell-fn {:cmd "echo progress-before-hang; echo err-before-hang >&2; sleep 10"
                             :cwd (str tmp)
                             :timeout-ms 500})]
          (is (= :error (:status res)))
          (is (true? (:timed-out? res)))
          (is (= 124 (:exit/code res)))
          (is (str/includes? (str (:stdout res)) "progress-before-hang"))
          (is (str/includes? (str (:stderr res)) "err-before-hang"))
          (testing "post-tool-pipeline attaches aci/exit-hint automatically for exit 124"
            (let [post (aw/post-tool-pipeline
                        {:tool/name "shell" :tool/args {:cmd "sleep 10"}}
                        res
                        {:session/id "v159-timeout-hint" :hooks/enabled? false})]
              (is (string? (:aci/exit-hint post)))
              (is (str/includes? (:aci/exit-hint post) "Timeout"))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest browser-cli-honors-timeout-and-sanitizes-env-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v159-bcli-"})
        ;; The fake CLI never connects; an IP literal keeps this fixture offline
        ;; while still going through the production URL guard.
        url "https://192.0.2.1"
        hang-script (fs/path tmp "hang-browser.sh")
        env-script (fs/path tmp "env-browser.sh")
        bcli-fn (get tproc/handlers "browser_cli")]
    (try
      (spit (str hang-script) "#!/bin/sh\necho bcli-partial\nsleep 10\n")
      (spit (str env-script) "#!/bin/sh\necho \"CI=$CI SECRET=$OPENAI_API_KEY\"\n")
      (when (platform/posix-perms-supported?)
        (fs/set-posix-file-permissions hang-script "rwxr-xr-x")
        (fs/set-posix-file-permissions env-script "rwxr-xr-x"))
      (let [script-cmd (fn [script u]
                         (if platform/windows?
                           [(or (platform/find-posix-shell) "sh") (platform/posix-slashes script) u]
                           [(str script) u]))]
        (testing "browser_cli enforces timeout-ms, kills hung child tree, and returns exit 124 + partial output"
          (with-redefs [tproc/browser-command (fn [u] (script-cmd hang-script u))]
            (let [res (bcli-fn {:url url :timeout-ms 1200})]
              (is (= :error (:status res)))
              (is (true? (:timed-out? res)))
              (is (= 124 (:exit/code res)))
              (is (str/includes? (str (:stdout res)) "bcli-partial")))))
        (testing "browser_cli injects non-interactive env and strips secret env keys"
          (with-redefs [tproc/browser-command (fn [u] (script-cmd env-script u))]
            (let [res (bcli-fn {:url url :timeout-ms 2000})]
              (is (= :ok (:status res)))
              (is (str/includes? (str (:stdout res)) "CI=true"))
              (is (str/includes? (str (:stdout res)) "SECRET="))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest edit-file-ambiguous-match-reports-line-numbers-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v159-ambig-"})
        f (fs/path tmp "sample.clj")
        edit-fn (get tfile/handlers "edit_file")]
    (try
      (spit (str f) (str "(ns sample)\n"
                         "(def a 1)\n"
                         "(defn dup [] :x)\n"
                         "(def b 2)\n"
                         "(def c 3)\n"
                         "(defn dup [] :x)\n"))
      (testing "Ambiguous exact match includes 1-based :match-lines and line numbers in error message"
        (let [res (edit-fn {:path (str f)
                            :old_text "(defn dup [] :x)"
                            :new_text "(defn dup [] :y)"})]
          (is (= :error (:status res)))
          (is (= [3 6] (:match-lines res)))
          (is (str/includes? (:error/message res) "3"))
          (is (str/includes? (:error/message res) "6"))))
      (testing "Ambiguous fuzzy-line match also reports 1-based :match-lines"
        (let [res (edit-fn {:path (str f)
                            :old_text "   (defn dup [] :x)   "
                            :new_text "(defn dup [] :y)"})]
          (is (= :error (:status res)))
          (is (= [3 6] (:match-lines res)))
          (is (str/includes? (:error/message res) "3"))
          (is (str/includes? (:error/message res) "6"))))
      (finally
        (fs/delete-tree tmp)))))

(deftest edit-file-not-found-reports-nearest-line-hint-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v159-near-"})
        f (fs/path tmp "sample.clj")
        edit-fn (get tfile/handlers "edit_file")]
    (try
      (spit (str f) (str "(ns sample)\n"
                         "(defn compute-total [items tax-rate]\n"
                         "  (* (reduce + items) (+ 1 tax-rate)))\n"
                         "(defn goodbye [] :bye)\n"))
      (testing "Missing old_text suggests the closest line number and snippet for rapid self-correction"
        (let [res (edit-fn {:path (str f)
                            :old_text "(defn compute-total [items rate]\n  (reduce + items))"
                            :new_text "(defn compute-total [items tax-rate] 0)"})]
          (is (= :error (:status res)))
          (is (= 2 (:nearest-line res)))
          (is (str/includes? (:error/message res) "line 2"))
          (is (str/includes? (:error/message res) "compute-total"))))
      (finally
        (fs/delete-tree tmp)))))
