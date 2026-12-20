(ns e2e.ops-stats-test
  "Pins `bb stats` (audit F5): one-screen ops summary built ONLY from
   ledgers that already exist -- usage.edn and outbox depth/dead-letters.
   No new infra."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.config :as config]
            [bb-agent.stats :as stats]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]))

(def ^:dynamic *home* nil)

(defn- fresh-home [f]
  (let [tmp (str (fs/create-temp-dir {:prefix "ops-stats-test"}))]
    (binding [*home* tmp]
      (with-redefs [config/home (constantly tmp)]
        (f)))))

(use-fixtures :each fresh-home)

(defn- seed-ledgers! []
  (let [h *home*]
    ;; usage: two events
    (fs/create-dirs (fs/path h "state"))
    (spit (str (fs/path h "state" "usage.edn"))
          (pr-str [{:usage/event :turn :provider :a :model "m"
                    :tokens/input 10 :tokens/output 5 :tokens/cache-read 0
                    :tokens/cache-write 0 :tokens/total 15 :cost/estimate-usd 0.01
                    :created/at "2026-09-09T00:00:00Z" :session/id "s1"}
                   {:usage/event :turn :provider :a :model "m"
                    :tokens/input 1 :tokens/output 1 :tokens/cache-read 0
                    :tokens/cache-write 0 :tokens/total 2 :cost/estimate-usd 0.0
                    :created/at "2026-09-09T01:00:00Z" :session/id "s1"}]))
    ;; outbox: 2 pending, 1 dead
    (fs/create-dirs (fs/path h "state" "outbox" "dead"))
    (spit (str (fs/path h "state" "outbox" "a.edn")) {:id "a"})
    (spit (str (fs/path h "state" "outbox" "b.edn")) {:id "b"})
    (spit (str (fs/path h "state" "outbox" "dead" "c.edn")) {:id "c"})))

(deftest summary-counts-from-fixtures
  (seed-ledgers!)
  (let [{:keys [usage outbox]} (stats/summary)]
    (is (= 2 (:usage/events usage)))
    (is (= 17 (:tokens/total usage)))
    (is (= {:outbox/pending 2 :outbox/dead 1} outbox))))

(deftest empty-home-is-all-zeros
  (let [{:keys [outbox]} (stats/summary)]
    (is (= {:outbox/pending 0 :outbox/dead 0} outbox))))

(deftest bb-stats-shell-task
  (seed-ledgers!)
  (let [{:keys [out err exit]} (p/shell {:out :string
                                         :err :string
                                         :continue true
                                         :extra-env {"THESEUS_HOME" *home*}}
                                        "bb" "stats")]
    (is (zero? exit))
    (is (str/includes? out "Theseus stats"))
    (is (str/includes? out "2 pending, 1 dead-lettered"))
    (is (empty? err))))
