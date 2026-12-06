(ns bb-agent.v155-destructive-git-and-crlf-bom-test
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.config :as config]
            [bb-agent.shell-lexer :as sl]
            [bb-agent.tool :as tool]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v155-"})]
    (try
      (with-redefs [config/home (fn [] tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(deftest shell-lexer-blocks-destructive-git-and-allows-safe-variants-test
  (testing "Destructive git commands are blocked at the lexer floor (including with -C dir)"
    (doseq [cmd ["git reset --hard"
                 "git -C /tmp/repo reset --hard HEAD~1"
                 "git clean -fd"
                 "git clean -fdx"
                 "git clean --force"
                 "git push --force origin main"
                 "git push -f"
                 "git checkout -- ."
                 "git restore ."
                 "git restore --staged --worktree ."]]
      (let [v (sl/catastrophic-command? cmd)]
        (is (true? (:catastrophic? v)) cmd)
        (is (= :destructive-git (:reason v)) cmd)))
    ;; Wired live in pre-tool-gate even when hooks are disabled
    (let [gate (aw/pre-tool-gate {:tool/name "shell" :tool/args {:cmd "git reset --hard HEAD"}}
                                 {:hooks/enabled? false})]
      (is (true? (:blocked? gate)))
      (is (= :shell-safety (:source gate)))))
  (testing "Safe git commands and quoted mentions pass cleanly"
    (doseq [cmd ["git status"
                 "git push --force-with-lease origin feat"
                 "git checkout feature-branch"
                 "git restore src/a.clj"
                 "echo \"git reset --hard\""
                 "git commit -m \"guard against git clean -fd\""]]
      (let [v (sl/catastrophic-command? cmd)]
        (is (false? (:catastrophic? v)) cmd)))))

(deftest edit-file-preserves-crlf-line-endings-and-utf8-bom-test
  (testing "edit_file preserves CRLF and UTF-8 BOM across exact LF old_text and line-range edits"
    (with-temp-home
      (fn [tmp]
        (let [f (str (fs/path tmp "win.txt"))
              cfg {:cwd (str tmp) :approval/mode :auto-all :hooks/enabled? false :repl/enforce false}
              initial "\uFEFFalpha\r\nbeta\r\ngamma\r\n"]
          (spit f initial)
          ;; 1. Exact old_text passed with LF against a CRLF+BOM file
          (let [r1 (tool/handle-tool-request
                    {:tool/name "edit_file"
                     :tool/args {:path f :old_text "alpha\nbeta" :new_text "alpha\nbeta-2"}}
                    cfg)]
            (is (= :ok (:status r1)))
            (is (= "\uFEFFalpha\r\nbeta-2\r\ngamma\r\n" (slurp f))))
          ;; 2. Line-range edit also preserves CRLF + BOM
          (let [r2 (tool/handle-tool-request
                    {:tool/name "edit_file"
                     :tool/args {:path f :start_line 3 :end_line 3 :new_text "gamma-2"}}
                    cfg)]
            (is (= :ok (:status r2)))
            (is (= "\uFEFFalpha\r\nbeta-2\r\ngamma-2\r\n" (slurp f)))))))))
