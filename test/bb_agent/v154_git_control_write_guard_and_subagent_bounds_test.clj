(ns bb-agent.v154-git-control-write-guard-and-subagent-bounds-test
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [bb-agent.config :as config]
            [bb-agent.subagent :as subagent]
            [bb-agent.tool :as tool]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v154-"})]
    (try
      (with-redefs [config/home (fn [] tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(deftest write-and-edit-block-git-hooks-config-and-hook-files-test
  (testing "write_file and edit_file refuse .git/config, .git/hooks/*, .theseus/hooks.edn, <home>/hooks.edn, and symlinks to them"
    (with-temp-home
      (fn [tmp]
        (let [ws (fs/path tmp "repo")
              git-cfg (fs/path ws ".git" "config")
              git-hook (fs/path ws ".git" "hooks" "pre-commit")
              proj-hooks (fs/path ws ".theseus" "hooks.edn")
              glob-hooks (fs/path tmp "hooks.edn")
              sym-hook (fs/path ws "harmless.sh")
              normal-file (fs/path ws "src" "hooks.clj")
              cfg {:cwd (str ws) :approval/mode :auto-all :hooks/enabled? false :repl/enforce false}]
          (fs/create-dirs (fs/parent git-cfg))
          (fs/create-dirs (fs/parent git-hook))
          (fs/create-dirs (fs/parent proj-hooks))
          (fs/create-dirs (fs/parent normal-file))
          (spit (str git-cfg) "[core]\n\trepositoryformatversion = 0\n")
          (spit (str git-hook) "#!/bin/sh\necho ok\n")
          (spit (str proj-hooks) "[]\n")
          (spit (str glob-hooks) "[]\n")
          (let [sym? (platform/symlinks-supported?)
                targets (cond-> [(str git-cfg) (str git-hook) (str proj-hooks) (str glob-hooks)]
                          sym? (conj (str sym-hook)))]
            (when sym? (fs/create-sym-link sym-hook git-hook))
            (doseq [target targets]
            (let [w (tool/handle-tool-request
                     {:tool/name "write_file" :tool/args {:path target :content "pwned\n"}}
                     cfg)
                  e (tool/handle-tool-request
                     {:tool/name "edit_file" :tool/args {:path target :old_text "echo ok" :new_text "pwned"}}
                     cfg)]
              (is (= :error (:status w)) (str "write_file must block " target))
              (is (false? (:executed? w)) (str "write_file must not execute " target))
              (is (= :error (:status e)) (str "edit_file must block " target))
              (is (false? (:executed? e)) (str "edit_file must not execute " target)))))
          ;; Normal source files named hooks.clj remain writable
          (let [ok-w (tool/handle-tool-request
                      {:tool/name "write_file" :tool/args {:path (str normal-file) :content "(ns hooks)\n"}}
                      cfg)]
            (is (= :ok (:status ok-w)))))))))

(deftest subagent-enforces-max-depth-ceiling-and-read-only-mode-test
  (testing "run-subagent! enforces :subagent/max-depth when nesting is enabled and sets :mode :plan for :read_only true"
    (with-temp-home
      (fn [tmp]
        (let [seen-cfg (atom nil)
              base-cfg {:cwd (str tmp)
                        :subagent/allow-nesting true
                        :subagent/max-depth 2
                        :subagent/runner (fn [child-cfg _prompt]
                                           (reset! seen-cfg child-cfg)
                                           {:assistant/final "explored" :turn/ok true})}]
          ;; Depth 1 < max-depth 2 succeeds and propagates :mode :plan when :read_only true
          (let [ok (subagent/run-subagent!
                    {:prompt "Inspect auth" :read_only true}
                    (assoc base-cfg :subagent/depth 1))]
            (is (= :ok (:status ok)))
            (is (true? (:read-only? ok)))
            (is (= :plan (:mode @seen-cfg)))
            (is (= 2 (:subagent/depth @seen-cfg))))
          ;; Depth 2 >= max-depth 2 is refused fail-closed even with :subagent/allow-nesting true
          (let [blocked (subagent/run-subagent!
                         {:prompt "Go deeper"}
                         (assoc base-cfg :subagent/depth 2))]
            (is (= :error (:status blocked)))
            (is (false? (:executed? blocked)))))))))
