(ns bb-agent.turn-efficiency-seams-test
  "Absence-gate tests for the batching seams in tool.clj and workflow_helpers.clj.
   Each test turns RED if its corresponding seam edit is reverted."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.tool.common :as common]
            [bb-agent.tool :as tool]
            [bb-agent.tool-efficiency :as te]
            [bb-agent.workflow :as workflow]
            [bb-agent.workflow-helpers :as wf-helpers]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [home (str (fs/create-temp-dir {:prefix "theseus-seams-home-"}))
        dir (str (fs/create-temp-dir {:prefix "theseus-seams-cwd-"}))]
    (try (with-redefs [config/home (fn [] home)] (f dir))
         (finally (fs/delete-tree home) (fs/delete-tree dir)))))

(deftest sh-many-chunks-commands-into-batched-shell-calls
  (let [calls (atom [])
        cmds (mapv #(str "echo " %) (range 15))
        res (workflow/run-workflow!
             {:script (str "(sh-many " (pr-str cmds) ")") :description "batch probe"}
             {:workflow/call-tool (fn [n a] (swap! calls conj [n a]) {:status :ok :output "ok"})})]
    (is (= :ok (:status res)))
    (let [shell-calls (filterv #(= "shell" (first %)) @calls)
          all-cmds (mapcat #(get-in % [1 :commands]) shell-calls)]
      (is (pos? (count shell-calls)))
      (is (every? #(vector? (get-in % [1 :commands])) shell-calls) "sh-many must use shell {:commands [...]}")
      (is (every? #(<= (count (get-in % [1 :commands])) 12) shell-calls))
      (is (= cmds (vec all-cmds)) "all commands preserved in order"))))

(deftest edit-many-chunks-edits-into-batched-edit-file-calls
  (let [calls (atom [])
        edits (mapv #(hash-map :path (str "f" % ".txt") :old "a" :new "b") (range 15))
        res (workflow/run-workflow!
             {:script (str "(edit-many " (pr-str edits) ")") :description "batch probe"}
             {:workflow/call-tool (fn [n a] (swap! calls conj [n a]) {:status :ok :output "ok"})})]
    (is (= :ok (:status res)))
    (let [edit-calls (filterv #(= "edit_file" (first %)) @calls)
          all-files (mapcat #(get-in % [1 :files]) edit-calls)]
      (is (pos? (count edit-calls)))
      (is (every? #(vector? (get-in % [1 :files])) edit-calls) "edit-many must use edit_file {:files [...]}")
      (is (every? #(<= (count (get-in % [1 :files])) 12) edit-calls))
      (is (= edits (vec all-files)) "all edits preserved in order")
      ;; edit-many emits {:files [{:path :old :new}]}. The one seam every real
      ;; request passes through must heal those ITEMS, or the batch shape that
      ;; workflow_helpers.clj, core.clj, tool/path.clj and doom_loop.clj all
      ;; document cannot execute at all.
      (let [healed (into [] (mapcat :files) (map #(common/heal-args "edit_file" (second %)) edit-calls))]
        (is (= (map :path edits) (map :path healed)) "healing preserves path and order")
        (is (every? #(and (:old_text %) (:new_text %)) healed)
            "edit-many items must reach the handler healed to :old_text/:new_text")))))


(deftest edit-many-preflight-rejects-blank-spans-naming-the-entry-index
  (testing "a nil :old/:new pair (the string-key args lookup bug) fails the batch up front"
    (let [edits [{:path "a.clj" :old "x" :new "y"}
                 {:path "b.clj" :old nil :new nil}
                 {:path "c.clj" :old "p" :new "q"}]
          ex (try (wf-helpers/edit-many-preflight edits) nil
                  (catch Exception e e))]
      (is (some? ex) "a nil-span entry must not pass preflight")
      (is (str/includes? (ex-message ex) "entry 1")
          (str "the error names the offending index, got: " (ex-message ex)))
      (is (= 1 (:edit-many/index (ex-data ex))))
      (is (= "b.clj" (:edit-many/path (ex-data ex))))
      (is (str/includes? (ex-message ex) "Nothing was written"))))
  (testing "an entry with no :path is rejected"
    (let [ex (try (wf-helpers/edit-many-preflight [{:old "a" :new "b"}]) nil
                  (catch Exception e e))]
      (is (some? ex))
      (is (str/includes? (ex-message ex) ":path"))))
  (testing "blank-but-present strings are as useless as nil"
    (let [ex (try (wf-helpers/edit-many-preflight [{:path "a.clj" :old "   " :new ""}]) nil
                  (catch Exception e e))]
      (is (some? ex))))
  (testing "well-formed batches pass through untouched"
    (let [edits [{:path "a.clj" :old "x" :new "y"}
                 {:path "b.clj" :old_text "x" :new_text "y"}
                 {:path "c.clj" :content "whole file"}]]
      (is (= edits (wf-helpers/edit-many-preflight edits)))))
  (testing "a non-sequential batch is refused"
    (is (thrown? Exception (wf-helpers/edit-many-preflight {:path "a"})))))



(deftest list-files-and-search-inject-session-cwd-when-args-omit-it
  (with-temp-home
   (fn [dir]
     (let [sid "cwd-inject-seam"
           cfg {:session/id sid :approval/mode :auto-all :cwd dir}]
       (spit (str (fs/path dir "marker-unique-42.txt")) "needle-42")
       (te/reset-session! sid)
       (let [lr (tool/handle-tool-request {:tool/name "list_files" :tool/args {}} cfg)
             sr (tool/handle-tool-request {:tool/name "search" :tool/args {:pattern "needle-42"}} cfg)]
         (is (= :ok (:status lr)) (str "list_files: " (:error/message lr)))
         (is (= :ok (:status sr)) (str "search: " (:error/message sr)))
         (is (= dir (:path lr)) "list_files must inherit cfg :cwd")
         (is (some #(clojure.string/includes? % "marker-unique-42.txt") (:files lr))
             "list_files must list files under cfg :cwd")
         (is (= dir (:path sr)) "search must inherit cfg :cwd")
         (is (some #(clojure.string/includes? (:path %) "marker-unique-42.txt") (:matches sr))
             "search must find matches under cfg :cwd"))))))

(deftest delimiter-rejection-windows-long-lines-around-the-offending-column
  (let [prefix (apply str (repeat 160 "(println \"ok\") "))
        src (str "(do " prefix "(let [x 1)\n")
        msg (wf-helpers/check-delimiters src)]
    (is (str/includes? msg "expected ']'"))
    (is (str/includes? msg "(let [x 1)") "long-line window must include the actual broken delimiter")
    (is (str/includes? msg "^") "long-line window must carry a caret")
    (is (not (str/includes? msg "(println \"ok\") (println \"ok\") (println \"ok\")"))
        "diagnostic must not dump the harmless head of the line")))

(deftest codemode-prompt-blocks-teach-workflow-script-hygiene
  (doseq [mode [:hybrid :codemode]]
    (let [blk (wf-helpers/codemode-prompt-block {:tools/mode mode})]
      (is (str/includes? blk "Workflow script hygiene"))
      (is (str/includes? blk "sh-many")))))

(deftest batch-shell-default-runs-past-a-failing-command-and-carries-aggregate-output
  ;; Default fail_fast used to be true: one failing command aborted the batch and
  ;; threw away every command after it, so the caller spent a second round
  ;; re-running work the batch had already been told to do. And the failure
  ;; path returned no folded :stdout at all, so a reader that had already run
  ;; two of three commands saw nothing back from them.
  (with-temp-home
   (fn [dir]
     (let [sid "batch-default-fail-fast-off"
           cfg {:session/id sid :approval/mode :auto-all :cwd dir}
           res (tool/handle-tool-request
                {:tool/name "shell"
                 :tool/args {:commands ["echo one" "exit 3" "echo three"] :cwd dir}}
                cfg)]
       (is (= :partial (:status res)) "some commands succeeded is :partial, not a bare error")
       (is (= 3 (count (:results res)))
           "every command in the batch runs by default")
       (is (= [:ok :error :ok] (mapv :status (:results res))))
       (is (str/includes? (str (:stdout (nth (:results res) 2))) "three"))
       (is (str/includes? (str (:stdout res)) "three")
           "the failure path must still carry the folded :stdout aggregate")
       (is (= 3 (:exit/code res)) "aggregate exit code is the first non-zero one")
       (is (str/includes? (str (:error/message res)) "exit 3")
           "the error message names the command that failed")))))

(deftest edit-file-batch-applies-the-rest-when-one-item-fails
  ;; Same class as the shell batch: item #1's old_text does not match, and the
  ;; whole batch used to stop there, throwing away item #2's edit. The caller
  ;; then spent another round re-requesting work the tool had already been told
  ;; to do.
  (with-temp-home
   (fn [dir]
     (let [f1 (str (fs/path dir "one.txt"))
           f2 (str (fs/path dir "two.txt"))
           f3 (str (fs/path dir "three.txt"))]
       (spit f1 "alpha\n")
       (spit f2 "beta\n")
       (spit f3 "gamma\n")
       (let [cfg {:session/id "edit-batch-continues" :approval/mode :auto-all :cwd dir}
             res (tool/handle-tool-request
                  {:tool/name "edit_file"
                   :tool/args {:files [{:path f1 :old_text "alpha" :new_text "ALPHA"}
                                       {:path f2 :old_text "NOT-THERE" :new_text "BETA"}
                                       {:path f3 :old_text "gamma" :new_text "GAMMA"}]}
                   :approval/policy :auto-all}
                  cfg)]
         (is (= :partial (:status res)) "some items applied is :partial, not a bare error")
         (is (= 3 (count (:files res))) "every item in the batch is attempted")
         (is (= [1] (:failed-indexes res)))
         (is (= "ALPHA" (str/trim (slurp f1))) "the item before the failure applied")
         (is (= "beta" (str/trim (slurp f2))) "the failing item leaves its file untouched")
         (is (= "GAMMA" (str/trim (slurp f3)))
             "the item after the failure still applies"))))))


(deftest edit-file-batch-partial-application-reports-partial
  ;; A batch where some rows applied and one failed is PARTIAL work. Reporting
  ;; bare :status :error made a caller that reads only :status believe nothing
  ;; happened, so it re-issued edits that had already landed (msg 3207/3210).
  (with-temp-home
   (fn [dir]
     (let [f1 (str (fs/path dir "part-one.txt"))
           f2 (str (fs/path dir "part-two.txt"))]
       (spit f1 "alpha\n")
       (spit f2 "beta\n")
       (let [cfg {:session/id "edit-batch-partial" :approval/mode :auto-all :cwd dir}
             res (tool/handle-tool-request
                   {:tool/name "edit_file"
                    :tool/args {:files [{:path f1 :old_text "alpha" :new_text "ALPHA"}
                                        {:path f2 :old_text "NOT-THERE" :new_text "BETA"}]}
                    :approval/policy :auto-all}
                   cfg)]
         (is (= :partial (:status res)) "one applied + one failed is :partial")
         (is (= [1] (:failed-indexes res)))
         (is (str/includes? (str (:error/message res)) "1 of 2")
             "the message still names the failed item")
         (is (= "ALPHA" (str/trim (slurp f1))) "the applied row really moved the disk")
         (is (= "beta" (str/trim (slurp f2)))))))))

(deftest edit-file-batch-all-items-failed-stays-error
  (with-temp-home
   (fn [dir]
     (let [f1 (str (fs/path dir "af-one.txt"))
           f2 (str (fs/path dir "af-two.txt"))]
       (spit f1 "alpha\n")
       (spit f2 "beta\n")
       (let [cfg {:session/id "edit-batch-allfail" :approval/mode :auto-all :cwd dir}
             res (tool/handle-tool-request
                   {:tool/name "edit_file"
                    :tool/args {:files [{:path f1 :old_text "NOPE-1" :new_text "X"}
                                        {:path f2 :old_text "NOPE-2" :new_text "Y"}]}
                    :approval/policy :auto-all}
                   cfg)]
         (is (= :error (:status res)) "nothing applied is still a plain error")
         (is (= [0 1] (:failed-indexes res)))
         (is (= "alpha" (str/trim (slurp f1)))))))))

(deftest shell-batch-distinguishes-partial-from-all-failed
  (with-temp-home
   (fn [dir]
     (let [cfg {:session/id "shell-batch-partial" :approval/mode :auto-all :cwd dir}
           partial (tool/handle-tool-request
                     {:tool/name "shell"
                      :tool/args {:commands ["echo one" "exit 3"] :cwd dir}}
                     cfg)
           allfail (tool/handle-tool-request
                     {:tool/name "shell"
                      :tool/args {:commands ["exit 2" "exit 3"] :cwd dir}}
                     cfg)]
       (is (= :partial (:status partial)) "some commands succeeded is :partial")
       (is (str/includes? (str (:stdout partial)) "one")
           "the partial receipt still folds the output of what ran")
       (is (= 3 (:exit/code partial)) "aggregate exit is the first non-zero one")
       (is (= :error (:status allfail)) "every command failed stays :error")))))

(deftest shell-batch-gate-still-denies-unbatched-fifth-single-command
  (with-temp-home
   (fn [dir]
     (let [sid "gate-still-enforces"
           cfg {:session/id sid :approval/mode :auto-all :cwd dir}]
       (te/reset-session! sid)
       (dotimes [i 4]
         (is (= :ok (:status (tool/handle-tool-request {:tool/name "shell" :tool/args {:cmd (str "echo " i) :cwd dir}} cfg)))))
       (let [blocked (tool/handle-tool-request {:tool/name "shell" :tool/args {:cmd "echo 5" :cwd dir}} cfg)]
         (is (= :denied (:status blocked)) "gate must enforce explicit batching, not silently normalize")
         (is (= :shell-batch-gate (:denial/source blocked))))))))
