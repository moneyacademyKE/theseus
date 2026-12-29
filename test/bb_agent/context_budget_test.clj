(ns bb-agent.context-budget-test
  "Red/green TDD tests for v1.23.0 7-Slot Context Budget, Prompt-Cache Stability & Rot Guard."
  (:require [bb-agent.autonomy-wiring :as aw]
            [bb-agent.context-budget :as cb]
            [clojure.test :refer [deftest is testing]]))

(deftest accounts-seven-slots-and-computes-economics
  (let [slots {:system "You are Theseus."
               :rules "Never use new deps."
               :tools (apply str (repeat 400 "schema "))
               :repo-map "(ns bb-agent.core)"
               :memory "User prefers brevity."
               :history [{:role :user :content "fix bug"}
                         {:role :assistant :content "checking"}]
               :scratchpad "Step 1 done"}
        report (cb/account-slots slots {:window-tokens 8000})]
    (is (= 7 (count (:slots report))))
    (is (pos? (:total-tokens report)))
    (is (< 0.0 (:utilization report) 1.0))
    (is (every? #(contains? (:slots report) %) cb/canonical-slots))
    (let [econ (cb/estimate-turn-cost report {:input-per-mtok 3.0 :cache-read-per-mtok 0.3 :warm? true})
          cold (cb/estimate-turn-cost report {:input-per-mtok 3.0 :cache-read-per-mtok 0.3 :warm? false})]
      (is (< (:cost-usd econ) (:cost-usd cold)))
      (is (pos? (:savings-pct econ))))))

(deftest detects-prompt-cache-prefix-stability-and-volatile-leaks
  (testing "identical static prefix slots share exact fingerprint"
    (let [p1 (cb/prefix-fingerprint {:system "Sys" :rules "Rule" :tools "Tools" :repo-map "Map"})
          p2 (cb/prefix-fingerprint {:system "Sys" :rules "Rule" :tools "Tools" :repo-map "Map"
                                     :history [{:role :user :content "different tail"}]})]
      (is (= (:fingerprint p1) (:fingerprint p2)))))
  (testing "flags ISO timestamps, UUIDs, and volatile tokens inside static prefix"
    (let [leaks (cb/detect-cache-busters
                 {:system "Time is 2026-12-03T16:10:00Z id=550e8400-e29b-41d4-a716-446655440000"
                  :rules "Static rules"
                  :tools "Turn 12 of 50"
                  :repo-map "Static map"})]
      (is (false? (:cache-safe? leaks)))
      (is (>= (count (:findings leaks)) 2))
      (is (= #{:system :tools} (set (map :slot (:findings leaks))))))))

(deftest projects-deferred-tool-catalog-scores-rot-and-plans-evictions
  (let [full-tools (mapv (fn [i]
                           {:name (str "tool_" i)
                            :description (str "Tool " i " summary")
                            :schema {:type "object" :properties (into {} (for [k (range 8)] [(str "p" k) {:type "string" :description (apply str (repeat 20 "x"))}]))}})
                         (range 20))
        proj (cb/project-tool-catalog full-tools #{"tool_0" "tool_1"})]
    (is (= 20 (count (:catalog proj))))
    (is (> (:savings-pct proj) 65.0)))
  (let [history [{:id "h1" :role :tool :content (apply str (repeat 3000 "err ")) :tokens 2200 :file "a.clj" :pinned? false}
                 {:id "h2" :role :tool :content "dup read" :tokens 2200 :file "a.clj" :pinned? false}
                 {:id "h3" :role :user :content "goal" :tokens 100 :pinned? true}
                 {:id "h4" :role :assistant :content "ok" :tokens 1500 :error? true}]]
    (let [evict (cb/plan-evictions history {:target-free-tokens 2500})]
      (is (pos? (count (:evict-ids evict))))
      (is (not (some #{"h3"} (:evict-ids evict)))))))

(deftest rot-score-answers-only-what-the-turn-wiring-measures
  (let [slots {:system "You are Theseus."
               :rules "No new deps."
               :tools (apply str (repeat 2000 "schema "))
               :repo-map "(ns bb-agent.core)"
               :memory "User prefers brevity."
               :history [{:role :user :content "fix the bug"}]
               :scratchpad ""}
        heavy (aw/compute-turn-telemetry slots {:window-tokens 4000 :turns 40})
        light (aw/compute-turn-telemetry slots {:window-tokens 200000 :turns 1})]
    (is (contains? #{:healthy :warning :critical} (get-in heavy [:rot :band])))
    (is (= #{:utilization :turns} (set (keys (get-in heavy [:rot :penalties]))))
        "the score may only claim the dimensions the live wiring supplies")
    (is (> (get-in light [:rot :score]) (get-in heavy [:rot :score]))
        "a packed context with a deep turn stack must read as worse health")
    (is (= :healthy (get-in light [:rot :band])))))
