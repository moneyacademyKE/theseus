(ns bb-agent.denial-message-test
  "Every denial must tell the model the truth about what happened.

   Session audit (2026-12-08): 1,290 failed tool results across 79 sessions,
   of which 151 were denials. Five denial sources (:plan-gate, :skill-gate,
   :tool-breaker, :ssrf-guard, and a nil source from a plain `:denied`
   decision) were not in `deny-result`'s case at all, so they fell to a
   default branch that dropped their reason and said 'requires explicit
   approval'. That is a denial described as a pending human decision: the
   model waits for a reply nobody is going to send.

   Measured proof of the loss: the string 'Plan gate' appeared in ZERO
   session files, so the one message that tells the model to call plan/init
   had never once reached it."
  (:require [bb-agent.tool.common :as common]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- msg [source decision]
  (:error/message (common/deny-result {:tool/name "shell"} source decision)))

(deftest plan-gate-carries-its-reason-test
  (testing "the reason the caller composed is what the model reads"
    (let [reason "Plan gate: 6 tool calls without a plan. Call plan init."
          m (msg :plan-gate {:reason reason})]
      (is (= reason m)))))

(deftest plan-gate-has-a-default-reason-test
  (testing "even without a supplied reason the model is told what to do"
    (is (str/includes? (msg :plan-gate nil) "plan"))))

(deftest skill-gate-carries-its-reason-test
  (let [reason "Skill gate: read skill 'x' before editing y.clj."]
    (is (= reason (msg :skill-gate {:reason reason})))))

(deftest tool-breaker-says-do-not-retry-test
  (testing "a circuit breaker is not an approval request"
    (let [m (msg :tool-breaker nil)]
      (is (not (str/includes? m "requires explicit approval")))
      (is (str/includes? m "retry")))))

(deftest ssrf-guard-names-itself-test
  (let [m (msg :ssrf-guard nil)]
    (is (str/includes? m "SSRF"))
    (is (not (str/includes? m "requires explicit approval")))))

(deftest nil-source-denial-is-not-an-approval-request-test
  (testing "a plain :denied decision has no human pending"
    (let [m (msg nil nil)]
      (is (not (str/includes? m "requires explicit approval"))
          (str "a nil-source denial must not claim approval is pending: " m))
      (is (str/includes? m "denied")))))

(deftest nil-source-denial-keeps-a-supplied-reason-test
  (is (= "owner said no" (msg nil {:reason "owner said no"}))))

(deftest approval-source-still-says-approval-test
  (testing "the one case that IS a pending human decision keeps its wording"
    (is (str/includes? (msg :approval nil) "requires explicit approval"))))

(deftest no-approver-does-not-say-wait-test
  (testing "a detached lane has nobody to ask"
    (let [m (msg :no-approver nil)]
      (is (str/includes? m "no approver"))
      (is (str/includes? (str/lower-case m) "do not wait")
          "it must explicitly forbid waiting, not merely omit the word"))))

(deftest every-denial-carries-a-source-test
  (testing "a denial without a source is indistinguishable from a crash upstream"
    (doseq [s [:dormant :approval :no-approver :taint :repl-gate :plan-gate
               :skill-gate :mode-fence :shell-safety :secret-firewall
               :policy-deny :hook-block :direction-forbid :tool-breaker
               :ssrf-guard]]
      (let [r (common/deny-result {:tool/name "shell"} s nil)]
        (is (= :denied (:status r)))
        (is (= s (:denial/source r)))
        (is (not (str/blank? (str (:error/message r))))
            (str "empty message for source " s))))))
