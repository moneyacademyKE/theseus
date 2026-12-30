(ns bb-agent.progress-guard-churn-test
  "The churn breaker counts edits, not edit attempts.

   Refused attempts leave the file untouched, but the counter read paths out of
   the REQUEST and ignored the result status. Two real edits plus nine refusals
   therefore looked like eleven edits to one file and halted a live turn
   mid-task, while the model was blocked from the very verification that would
   have reset the counter. The runaway signal must survive: an agent that
   genuinely rewrites one file ten times still gets stopped, and a refusal storm
   still trips :error-thrash and :repeated-error-signature."
  (:require [bb-agent.progress-guard :as pg]
            [clojure.test :refer [deftest is testing]]))

(def ^:private file "src/a.clj")

(defn- req-for [tool]
  {:tool/name tool :tool/args {:path file}})

(defn- ok-res [tool]
  {:tool/name tool :status :ok})

(defn- refused-res
  "The four refusal shapes seen in one live turn, each with a distinct message so
   the same-signature breaker does not preempt the verdict under test."
  [tool kind]
  (case kind
    :delimiter {:tool/name tool :status :error :error/message "Unbalanced Clojure delimiters"}
    :syntax {:tool/name tool :status :denied :error/message "Refused: invalid Clojure syntax after edit"}
    :authority {:tool/name tool :status :denied :error/message "REPL-driven gate: evaluate first"}
    :shape {:tool/name tool :status :error :error/message "edit_file requires :path"}))

(defn- run
  "Feed `rounds` (each [req res]) to a fresh tracker; return the verdict sequence."
  [rounds]
  (rest
    (reductions (fn [state [req res]]
                  (pg/observe-round (:tracker state) [req] [res]
                                    {:now-ms (:next-ms state)}))
                {:tracker (pg/new-tracker 0) :next-ms 1000}
                rounds)))

(deftest refused-attempts-are-not-file-edits
  (testing "ten refusals across four shapes never produce a churn verdict"
    (let [rounds (map-indexed
                   (fn [i kind]
                     (let [tool (if (even? i) "clj_edit" "edit_file")]
                       [(req-for tool) (refused-res tool kind)]))
                   [:delimiter :syntax :authority :shape :delimiter :syntax :authority :shape :delimiter :shape])
          vs (run rounds)]
      (is (= 10 (count vs)))
      (is (every? #(not= :same-file-edit-churn (:reason %)) vs)
          (str "refusals counted as churn: " (pr-str (map :reason vs))))
      (is (= {} (:file-edits (:tracker (last vs)))) "no bytes moved, no churn recorded"))))

(deftest ten-successful-edits-still-halt
  (testing "the runaway signal is intact: nudge at 6, synthesize at 10"
    (let [vs (run (repeat 10 [(req-for "clj_edit") (ok-res "clj_edit")]))]
      (is (= :ok (:verdict (nth vs 4))) "five edits is still progress")
      (is (= :nudge (:verdict (nth vs 5))) "sixth edit nudges")
      (is (= :same-file-edit-churn (:reason (nth vs 5))))
      (is (= :synthesize (:verdict (last vs))) "tenth edit halts the turn")
      (is (= :same-file-edit-churn (:reason (last vs))))
      (is (= 10 (get (:file-edits (:tracker (last vs))) file))))))

(deftest two-successes-amid-nine-refusals-count-as-two
  (testing "the live shape that killed the turn: 2 ok + 8 refused stays under the nudge"
    (let [rounds (concat (repeat 2 [(req-for "clj_edit") (ok-res "clj_edit")])
                         (map-indexed
                           (fn [_ kind]
                             [(req-for "clj_edit") (refused-res "clj_edit" kind)])
                           [:delimiter :syntax :authority :shape :delimiter :syntax :authority :shape]))
          vs (run rounds)]
      (is (every? #(not= :same-file-edit-churn (:reason %)) vs)
          (str "mixed turn miscounted: " (pr-str (map :reason vs))))
      (is (= 2 (get (:file-edits (:tracker (last vs))) file))
          "only the two edits that landed are counted"))))

(deftest genuine-error-status-without-refusal-still-counts
  (testing "a failure reported after the write is not excused"
    (let [vs (run (repeat 10 [(req-for "clj_edit") {:tool/name "clj_edit" :status :error}]))]
      (is (= 10 (get (:file-edits (:tracker (last vs))) file))
          "an error result with no refusal message still counts as an attempt"))))

(deftest batched-edit-counts-each-path-once-per-round
  (let [batch {:tool/name "edit_file" :tool/args {:files [{:path file} {:path "src/b.clj"}]}}
        vs (run (repeat 2 [batch {:tool/name "edit_file" :status :ok}]))]
    (is (= {file 2 "src/b.clj" 2} (:file-edits (:tracker (last vs)))))))
