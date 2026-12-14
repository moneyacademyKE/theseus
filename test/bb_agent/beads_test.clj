(ns bb-agent.beads-test
  "Red/green TDD suite for v1.13.0 Beads Git-Native Task Graph & Worktrees (32 features)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.beads :as beads]
            [bb-agent.beads-cli :as cli]
            [bb-agent.config :as config]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.tool :as tool]
            [bb-agent.tool.beads :as beads-tool]
            [bb-agent.web-http :as web-http]
            [bb-agent.web-beads :as web-beads]
            [cheshire.core :as json]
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
      (testing "an oversized reply is truncated under Telegram's cap"
        (let [b (beads/add-bead! ws {:title "Long" :description (apply str (repeat 5000 "x"))})
              out (intake/handle-chat-command :beads "s1" (str "/beads show " (:id b)) nil nil)]
          (is (<= (count out) 4096))
          (is (str/includes? out "truncated")))))))

;; ── web deck surface ────────────────────────────────────────────────────────
;; The deck's beads API is a pipe into the CLI, not a second verb table. These
;; tests pin that: same store as the CLI, every verb reachable, a typo fails
;; loudly, and a refused verb leaves the store alone.

(defn- web-req [payload]
  {:request-method :post
   :uri "/api/beads"
   :headers {"authorization" "Bearer test"}
   :body (java.io.ByteArrayInputStream.
          (.getBytes (json/generate-string payload) "UTF-8"))})

(defn- call-beads-action
  "Drive POST /api/beads through its real guard with an owner session."
  [ws payload]
  (with-redefs [web-http/authorized? (constantly true)
                web-http/owner? (constantly true)
                beads/repo-root (constantly ws)]
    (let [res (web-beads/handle-beads-action (web-req payload))]
      {:status (:status res) :body (json/parse-string (:body res) true)})))

(deftest web-deck-beads-surface-parity
  (let [ws (temp-dir)]
    (with-redefs [beads/repo-root (constantly ws)]
      (testing "the list route reads the store the CLI reads, and says which"
        (beads/add-bead! ws {:title "Deck bead" :priority :p1})
        (with-redefs [web-http/authorized? (constantly true)]
          (let [res (web-beads/handle-beads-list {:request-method :get
                                               :uri "/api/beads"
                                               :headers {"authorization" "Bearer test"}})
                body (json/parse-string (:body res) true)]
            (is (= 200 (:status res)))
            (is (= ws (:root body)))
            (is (= 1 (count (:beads body)))))))
      (testing "a read verb runs through the CLI"
        (let [{:keys [status body]} (call-beads-action ws {:action "cli" :argv ["ready"]})]
          (is (= 200 status))
          (is (true? (:ok body)))
          (is (str/includes? (:output body) "bd-"))))
      (testing "an unknown verb fails loudly instead of no-oping"
        (let [{:keys [body]} (call-beads-action ws {:action "cli" :argv ["frobnicate"]})]
          (is (false? (:ok body)))
          (is (= 2 (:exit body)))
          (is (str/includes? (:output body) "unknown command"))))
      (testing "the add shim still creates a bead for the kanban"
        (let [{:keys [body]} (call-beads-action ws {:action "add" :title "From kanban" :priority "p1"})
              id (str/trim (:output body))]
          (is (true? (:ok body)))
          (is (str/starts-with? id "bd-"))
          (is (= "From kanban" (:title (get-in (beads/load-store ws) [:beads id]))))))
      (testing "a refused verb does not mutate the store"
        (let [before (count (:beads (beads/load-store ws)))
              {:keys [body]} (call-beads-action ws {:action "complete" :id "bd-nope"})]
          (is (false? (:ok body)))
          (is (= before (count (:beads (beads/load-store ws)))))))
      (testing "an unknown action is a 400, not a silent success"
        (let [{:keys [status]} (call-beads-action ws {:action "nonsense"})]
          (is (= 400 status)))))))
