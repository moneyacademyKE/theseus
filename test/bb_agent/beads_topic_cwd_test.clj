(ns bb-agent.beads-topic-cwd-test
  "Topic sessions have no explicit workspace `:cwd`. Their metadata used to
   default to the data home, so `beads` calls injected that home as `:cwd`
   and created a second `.beads/tasks.edn` beside `config.edn` while the
   git-tracked repo store went stale. This test pins the whole class at the
   seam: one store, in the repo."
  (:require [babashka.fs :as fs]
            [bb-agent.beads :as beads]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [bb-agent.tool :as tool]
            [bb-agent.workspace :as workspace]
            [clojure.test :refer [deftest is testing]]))

(deftest topic-session-beads-land-in-repo-store
  (let [repo-dir (workspace/default-workspace)
        home (str (config/home))
        repo-store (fs/path repo-dir ".beads" "tasks.edn")
        ]
    (is (fs/exists? (fs/path repo-dir ".git")))
    (is (fs/exists? repo-store))
    (testing "topic session metadata gets the repo cwd, not the data home"
      (let [meta (session/touch-metadata! "topic-cwd-session" {:session/id "topic-cwd-session"})]
        (is (= repo-dir (:cwd meta)))
        (is (not= home (:cwd meta)))))
    (testing "data-home metadata cwd is normalized to the repo by the beads seam"
      (is (= repo-dir (beads/repo-root home))))
    (testing "a beads add with the injected data-home cwd writes in the repo"
      (let [before (set (keys (get-in (beads/load-store repo-dir) [:beads])))
            req {:tool/name "beads"
                 :approval/policy :auto-all
                 :tool/args {"action" "add" "title" "topic-cwd regression"}}
            res (tool/handle-tool-request req {:cwd home})
            id (get-in res [:bead :id])
            after (set (keys (get-in (beads/load-store repo-dir) [:beads])))]
        (is (= :ok (:status res)) (pr-str res))
        (is (some? id))
        (is (= (inc (count before)) (count after)))
        (is (contains? after id))
        (is (not (fs/exists? (fs/path home ".beads" "tasks.edn"))))
        (when id
          (beads/close-bead! repo-dir id {:note "Cleaned up by topic-cwd test."}))))))
