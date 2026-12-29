(ns bb-agent.call-memo-test
  "Contract of the turn-scoped call memo (issue #58).

   The memo is what stops a turn from re-deriving state it already proved:
   an identical `run_workflow` inside one turn replays its receipt, and any
   file mutation makes the receipt stale again."
  (:require [bb-agent.call-memo :as memo]
            [clojure.test :refer [deftest is testing]]))

(def wf-key ["run_workflow" "{\"script\":\"(+ 1 2)\"}"])

(def wf-ok
  {:tool/name "run_workflow"
   :status :ok
   :executed? true
   :output "3"})

(deftest an-identical-workflow-replays-its-receipt
  (testing "the second identical call is answered from the memo, not re-run"
    (let [t0 (memo/new-tracker)
          t1 (memo/note-call! t0 "run_workflow" wf-key wf-ok)]
      (is (nil? (memo/replay t0 "run_workflow" wf-key)) "nothing is memoized before the first call")
      (is (= wf-ok (memo/replay t1 "run_workflow" wf-key)))
      (is (= wf-ok (memo/replay t1 "run_workflow" wf-key)) "the replay is stable across repeats"))))

(deftest a-different-script-is-not-replayed
  (testing "only identical arguments hit the memo"
    (let [t1 (memo/note-call! (memo/new-tracker) "run_workflow" wf-key wf-ok)
          other ["run_workflow" "{\"script\":\"(+ 2 2)\"}"]]
      (is (nil? (memo/replay t1 "run_workflow" other))))))

(deftest a-file-edit-invalidates-the-memo
  (testing "an unrelated edit makes the prior receipt stale, so a re-run is allowed"
    (let [t1 (memo/note-call! (memo/new-tracker) "run_workflow" wf-key wf-ok)
          t2 (memo/note-call! t1 "edit_file" ["edit_file" "{\"path\":\"a.clj\"}"]
                               {:tool/name "edit_file" :status :ok})
          t3 (memo/note-call! t2 "write_file" ["write_file" "{\"path\":\"b.clj\"}"]
                               {:tool/name "write_file" :status :ok})]
      (is (nil? (memo/replay t2 "run_workflow" wf-key)) "an edit invalidates the memo")
      (is (nil? (memo/replay t3 "run_workflow" wf-key))))))

(deftest a-workflow-that-wrote-is-never-re-applied
  (testing "a mutating workflow is answered from the memo, so it cannot double-apply"
    (let [mutating {:tool/name "run_workflow"
                    :status :ok
                    :output "wrote"
                    :workflow/inner-calls [{:tool/name "write_file" :status :ok}]}
          t1 (memo/note-call! (memo/new-tracker) "run_workflow" wf-key mutating)]
      (is (= mutating (memo/replay t1 "run_workflow" wf-key))
          "the second run of a writing script replays the receipt instead of writing twice"))))

(deftest a-pure-workflow-survives-its-own-run
  (testing "a read-only workflow stays memoized: nothing on disk changed"
    (let [t1 (memo/note-call! (memo/new-tracker) "run_workflow" wf-key wf-ok)]
      (is (= wf-ok (memo/replay t1 "run_workflow" wf-key))))))

(deftest failed-results-are-not-memoized
  (testing "a failure may be retried after a fix"
    (let [fail {:tool/name "run_workflow" :status :error :error/message "boom"}
          t1 (memo/note-call! (memo/new-tracker) "run_workflow" wf-key fail)]
      (is (nil? (memo/replay t1 "run_workflow" wf-key))))))

(deftest only-run-workflow-is-memoized
  (testing "other tools keep their existing guards"
    (let [res {:tool/name "read_file" :status :ok :output "x"}
          t1 (memo/note-call! (memo/new-tracker) "read_file" ["read_file" "{}"] res)]
      (is (false? (memo/memoizable? "read_file")))
      (is (nil? (memo/replay t1 "read_file" ["read_file" "{}"]))))))

(deftest the-memo-is-capped
  (testing "a long turn cannot grow the memo without bound"
    (let [t (reduce (fn [t i]
                      (memo/note-call! t "run_workflow" ["run_workflow" (str i)]
                                       {:tool/name "run_workflow" :status :ok}))
                    (memo/new-tracker)
                    (range 100))]
      (is (<= (count (:order t)) 64))
      (is (nil? (memo/replay t "run_workflow" ["run_workflow" "0"]))
          "the oldest entries were evicted"))))

(deftest a-replay-teaches-the-model-to-cite
  (testing "the replayed receipt says what to do with it"
    (let [r (memo/replayed-result "run_workflow" wf-ok)]
      (is (true? (:cached? r)))
      (is (true? (:memo/replayed r)))
      (is (= :repeat-cached (:loop-guard r)))
      (is (re-find #"(?i)cite" (:loop-guard/message r))))))
