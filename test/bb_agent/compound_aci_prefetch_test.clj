(ns bb-agent.compound-aci-prefetch-test
  "ADR 0141: Batch read_file (`paths`), compound edit_file (`verify_cmd`),
   batch shell (`commands`) + failure footprint, Turn-0 deterministic
   context prefetcher, and shell/read_file streak-to-CodeMode nudger."
  (:require [babashka.fs :as fs]
            [bb-agent.prefetch :as prefetch]
            [bb-agent.tool :as tool]
            [bb-agent.tool-efficiency :as te]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-dir [f]
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-aci-"}))]
    (try
      (f dir)
      (finally
        (fs/delete-tree dir)))))

(deftest batch-read-file-reads-multiple-paths-in-one-call
  (with-temp-dir
   (fn [dir]
     (let [f1 (str (fs/path dir "a.txt"))
           f2 (str (fs/path dir "b.txt"))]
       (spit f1 "line1\nline2\nline3\n")
       (spit f2 "alpha\nbeta\ngamma\n")
       (let [res (tool/handle-tool-request
                  {:tool/name "read_file"
                   :tool/args {:paths [{:path f1 :start_line 2 :end_line 3}
                                       {:path f2 :start_line 1 :end_line 1}]}
                   :approval/policy :auto-all}
                  {:session/id "s-batch-read"})]
         (is (= :ok (:status res)) (pr-str res))
         (is (= 2 (count (:files res))))
         (is (= "line2\nline3" (:content (first (:files res)))))
         (is (= "alpha" (:content (second (:files res))))))))))

(deftest compound-edit-file-runs-inline-verify-cmd
  (with-temp-dir
   (fn [dir]
     (let [f1 (str (fs/path dir "hello.txt"))]
       (spit f1 "hello world\n")
       (let [res (tool/handle-tool-request
                  {:tool/name "edit_file"
                   :tool/args {:path f1
                               :old_text "world"
                               :new_text "theseus"
                               :verify_cmd "grep -q theseus hello.txt && echo VERIFIED"}
                   :approval/policy :auto-all}
                  {:cwd dir :session/id "s-edit-ver"})]
         (is (= :ok (:status res)) (pr-str res))
         (is (true? (get-in res [:verify :ok?])))
         (is (= 0 (get-in res [:verify :exit/code])))
         (is (str/includes? (get-in res [:verify :stdout]) "VERIFIED")))))))

(deftest batch-shell-commands-and-failure-footprint
  (with-temp-dir
   (fn [dir]
     (testing "commands array runs sequentially in one tool call"
       (let [res (tool/handle-tool-request
                  {:tool/name "shell"
                   :tool/args {:commands ["echo one" "echo two"]
                               :cwd dir}
                   :approval/policy :auto-all}
                  {:cwd dir})]
         (is (= :ok (:status res)) (pr-str res))
         (is (= 2 (count (:results res))))
         (is (str/includes? (:stdout (first (:results res))) "one"))
         (is (str/includes? (:stdout (second (:results res))) "two"))))

     (testing "failing shell command extracts structured failure footprint"
       (let [res (tool/handle-tool-request
                  {:tool/name "shell"
                   :tool/args {:cmd "echo 'FAIL in (my-test) (src/foo.clj:42)'; echo 'expected: (= 1 2)'; exit 1"
                               :cwd dir}
                   :approval/policy :auto-all}
                  {:cwd dir})]
         (is (= :error (:status res)))
         (is (seq (:failure/footprint res)))
         (is (some #(str/includes? % "FAIL in (my-test)") (:failure/footprint res))))))))

(deftest batch-shell-preserves-per-command-execution-and-timeout
  (with-temp-dir
   (fn [dir]
     (let [res (tool/handle-tool-request
                {:tool/name "shell"
                 :tool/args {:commands ["sleep 5" "exit 124" "printf ok"]
                             :cwd dir :timeout-ms 500 :fail_fast false}
                 :approval/policy :auto-all}
                {:cwd dir})]
       (is (= [{:status :error :exit/code 124 :executed? true :timeout-ms 500 :timed-out? true}
               {:status :error :exit/code 124 :executed? true :timeout-ms 500}
               {:status :ok :exit/code 0 :executed? true :timeout-ms 500}]
              (mapv #(select-keys % [:status :exit/code :executed? :timeout-ms :timed-out?])
                    (:results res))))))))

(deftest turn-0-deterministic-prefetch-extracts-mentioned-paths
  (with-temp-dir
   (fn [dir]
     (let [sub (fs/path dir "src" "demo.clj")]
       (fs/create-dirs (fs/parent sub))
       (spit (str sub) "(ns demo)\n(defn greet [x] (str \"hi \" x))\n")
       (let [paths (prefetch/extract-prompt-paths "fix the bug in src/demo.clj and check missing/nope.clj" dir)
             block (prefetch/prefetch-block "fix the bug in src/demo.clj" dir)]
         (is (= ["src/demo.clj"] paths))
         (is (string? block))
         (is (str/includes? block "src/demo.clj"))
         (is (str/includes? block "(defn greet [x]"))
         (is (nil? (prefetch/prefetch-block "hello how are you?" dir))))))))

(deftest tool-efficiency-nudges-shell-and-read-file-streaks
  (te/reset-session! "s-streak")
  (is (nil? (te/record-and-advise! "s-streak" "shell" {:cmd "echo 1"} {:status :ok})))
  (let [hint (te/record-and-advise! "s-streak" "shell" {:cmd "echo 2"} {:status :ok})]
    (is (string? hint))
    (is (or (str/includes? hint "commands") (str/includes? hint "run_workflow"))))
  (te/reset-session! "s-rstreak")
  (is (nil? (te/record-and-advise! "s-rstreak" "read_file" {:path "a"} {:status :ok})))
  (is (nil? (te/record-and-advise! "s-rstreak" "read_file" {:path "b"} {:status :ok})))
  (let [hint (te/record-and-advise! "s-rstreak" "read_file" {:path "c"} {:status :ok})]
    (is (string? hint))
    (is (or (str/includes? hint "paths") (str/includes? hint "run_workflow")))))
