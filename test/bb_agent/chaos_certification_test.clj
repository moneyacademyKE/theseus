(ns bb-agent.chaos-certification-test
  "Red/green TDD suite for v1.19.0 Chaos Harness & Rich Hickey Release Certification (30 features)."
  (:require [bb-agent.certification :as cert]
            [bb-agent.chaos-harness :as chaos]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest chaos-harness-runs-all-15-fault-injection-probes-cleanly
  (let [res (chaos/run-all-probes)]
    (is (= 15 (count (:results res))) "all 15 deterministic chaos probes execute")
    (is (= 0 (:failed res)) (str "failed probes: " (pr-str (remove :ok? (:results res)))))
    (is (= 15 (:passed res)))
    (is (pos? (count (chaos/format-chaos-report res))))))

(deftest certification-audits-deps-loc-slop-chaos-and-scores-cleanly
  (testing "zero new dependencies and clean LOC discipline"
    (let [dep-check (cert/check-zero-new-deps "bb.edn")
          loc-check (cert/check-loc-ceiling ["src/bb_agent/anti_slop.clj"
                                             "src/bb_agent/repo_map.clj"
                                             "src/bb_agent/aci.clj"
                                             "src/bb_agent/beads.clj"
                                             "src/bb_agent/modes.clj"
                                             "src/bb_agent/time_travel.clj"
                                             "src/bb_agent/episodic.clj"
                                             "src/bb_agent/telegram_cockpit.clj"
                                             "src/bb_agent/chaos_harness.clj"
                                             "src/bb_agent/certification.clj"])]
      (is (true? (:ok? dep-check)))
      (is (true? (:ok? loc-check)))))
  (testing "full release certification achieves grade A/A+ and certified?=true"
    (let [res (cert/certify! {:run-lint? false :run-roster? false})
          md (cert/render-scorecard res)]
      (is (true? (:certified? res)))
      (is (>= (:score res) 90))
      (is (#{"A+" "A"} (:grade res)))
      (is (str/includes? md "Rich Hickey Release Certification")))))
