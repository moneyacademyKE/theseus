(ns bb-agent.session-denial-preserve-test
  "Regression: a :denied tool result must survive slimming, compaction and
   persistence with its :denial/source and :error/message intact.

   Live session logs showed persisted :denied results carrying a nil
   :denial/source and an empty/missing :error/message — a refusal with no
   explanation of which rule fired, and no recourse for the operator."
  (:require [bb-agent.config :as config]
            [bb-agent.session :as session]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]])
  (:import (java.nio.file Files)))

(def ^:private ^:dynamic *tmp* nil)

(defn- tmp-home-fixture [f]
  (let [dir (str (Files/createTempDirectory "theseus-session-denial-test"
                                            (into-array java.nio.file.attribute.FileAttribute [])))]
    (with-redefs [config/home (constantly dir)]
      (binding [*tmp* dir]
        (f)))))

(use-fixtures :each tmp-home-fixture)

(def ^:private denial-message
  "Tool write_file requires explicit approval and no approver is present in this turn. Recourse: ask the user to approve, or report this step as skipped - do not silently retry.")

(defn- denied-result []
  {:tool/name "write_file"
   :status :denied
   :executed? false
   :approval/required? true
   :denial/source :approval
   :denial/rule "write_file.mutating"
   :denial/category "mutating"
   :denial/reason "the mutation floor requires an explicit human approval"
   :error/message denial-message})

(deftest slim-old-turn-keeps-denial-source-and-message
  (let [r (first (:tool/results (session/slim-old-turn {:tool/results [(denied-result)]})))]
    (is (= :denied (:status r)))
    (is (= :approval (:denial/source r)) "the denial source survives slimming")
    (is (= denial-message (:error/message r)) "the denial message survives slimming")
    (is (= "write_file.mutating" (:denial/rule r)) "the denial rule survives slimming")
    (is (= "mutating" (:denial/category r)) "the denial category survives slimming")
    (is (= "the mutation floor requires an explicit human approval"
           (:denial/reason r)) "the denial reason survives slimming")))

(deftest slim-old-turn-keeps-error-messages
  (let [r (first (:tool/results (session/slim-old-turn
                                 {:tool/results [{:tool/name "shell" :status :error :error/message "boom"}]})))]
    (is (= :error (:status r)))
    (is (= "boom" (:error/message r)) "an error message survives slimming")))

(deftest slim-old-turn-bounds-a-huge-denial-message
  (let [huge (apply str (repeat 5000 "x"))
        r (first (:tool/results (session/slim-old-turn
                                 {:tool/results [{:tool/name "shell" :status :denied
                                                 :denial/source :policy-deny
                                                 :error/message huge}]})))]
    (is (<= (count (:error/message r)) 241) "the denial message is bounded")
    (is (str/includes? (:error/message r) "…") "the cut is marked, not silent")))

(deftest slim-old-turn-names-a-missing-denial-source
  (let [r (first (:tool/results (session/slim-old-turn
                                 {:tool/results [{:tool/name "shell" :status :denied}]})))]
    (is (= :unknown (:denial/source r)) "a missing source is named, not silently nil")
    (is (not (str/blank? (:error/message r))) "a missing message is never left blank")))

(deftest slim-old-turn-leaves-healthy-results-alone
  (let [r (first (:tool/results (session/slim-old-turn
                                 {:tool/results [{:tool/name "read_file" :status :ok :stdout "hi"}]})))]
    (is (= :ok (:status r)))
    (is (not (contains? r :denial/source)) "no denial noise on a healthy result")
    (is (not (contains? r :error/message)) "no error noise on a healthy result")))

(deftest slimming-a-slimmed-denial-is-idempotent
  (let [once (session/slim-old-turn {:tool/results [(denied-result)]})
        twice (session/slim-old-turn once)]
    (is (= once twice) "slimming a slimmed denial changes nothing")))

(deftest hot-persistence-keeps-denial-source-and-message
  (session/append-turn! "denial-hot" {:session/id "denial-hot"
                                       :tool/results [(denied-result)]})
  (let [r (first (:tool/results (first (session/load-turns "denial-hot"))))]
    (is (= :denied (:status r)))
    (is (= :approval (:denial/source r)) "the denial source survives persistence")
    (is (= denial-message (:error/message r)) "the denial message survives persistence")
    (is (= "write_file.mutating" (:denial/rule r)) "the denial rule survives persistence")))

(deftest hot-persistence-bounds-a-huge-denial-message
  (let [huge (apply str (repeat 5000 "x"))]
    (session/append-turn! "denial-big" {:session/id "denial-big"
                                         :tool/results [{:tool/name "shell" :status :denied
                                                         :denial/source :policy-deny
                                                         :error/message huge}]})
    (let [r (first (:tool/results (first (session/load-turns "denial-big"))))]
      (is (= :policy-deny (:denial/source r)))
      (is (<= (count (:error/message r)) 241) "the persisted denial message is bounded"))))

(deftest hot-persistence-fills-a-missing-denial-message
  (session/append-turn! "denial-missing" {:session/id "denial-missing"
                                           :tool/results [{:tool/name "shell" :status :denied
                                                           :denial/source :approval}]})
  (let [r (first (:tool/results (first (session/load-turns "denial-missing"))))]
    (is (= :approval (:denial/source r)))
    (is (not (str/blank? (:error/message r)))
        "a persisted denial never carries an empty message")))

(deftest compaction-keeps-denial-source-and-message
  (session/append-turn! "denial-compact" {:session/id "denial-compact"
                                           :tool/results [(denied-result)]})
  (session/append-turn! "denial-compact" {:session/id "denial-compact"
                                           :assistant/final "later turn"})
  (let [res (session/compact-session-file! "denial-compact" {:keep-full 1})
        r (first (:tool/results (first (session/load-turns "denial-compact"))))]
    (is (:compacted? res) "the session really was compacted")
    (is (= :denied (:status r)))
    (is (= :approval (:denial/source r)) "the denial source survives compaction")
    (is (= denial-message (:error/message r)) "the denial message survives compaction")
    (is (= "write_file.mutating" (:denial/rule r)) "the denial rule survives compaction")))

(deftest over-budget-spill-keeps-denial-source-and-message
  (let [fat (apply str (repeat 40000 "x"))
        results (mapv (fn [i]
                        (if (zero? i)
                          (assoc (denied-result) :stdout fat)
                          {:tool/name "shell" :status :ok :stdout fat}))
                      (range 6))]
    (session/append-turn! "denial-spill" {:session/id "denial-spill"
                                           :tool/results results})
    (let [rs (:tool/results (first (session/load-turns "denial-spill")))
          denied (first (filter #(= :denied (:status %)) rs))]
      (is (some? denied) "the denied result survived the spill")
      (is (= :approval (:denial/source denied))
          "a spilled denial keeps its source — the spill path replaces the map wholesale")
      (is (= denial-message (:error/message denied))
          "a spilled denial keeps its message")
      (is (some #(= :denied (:status %)) (filter :turn-budget/spilled? rs))
          "the denied result really was the one that spilled"))))
