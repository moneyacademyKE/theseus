(ns bb-agent.workflow-script-shape-test
  (:require [bb-agent.workflow :as workflow]
            [bb-agent.workflow-helpers :as wf-helpers]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest long-single-line-delimiter-error-carries-rewrite-advice
  (testing "short and multi-line scripts get no advice"
    (is (nil? (wf-helpers/long-line-script-advice "(println :ok)")))
    (is (nil? (wf-helpers/long-line-script-advice
                (str/join "\n" (repeat 20 "(println :ok)"))))))
  (testing "long single-line delimiter error names multi-line + batched forms"
    (let [src (str "(let [x \"" (apply str (repeat 250 "a")) "\"] (println x)")
          msg (wf-helpers/check-delimiters src)]
      (is (string? msg))
      (is (str/includes? msg "multi-line"))
      (is (str/includes? msg "sh-many"))
      (is (str/includes? msg "edit-many"))
      (is (str/includes? msg ":args")))))

(deftest long-valid-script-still-runs
  (let [src (str "(log \"" (apply str (repeat 250 "x")) "\")")
        res (workflow/run-workflow! {:script src} {})]
    (is (= :ok (:status res)))))

(deftest long-broken-script-rejected-with-advice
  (let [src (str "(let [x \"" (apply str (repeat 250 "a")) "\"] (println x)")
        res (workflow/run-workflow! {:script src} {})]
    (is (= :error (:status res)))
    (is (str/includes? (:error/message res) "multi-line"))))
(deftest multi-line-long-offending-line-carries-rewrite-advice
  (testing "short multi-line delimiter errors get no advice"
    (let [msg (wf-helpers/check-delimiters "(println :ok)\n(let [x 1] (println x)")]
      (is (string? msg))
      (is (not (str/includes? msg "multi-line")))))
  (testing "multi-line script with a >120-char offending line gets the advice"
    (let [src (str "(println :ok)\n(let [x \"" (apply str (repeat 250 "a")) "\"] (println x)")
          msg (wf-helpers/check-delimiters src)]
      (is (string? msg))
      (is (str/includes? msg "…"))
      (is (str/includes? msg "multi-line"))
      (is (str/includes? msg "sh-many"))
      (is (str/includes? msg "edit-many")))))

(deftest long-single-line-nested-quotes-rejected-at-the-door
  (let [q "\""
        bs "\\"
        esc-q (str bs q)]
    (testing "shape check is narrow: only long single-line scripts with nested quotes"
      (is (nil? (wf-helpers/long-single-line-script-error "(println :ok)")))
      (is (nil? (wf-helpers/long-single-line-script-error
                  (str/join "\n" (repeat 5 (str "(println " q "ok" q ")"))))))
      (is (nil? (wf-helpers/long-single-line-script-error
                  (str "(log " q (apply str (repeat 250 "x")) q ")")))))
    (testing "even a balanced long single-line nested-quote script is rejected with working forms"
      (let [src (str "(log " q (apply str (repeat 80 (str "a" esc-q "b"))) q ")")
            msg (wf-helpers/long-single-line-script-error src)
            res (workflow/run-workflow! {:script src} {})]
        (is (nil? (wf-helpers/check-delimiters src))
            "premise: this script is delimiter-balanced")
        (is (string? msg))
        (is (str/includes? msg "multi-line"))
        (is (str/includes? msg "sh-many"))
        (is (str/includes? msg "edit-many"))
        (is (= :error (:status res)))
        (is (false? (:executed? res)))
        (is (str/includes? (:error/message res) "multi-line"))))))
