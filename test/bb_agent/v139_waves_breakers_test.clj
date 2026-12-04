(ns bb-agent.v139-waves-breakers-test
  "Red/Green TDD tests for v1.39.0 (ADR 0055):
   1. Bounded-concurrency Beads DAG wave planner (:max-parallel + :blocked isolation) & /beads waves
   2. Mobile Telegram /breakers [reset] & owner-only POST /api/tool-breakers/reset"
  (:require [babashka.fs :as fs]
            [bb-agent.beads :as beads]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.tool-breaker :as tb]
            [bb-agent.web-http :as web-http]
            [bb-agent.web-routes :as routes]
            [cheshire.core :as json]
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

(deftest telegram-breakers-and-web-reset-control-plane
  (tb/reset!)
  (try
    (dotimes [i 3] (tb/record-outcome! "web_search" false {:now-ms (+ 1000 i)}))
    (testing "format-report and Telegram /breakers show open circuit"
      (let [rep (intake/handle-chat-command :breakers "s1" "/breakers" nil nil)]
        (is (string? rep))
        (is (str/includes? rep "web_search"))
        (is (str/includes? (str/lower-case rep) "open"))))
    (testing "POST /api/tool-breakers/reset clears tripped circuits for owner"
      (with-redefs [web-http/owner? (constantly true)
                    web-http/authorized? (constantly true)]
        (let [resp (routes/handle-tool-breakers-reset {:request-method :post :uri "/api/tool-breakers/reset"})
              body (json/parse-string (:body resp) true)]
          (is (= 200 (:status resp)))
          (is (true? (:reset body)))
          (is (empty? (tb/snapshot))))))
    (testing "Telegram /breakers reset clears tripped circuits cleanly"
      (dotimes [i 3] (tb/record-outcome! "browser_read" false {:now-ms (+ 2000 i)}))
      (let [rep (intake/handle-chat-command :breakers "s1" "/breakers reset" nil nil)]
        (is (str/includes? (str/lower-case rep) "reset"))
        (is (empty? (tb/snapshot)))))
    (finally
      (tb/reset!))))
