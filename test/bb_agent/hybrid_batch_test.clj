(ns bb-agent.hybrid-batch-test
  (:require [babashka.fs :as fs]
            [bb-agent.tool :as tool]
            [bb-agent.workflow-helpers :as wf-helpers]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest cwd-resolves-batch-paths-and-multifile-edit-verify-test
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-hb-"}))]
    (try
      (fs/create-dirs (fs/path dir "src"))
      (spit (str (fs/path dir "src" "a.txt")) "hello world\n")
      (spit (str (fs/path dir "src" "b.txt")) "foo bar\n")
      (let [cfg {:cwd dir :approval/mode :auto-all :repl/enforce false}
            ;; 1. Batch read_file resolves relative :paths against :cwd
            r1 (tool/handle-tool-request
                {:tool/name "read_file"
                 :tool/args {:paths ["src/a.txt" {:path "src/b.txt"}]}}
                cfg)
            ;; 2. Multi-file edit_file resolves :files paths + runs :verify_cmd in :cwd
            r2 (tool/handle-tool-request
                {:tool/name "edit_file"
                 :tool/args {:files [{:path "src/a.txt" :old_text "hello" :new_text "HI"}
                                     {:path "src/b.txt" :old_text "foo" :new_text "FOO"}]
                             :verify_cmd "grep -q HI src/a.txt && grep -q FOO src/b.txt"}}
                cfg)]
        (is (= :ok (:status r1)))
        (is (= 2 (:count r1)))
        (is (= :ok (:status r2)))
        (is (true? (:batch? r2)))
        (is (= 2 (:count r2)))
        (is (true? (get-in r2 [:verify :ok?])) "verify_cmd must execute in workspace root :cwd")
        (is (= "HI world\n" (slurp (str (fs/path dir "src" "a.txt")))))
        (is (= "FOO bar\n" (slurp (str (fs/path dir "src" "b.txt"))))))
      (finally
        (fs/delete-tree dir)))))

(deftest hybrid-prompt-injects-cwd-and-minimal-call-rules-test
  (let [p (wf-helpers/codemode-prompt-block {:tools/mode :hybrid :cwd "/tmp/my-repo"})]
    (is (str/includes? p "HYBRID MINIMAL-CALL MODE"))
    (is (str/includes? p "/tmp/my-repo"))
    (is (str/includes? p "verify_cmd"))
    (is (str/includes? p ":files"))))
