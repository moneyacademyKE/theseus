(ns bb-agent.v150-error-spillover-and-edit-guard-test
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.config :as config]
            [bb-agent.tool :as tool]
            [bb-agent.tool.file :as tool-file]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v150-"})]
    (try
      (with-redefs [config/home (fn [] tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(deftest error-shell-output-gets-aci-compressed-and-offloaded-test
  (testing "Failing shell (:status :error) compresses & offloads both stdout and stderr while keeping exit-hint"
    (with-temp-home
      (fn [tmp]
        (let [passing-lines (str/join "\n" (map #(str "PASS test-case-" % " ok") (range 250)))
              big-stdout (str passing-lines
                              "\nFAIL in (important-test)\nexpected: (= 1 2)\nactual: (not (= 1 2))\nRan 251 tests containing 251 assertions.\n1 failures, 0 errors.\n")
              big-stderr (str "Exception in thread \"main\" java.lang.RuntimeException: boom\n"
                              (str/join "\n" (repeat 200 "    at clojure.lang.AFn.applyTo(AFn.java:154)")))
              req {:tool/name "shell"
                   :tool/args {:cmd "bb test"}}
              raw-res {:tool/name "shell"
                       :status :error
                       :executed? true
                       :exit/code 127
                       :stdout big-stdout
                       :stderr (str "sh: bb: command not found\n" big-stderr)
                       :error/message "Shell command failed"}
              out (aw/post-tool-pipeline req raw-res {:session/id "v150-err-spill"
                                                      :hooks/enabled? false
                                                      :aci/threshold 500
                                                      :aci/max-chars 600
                                                      :autonomy/record-in-tests? true})]
          (is (= :error (:status out)))
          (is (true? (:aci/compressed? out)))
          (is (< (count (:stdout out)) (count big-stdout)))
          (is (str/includes? (:stdout out) "FAIL in (important-test)"))
          (is (string? (:aci/offload-path out)))
          (is (fs/regular-file? (:aci/offload-path out)))
          (is (str/starts-with? (str (:aci/offload-path out)) (str tmp)))
          (is (< (count (:stderr out)) (count big-stderr)))
          (is (string? (:aci/stderr-offload-path out)))
          (is (fs/regular-file? (:aci/stderr-offload-path out)))
          (is (some? (:aci/exit-hint out))))))))

(deftest edit-file-blocks-external-modification-after-read-test
  (testing "edit_file fails closed with :stale-read? true when file changed externally after read_file"
    (with-temp-home
      (fn [tmp]
        (let [target (str (fs/path tmp "sample.txt"))
              sid "v150-edit-stale-1"
              cfg {:cwd (str tmp) :session/id sid :approval/mode :auto-all :hooks/enabled? false}]
          (spit target "line1\nline2\nline3\n")
          ;; 1. Session reads file in full -> records SHA-256 snapshot
          (let [r (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path target}} cfg)]
            (is (= :ok (:status r)))
            (is (tool-file/was-fully-read? sid target)))
          ;; 2. External writer modifies file on disk
          (spit target "external-header\nline1\nline2\nline3\n")
          ;; 3. Line-range edit must be refused fail-closed
          (let [e1 (tool/handle-tool-request {:tool/name "edit_file"
                                              :tool/args {:path target
                                                          :start_line 2
                                                          :end_line 2
                                                          :new_text "patched"}}
                                             cfg)]
            (is (= :error (:status e1)))
            (is (false? (:executed? e1)))
            (is (true? (:stale-read? e1)))
            (is (= "external-header\nline1\nline2\nline3\n" (slurp target))))
          ;; 4. Re-reading refreshes snapshot -> edit succeeds
          (let [r2 (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path target}} cfg)
                e2 (tool/handle-tool-request {:tool/name "edit_file"
                                              :tool/args {:path target
                                                          :old_text "line2"
                                                          :new_text "line2-updated"}}
                                             cfg)]
            (is (= :ok (:status r2)))
            (is (= :ok (:status e2)))
            (is (= "external-header\nline1\nline2-updated\nline3\n" (slurp target))))
          ;; 5. Consecutive self-edit succeeds without re-read
          (let [e3 (tool/handle-tool-request {:tool/name "edit_file"
                                              :tool/args {:path target
                                                          :old_text "line3"
                                                          :new_text "line3-updated"}}
                                             cfg)]
            (is (= :ok (:status e3)))
            (is (= "external-header\nline1\nline2-updated\nline3-updated\n" (slurp target))))
          ;; 6. Identical-byte mtime touch does NOT trip the guard
          (fs/set-last-modified-time target (+ (System/currentTimeMillis) 5000))
          (let [e4 (tool/handle-tool-request {:tool/name "edit_file"
                                              :tool/args {:path target
                                                          :old_text "line1"
                                                          :new_text "line1-updated"}}
                                             cfg)]
            (is (= :ok (:status e4)))
            (is (= "external-header\nline1-updated\nline2-updated\nline3-updated\n" (slurp target)))))))))

(deftest edit-file-without-prior-read-still-works-test
  (testing "Surgical edit_file without a prior full read_file snapshot is preserved"
    (with-temp-home
      (fn [tmp]
        (let [target (str (fs/path tmp "direct.txt"))
              cfg {:cwd (str tmp) :session/id "v150-no-prior-read" :approval/mode :auto-all :hooks/enabled? false}]
          (spit target "hello world\n")
          (let [res (tool/handle-tool-request {:tool/name "edit_file"
                                               :tool/args {:path target
                                                           :old_text "world"
                                                           :new_text "theseus"}}
                                              cfg)]
            (is (= :ok (:status res)))
            (is (= "hello theseus\n" (slurp target)))))))))
