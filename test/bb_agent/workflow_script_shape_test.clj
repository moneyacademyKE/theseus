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
      (is (str/includes? msg "edit-many")))))

(deftest long-valid-script-still-runs
  (let [src (str "(log \"" (apply str (repeat 250 "x")) "\")")
        res (workflow/run-workflow! {:script src} {})]
    (is (= :ok (:status res)))))

(deftest long-broken-script-rejected-with-advice
  (let [src (str "(let [x \"" (apply str (repeat 250 "a")) "\"] (println x)")
        res (workflow/run-workflow! {:script src} {})]
    (is (= :error (:status res)))
    (is (str/includes? (:error/message res) "multi-line"))))
