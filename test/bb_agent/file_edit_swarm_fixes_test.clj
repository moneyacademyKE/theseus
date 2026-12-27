(ns bb-agent.file-edit-swarm-fixes-test
  (:require [babashka.fs :as fs]
            [bb-agent.tool.file-edit :as fe]
            [bb-agent.tool.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest default-verify-cmd-timeout-is-60s
  (is (= 60000 fe/default-verify-cmd-timeout-ms))
  (let [src (slurp "src/bb_agent/tool/file_edit.clj")]
    (is (not (re-find #"run-verify-cmd!\)\s+vcmd\s+vcwd\s+30000" src))
        "no hardcoded 30000 ms verify_cmd timeout should remain in file_edit.clj")))

(deftest batch-edit-missing-path-names-index-and-keys
  (let [res (fe/edit-file! {:files [{:old_text "a" :new_text "b"}]})]
    (is (= :error (:status res)))
    (is (= 0 (:failed-index res)))
    (is (str/includes? (:error/message res) "item #0"))
    (is (str/includes? (:error/message res) ":old_text"))))

(deftest old-text-not-found-includes-actionable-tip
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-fe-tip-"}))
        f (str (fs/path dir "sample.blood"))]
    (try
      (spit f "fn foo() {\n  let x = 1\n  x + 2\n}\n")
      (let [res (fe/edit-file! {:path f
                                :old_text "fn foo() {\n  let x = 999\n}"
                                :new_text "fn foo() { 0 }"})]
        (is (= :error (:status res)))
        (is (str/includes? (:error/message res) "do NOT resend the same old_text"))
        (is (str/includes? (:error/message res) "start_line/end_line")))
      (finally
        (fs/delete-tree dir)))))

(deftest delimiter-balance-handles-strings-comments-and-transitions
  (testing "ignores delimiters inside strings and comments"
    (is (:ok? (fe/delimiter-balance "fn f() { let s = \"{{{\"; // ]))\n /* ({ */ }"))))
  (testing "warns ONLY when transitioning balanced -> unbalanced"
    (is (nil? (fe/delimiter-transition-warning "a.blood" "fn f() { }" "fn f() { let x = 1 }")))
    (is (nil? (fe/delimiter-transition-warning "a.blood" "fn f() { " "fn f() { let x = 1")))
    (is (nil? (fe/delimiter-transition-warning "notes.md" "hello { }" "hello {")))
    (let [w (fe/delimiter-transition-warning "a.blood" "fn f() {\n  1\n}" "fn f() {\n  1\n")]
      (is (string? w))
      (is (str/includes? w "Unbalanced delimiters introduced"))
      (is (str/includes? w "unclosed '{'"))))
  (testing "edit_file attaches non-blocking :warnings instead of refusing"
    (let [dir (str (fs/create-temp-dir {:prefix "theseus-fe-warn-"}))
          f (str (fs/path dir "mod.blood"))]
      (try
        (spit f "fn ok() {\n  1\n}\n")
        (let [res (fe/edit-file! {:path f :old_text "  1\n}" :new_text "  1"})]
          (is (= :ok (:status res)))
          (is (seq (:warnings res)))
          (is (str/includes? (first (:warnings res)) "Unbalanced delimiters introduced")))
        (finally
          (fs/delete-tree dir))))))

(deftest verify-cmd-uses-shared-60s-timeout
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-fe-vcmd-"}))
        f (str (fs/path dir "v.txt"))
        seen-timeout (atom nil)]
    (try
      (spit f "hello\n")
      (with-redefs [proc/run-verify-cmd! (fn [_ _ t] (reset! seen-timeout t) {:ok? true})]
        (let [res (fe/edit-file! {:path f :old_text "hello" :new_text "world" :verify_cmd "echo ok"})]
          (is (= :ok (:status res)))
          (is (= 60000 @seen-timeout))))
      (finally
        (fs/delete-tree dir)))))
