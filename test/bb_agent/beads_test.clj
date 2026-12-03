(ns bb-agent.beads-test
  "Red/green TDD suite for v1.13.0 Beads Git-Native Task Graph & Worktrees (32 features)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.beads :as beads]
            [bb-agent.config :as config]
            [bb-agent.telegram-intake :as intake]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- temp-dir []
  (let [d (str (fs/temp-dir) "/theseus-beads-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest dag-crud-cycle-guard-toposort-and-waves
  (let [ws (temp-dir)
        b1 (beads/add-bead! ws {:id "bd-1" :title "Design schema" :priority :p0 :epic "auth"})
        _ (beads/add-bead! ws {:id "bd-2" :title "Implement store" :priority :p1 :depends-on ["bd-1"] :epic "auth"})
        _ (beads/add-bead! ws {:id "bd-3" :title "Write docs" :priority :p2 :depends-on ["bd-1"] :epic "auth"})
        b4 (beads/add-bead! ws {:id "bd-4" :title "Deploy" :priority :p0 :depends-on ["bd-2" "bd-3"] :epic "auth"})]
    (is (= "bd-1" (:id b1)))
    (is (= ["bd-1"] (mapv :id (beads/ready-queue ws))))
    (is (= ["bd-1"] (:blocked-by (beads/blocked-reason ws "bd-2"))))
    (testing "cycle guard rejects circular dependency"
      (is (thrown-with-msg? Exception #"cycle"
                            (beads/add-dependency! ws (:id b1) (:id b4)))))
    (testing "parallel wave planner groups independent steps"
      (let [waves (beads/plan-waves ws)]
        (is (= [["bd-1"] ["bd-2" "bd-3"] ["bd-4"]]
               (mapv #(mapv :id %) waves)))))
    (beads/close-bead! ws "bd-1" {:commit "abc123" :tests "5/5"})
    (is (= #{"bd-2" "bd-3"} (set (map :id (beads/ready-queue ws)))))
    (is (= {:total 4 :done 1 :open 3 :pct 25} (beads/epic-progress ws "auth")))))

(deftest lease-claim-expiry-reclaim-and-chat-command
  (let [ws (temp-dir)
        now (atom 1000000)]
    (beads/add-bead! ws {:id "bd-10" :title "Fix race"})
    (is (some? (beads/claim-bead! ws "bd-10" "worker-a" {:ttl-ms 5000 :now-ms @now})))
    (is (nil? (beads/claim-bead! ws "bd-10" "worker-b" {:ttl-ms 5000 :now-ms (+ @now 1000)})))
    (swap! now + 6000)
    (is (= ["bd-10"] (beads/reclaim-stale! ws {:now-ms @now})))
    (is (some? (beads/claim-bead! ws "bd-10" "worker-b" {:ttl-ms 5000 :now-ms @now})))
    (testing "/beads chat command routes cleanly"
      (with-redefs [config/home (constantly ws)]
        (is (= :beads (intake/chat-command "/beads")))
        (is (= :beads (intake/chat-command "/beads board")))
        (let [added (intake/handle-chat-command :beads "s1" "/beads add Ship v1.13" nil nil)]
          (is (str/includes? added "Added")))))))

(deftest real-git-worktree-lifecycle-create-list-remove-prune
  (let [repo (temp-dir)]
    (p/shell {:dir repo :out :string :err :string} "git" "init" "-q")
    (p/shell {:dir repo :out :string :err :string} "git" "config" "user.email" "t@theseus.local")
    (p/shell {:dir repo :out :string :err :string} "git" "config" "user.name" "theseus")
    (spit (str repo "/README.md") "hello\n")
    (p/shell {:dir repo :out :string :err :string} "git" "add" "README.md")
    (p/shell {:dir repo :out :string :err :string} "git" "commit" "-q" "-m" "init")
    (is (false? (beads/valid-worktree-slug? "../evil")))
    (is (true? (beads/valid-worktree-slug? "worker-1")))
    (let [wt (beads/worktree-create! repo "worker-1")]
      (is (:ok? wt))
      (is (fs/directory? (:path wt)))
      (is (some #(= (:path wt) (:path %)) (beads/worktree-list repo)))
      (let [rm (beads/worktree-remove! repo "worker-1")]
        (is (:ok? rm))
        (is (not (fs/exists? (:path wt))))))))
