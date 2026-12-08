(ns bb-agent.full-autonomy-wiring-test
  "End-to-end tests proving all v1.10-v1.29 autonomy subsystems execute
   on the live runtime paths (tool gate, turn loop, orchestrator, subagent,
   Telegram delivery splitter, and daemon boot)."
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.beads :as beads]
            [bb-agent.blackboard :as bb]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.daemon :as daemon]
            [bb-agent.modes :as modes]
            [bb-agent.orchestrator :as orch]
            [bb-agent.provider :as provider]
            [bb-agent.review-queue :as rq]
            [bb-agent.subagent :as subagent]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.tool :as tool]
            [bb-agent.tools :as tools]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-aw-test-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest tool-gate-enforces-modes-secrets-hooks-rules-aci-and-antislop
  (let [home (tmp-dir "home")
        ws (tmp-dir "ws")
        fake-tok (str "ghp_" (apply str (repeat 24 "m")))]
    (fs/create-dirs (fs/path ws ".theseus" "rules"))
    (spit (str (fs/path ws ".theseus" "rules" "ui.mdc"))
          "---\nglobs: web/**/*.js\nforbid:\n  - innerHTML\n---\nSafe DOM only.")
    (spit (str (fs/path ws ".theseus" "hooks.edn"))
          (pr-str [{:id "block-rm" :event :pre-tool-use :tool "shell"
                    :command-re "rm\\s+-rf" :command ["sh" "-c" "echo 'hook blocked rm' >&2; exit 2"]}]))
    (with-redefs [config/home (constantly home)]
      (testing "mode fence blocks write_file when session is :architect"
        (modes/set-session-mode! "s-arch" :architect)
        (let [res (tool/handle-tool-request
                   {:tool/name "write_file" :approval/policy :auto-all
                    :tool/args {:path "a.txt" :content "hi"}}
                   {:session/id "s-arch" :cwd ws})]
          (is (= :denied (:status res)))
          (is (= :mode-fence (:denial/source res)))))
      (testing "outbound secret firewall redacts/blocks leaked tokens in shell"
        (let [res (tool/handle-tool-request
                   {:tool/name "shell" :approval/policy :auto-all
                    :tool/args {:cmd (str "echo " fake-tok)}}
                   {:session/id "s-code" :cwd ws})]
          (is (= :denied (:status res)))
          (is (= :secret-firewall (:denial/source res)))))
      (testing "pre-tool-use exit-2 hook blocks matching shell command"
        (let [res (tool/handle-tool-request
                   {:tool/name "shell" :approval/policy :auto-all
                    :tool/args {:cmd "rm -rf /tmp/nonexistent"}}
                   {:session/id "s-code" :cwd ws})]
          (is (= :denied (:status res)))
          (is (= :hook-block (:denial/source res)))))
      (testing "rules forbid gate blocks innerHTML in matched web/**/*.js write"
        (let [res (tool/handle-tool-request
                   {:tool/name "write_file" :approval/policy :auto-all
                    :tool/args {:path "web/app.js" :content "el.innerHTML = 'x';" :create-dirs? true}}
                   {:session/id "s-code" :cwd ws})]
          (is (= :denied (:status res)))
          (is (= :direction-forbid (:denial/source res)))))
      (testing "ACI compresses huge shell output and clean writes get checkpoint + anti-slop warnings"
        (let [huge (tool/handle-tool-request
                    {:tool/name "shell" :approval/policy :auto-all
                     :tool/args {:cmd "bb -e '(dotimes [_ 400] (println \"0123456789abcdef\"))'"}}
                    {:session/id "s-code" :cwd ws})
              wr (tool/handle-tool-request
                  {:tool/name "write_file" :approval/policy :auto-all
                   :tool/args {:path (str (fs/path home "src/sloppy.clj"))
                               :content (str "(defn f [] (" "prn :debug))")
                               :create-dirs? true}}
                  {:session/id "s-code" :cwd ws :repl/enforce false :autonomy/record-in-tests? true})]
          (is (= :ok (:status huge)))
          (is (true? (:aci/compressed? huge)))
          (is (= :ok (:status wr)))
          (is (seq (:anti-slop/warnings wr))))))))

(deftest native-autonomy-tools-execute-through-dispatch
  (let [home (tmp-dir "tools")
        ws (tmp-dir "tws")]
    (with-redefs [config/home (constantly home)]
      (let [names (set (map #(get-in % [:function :name]) (tools/active-definitions nil)))]
        (is (every? names ["beads_task" "blackboard_ops" "run_recipe" "episodic_memory"])))
      (let [b (tool/handle-tool-request
               {:tool/name "beads_task" :tool/args {:action "add" :title "Wire autonomy" :workspace ws}}
               {:cwd ws :approval/mode :auto-safe})
            bb-r (tool/handle-tool-request
                  {:tool/name "blackboard_ops"
                   :tool/args {:action "put" :key "phase" :value "live" :expected_version 0 :owner "agent"}}
                  {:cwd ws :approval/mode :auto-safe})
            rec (tool/handle-tool-request
                 {:tool/name "run_recipe" :approval/policy :auto-all
                  :tool/args {:action "plan" :id "slop-audit" :params {:target "src"}}}
                 {:cwd ws :approval/mode :auto-safe})
            ep (tool/handle-tool-request
                {:tool/name "episodic_memory"
                 :tool/args {:action "remember" :text "Always verify bare exit codes #discipline"}}
                {:session/id "s-ep" :cwd ws :approval/mode :auto-safe})]
        (is (= :ok (:status b)))
        (is (some? (get-in b [:bead :id])))
        (is (= :ok (:status bb-r)))
        (is (= :ok (:status rec)))
        (is (= :ok (:status ep)))))))

(deftest turn-spine-enriches-context-and-records-trajectory
  (let [home (tmp-dir "turn")
        ws (tmp-dir "turnws")
        seen-msgs (atom nil)]
    (fs/create-dirs (fs/path ws ".theseus" "rules"))
    (spit (str (fs/path ws ".theseus" "rules" "core.md"))
          "---\nalwaysApply: true\npriority: 95\n---\nRule: prefer clarity over cleverness.")
    (with-redefs [config/home (constantly home)
                  provider/complete (fn [_p req]
                                      (reset! seen-msgs (:messages req))
                                      {:content "All wired and verified."})]
      (modes/set-session-mode! "s-turn" :review)
      (let [turn (core/run-turn! {:provider :fake
                                  :model "m"
                                  :session/id "s-turn"
                                  :cwd ws
                                  :autonomy/record-in-tests? true}
                                 "review architecture")
            sys-text (str/join "\n" (map :content (filter #(= :system (:role %)) @seen-msgs)))
            traj-dir (fs/path home "state" "evals" "trajectories")]
        (is (str/includes? sys-text "Rule: prefer clarity over cleverness."))
        (is (str/includes? sys-text "Review"))
        (is (some? (:context/telemetry turn)))
        (is (pos? (count (fs/glob traj-dir "*.traj.edn"))))))))

(deftest orchestrator-subagent-delivery-and-daemon-hygiene-are-live
  (let [home (tmp-dir "orch")
        ws (tmp-dir "ows")]
    (with-redefs [config/home (constantly home)]
      (let [r (orch/run! "Ship autonomy"
                         {:cwd ws
                          :run-agent (fn [_] {:ok? true :summary "ok"})
                          :run-gate (fn [_] {:ok? true :exit 0 :output "ok"})})]
        (is (= :done (:status r)))
        (is (true? (:anti-slop? r)))
        (is (= 1 (count (rq/list-queue :pending)))))
      (let [sub (subagent/run-subagent!
                 {:prompt "Check module"}
                 {:cwd ws
                  :subagent/runner (fn [cfg _]
                                     (is (= 1 (count (get-in (bb/bb-snapshot) [:leases] ))))
                                     {:assistant/final "checked" :turn/ok true :session/id (:session/id cfg)})})]
        (is (= :ok (:status sub)))
        (is (empty? (:leases (bb/bb-snapshot))))
        (is (= 1 (count (bb/poll-mail "coordinator")))))
      (let [sent (atom [])]
        (delivery/send-html! {:token "t"} 1 (str "<pre>" (str/join "\n" (repeat 1200 "0123456789")) "</pre>")
                             {:parse-mode "HTML"}
                             {:transport (fn [_url req] (swap! sent conj (:body req)) {:status 200 :body "{\"ok\":true,\"result\":{\"message_id\":1}}"})})
        (is (> (count @sent) 1))
        (is (every? #(and (str/includes? % "<pre>") (str/includes? % "</pre>")) @sent)))
      (fs/create-dirs (fs/path home "state"))
      (spit (str (fs/path home "state" "review-queue.edn")) "{corrupt")
      (daemon/start! {:once? true})
      (is (= [] (edn/read-string (slurp (str (fs/path home "state" "review-queue.edn"))))))
      (is (some? aw/pre-tool-gate))
      (is (some? beads/list-beads)))))

(deftest shell-lexer-safety-floor-and-action-receipts-are-live
  (let [home (tmp-dir "slar")
        ws (tmp-dir "slarws")]
    (with-redefs [config/home (constantly home)]
      (testing "shell-lexer blocks catastrophic rm -rf / and fork bombs while allowing quoted strings"
        (let [rm-res (tool/handle-tool-request
                      {:tool/name "shell" :approval/policy :auto-all
                       :tool/args {:cmd "rm -rf /"}}
                      {:session/id "s-lex" :cwd ws})
              bomb-res (tool/handle-tool-request
                        {:tool/name "shell" :approval/policy :auto-all
                         :tool/args {:cmd ":(){ :|:& };:"}}
                        {:session/id "s-lex" :cwd ws})
              ok-res (tool/handle-tool-request
                      {:tool/name "shell" :approval/policy :auto-all
                       :tool/args {:cmd "echo 'rm -rf /'"}}
                      {:session/id "s-lex" :cwd ws :autonomy/record-in-tests? true})]
          (is (= :denied (:status rm-res)))
          (is (= :shell-safety (:denial/source rm-res)))
          (is (= :denied (:status bomb-res)))
          (is (= :shell-safety (:denial/source bomb-res)))
          (is (= :ok (:status ok-res)))))
      (testing "post-tool-pipeline persists JSONL receipt and on-turn-finished! detects unbacked claims"
        (let [rfiles (fs/glob (fs/path home "state" "receipts") "*.jsonl")
              turn-audit (aw/on-turn-finished!
                          {:session/id "s-lex" :cwd ws :hooks/enabled? false}
                          "send email"
                          {:assistant/final "I sent the email just now."
                           :tool/results []
                           :turn/ok true})]
          (is (pos? (count rfiles)))
          (is (= [:send] (:unbacked-claims turn-audit))))))))

;; ---------------------------------------------------------------------------
;; A detached lane has no human to approve (session audit round 2, P2-9): the
;; eval session showed 6 denials that read "requires explicit approval" with no
;; approver present, each ending a turn nobody could unblock, and 87 retries.
;; The denial now names that condition distinctly so the loop can recover.
;; ---------------------------------------------------------------------------

(deftest no-approver-denial-is-distinct-from-a-pending-approval-test
  (let [ws (fs/create-temp-dir {:prefix "theseus-noapprover-"})]
    (try
      (testing "a :ask policy with no approver names :no-approver, not :approval"
        (let [res (tool/handle-tool-request
                   {:tool/name "write_file" :approval/policy :ask
                    :tool/args {:path (str (fs/path ws "a.txt")) :content "hi"}}
                   {:session/id "s-detached" :cwd (str ws)})]
          (is (= :denied (:status res)))
          (is (= :no-approver (:denial/source res))
              "a pending-approval denial means a human is waiting; this one means nobody is")
          (is (str/includes? (str (:error/message res)) "no approver"))
          (is (str/includes? (str (:error/message res)) "Do NOT wait")
              "the model must be told to continue, not to stall")))
      (finally (fs/delete-tree ws)))))
