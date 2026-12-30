(ns bb-agent.beads-store-reader-test
  "The beads ledger's reader is the task plane's lifeline.

   One token that `edn/read-string` refuses made `bb beads list` exit 1 and
   silently deleted the `## TASK PLANE (harness)` block from every turn bound to
   that repo, while the test roster stayed green because nothing in it read the
   committed store. These gates bind the shipped file to the reader, and the
   writer to the file."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.beads :as beads]
            [bb-agent.beads-context :as ctx]
            [bb-agent.beads-ledger :as ledger]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private self-file (when *file* (str (fs/absolutize (io/file *file*)))))

(defn- repo-root
  "Resolve the checkout that actually ships .beads/tasks.edn by walking up from
   this file until a directory holds both bb.edn and src/. A fixed parent count
   is wrong here: the file sits two dirs deep, so a naive walk lands on test/."
  []
  (let [good? (fn [d] (and (some? d)
                           (fs/exists? (fs/path d "bb.edn"))
                           (fs/exists? (fs/path d "src"))))
        walk (fn walk [d]
               (cond (nil? d) nil
                     (good? d) (str d)
                     :else (walk (fs/parent d))))]
    (when self-file (walk (fs/parent (io/file self-file))))))

(defn- plainness-problems [store]
  (for [[id b] (seq (:beads store))
        :let [bad (filter (fn [k] (some? (namespace (get b k)))) [:priority :status])]
        :when (seq bad)]
    [id (vec bad)]))

(defn- foreign-store []
  {:beads {"bd-1" {:id "bd-1"
                   :title "one"
                   :status (keyword "bb-agent.beads" "open")
                   :priority (keyword "bb-agent.beads" "p2")
                   :depends-on []
                   :created-at "2026-01-01T00:00:00Z"}}})

(deftest committed-store-survives-the-strict-reader
  "The regression gate: an unreadable ledger must turn the roster red instead of
   quietly deleting the harness task-plane block."
  (let [p (str (fs/path (repo-root) ".beads" "tasks.edn"))
        raw (when (fs/exists? p) (slurp p))
        store (when raw (aio/read-edn-strict p nil))]
    (is (some? raw) "the repo ships .beads/tasks.edn")
    (is (map? (:beads store)) "shipped ledger parses under read-edn-strict")
    (is (not (str/includes? (str raw) "::")) "shipped ledger holds no :: token")
    (is (empty? (plainness-problems store))
        (str "non-plain enum keywords: " (pr-str (plainness-problems store))))))

(deftest task-plane-block-renders-from-the-shipped-store
  "End-to-end at the seam the harness calls: a store the strict reader refuses
   yields a nil block, and a nil block is invisible to a green roster."
  (let [blk (ctx/task-plane-block (repo-root))]
    (is (string? blk) "task-plane-block must render from the shipped store")
    (when (string? blk)
      (is (str/includes? blk "## TASK PLANE (harness)") "block names the plane")
      (is (re-find #"(?m)^Ready: [0-9]+" blk) "block reports the ready count"))))

(deftest serialized-store-never-holds-an-unreadable-token
  (let [store (foreign-store)
        txt (ledger/serialize-store store)]
    (is (not (str/includes? txt "::")) (str "serialized store leaked :: token: " txt))
    (is (= (ledger/normalize-store store) (edn/read-string txt))
        "rendered bytes read back as the normalized store")))

(deftest normalize-store-coerces-foreign-enum-spelling-on-load
  (let [ws (str (fs/create-temp-dir "beads-load-"))
        p (str (fs/path ws ".beads" "tasks.edn"))]
    (fs/create-dirs (fs/parent p))
    (aio/write-private-file! p
      (str "{:beads {\"bd-9\" {:id \"bd-9\" :title \"nine\" :status :default/OPEN"
           " :priority :P2 :depends-on [] :created-at \"2026-01-01T00:00:00Z\"}}}\n"))
    (let [bs (beads/ready-queue ws)]
      (is (= 1 (count bs)) "a foreign-spelled open bead reaches the ready queue")
      (is (= :open (:status (first bs))))
      (is (= :p2 (:priority (first bs)))))))

(deftest write-store-refuses-bytes-its-own-reader-would-reject
  (let [dir (fs/create-temp-dir "beads-poison-")
        p (str (fs/path dir "tasks.edn"))
        poison {:beads {"bd-1" {:id "bd-1"
                                :status :open
                                :priority :p2
                                :stamp Double/NaN}}}]
    (is (thrown? Exception (ledger/write-store! p poison)))
    (is (not (fs/exists? p)) "a store that cannot round-trip never reaches disk")))

(deftest mutations-round-trip-through-the-strict-reader
  (binding [ledger/*commit-ledger?* false]
    (let [ws (str (fs/create-temp-dir "beads-round-"))
          b (beads/add-bead! ws {:title "round trip" :priority :P1})
          id (:id b)]
      (beads/claim-bead! ws id "tester")
      (beads/close-bead! ws id {:note "run-tests over this namespace, 0 failures"})
      (let [path (beads/store-path ws)
            bead (get-in (aio/read-edn-cached-strict path nil) [:beads id])
            raw (slurp path)]
        (is (not (str/includes? raw "::")) "mutations must not leak a :: token")
        (is (= :done (:status bead)))
        (is (= :p1 (:priority bead)) "an uppercase priority is normalized on write")
        (is (= :verified (:verification/status bead)))))))
