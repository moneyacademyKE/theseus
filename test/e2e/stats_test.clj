(ns e2e.stats-test
  "Usage-report contract tests.

   ADR 0335 (v2.147.0) removed live usage monitoring as a nongoal: the
   `bb usage report` CLI now only announces the removal, and `usage/report`
   stays available as an in-process seam over `usage/load-events`. The report
   tests therefore pin `usage/load-events` with `with-redefs` instead of
   shelling out and parsing EDN that no longer exists."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [bb-agent.usage :as usage]))

(defn- shell! [home & args]
  (apply p/shell {:out :string
                  :err :string
                  :continue true
                  :extra-env {"THESEUS_HOME" (str home)}}
         "bb" args))

(defn- base-event [provider]
  {:usage/event :turn
   :session/id "s1"
   :provider provider
   :model "m"
   :tokens/input 10
   :tokens/output 5
   :tokens/cache-read 0
   :tokens/cache-write 0
   :tokens/total 15
   :cost/estimate-usd 0.0
   :created/at "2026-08-29T00:00:00Z"})

(deftest event-carries-fallback-fields
  (let [e (usage/event {:session-id "s1"
                        :provider :b
                        :model "m"
                        :prompt "hi"
                        :final "fake: hi"
                        :usage nil
                        :fallback-tried [:a :b]
                        :fallback-served :b})]
    (is (= [:a :b] (:fallback/tried e)))
    (is (= :b (:fallback/served e)))))

(deftest event-omits-fallback-fields-when-absent
  (let [e (usage/event {:session-id "s1" :provider :fake :model "m"
                        :prompt "hi" :final "fake: hi" :usage nil})]
    (is (nil? (:fallback/tried e)))
    (is (nil? (:fallback/served e)))))

(deftest report-aggregates-fallback-stats
  (testing "usage/report aggregates fallback stats over the load-events seam"
    (let [events [(assoc (base-event :b)
                         :fallback/tried [:a :b]
                         :fallback/served :b)
                  (base-event :a)]]
      (with-redefs [usage/load-events (fn [] events)]
        (let [report (usage/report)
              fb (:fallback report)]
          (is (some? fb) (pr-str report))
          (is (= 1 (:hits fb)))
          (is (= 0.5 (:rate fb)))
          (is (= {:b 1} (:by-served fb)))
          (is (= 2 (:usage/events report))))))))

(deftest report-zero-fallbacks-for-legacy-events
  (testing "events without fallback fields report zero fallbacks"
    (with-redefs [usage/load-events (fn [] [(base-event :a) (base-event :a)])]
      (let [report (usage/report)
            fb (:fallback report)]
        (is (some? fb) (pr-str report))
        (is (= 0 (:hits fb)))
        (is (= 0.0 (:rate fb)))
        (is (= {} (:by-served fb)))))))

(deftest usage-report-cli-announces-removal-per-adr-0335
  (testing "bb usage report prints the ADR 0335 removal notice and exits clean"
    (let [home (fs/create-temp-dir {:prefix "theseus-stats-cli-"})]
      (try
        (let [result (shell! home "usage" "report")]
          (is (= 0 (:exit result)) (:err result))
          (is (str/includes? (:out result) "Usage monitoring has been removed")
              (str "expected the ADR 0335 removal notice, got: " (pr-str (:out result)))))
        (finally
          (fs/delete-tree home))))))
