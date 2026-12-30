(ns bb-agent.doom-loop-inert-rejection-test
  "An inert pre-execution rejection (zero tool calls, nothing ran) must not kill a
   turn the way a failure that actually executed does. Owner directive 2026-12-30,
   'this shouldnt happen': three malformed `run_workflow` scripts halted a turn that
   already carried verified edits."
  (:require [bb-agent.doom-loop :as dl]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- parse-reject [line]
  {:tool/name "run_workflow"
   :status :error
   :executed? false
   :tool-calls 0
   :error/message (str "run_workflow (error): Mismatched delimiter '}' at line "
                       line ", col 4200 - expected ']' to close '[' from line 1")})

(defn walk
  "Fold n same-class inert rejections through a fresh tracker; return the nth result."
  [n]
  (loop [i 1
         trk (dl/new-tracker)
         res nil]
    (if (> i n)
      res
      (let [r (dl/observe-results trk [(parse-reject (* i 7))])]
        (recur (inc i) (:tracker r) r)))))

(deftest inert-rejections-coach-instead-of-killing-the-turn
  (testing "three pre-execution rejections nudge with a countdown and never trip"
    (let [r2 (walk 2)
          r3 (walk 3)]
      (is (= :nudge (:verdict r2)))
      (is (true? (:inert? r2)) "round tagged inert")
      (is (str/includes? (:nudge r2) "NONE of them executed"))
      (is (str/includes? (:nudge r2) "bracket"))
      (is (str/includes? (:nudge r2) "identical rejections left"))
      (is (= :nudge (:verdict r3)) "still coaching at three")
      (is (nil? (:message r3)) "no halt message for an inert rejection at three"))))

(deftest inert-fuse-still-halts-a-runaway-loop
  (testing "the inert ceiling is real, sits at 6, and is worded as a call-form wall"
    (let [r5 (walk 5)
          r6 (walk 6)]
      (is (= :nudge (:verdict r5)) "five identical rejections survive")
      (is (= :trip (:verdict r6)))
      (is (= 6 (:streak r6)))
      (is (true? (:inert? r6)))
      (is (str/includes? (:message r6) "call-form wall"))
      (is (str/includes? (:message r6) "keep any edits already verified")))))

(deftest inert-variants-of-one-class-accumulate-instead-of-splitting
  (testing "a differently-worded rejection of the same class extends the streak"
    (let [a (dl/observe-results (dl/new-tracker)
                                [{:tool/name "run_workflow"
                                  :status :error
                                  :executed? false
                                  :tool-calls 0
                                  :error/message "run_workflow (error): Unexpected closing delimiter ')' at line 4, col 40."}])
          b (dl/observe-results (:tracker a) [(parse-reject 91)])]
      (is (= :nudge (:verdict b)) "shape variant extends the syntax streak")
      (is (= 2 (:streak (:tracker b)))))))

(deftest zero-tool-call-workflow-error-is-inert-even-when-flagged-executed
  (testing "a script that threw before firing any inner tool counts as inert"
    (let [r (dl/observe-results (dl/new-tracker)
                                [{:tool/name "run_workflow"
                                  :status :error
                                  :executed? true
                                  :tool-calls 0
                                  :error/message "Unable to resolve classname: Throwable"}])]
      (is (true? (:inert? r)))
      (is (str/ends-with? (str (:failure-key r)) ":eval")))))

(deftest executed-failures-keep-the-three-round-world-fuse
  (testing "a failure that actually ran gets no inert grace period"
    (let [boom (fn [n] {:tool/name "shell"
                        :status :error
                        :executed? true
                        :exit/code 1
                        :stderr (str "boom at src/file" n ".clj line 12")})
          r1 (dl/observe-results (dl/new-tracker) [(boom "a")])
          r2 (dl/observe-results (:tracker r1) [(boom "b")])
          r3 (dl/observe-results (:tracker r2) [(boom "c")])]
      (is (= :ok (:verdict r1)))
      (is (= :nudge (:verdict r2)))
      (is (false? (:inert? r2)))
      (is (str/includes? (:nudge r2) "Doom-loop warning"))
      (is (= :trip (:verdict r3)) "world-touching failures still trip at three")
      (is (str/includes? (:message r3) "Doom-loop circuit breaker tripped")))))

(deftest inert-ceilings-are-tunable-and-clamped
  (testing "inert ceilings come from opts and respect the same floor as live ones"
    (let [t (dl/new-tracker {:inert-trip-at 4})
          c (dl/new-tracker {:inert-trip-at 1})]
      (is (= 4 (:inert-trip-at t)))
      (is (= 2 (:inert-trip-at c)) "clamped to a minimum of 2")
      (is (= 2 (:inert-nudge-at t)))
      (is (= 6 dl/default-inert-trip-at)))))
