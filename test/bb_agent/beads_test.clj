(ns bb-agent.beads-test
  "Red/green TDD suite for v1.13.0 Beads Git-Native Task Graph & Worktrees (32 features)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.beads :as beads]
            [bb-agent.beads-cli :as cli]
            [bb-agent.beads-ledger :as ledger]
            [bb-agent.config :as config]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.tool :as tool]
            [bb-agent.tool.beads :as beads-tool]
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
      ;; The store location comes from beads/repo-root now, not config/home:
      ;; Telegram and the `beads` tool must share one store per repo.
      (with-redefs [beads/repo-root (constantly ws)]
        (is (= :beads (intake/chat-command "/beads")))
        (is (= :beads (intake/chat-command "/beads board")))
        (let [added (intake/handle-chat-command :beads "s1" "/beads add Ship v1.13" nil nil
                                                {:operator? true})]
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

;; ── CLI surface (bb-agent.beads-cli) ────────────────────────────────────────

(defn- run-cli
  "Drive the CLI in-process, capturing what it prints. `run` returns the exit
   code instead of calling System/exit precisely so this can exist."
  [argv]
  (let [sw (java.io.StringWriter.)
        code (binding [*out* sw] (cli/run argv))]
    {:code code :out (str sw)}))

(deftest cli-add-claim-complete-and-refusals
  (let [repo (temp-dir)]
    (p/shell {:dir repo :out :string :err :string} "git" "init" "-q")
    (testing "add prints a generated bd- id and exits 0"
      (let [{:keys [code out]} (run-cli ["add" "Wire CLI" "--repo" repo "--priority" "p1"])]
        (is (zero? code))
        (is (re-find #"^bd-[0-9a-f]+$" (str/trim out)))))
    (let [id (str/trim (:out (run-cli ["add" "Second" "--repo" repo])))
          claimed (run-cli ["claim" id "worker-a" "--repo" repo])
          stolen (run-cli ["claim" id "worker-b" "--repo" repo])]
      (testing "claim by a second worker is refused with exit 1"
        (is (zero? (:code claimed)))
        (is (str/includes? (:out claimed) "claimed"))
        (is (= 1 (:code stolen)))
        (is (str/includes? (:out stolen) "already-claimed")))
      (testing "complete records a witness"
        (let [{:keys [code out]} (run-cli ["complete" id "--repo" repo "--witness" "tests 3/3"])]
          (is (zero? code))
          (is (str/includes? out "verified")))))
    (testing "--repo works before the command too"
      (let [{:keys [code out]} (run-cli ["--repo" repo "ready"])]
        (is (zero? code))
        (is (str/includes? out "bd-"))))
    (testing "usage errors exit 2"
      (is (= 2 (:code (run-cli ["frobnicate" "--repo" repo]))))
      (is (= 2 (:code (run-cli ["list" "--nope" "x" "--repo" repo]))))
      (is (= 2 (:code (run-cli ["claim" "bd-1" "--repo" repo])))))))

;; ── Agent tool (bb-agent.tool.beads) ────────────────────────────────────────

(deftest beads-tool-actions-blocked-and-refusals
  (let [repo (temp-dir)
        h beads-tool/beads-tool
        parent (h {"action" "add" "repo" repo "title" "Parent" "priority" "p0"
                   "acceptance_criteria" ["cmd exits 0"]})
        pid (get-in parent [:bead :id])
        child (h {"action" "add" "repo" repo "title" "Child" "depends_on" [pid]})
        cid (get-in child [:bead :id])]
    (is (= :ok (:status parent)))
    (is (= :ok (:status child)))
    (testing "a dependency blocks the child until the parent closes"
      (let [blocked (h {"action" "blocked" "repo" repo})]
        (is (= :ok (:status blocked)))
        (is (= 1 (:count blocked)))
        (is (= [pid] (get-in blocked [:blocked 0 :blocked-by]))))
      (is (= 1 (:count (h {"action" "ready" "repo" repo})))))
    (testing "claim then a second claim is refused"
      (is (= :in-progress (get-in (h {"action" "claim" "repo" repo "id" pid}) [:bead :status])))
      (let [dup (h {"action" "claim" "repo" repo "id" pid "worker" "other"})]
        (is (= :error (:status dup)))
        (is (str/includes? (:error/message dup) "already claimed"))))
    (testing "closing without a witness is recorded uncertain, with one verified"
      (is (= :uncertain (:verification (h {"action" "complete" "repo" repo "id" pid}))))
      (is (= :verified (:verification (h {"action" "complete" "repo" repo "id" pid
                                          "witness" "cmd exits 0"})))))
    (testing "the child is ready once the parent is done"
      (is (= [cid] (mapv :id (get-in (h {"action" "ready" "repo" repo}) [:beads])))))
    (testing "an unknown action is a named error, not a crash"
      (let [bad (h {"action" "frobnicate" "repo" repo})]
        (is (= :error (:status bad)))
        (is (str/includes? (:error/message bad) "unknown action"))))))

(deftest show-conforms-across-cli-telegram-and-agent
  (let [ws (temp-dir)
        expected {:id "bd-target" :title "Ship the ledger" :status :open :priority :p1
                  :owner "operator" :labels ["ledger"] :depends-on ["bd-gate"]
                  :description "Check the printed and structured detail."
                  :acceptance-criteria ["State is visible."]}
        cli-show (fn [id] @(p/process ["bb" "beads" "show" id "--repo" ws]
                                     {:out :string :err :string}))
        telegram-show (fn [id]
                        (let [text (str "/beads show " id)]
                          ;; The Telegram service resolves its ambient repo.
                          ;; Leave CLI and agent repo resolution unmocked.
                          (with-redefs [beads/repo-root (constantly ws)]
                            (intake/handle-chat-command (intake/chat-command text)
                                                        "telegram-1" text nil nil))))
        agent-show (fn [id]
                     (tool/handle-tool-request {:tool/name "beads"
                                                :tool/args {"action" "show" "id" id}}
                                               {:cwd ws :approval/ask (constantly :approved)}))]
    (try
      (beads/add-bead! ws {:id "bd-gate" :title "Check the schema"})
      (beads/add-bead! ws expected)
      (with-redefs [config/home (constantly ws)]
        (let [{:keys [exit out err]} (cli-show "bd-target")
              telegram (telegram-show "bd-target")
              agent (agent-show "bd-target")]
          (is (= 0 exit) err)
          (doseq [detail [out telegram]
                  field ["bd-target [open p1] Ship the ledger" "  owner: operator"
                         "  labels: ledger" "  blocked-by: bd-gate"
                         "  criterion: State is visible." (:description expected)]]
            (is (str/includes? detail field) (pr-str [field detail])))
          (is (= :ok (:status agent)))
          (is (= expected (select-keys (:bead agent) (keys expected))))
          (is (= {:blocked? true :blocked-by ["bd-gate"]} (:blocked agent))))
        (let [{:keys [exit out]} (cli-show "bd-missing")
              telegram (telegram-show "bd-missing")
              agent (agent-show "bd-missing")]
          (is (= 1 exit))
          (is (= "not-found bd-missing" (str/trim out)))
          (is (= "not-found bd-missing\n(exit 1)" telegram))
          (is (= :error (:status agent)))
          (is (str/includes? (:error/message agent) "bd-missing"))))
      (finally (fs/delete-tree ws)))))

(deftest telegram-beads-surface-delegates-gates-and-truncates
  "The chat surface is the CLI, not a second implementation: every verb the CLI
   grows is reachable from a phone, a typo fails loudly, mutating verbs need an
   operator, and no reply exceeds Telegram's message cap."
  (let [ws (temp-dir)]
    (with-redefs [beads/repo-root (constantly ws)]
      (testing "show is bead detail, not a silent board dump"
        (let [added (intake/handle-chat-command :beads "s1" "/beads add Ship v1.13" nil nil
                                                {:operator? true})
              ;; re-find with no capture group returns the match as a string;
              ;; (second ...) on a string yields a Character.
              id (re-find #"bd-[A-Za-z0-9]+" added)
              shown (intake/handle-chat-command :beads "s1" (str "/beads show " id) nil nil)]
          (is (some? id) "add reports the id it created")
          (is (str/includes? shown id))
          (is (str/includes? shown "open"))
          (is (not (str/includes? shown ":description")) "no raw EDN by default")))
      (testing "an unknown verb fails loudly instead of dumping the board"
        (is (str/includes? (intake/handle-chat-command :beads "s1" "/beads frobnicate" nil nil)
                           "unknown command")))
      (testing "mutating verbs are operator-only and refuse without mutating"
        (let [b (beads/add-bead! ws {:title "Gate me"})
              refused (intake/handle-chat-command :beads "s1" (str "/beads claim " (:id b) " me")
                                                  nil nil {:operator? false})]
          (is (str/includes? refused "operators only"))
          (is (= :open (get-in (beads/load-store ws) [:beads (:id b) :status]))
              "a refused claim must not move the bead")
          (is (str/includes? (intake/handle-chat-command :beads "s1" (str "/beads claim " (:id b) " moe")
                                                         nil nil {:operator? true})
                             "claimed"))))
      (testing "read-only verbs stay open to a non-operator"
        (is (str/includes? (intake/handle-chat-command :beads "s1" "/beads ready" nil nil
                                                       {:operator? false})
                           "bd-")))
      (testing "an actor-less caller (web/acp 5-arity) fails closed"
        (is (str/includes? (intake/handle-chat-command :beads "s1" "/beads add Nope" nil nil)
                           "operators only")))
      (testing "an oversized reply is NOT truncated (Telegram delivery splits cleanly)"
        (let [b (beads/add-bead! ws {:title "Long" :description (apply str (repeat 5000 "x"))})
              out (intake/handle-chat-command :beads "s1" (str "/beads show " (:id b)) nil nil)]
          (is (> (count out) 5000))
          (is (not (str/includes? out "truncated"))))))))

(deftest beads-close-rejects-placeholder-witnesses-and-accepts-real-receipts
  (let [ws (temp-dir)
        b (beads/add-bead! ws {:title "Ship witness guard"})]
    (try
      (doseq [bad ["TODO" "tbd" "WIP" "placeholder" "   " "ok"]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"placeholder"
                              (beads/close-bead! ws (:id b) {:note bad}))
            (str "must reject placeholder witness: " bad)))
      (let [closed (beads/close-bead! ws (:id b) {:note "bb test exit 0; 12 assertions"})]
        (is (= :done (:status closed)))
        (is (= :verified (:verification/status closed))))
      (finally
        (fs/delete-tree ws)))))

(defn- git-cmd
  "Run git in a temp workspace, tolerating non-zero exits; trimmed stdout."
  [ws & args]
  (let [p (apply p/process
                 {:dir (str ws) :out :string :err :string :continue true}
                 "git" args)]
    (str/trim (str (:out @p)))))

(defn- git-ok
  "Run git in a temp workspace and fail loudly when test setup itself breaks."
  [ws & args]
  (let [p (apply p/process
                 {:dir (str ws) :out :string :err :string :continue true}
                 "git" args)
        r @p]
    (when-not (zero? (:exit r))
      (throw (ex-info "git setup failed" {:args (vec args) :exit (:exit r) :err (:err r)})))
    r))

(defn- git-init-ws
  "A temp workspace with a committed HEAD, so ledger custody has somewhere to land."
  [ws]
  (git-ok ws "init" "-q" "-b" "main" (str ws))
  (git-ok ws "config" "user.email" "beads@test.invalid")
  (git-ok ws "config" "user.name" "Beads Test")
  (spit (str (fs/path ws "README")) "seed\n")
  (git-ok ws "add" "README")
  (git-ok ws "commit" "-q" "-m" "seed")
  ws)

(defn- bead-at
  "Read one bead back off disk, bypassing every memo, so a test proves what the
   file actually holds rather than what the writer handed back."
  [ws id]
  (get-in (ledger/parse-store (slurp (str (fs/path ws ".beads" "tasks.edn"))))
          [:beads id]))

(deftest ledger-renders-one-bead-per-line-and-round-trips
  (let [store {:beads {"bd-z" {:id "bd-z" :title "later" :status :in-progress
                                :created-at "2026-12-29T04:00:00Z" :priority :p2
                                :description "tail" :witness {:command "bb test"}}
                       "bd-a" {:id "bd-a" :title "first" :status :open
                               :created-at "2026-12-28T01:00:00Z" :priority :p0
                               :labels ["x"] :depends-on ["bd-q"]}}}
        txt (ledger/serialize-store store)
        lines (str/split-lines txt)]
    (is (str/ends-with? txt "\n") "trailing newline so the next append diffs clean")
    (is (= 4 (count lines)) "opener + one line per bead + closer")
    (is (str/starts-with? (first lines) "{:beads {") "opener line")
    (is (= "}}" (last lines)) "closer line")
    (is (str/starts-with? (second lines) " \"bd-a\"") "oldest bead sorts first")
    (is (str/starts-with? (nth lines 2) " \"bd-z\"") "newest bead sorts last")
    (is (= store (ledger/parse-store txt)) "round-trips to identical data")
    (is (= txt (ledger/serialize-store (ledger/parse-store txt)))
        "render is idempotent: an untouched ledger never re-diffs")))

(deftest ledger-status-flip-touches-exactly-one-line
  (let [store {:beads {"bd-a" {:id "bd-a" :title "A" :status :open :created-at "1"
                                :description (apply str (repeat 900 "long "))}
                       "bd-b" {:id "bd-b" :title "B" :status :open :created-at "2"}}}
        a (str/split-lines (ledger/serialize-store store))
        b (str/split-lines (ledger/serialize-store
                            (assoc-in store [:beads "bd-a" :status] :done)))]
    (is (= (count a) (count b)) "a status flip never rewraps the file")
    (is (= 1 (count (filter (fn [i] (not= (nth a i) (nth b i))) (range (count a)))))
        "the diff names the bead and nothing else")))

(deftest ledger-empty-and-corrupt-shapes-are-declared
  (is (= "{:beads {\n}}\n" (ledger/serialize-store {:beads {}}))
      "even the empty store keeps a newline terminator")
  (is (= {:beads {}} (ledger/parse-store (ledger/serialize-store {:beads {}}))))
  (is (nil? (ledger/parse-store "{:nope 1}")) "wrong shape is refused, not half-read")
  (is (nil? (ledger/parse-store "{broken")) "corrupt text is refused")
  (is (nil? (ledger/parse-store "   ")) "blank is refused"))

(deftest ledger-commit-subject-describes-the-real-transition
  (let [store {:beads {"bd-a" {:id "bd-a" :title "A" :status :open :created-at "1"}
                       "bd-z" {:id "bd-z" :title "Z" :status :open :created-at "2"}}}]
    (is (= "beads: bd-a edit-status done"
           (ledger/commit-subject store (assoc-in store [:beads "bd-a" :status] :done))))
    (is (= "beads: bd-a edit-status in-progress"
           (ledger/commit-subject
            store
            (update-in store [:beads "bd-a"]
                       merge {:status :in-progress :claimed-by "w1" :lease-until-ms 9})))
        "a claim moves owner and lease too; the subject reports the status")
    (is (= "beads: bd-a add, bd-z add" (ledger/commit-subject {} store)))
    (is (= "beads: bd-a remove"
           (ledger/commit-subject store {:beads (dissoc (:beads store) "bd-a")})))
    (is (nil? (ledger/commit-subject store store)) "no change, no subject, no commit")))

(deftest ready-queue-surfaces-expired-lease-work-but-not-live-leases
  (let [ws (temp-dir)
        now (System/currentTimeMillis)]
    (try
      (beads/add-bead! ws {:id "bd-open" :title "Open work"})
      (beads/add-bead! ws {:id "bd-live" :title "Leased, lease live"})
      (beads/add-bead! ws {:id "bd-stale" :title "Leased, lease expired"})
      (beads/add-bead! ws {:id "bd-nolease" :title "In progress, no lease"})
      (beads/claim-bead! ws "bd-live" "worker-a" {:ttl-ms 5000 :now-ms now})
      (beads/claim-bead! ws "bd-stale" "worker-b" {:ttl-ms 5000 :now-ms (- now 6000)})
      (beads/update-bead! ws "bd-nolease" {:status :in-progress :lease-until-ms nil})
      (let [before (beads/load-store ws)]
        (is (= ["bd-open" "bd-stale"] (mapv :id (beads/ready-queue ws)))
            "an expired lease puts the bead back on every ready surface")
        (is (= ["bd-open" "bd-stale"] (mapv :id (beads/ready-queue ws {:now-ms now})))
            "and the explicit clock says the same thing")
        (is (= before (beads/load-store ws))
            "reading the queue writes nothing to the store")
        (is (= :in-progress (get-in (beads/load-store ws) [:beads "bd-stale" :status]))
            "the bead is still in progress: ready-queue reports, it does not reclaim"))
      (is (not (some #{"bd-live"} (map :id (beads/ready-queue ws))))
          "a live lease stays off the ready queue")
      (is (not (some #{"bd-nolease"} (map :id (beads/ready-queue ws))))
          "an in-progress bead with no lease is not ready")
      (is (some #{"bd-live"} (map :id (beads/ready-queue ws {:now-ms (+ now 6000)})))
          "once that lease expires the bead returns to the queue")
      (finally
        (fs/delete-tree ws)))))

(deftest ledger-custody-commits-only-its-own-file
  (let [ws (git-init-ws (temp-dir))]
    (try
      (beads/add-bead! ws {:id "bd-1" :title "Design custody"})
      (is (= [".beads/tasks.edn"]
             (remove str/blank? (str/split-lines (git-cmd ws "ls-files" ".beads"))))
          "the file git just wrote is the file git tracks")
      (beads/claim-bead! ws "bd-1" "w1")
      (is (not (str/includes? (git-cmd ws "status" "--porcelain") "tasks.edn"))
          "a claim lands as a commit, not a dirty tree")
      (is (= "beads: bd-1 edit-status in-progress" (git-cmd ws "log" "-1" "--format=%s")))
      (spit (str (fs/path ws "someone-else.clj")) "(def stolen 1)\n")
      (git-ok ws "add" "someone-else.clj")
      (beads/close-bead! ws "bd-1" {:note "bb test exit 0; 12 assertions"})
      (is (= [".beads/tasks.edn"]
             (remove str/blank?
                     (str/split-lines (git-cmd ws "show" "--name-only" "--format=" "HEAD"))))
          "a beads commit never carries a foreign file")
      (is (str/includes? (git-cmd ws "diff" "--cached" "--name-only") "someone-else.clj")
          "the stranger stays staged exactly where we found it")
      (is (= :done (:status (bead-at ws "bd-1"))))
      (finally
        (fs/delete-tree ws)))))

(deftest ledger-respects-a-repo-that-ignores-its-queue
  (let [ws (git-init-ws (temp-dir))]
    (try
      (spit (str (fs/path ws ".gitignore")) "/.beads/\n")
      (git-ok ws "add" ".gitignore")
      (git-ok ws "commit" "-q" "-m" "keep beads private")
      (beads/add-bead! ws {:id "bd-p" :title "Private"})
      (is (= {:ok? false :reason :ledger-ignored}
             (ledger/committable? ws (str (fs/path ws ".beads" "tasks.edn"))))
          "force-adding an ignored queue would publish a private task plane")
      (is (str/blank? (git-cmd ws "ls-files" ".beads")) "nothing from .beads entered git")
      (is (str/includes? (slurp (str (fs/path ws ".beads" "tasks.edn"))) "bd-p")
          "and the write itself still happened: custody is orthogonal to storage")
      (finally
        (fs/delete-tree ws)))))

(deftest ledger-custody-degrades-quietly-outside-git
  (let [ws (temp-dir)]
    (try
      (beads/add-bead! ws {:id "bd-1" :title "No repo"})
      (is (= {:ok? false :reason :not-a-git-work-tree}
             (ledger/committable? ws (str (fs/path ws ".beads" "tasks.edn")))))
      (is (= ["bd-1"] (mapv :id (beads/ready-queue ws)))
          "a non-workspace still stores tasks; only custody is declined")
      (finally
        (fs/delete-tree ws)))))

(deftest ledger-refused-transitions-write-and-commit-nothing
  (let [ws (git-init-ws (temp-dir))
        path (str (fs/path ws ".beads" "tasks.edn"))]
    (try
      (beads/add-bead! ws {:id "bd-1" :title "Only mine"})
      (beads/claim-bead! ws "bd-1" "w1")
      (let [head (git-cmd ws "rev-parse" "HEAD")
            blob (slurp path)]
        (is (nil? (beads/claim-bead! ws "bd-1" "w2")) "a live lease cannot be stolen")
        (is (= blob (slurp path)) "a refusal rewrites nothing")
        (is (= head (git-cmd ws "rev-parse" "HEAD")) "and manufactures no empty commit")
        (is (nil? (beads/close-bead! ws "bd-nope" {:note "nothing"})))
        (is (= blob (slurp path)))
        (is (= head (git-cmd ws "rev-parse" "HEAD"))))
      (finally
        (fs/delete-tree ws)))))

(deftest ledger-custody-can-be-declined-by-the-caller
  (let [ws (git-init-ws (temp-dir))]
    (try
      (beads/add-bead! ws {:id "bd-1" :title "Self-owned commits"})
      (let [head (git-cmd ws "rev-parse" "HEAD")]
        (with-bindings {#'ledger/*commit-ledger?* false}
          (beads/close-bead! ws "bd-1" {:note "bb test exit 0; 12 assertions"}))
        (is (= :done (:status (bead-at ws "bd-1"))) "the write still lands")
        (is (= head (git-cmd ws "rev-parse" "HEAD")) "and no commit was made"))
      (finally
        (fs/delete-tree ws)))))

(deftest ledger-migrate-contracts-a-legacy-blob-and-refuses-garbage
  (let [ws (temp-dir)
        path (str (fs/path ws "tasks.edn"))
        legacy {:beads {"bd-1" {:id "bd-1" :title "Old" :status :done :created-at "1"
                                 :description (apply str (repeat 2000 "x"))}
                        "bd-2" {:id "bd-2" :title "Newer" :status :open :created-at "2"}}}]
    (try
      (spit path (pr-str legacy))
      (is (= 1 (count (str/split-lines (slurp path)))) "fixture really is the old blob")
      (let [r (ledger/migrate-file! path)]
        (is (= :migrated (:phase r)))
        (is (= 4 (:lines r)) "opener + 2 beads + closer")
        (is (= 2 (:beads r)))
        (is (= legacy (ledger/parse-store (slurp path))) "no data lost in the rewrite"))
      (is (= :unchanged (:phase (ledger/migrate-file! path))) "idempotent")
      (spit path "{broken")
      (is (= :refused (:phase (ledger/migrate-file! path))))
      (is (= "{broken" (slurp path)) "corrupt input survives untouched for a human")
      (finally
        (fs/delete-tree ws)))))

(deftest a-missing-bead-id-names-the-ids-that-exist
  ;; `no bead bd-14al` against a store holding `bd-14a1` is a typo, and the refusal
  ;; said nothing about it: the caller had to spend a `list` round to find the real
  ;; id. A rejection of this class now names the near miss and the open ids, so the
  ;; next call is right on the first try.
  (let [repo (temp-dir)
        h beads-tool/beads-tool
        aid (get-in (h {"action" "add" "repo" repo "title" "Anchor"}) [:bead :id])
        near (str (subs aid 0 (dec (count aid))) "q")]
    (is (not= aid near) "the near miss really is a different id")
    (testing "show on a one-character typo names the bead the caller meant"
      (let [r (h {"action" "show" "repo" repo "id" near})]
        (is (= :error (:status r)))
        (is (str/includes? (:error/message r) "no bead"))
        (is (str/includes? (:error/message r) aid)
            (str "the refusal must name the near miss, got: " (:error/message r)))))
    (testing "complete on an unfamiliar id lists what is open"
      (let [r (h {"action" "complete" "repo" repo "id" "bd-zzzz" "witness" "x"})]
        (is (= :error (:status r)))
        (is (str/includes? (:error/message r) "Open:")
            (str "an unfamiliar id must still show what is open, got: " (:error/message r)))
        (is (str/includes? (:error/message r) aid))))
    (testing "the refusal names the near miss and what is open"
      (let [r (h {"action" "show" "repo" repo "id" near})]
        (is (str/includes? (str (:error/message r)) "Did you mean")
            (str "a typo refusal must offer the bead it meant, got: " (:error/message r)))
        (is (str/includes? (str (:error/message r)) "Open:")
            (str "a refusal must list what this repo can act on, got: " (:error/message r)))))
    (testing "both repaired namespaces load in this build"
      (is (some? (resolve 'bb-agent.tool.beads/beads-tool))
          "the beads tool namespace must be loadable")
      (is (some? (resolve 'bb-agent.tool.beads/open-ids))
          "the refusal helper must be wired, not dead code")
      (is (some? (resolve 'bb-agent.plan-batch/advance-step!))
          "the plan batch namespace must be loadable"))))
