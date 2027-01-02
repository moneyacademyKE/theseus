(ns bb-agent.beads-topic-cwd-test
  "Topic sessions have no explicit workspace `:cwd`. Their metadata used to
   default to the data home, so `beads` calls injected that home as `:cwd`
   and created a second `.beads/tasks.edn` beside `config.edn` while the
   git-tracked repo store went stale. This test pins the whole class at the
   seam: one store, in the repo.

   The store that seam resolves to is the TRACKED repo ledger, so the write
   half of this test used to land in `.beads/tasks.edn` itself: every suite
   run added a bead to the real task graph and took git custody of it, which
   is how 35 `topic-cwd regression` beads leaked into the ledger. The write
   half now runs against a temp store; the tracked ledger is only ever READ
   here, and a count assertion proves a suite run leaves it untouched."
  (:require [babashka.fs :as fs]
            [bb-agent.beads :as beads]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [bb-agent.tool :as tool]
            [bb-agent.workspace :as workspace]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tracked-ledger-count []
  (count (:beads (beads/load-store (workspace/default-workspace)))))

(defn- temp-workspace []
  (let [f (java.io.File/createTempFile "theseus-beads-" ".dir")]
    (.delete f)
    (.mkdirs f)
    (fs/path (.getAbsolutePath f))))

(deftest topic-session-beads-land-in-repo-store
  (let [repo-dir (workspace/default-workspace)
        home (str (config/home))
        repo-store (fs/path repo-dir ".beads" "tasks.edn")
        tmp (temp-workspace)]
    (try
      (fs/create-dirs (fs/path tmp ".beads"))
      (is (fs/exists? (fs/path repo-dir ".git")))
      (is (fs/exists? repo-store))
      (testing "topic session metadata gets the repo cwd, not the data home"
        (let [meta (session/touch-metadata! "topic-cwd-session" {:session/id "topic-cwd-session"})]
          (is (= repo-dir (:cwd meta)))
          (is (not= home (:cwd meta)))))
      (testing "data-home metadata cwd is normalized to the repo by the beads seam"
        (is (= repo-dir (beads/repo-root home))))
      (testing "a beads add through the tool seam writes to a temp store, never the tracked ledger"
        (let [tracked-before (tracked-ledger-count)
              req {:tool/name "beads"
                   :approval/policy :auto-all
                   :tool/args {"action" "add" "title" "topic-cwd regression" "repo" (str tmp)}}
              res (tool/handle-tool-request req {:cwd home})
              id (get-in res [:bead :id])]
          (is (= :ok (:status res)) (pr-str res))
          (is (some? id))
          (is (fs/exists? (fs/path tmp ".beads" "tasks.edn")))
          (is (str/includes? (slurp (str (fs/path tmp ".beads" "tasks.edn"))) (str id)))
          (is (= tracked-before (tracked-ledger-count))
              "a suite run must not add a bead to the tracked ledger")))
      (finally
        (fs/delete-tree tmp)))))
