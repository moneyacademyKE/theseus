(ns bb-agent.beads-claim-test
  "Typed witness claim kinds (bd-0b09).

   A witness is a CLAIM. An :observed claim carries a receipt (command +
   exit); an :inferred claim carries a basis; prose is grandfathered through
   the migration path. An inferred-only witness may NOT close a bead, and an
   ambiguous citation is refused - the shapes blood-craft-anything's
   evidence.blood:277 / :632 refuses."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.beads :as beads]
            [bb-agent.beads-claim :as claim]
            [clojure.test :refer [deftest is testing]]))

(defn- temp-dir []
  (let [d (str (fs/temp-dir) "/theseus-beads-claim-" (random-uuid))]
    (fs/create-dirs d)
    d))

(def ^:private observed-witness
  {:claim/kind :observed
   :command "bb test:bb-agent"
   :exit 0
   :citations {"ev-1" "receipt-A"}})

(def ^:private inferred-witness
  {:claim/kind :inferred :basis "the diff looked right"})

(deftest observed-claim-needs-a-command-and-an-exit
  (testing "an :observed claim without :command is refused"
    (let [r (claim/validate-witness {:claim/kind :observed :exit 0} {})]
      (is (false? (:ok? r)))
      (is (= :observed-without-command (:reason r)))))
  (testing "an :observed claim without :exit is refused"
    (let [r (claim/validate-witness {:claim/kind :observed :command "bb lint"} {})]
      (is (false? (:ok? r)))
      (is (= :observed-without-exit (:reason r)))))
  (testing "a complete :observed claim passes"
    (let [r (claim/validate-witness observed-witness {})]
      (is (:ok? r))
      (is (= :verified (:status r)))
      (is (= 1 (:observed r))))))

(deftest inferred-claim-needs-a-basis
  (let [r (claim/validate-witness {:claim/kind :inferred} {})]
    (is (false? (:ok? r)))
    (is (= :inferred-without-basis (:reason r)))))

(deftest inferred-only-witness-cannot-close-a-bead
  (testing "an :inferred claim alone is refused as sole grounds for :verified"
    (let [r (claim/validate-witness inferred-witness {})]
      (is (false? (:ok? r)))
      (is (= :no-observed-claim (:reason r)))))
  (testing "close-bead! throws and leaves the bead open"
    (let [ws (temp-dir)]
      (beads/add-bead! ws {:id "bd-inf" :title "Inferred only"})
      (is (thrown-with-msg? Exception #"observed"
                            (beads/close-bead! ws "bd-inf" inferred-witness)))
      (is (= :open (:status (get-in (beads/load-store ws) [:beads "bd-inf"])))))))

(deftest ambiguous-citation-is-refused
  (let [w {:claim/kind :observed :command "bb lint" :exit 0
           :citations {"ev-1" "sha-1" "ev-2" "sha-1"}}]
    (is (claim/ambiguous-citation? w))
    (let [r (claim/validate-witness w {})]
      (is (false? (:ok? r)))
      (is (= :ambiguous-citation (:reason r))))))

(deftest prose-witness-survives-the-migration-path
  (testing "legacy prose is grandfathered"
    (let [r (claim/validate-witness {:note "pushed, tests green"} {})]
      (is (:ok? r))
      (is (= :verified (:status r)))
      (is (:grandfathered r))))
  (testing "the migration flag can be switched off"
    (let [r (claim/validate-witness {:note "prose"} {:legacy-grandfather? false})]
      (is (false? (:ok? r)))
      (is (= :legacy-not-grandfathered (:reason r))))))

(deftest migration-marker-records-which-witnesses-were-never-typed
  (let [ws (temp-dir)]
    (beads/add-bead! ws {:id "bd-legacy" :title "Prose witness"})
    (beads/close-bead! ws "bd-legacy" {:note "pushed, tests green"})
    (let [b (get-in (beads/load-store ws) [:beads "bd-legacy"])]
      (is (= [:legacy-grandfathered] (:verification/claim-kinds b))
          "a prose witness is recorded as grandfathered, not as an observed claim")
      (is (= :verified (:verification/status b)))))
  (let [ws (temp-dir)]
    (beads/add-bead! ws {:id "bd-typed" :title "Typed witness"})
    (beads/close-bead! ws "bd-typed" observed-witness)
    (let [b (get-in (beads/load-store ws) [:beads "bd-typed"])]
      (is (= [:observed] (:verification/claim-kinds b))
          "a typed :observed witness is recorded as observed"))))

(deftest recorded-ledger-witnesses-still-validate
  (let [p (beads/store-path (beads/repo-root nil))
        store (aio/read-edn-safe p nil)]
    (when (map? store)
      (let [recorded (vec (for [[_ b] (:beads store) :when (:witness b)]
                            (:witness b)))]
        (when (seq recorded)
          (is (every? (fn [w] (:ok? (claim/validate-witness w {}))) recorded)
              "every witness already recorded in the ledger must stay closable"))))))
