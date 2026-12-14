(ns bb-agent.v139-waves-breakers-test
  "Red/Green TDD tests for v1.39.0 (ADR 0055):
   1. Bounded-concurrency Beads DAG wave planner (:max-parallel + :blocked isolation) & /beads waves
   2. Mobile Telegram /breakers [reset] & owner-only POST /api/tool-breakers/reset"
  (:require [babashka.fs :as fs]
            [bb-agent.beads :as beads]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-v139-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest beads-bounded-wave-planner-and-blocked-isolation
  (let [ws (tmp-dir "waves")
        a (beads/add-bead! ws {:title "Task A" :priority :p1})
        b (beads/add-bead! ws {:title "Task B" :priority :p1})
        c (beads/add-bead! ws {:title "Task C" :priority :p1})
        d (beads/add-bead! ws {:title "Task D" :priority :p2 :depends-on [(:id a)]})
        orphan (beads/add-bead! ws {:title "Task Ghost" :priority :p2 :depends-on ["bd-missing"]})]
    (testing "plan-waves-report caps wave width at :max-parallel and isolates unmet deps in :blocked"
      (let [rep (beads/plan-waves-report ws {:max-parallel 2})]
        (is (= 2 (:max-parallel rep)))
        (is (every? #(<= (count %) 2) (:waves rep)))
        (is (= 1 (count (:blocked rep))))
        (is (= (:id orphan) (:id (first (:blocked rep)))))
        (is (= 4 (reduce + 0 (map count (:waves rep)))))
        (is (= #{(:id a) (:id b) (:id c) (:id d)}
               (set (map :id (apply concat (:waves rep))))))))
    (testing "/beads waves command renders wave summary"
      (let [out (beads/handle-command! "/beads waves" ws)]
        (is (string? out))
        (is (str/includes? (str/lower-case out) "wave"))
        (is (str/includes? out "Task Ghost"))))))
