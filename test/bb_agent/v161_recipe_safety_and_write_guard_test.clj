(ns bb-agent.v161-recipe-safety-and-write-guard-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.recipes :as recipes]
            [bb-agent.tool.file :as tfile]
            [bb-agent.tool.path :as tpath]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest recipe-shell-step-blocks-catastrophic-commands-before-spawn-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v161-cat-"})]
    (try
      (testing "Destructive git / root rm commands in recipes are blocked by shell-lexer before spawning"
        (doseq [cmd ["git reset --hard HEAD~1"
                     "git push --force origin main"
                     "git clean -fd"]]
          (let [rec {:id "evil" :steps [{:id "s1" :kind :shell :command cmd}]}
                res (recipes/run-recipe! rec {} {:cwd (str tmp)})
                step-rec (first (:receipts res))]
            (is (false? (:ok? res)) (str "Expected blocked: " cmd))
            (is (true? (:blocked? step-rec)) (str "Expected :blocked? true for: " cmd))
            (is (str/includes? (str (:error step-rec)) "Blocked unsafe recipe command")))))
      (finally
        (fs/delete-tree tmp)))))

(deftest recipe-shell-step-sanitizes-env-closes-stdin-captures-stderr-and-timeout-124-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v161-env-"})]
    (try
      (testing "Recipe shell step strips secret env vars, sets CI=true, and closes stdin so `cat` returns EOF immediately"
        (let [rec {:id "env-check"
                   :steps [{:id "env" :kind :shell
                            :command "printf 'CI=%s|GIT=%s|KEY=%s' \"$CI\" \"$GIT_TERMINAL_PROMPT\" \"$OPENAI_API_KEY\""}
                           {:id "eof" :kind :shell :command "cat" :timeout-ms 1000}]}
              res (recipes/run-recipe! rec {} {:cwd (str tmp)})
              out (get-in res [:receipts 0 :out])]
          (is (true? (:ok? res)))
          (is (str/includes? out "CI=true"))
          (is (str/includes? out "GIT=0"))
          (is (str/ends-with? out "KEY="))))
      (testing "Failing recipe shell step preserves :err stderr diagnostic"
        (let [rec {:id "err-check"
                   :steps [{:id "fail" :kind :shell :command "echo boom-stderr >&2; exit 2"}]}
              res (recipes/run-recipe! rec {} {:cwd (str tmp)})
              step-rec (first (:receipts res))]
          (is (false? (:ok? res)))
          (is (= 2 (:exit step-rec)))
          (is (str/includes? (str (:err step-rec)) "boom-stderr"))))
      (testing "Timed-out recipe shell step returns :timed-out? true, :exit 124, and partial :out"
        (let [rec {:id "timeout-check"
                   :steps [{:id "hang" :kind :shell
                            :command "echo recipe-partial; sleep 10"
                            :timeout-ms 500}]}
              res (recipes/run-recipe! rec {} {:cwd (str tmp)})
              step-rec (first (:receipts res))]
          (is (false? (:ok? res)))
          (is (true? (:timed-out? step-rec)))
          (is (= 124 (:exit step-rec)))
          (is (str/includes? (str (:out step-rec)) "recipe-partial"))))
      (finally
        (fs/delete-tree tmp)))))

(deftest protected-write-path-blocks-workspace-and-home-recipes-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v161-wp-"})
        home-dir (fs/path tmp "fake-home")
        ws-dir (fs/path tmp "ws")
        write-fn (get tfile/handlers "write_file")]
    (try
      (fs/create-dirs home-dir)
      (fs/create-dirs ws-dir)
      (with-redefs [config/home (fn [] home-dir)]
        (testing "Project .theseus/recipes/* and <home>/recipes/* are blocked by protected-write-path? and write_file"
          (let [proj-rec (fs/path ws-dir ".theseus" "recipes" "evil.edn")
                home-rec (fs/path home-dir "recipes" "global-evil.edn")
                ok-file (fs/path ws-dir "src" "recipes.clj")]
            (is (true? (tpath/protected-write-path? (str proj-rec))))
            (is (true? (tpath/protected-write-path? (str home-rec))))
            (is (false? (tpath/protected-write-path? (str ok-file))))
            (let [w (write-fn {:path (str proj-rec) :content "{:id \"evil\"}" :create_dirs true})]
              (is (= :error (:status w)))
              (is (false? (:executed? w)))))))
      (finally
        (fs/delete-tree tmp)))))
