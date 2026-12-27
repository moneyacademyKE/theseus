(ns bb-agent.blood-bankai-sync-test
  "Pure-data tests for the Beads -> BloodBankai sync helper.

  Every test uses literal fixtures and `with-redefs` over the binary seam; the
  real `.beads/tasks.edn` and the real `bloodbankai` binary are never touched."
  (:require [bb-agent.blood-bankai :as bk]
            [bb-agent.blood-bankai-sync :as bbs]
            [clojure.test :refer [deftest is]]))

;; --- fixtures ---------------------------------------------------------------

(def ^:private bead-a
  {:id "bd-a1" :title "Fix the seam" :description "Body text"
   :priority :p1 :status :open :labels ["ops" "telegram"]})

(def ^:private bead-b
  {:id "bd-b2" :title "Ship the thing" :description ""
   :priority :p3 :status :done :labels []})

(def ^:private ok-result
  {:ok? true :exit 0 :out "" :err "" :bin "stub"})

(def ^:private missing-binary-result
  {:ok? false :exit 127 :out "" :err "binary not found" :bin "stub"
   :error :binary-missing})

;; --- stubs ------------------------------------------------------------------

(defn- list-stub
  "A list-tasks stub answering with `tasks` (a value or a thunk) and recording
  the call."
  [tasks calls]
  (fn [opts]
    (swap! calls conj {:op :list :opts opts})
    (assoc ok-result :data (if (fn? tasks) (tasks) tasks))))

(defn- create-stub
  "A create! stub that appends the task it was asked to make to `store`."
  [store calls]
  (fn [m]
    (swap! calls conj {:op :create :m m})
    (let [task {:id (str "bk-" (inc (count @store)))
                :title (:title m)
                :labels (:labels m)
                :priority (:priority m)}]
      (swap! store conj task)
      (assoc ok-result :data task))))

(defn- creates
  "The create! calls recorded in a call log."
  [calls]
  (filter #(= :create (:op %)) calls))

(defn- list-call
  "The first list-tasks call recorded in a call log."
  [calls]
  (first (filter #(= :list (:op %)) calls)))

;; --- bead -> create! arg map ------------------------------------------------

(deftest bead-to-spec-maps-the-fields
  (let [spec (bbs/bead->bankai-spec bead-a)]
    (is (= "Fix the seam" (:title spec)))
    (is (= "Body text" (:description spec)))
    (is (= 1 (:priority spec)))
    (is (= "task" (:kind spec)))
    (is (= :open (:status spec)))
    (is (= "bd-a1" (:bead-id spec)))))

(deftest bead-to-spec-prefixes-the-bead-id-as-a-label
  (let [spec (bbs/bead->bankai-spec bead-a)]
    (is (some #{"bead:bd-a1"} (:labels spec)))
    (is (some #{"ops" "telegram"} (:labels spec)))
    (is (some #{"status:open"} (:labels spec)))))

(deftest bead-to-spec-tolerates-thin-beads
  (let [spec (bbs/bead->bankai-spec {:id "bd-c3" :title "Bare"})]
    (is (= "Bare" (:title spec)))
    (is (nil? (:description spec)))
    (is (nil? (:priority spec)))
    (is (nil? (:status spec)))
    (is (= ["bead:bd-c3"] (:labels spec)))))

(deftest priority-mapping-is-clean
  (let [cases [[:p0 0] [:p1 1] [:p2 2] [:p3 3] [:p4 4]
               ["P2" 2] ["p2" 2] ["4" 4] [3 3] [0 0]]]
    (doseq [[in out] cases]
      (is (= out (bbs/priority->number in)) (str in " -> " out))))
  (let [bad [nil :bogus "high" 9 5 :p5 "p9"]]
    (doseq [in bad]
      (is (nil? (bbs/priority->number in)) (str in " -> nil")))))

(deftest status-mapping-is-canonical
  (is (= :open (bbs/canonical-status :open)))
  (is (= :in_progress (bbs/canonical-status :in_progress)))
  (is (= :in_progress (bbs/canonical-status "in-progress")))
  (is (= :in_progress (bbs/canonical-status "IN_PROGRESS")))
  (is (= :blocked (bbs/canonical-status :blocked)))
  (is (= :done (bbs/canonical-status :done)))
  (is (= :done (bbs/canonical-status :closed)))
  (is (nil? (bbs/canonical-status nil)))
  (is (nil? (bbs/canonical-status :weird))))

(deftest normalize-title-collapses-case-and-space
  (is (= "fix the seam" (bbs/normalize-title "  Fix   The\tSeam ")))
  (is (= "fix the seam" (bbs/normalize-title "FIX THE SEAM")))
  (is (nil? (bbs/normalize-title nil))))

;; --- plan-sync --------------------------------------------------------------

(deftest plan-sync-creates-what-is-missing
  (let [plan (bbs/plan-sync [bead-a] [])]
    (is (= 1 (count (:to-create plan))))
    (is (empty? (:skipped plan)))
    (is (= 0 (:existing-count plan)))
    (is (= "Fix the seam" (:title (first (:to-create plan)))))))

(deftest plan-sync-reports-the-existing-count
  (let [existing [{:id "bk-1" :title "Other"} {:id "bk-2" :title "Another"}]]
    (is (= 2 (:existing-count (bbs/plan-sync [bead-a] existing))))))

(deftest plan-sync-skips-by-normalized-title
  (let [existing [{:id "bk-1" :title "fix   the SEAM"}]
        plan (bbs/plan-sync [bead-a] existing)]
    (is (empty? (:to-create plan)))
    (is (= 1 (count (:skipped plan))))
    (is (= :duplicate-title (:reason (first (:skipped plan)))))
    (is (= "bd-a1" (:bead-id (first (:skipped plan)))))))

(deftest plan-sync-skips-by-bead-label
  (let [existing [{:id "bk-9" :title "Totally different title" :labels ["bead:bd-a1"]}]
        plan (bbs/plan-sync [bead-a] existing)]
    (is (empty? (:to-create plan)))
    (is (= :duplicate-bead-label (:reason (first (:skipped plan)))))))

(deftest plan-sync-reads-labels-in-any-shape
  (let [existing [{:id "bk-9" :title "x" :labels "bead:bd-a1"}]
        plan (bbs/plan-sync [bead-a] existing)]
    (is (empty? (:to-create plan)))
    (is (= :duplicate-bead-label (:reason (first (:skipped plan)))))))

(deftest plan-sync-dedupes-inside-the-batch
  (let [by-title (bbs/plan-sync [bead-a (assoc bead-a :id "bd-a2")] [])
        by-label (bbs/plan-sync [bead-a (assoc bead-a :title "Other title")] [])]
    (is (= 1 (count (:to-create by-title))))
    (is (= :duplicate-title (:reason (first (:skipped by-title)))))
    (is (= 1 (count (:to-create by-label))))
    (is (= :duplicate-bead-label (:reason (first (:skipped by-label)))))))

(deftest plan-sync-rejects-unusable-beads
  (let [plan (bbs/plan-sync [{:title "No id"} {:id "bd-x"}] [])]
    (is (empty? (:to-create plan)))
    (is (= #{:missing-id :missing-title}
           (set (map :reason (:skipped plan)))))))

(deftest plan-sync-is-empty-safe
  (let [plan (bbs/plan-sync [] [])]
    (is (= [] (:to-create plan)))
    (is (= [] (:skipped plan)))
    (is (= 0 (:existing-count plan)))))

;; --- sync! : dry run --------------------------------------------------------

(deftest sync-dry-run-with-known-existing-tasks-touches-nothing
  (let [calls (atom [])
        store (atom [])
        r (with-redefs [bk/list-tasks (list-stub [] calls)
                        bk/create! (create-stub store calls)]
            (bbs/sync! [bead-a] {:dry-run? true :existing-tasks []}))]
    (is (true? (:ok? r)))
    (is (true? (:dry-run? r)))
    (is (nil? (:error r)))
    (is (empty? (:created r)))
    (is (= 1 (count (:planned r))))
    (is (= "Fix the seam" (:title (first (:planned r)))))
    (is (empty? @calls) "dry run must not touch the binary")
    (is (empty? @store) "dry run must not create anything")))

(deftest sync-dry-run-lists-but-never-creates
  (let [calls (atom [])
        store (atom [])
        r (with-redefs [bk/list-tasks (list-stub [] calls)
                        bk/create! (create-stub store calls)]
            (bbs/sync! [bead-a] {:dry-run? true :bin "stub"}))]
    (is (true? (:ok? r)))
    (is (true? (:dry-run? r)))
    (is (= 1 (count (:planned r))))
    (is (empty? (creates @calls)) "dry run must not create")
    (is (empty? @store))
    (is (some? (list-call @calls)) "dry run may read the store")))

;; --- sync! : live -----------------------------------------------------------

(deftest sync-creates-the-missing-tasks
  (let [calls (atom [])
        store (atom [])
        r (with-redefs [bk/list-tasks (list-stub [] calls)
                        bk/create! (create-stub store calls)]
            (bbs/sync! [bead-a bead-b] {:bin "stub" :cwd "/tmp/x"}))]
    (is (true? (:ok? r)))
    (is (nil? (:error r)))
    (is (false? (:dry-run? r)))
    (is (= 2 (count (:created r))))
    (is (= 2 (count @store)))
    (is (= "/tmp/x" (:cwd (:opts (list-call @calls)))))
    (is (= "stub" (:bin (:opts (list-call @calls)))))
    (is (= 2 (count (creates @calls))))
    (is (= "Fix the seam" (:title (:m (first (creates @calls))))))
    (is (= "stub" (:bin (:m (first (creates @calls))))))))

(deftest sync-skips-what-already-exists
  (let [calls (atom [])
        store (atom [])
        r (with-redefs [bk/list-tasks (list-stub [{:id "bk-1" :title "fix the seam"}] calls)
                        bk/create! (create-stub store calls)]
            (bbs/sync! [bead-a] {:bin "stub"}))]
    (is (true? (:ok? r)))
    (is (empty? (:created r)))
    (is (= 1 (count (:skipped r))))
    (is (= :duplicate-title (:reason (first (:skipped r)))))
    (is (empty? @store) "nothing may be created for a duplicate")))

(deftest sync-reports-a-create-failure
  (let [calls (atom [])
        r (with-redefs [bk/list-tasks (list-stub [] calls)
                        bk/create! (fn [_] {:ok? false :exit 1 :out "" :err "boom" :bin "stub"})]
            (bbs/sync! [bead-a] {:bin "stub"}))]
    (is (false? (:ok? r)))
    (is (= :create-failed (:error r)))
    (is (empty? (:created r)))))

(deftest sync-is-idempotent
  (let [calls (atom [])
        store (atom [])
        r1 (with-redefs [bk/list-tasks (list-stub (fn [] @store) calls)
                         bk/create! (create-stub store calls)]
             (bbs/sync! [bead-a] {:bin "stub"}))
        r2 (with-redefs [bk/list-tasks (list-stub (fn [] @store) calls)
                         bk/create! (create-stub store calls)]
             (bbs/sync! [bead-a] {:bin "stub"}))]
    (is (= 1 (count (:created r1))))
    (is (= 1 (count (creates @calls))) "the second run creates nothing")
    (is (empty? (:created r2)))
    (is (= 1 (count (:skipped r2))))
    (is (= :duplicate-bead-label (:reason (first (:skipped r2)))))
    (is (true? (:ok? r2)))))

;; --- sync! : failure modes --------------------------------------------------

(deftest sync-is-graceful-when-the-binary-is-missing
  (let [calls (atom [])
        r (with-redefs [bk/list-tasks (fn [_] missing-binary-result)
                        bk/create! (fn [_] (swap! calls conj {:op :create}))]
            (bbs/sync! [bead-a] {:bin "/definitely/not/here"}))]
    (is (false? (:ok? r)))
    (is (= :binary-missing (:error r)))
    (is (empty? (:created r)))
    (is (empty? (:skipped r)))
    (is (false? (:dry-run? r)))
    (is (empty? @calls) "a missing binary must not create anything")))

(deftest sync-reports-a-list-failure
  (let [calls (atom [])
        r (with-redefs [bk/list-tasks (fn [_] {:ok? false :exit 1 :err "boom" :bin "stub"})
                        bk/create! (fn [_] (swap! calls conj {:op :create}))]
            (bbs/sync! [bead-a] {:bin "stub"}))]
    (is (false? (:ok? r)))
    (is (= :list-failed (:error r)))
    (is (empty? @calls))))
