(ns bb-agent.archetypes-test
  (:require [babashka.fs :as fs]
            [bb-agent.archetypes :as arch]
            [bb-agent.config :as config]
            [bb-agent.subagent :as sub]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest builtin-archetypes-contract-test
  (testing "all 9 talk-grounded archetypes exist with required data fields"
    (let [expected [:hammock-architect :repl-scientist :scientific-debugger
                    :component-architect :spec-auditor :dependency-steward
                    :dataflow-optimizer :first-principles-scout :security-auditor]]
      (doseq [k expected]
        (let [a (get arch/builtin-archetypes k)]
          (is (map? a) (str "missing archetype " k))
          (is (string? (:label a)))
          (is (string? (:lineage a)))
          (is (boolean? (:read-only? a)))
          (is (string? (:personality a)))
          (is (vector? (:mental-models a)))
          (is (seq (:mental-models a)))
          (is (vector? (:anti-patterns a)))
          (is (string? (:directive a))))))))

(deftest legacy-role-aliases-preserve-contracts-test
  (testing "all 6 legacy subagent role-presets resolve and keep exact :read-only? contracts"
    (let [legacy {:reviewer true
                  :researcher true
                  :security-auditor true
                  :architect true
                  :tester false
                  :release-manager false}]
      (doseq [[k ro?] legacy]
        (let [resolved (arch/resolve-archetype k)]
          (is (map? resolved) (str "legacy role failed to resolve: " k))
          (is (= ro? (:read-only? resolved)) (str "read-only mismatch for " k))
          (is (string? (:directive resolved))))))))

(deftest resolve-and-format-directive-test
  (testing "resolve-archetype normalizes strings, keywords, whitespace, and case"
    (is (= :scientific-debugger (:id (arch/resolve-archetype "  Scientific-Debugger "))))
    (is (= :repl-scientist (:id (arch/resolve-archetype :repl-scientist))))
    (is (nil? (arch/resolve-archetype nil)))
    (is (nil? (arch/resolve-archetype "   ")))
    (is (nil? (arch/resolve-archetype :nonexistent-role))))

  (testing "format-directive renders personality, mental models, and anti-patterns"
    (let [s (arch/format-directive (arch/resolve-archetype :scientific-debugger))]
      (is (str/includes? s "Scientific Debugger"))
      (is (str/includes? s "Halloway"))
      (is (str/includes? s "Mental models:"))
      (is (str/includes? s "Avoid:")))))

(deftest custom-archetypes-edn-override-test
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-arch-test-"}))]
    (try
      (spit (str (fs/path tmp "archetypes.edn"))
            (pr-str {:custom-scout {:label "Custom Scout"
                                    :lineage "local"
                                    :read-only? true
                                    :personality "Terse and surgical."
                                    :mental-models ["Check primary sources."]
                                    :anti-patterns ["Guessing"]
                                    :directive "Role: custom-scout. Gather exact file:line facts."}}))
      (with-redefs [config/home (constantly tmp)]
        (let [a (arch/resolve-archetype :custom-scout)]
          (is (= :custom-scout (:id a)))
          (is (true? (:read-only? a)))
          (is (= "Custom Scout" (:label a)))))
      (finally
        (fs/delete-tree tmp)))))

(deftest subagent-uses-archetype-directive-and-fencing-test
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-sub-arch-"}))
        seen (atom nil)]
    (try
      (with-redefs [config/home (constantly tmp)]
        (let [res (sub/run-subagent!
                   {:prompt "Diagnose the timeout"
                    :role "hammock-architect"}
                   {:cwd tmp
                    :subagent/runner (fn [child-cfg prompt-s]
                                       (reset! seen {:cfg child-cfg :prompt prompt-s})
                                       {:assistant/final "ok" :turn/ok true})})]
          (is (= :ok (:status res)))
          (is (true? (:read-only? res)))
          (is (= :plan (:mode (:cfg @seen))))
          (is (str/includes? (:prompt @seen) "Hammock Architect"))
          (is (str/includes? (:prompt @seen) "Diagnose the timeout"))))
      (finally
        (fs/delete-tree tmp)))))
