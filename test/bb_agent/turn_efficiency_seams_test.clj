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
            [clojure.test :refer [deftest is]]))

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
