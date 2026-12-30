(ns bb-agent.turn-efficiency-baseline-test
  (:require [clojure.test :refer [deftest is testing]]))

(defn- load-baseline-into-ns! []
  (System/setProperty "turn.efficiency.baseline.no-main" "true")
  (try
    (load-file "scripts/turn_efficiency_baseline.bb")
    (finally (System/clearProperty "turn.efficiency.baseline.no-main"))))

(defn- baseline-fn [sym]
  (let [v (ns-resolve 'user sym)]
    (when-not v (throw (ex-info "baseline var not loaded" {:sym sym})))
    @v))

(deftest outcome-rate-locks-both-turn-shapes
  (load-baseline-into-ns!)
  (let [turn-outcome (baseline-fn 'turn-outcome)
        report-row (baseline-fn 'report-row)]
    (testing "provenance wins; legacy :turn/ok is only a fallback when provenance is absent"
      (is (= :verified (turn-outcome {:turn/ok true})))
      (is (= :failed (turn-outcome {:turn/ok false})))
      (is (= :unverified (turn-outcome {})))
      (is (= :verified (turn-outcome {:turn/ok false
                                      :turn/provenance {:turn/outcome :verified}})))
      (is (= :failed (turn-outcome {:turn/ok true
                                    :turn/provenance {:turn/outcome :failed}})))
      (is (= :unverified (turn-outcome {:turn/ok true
                                        :turn/provenance {:turn/outcome :unverified}}))))
    (testing "report-row outcome_rate_pct over mixed legacy, modern, and failed turns"
      (let [xs [{:turn/ok true}
                {:turn/provenance {:turn/outcome :verified}}
                {:turn/provenance {:turn/outcome :verified}}
                {:turn/provenance {:turn/outcome :failed}}
                {:turn/ok false}
                {:turn/provenance {:turn/outcome :unverified}}]
            row (report-row "MIXED" xs)]
        (is (= 6 (:turns row)))
        (is (= 3 (:turn_ok row)))
        (is (= 2 (:turn_halted row)))
        (is (= "50.00" (:outcome_rate_pct row)))
        (is (= "33.33" (:halted_pct row)))))))
