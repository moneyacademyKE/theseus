(ns bb-agent.blood-codemode-sync-test
  "Tests for the Beads -> BloodBankai sync helpers on the Code Mode surface.

  Every test stubs the seam it exercises with `with-redefs`, so the real
  `bloodbankai` binary, the real store and the real `.beads/tasks.edn` are
  never touched."
  (:require [clojure.string :as string]
            [clojure.test :refer [deftest is testing]]
            [bb-agent.blood-bankai :as bankai]
            [bb-agent.blood-bankai-sync :as bbs]
            [bb-agent.blood-codemode :as cm]))

(def ^:private bead-a
  {:id "bd-a1" :title "Fix the seam" :description "Body text"
   :priority :p1 :status :open :labels ["ops"]})

(def ^:private bead-b
  {:id "bd-b2" :title "Ship the thing" :description ""
   :priority :p3 :status :done :labels []})

;; ---------------------------------------------------------------------------
;; bbk-sync-plan
;; ---------------------------------------------------------------------------

(deftest bbk-sync-plan-delegates-test
  (testing "the plan is computed by the sync module and handed back unchanged"
    (let [plan {:to-create [{:title "Fix the seam"}] :skipped [] :existing-count 3}
          seen (atom nil)]
      (with-redefs [bbs/plan-sync (fn [beads existing]
                                    (reset! seen [beads existing])
                                    plan)]
        (is (= plan (cm/bbk-sync-plan [bead-a] [{:id "bk-1"}])))
        (is (= [[bead-a] [{:id "bk-1"}]] @seen))))))

(deftest bbk-sync-plan-keeps-the-plan-shape-test
  (testing "the real plan comes back with to-create, skipped and the count"
    (let [plan (cm/bbk-sync-plan [bead-a] [])]
      (is (= 1 (count (:to-create plan))))
      (is (empty? (:skipped plan)))
      (is (= 0 (:existing-count plan)))))
  (testing "an existing task with the same title is skipped, not created"
    (let [plan (cm/bbk-sync-plan [bead-a] [{:id "bk-9" :title "fix   the SEAM"}])]
      (is (empty? (:to-create plan)))
      (is (= 1 (count (:skipped plan))))
      (is (= :duplicate-title (:reason (first (:skipped plan))))))))

(deftest bbk-sync-plan-wraps-exceptions-test
  (testing "a throwing planner becomes a failure receipt"
    (with-redefs [bbs/plan-sync (fn [_ _] (throw (ex-info "boom" {:why "test"})))]
      (let [r (cm/bbk-sync-plan [bead-a] [])]
        (is (false? (:ok? r)))
        (is (= :exception (:error r)))
        (is (re-find #"boom" (:err r)))))))

;; ---------------------------------------------------------------------------
;; bbk-sync!
;; ---------------------------------------------------------------------------

(deftest bbk-sync-delegates-test
  (testing "the two-arity form forwards the beads and the opts"
    (let [seen (atom nil)]
      (with-redefs [bbs/sync! (fn [beads opts]
                                (reset! seen [beads opts])
                                {:ok? true :stub 'sync})]
        (is (= {:ok? true :stub 'sync}
               (cm/bbk-sync! [bead-a] {:dry-run? true :cwd "/tmp"})))
        (is (= [[bead-a] {:dry-run? true :cwd "/tmp"}] @seen)))))
  (testing "the one-arity form sends empty opts"
    (let [seen (atom nil)]
      (with-redefs [bbs/sync! (fn [beads opts]
                                (reset! seen [beads opts])
                                {:ok? true})]
        (cm/bbk-sync! [bead-a])
        (is (= [[bead-a] {}] @seen))))))

(deftest bbk-sync-wraps-exceptions-test
  (testing "a throwing syncer becomes a failure receipt"
    (with-redefs [bbs/sync! (fn [_ _] (throw (ex-info "boom" {})))]
      (let [r (cm/bbk-sync! [bead-a] {})]
        (is (false? (:ok? r)))
        (is (= :exception (:error r)))
        (is (re-find #"boom" (:err r)))))))

(deftest bbk-sync-dry-run-touches-nothing-test
  (let [calls (atom [])]
    (with-redefs [bankai/list-tasks (fn [opts]
                                      (swap! calls conj [:list opts])
                                      {:ok? true :data {:tasks []}})
                  bankai/create! (fn [m]
                                   (swap! calls conj [:create m])
                                   {:ok? true :data m})]
      (let [r (cm/bbk-sync! [bead-a] {:dry-run? true :existing-tasks []})]
        (is (true? (:ok? r)))
        (is (true? (:dry-run? r)))
        (is (nil? (:error r)))
        (is (= 1 (count (:planned r))))
        (is (empty? (:created r)))
        (is (empty? @calls) "a dry run must not touch the binary")))))

(deftest bbk-sync-creates-only-what-is-missing-test
  (let [calls (atom [])
        store (atom [])]
    (with-redefs [bankai/list-tasks (fn [opts]
                                      (swap! calls conj [:list opts])
                                      {:ok? true :data {:tasks [{:id "bk-1" :title "Ship the thing"}]}})
                  bankai/create! (fn [m]
                                   (swap! calls conj [:create m])
                                   (let [t {:id (str "bk-" (inc (count @store))) :title (:title m)}]
                                     (swap! store conj t)
                                     {:ok? true :data t}))]
      (let [r (cm/bbk-sync! [bead-a bead-b] {:cwd "/tmp/x"})]
        (is (true? (:ok? r)))
        (is (false? (:dry-run? r)))
        (is (= 1 (count (:created r))) "only the missing bead is created")
        (is (= 1 (count (:skipped r))))
        (is (= 1 (count @store)))
        (is (= "/tmp/x" (:cwd (second (first @calls)))) "the list call carries the run opts")))))

(deftest bbk-sync-missing-binary-is-a-value-test
  (testing "a missing binary is reported, never thrown"
    (with-redefs [bankai/list-tasks (fn [_] {:ok? false :exit 127 :out ""
                                             :err "binary not found" :error :binary-missing})]
      (let [r (cm/bbk-sync! [bead-a] {:bin "/definitely/not/here"})]
        (is (false? (:ok? r)))
        (is (= :binary-missing (:error r)))
        (is (empty? (:created r)))))))

;; ---------------------------------------------------------------------------
;; helpers-doc
;; ---------------------------------------------------------------------------

(deftest helpers-doc-covers-the-sync-helpers-test
  (let [doc cm/helpers-doc
        lines (string/split-lines doc)]
    (testing "both sync helpers have their own described line"
      (doseq [sym ['bbk-sync-plan 'bbk-sync!]]
        (is (some #(re-find (re-pattern (str "^\\s*" sym "\\s+\\S")) %) lines)
            (str "no description line for " sym))))
    (testing "the doc names both sync helpers"
      (is (re-find #"bbk-sync-plan" doc))
      (is (re-find #"bbk-sync!" doc)))))

;; ---------------------------------------------------------------------------
;; bindings-map
;; ---------------------------------------------------------------------------

(deftest bindings-map-exposes-the-sync-helpers-test
  (let [m (cm/bindings-map)]
    (testing "both sync helpers are injected"
      (is (contains? m 'bbk-sync-plan))
      (is (contains? m 'bbk-sync!)))
    (testing "every injected sync helper is callable"
      (doseq [sym ['bbk-sync-plan 'bbk-sync!]]
        (is (fn? (get m sym)) (str sym " is not a fn"))))
    (testing "the injected plan helper reaches the planner"
      (with-redefs [bbs/plan-sync (fn [beads existing] {:beads beads :existing existing})]
        (is (= {:beads [bead-a] :existing []}
               ((get m 'bbk-sync-plan) [bead-a] [])))))
    (testing "the injected sync helper reaches the syncer"
      (with-redefs [bbs/sync! (fn [beads opts] {:beads beads :opts opts})]
        (is (= {:beads [bead-a] :opts {:dry-run? true}}
               ((get m 'bbk-sync!) [bead-a] {:dry-run? true})))))
    (testing "an injected sync helper degrades instead of throwing"
      (with-redefs [bbs/sync! (fn [_ _] (throw (ex-info "boom" {})))]
        (let [r ((get m 'bbk-sync!) [bead-a] {})]
          (is (false? (:ok? r)))
          (is (= :exception (:error r))))))))
