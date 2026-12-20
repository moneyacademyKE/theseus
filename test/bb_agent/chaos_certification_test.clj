(ns bb-agent.chaos-certification-test
  "Red/green TDD suite for v1.29.0 30-Probe Chaos Harness & Release Certification v2."
  (:require [bb-agent.anti-slop :as slop]
            [bb-agent.certification :as cert]
            [bb-agent.chaos-harness :as chaos]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest chaos-harness-runs-all-fault-injection-probes-cleanly
  (let [res (chaos/run-all-probes)]
    (is (= 239 (count (:results res))) "all 239 deterministic chaos probes execute")
    (is (= 0 (:failed res)) (str "failed probes: " (pr-str (remove :ok? (:results res)))))
    (is (= 239 (:passed res)))
    (is (pos? (count (chaos/format-chaos-report res))))))

(deftest certification-audits-deps-loc-slop-chaos-and-scores-cleanly
  (testing "zero new dependencies and clean LOC discipline across all 20 new modules"
    (let [dep-check (cert/check-zero-new-deps "bb.edn")
          loc-check (cert/check-loc-ceiling cert/core-new-modules)]
      (is (true? (:ok? dep-check)))
      (is (true? (:ok? loc-check)))))
  (testing "full release certification achieves grade A/A+ and certified?=true"
    (let [res (cert/certify! {:run-lint? false :run-roster? false :run-web-graph? false})
          md (cert/render-scorecard res)]
      (is (true? (:certified? res)))
      (is (>= (:score res) 90))
      (is (#{"A+" "A"} (:grade res)))
      (is (str/includes? md "Rich Hickey Release Certification")))))

(deftest taste-source-stays-within-release-quality-gates
  (let [paths ["src/bb_agent/taste.clj" "src/bb_agent/taste_recall.clj"]
        loc (cert/check-loc-ceiling paths)
        audit (slop/scan-paths paths)]
    (is (= 2 (:files-scanned audit)))
    (is (empty? (:violations loc)) (pr-str (:violations loc)))
    (is (empty? (:findings audit)) (pr-str (:findings audit)))))
