(ns bb-agent.audit-wave1-test
  "Red/green TDD tests for Codebase Audit Wave 1:
   - P0-1: usage/cost-coverage nil :provider NPE
   - P0-2: outbox enqueue! :grace-ms prevents concurrent duplicate send + NoSuchFileException safe pending
   - P0-3: telegram_intake operator? gate on mutating commands + secret redaction
   - P0-4 + P1: workflow taint threading + safe workflow-prefixed session IDs
   - P1: web_auth rejects raw sha256: hash tokens"
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.outbox :as outbox]
            [bb-agent.schedule :as schedule]
            [bb-agent.subagent :as subagent]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.tool :as tool]
            [bb-agent.tool.path :as tool-path]
            [bb-agent.tool.process :as tool-proc]
            [bb-agent.usage :as usage]
            [bb-agent.web-auth :as web-auth]
            [bb-agent.workflow :as workflow]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest usage-cost-coverage-handles-nil-provider-test
  (let [cov (usage/cost-coverage [{:provider nil :model "unknown" :tokens/total 10}
                                  {:provider :infered-local :model "x" :tokens/total 5}])]
    (is (= 2 (count (:unpriced cov))))
    (is (= ["infered-local"] (:unpriced-providers cov)))))

(deftest outbox-grace-window-prevents-concurrent-duplicate-send-test
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-ob-grace-"}))
        cfg {:outbox-root tmp}
        sent (atom 0)]
    (try
      (let [id (outbox/enqueue! cfg {:method "sendMessage" :params {:chat_id 1 :text "hi"} :grace-ms 30000})
            res (outbox/drain! cfg (fn [_] (swap! sent inc) {:ok true}))]
        (is (string? id))
        (is (= 0 @sent) "in-flight intent within grace window must not be double-sent by drain!")
        (is (= 1 (or (:skipped res) (:deferred res) 0))))
      (finally
        (fs/delete-tree tmp)))))

(deftest telegram-non-operator-blocked-from-mutating-commands-test
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-tg-op-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (testing "non-operator cannot run mutating chat commands"
          (doseq [[cmd txt] [[:model "/model openai/gpt-4o"]
                             [:mode "/mode code"]
                             [:policy "/policy auto-all"]
                             [:undo "/undo"]
                             [:orchestrate "/orchestrate fix bug"]
                             [:heal "/heal apply"]
                             [:breakers "/breakers reset"]
                             [:outbox "/outbox replay"]
                             [:new "/new"]
                             [:remember "/remember secret"]
                             [:forget "/forget 1"]]]
            (let [reply (intake/handle-chat-command cmd "s-group" txt 123 nil {:operator? false})]
              (is (str/includes? (str/lower-case (str reply)) "operator")
                  (str "expected operator denial for " cmd ", got: " reply)))))
        (testing "non-operator can still run read-only commands"
          (let [reply (intake/handle-chat-command :modes "s-group" "/modes" 123 nil {:operator? false})]
            (is (not (str/includes? (str/lower-case (str reply)) "operator only"))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest workflow-threads-security-exposure-and-forbids-arbitrary-session-id-test
  (testing "workflow call-tool threads :security/exposure across calls into handle-tool-request"
    (let [seen-exps (atom [])]
      (with-redefs [tool/handle-tool-request
                    (fn [req cfg]
                      (swap! seen-exps conj [(:tool/name req) (:security/exposure cfg)])
                      {:status :ok :output "ok"})]
        (let [res (workflow/run-workflow!
                   {:script "(do (call-tool \"browser_read\" {:url \"https://example.com\"})
                                 (call-tool \"shell\" {:cmd \"echo hi\"}))"}
                   {})]
          (is (= :ok (:status res)) (str "workflow error: " (:error/message res)))
          (is (true? (get-in (second @seen-exps) [1 :external?]))
              (str "expected tainted exposure on second tool call, saw: " @seen-exps))))))

  (testing "workflow invoke-agent! ignores external :session-id override"
    (let [seen-sid (atom nil)
          res (workflow/run-workflow!
               {:script "(agent \"hello\" {:session-id \"main\"})"}
               {:workflow/run-agent (fn [_prompt opts]
                                      (reset! seen-sid (:session-id opts))
                                      "done")})]
      (is (= :ok (:status res)))
      (is (not= "main" @seen-sid))
      (is (str/starts-with? (str @seen-sid) "workflow-wf-")))))

(deftest web-auth-rejects-raw-sha256-hash-as-bearer-token-test
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-wauth-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (web-auth/reset-sessions!)
        (let [minted (web-auth/mint-role-session! :owner)
              tok (if (map? minted) (:token minted) minted)
              stored-hash (first (keys (web-auth/load-sessions!)))]
          (is (str/starts-with? (str stored-hash) "sha256:"))
          (is (true? (web-auth/session-live? tok)))
          (is (false? (web-auth/session-live? stored-hash))
              "leaked on-disk sha256: hash must NEVER authenticate as a Bearer token")))
      (finally
        (web-auth/reset-sessions!)
        (fs/delete-tree tmp)))))

(deftest wave2-security-hardening-test
  (testing "case-insensitive protected write paths blocked on macOS/Windows"
    (is (true? (tool-path/protected-write-path? "/tmp/nonexistent-project/.MCP.JSON")))
    (is (true? (tool-path/protected-write-path? "/tmp/nonexistent-project/.CLAUDE/Settings.json"))))

  (testing "sanitized-shell-env strips *_TOKEN, *_PRIVATE_KEY, and DATABASE_URL"
    (let [env (tool-proc/sanitized-shell-env {"GITHUB_TOKEN" "ghp_secret"
                                              "SSH_PRIVATE_KEY" "pem"
                                              "DATABASE_URL" "postgres://secret"
                                              "PATH" "/usr/bin"})]
      (is (nil? (get env "GITHUB_TOKEN")))
      (is (nil? (get env "SSH_PRIVATE_KEY")))
      (is (nil? (get env "DATABASE_URL")))
      (is (= "/usr/bin" (get env "PATH")))))

  (testing "browser_cli blocks SSRF / metadata URLs before spawning"
    (let [res ((get tool-proc/handlers "browser_cli")
               {:url "http://169.254.169.254/latest/meta-data/"})]
      (is (= :error (:status res)))
      (is (false? (:executed? res)))
      (is (str/includes? (str (:error/message res)) "SSRF")))))

(deftest wave3-reliability-subagent-stale-ttl-and-schedule-timeout-test
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-w3-rel-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (testing "subagent prunes stale :claimed entries past TTL so capacity never wedges"
          (subagent/spawn! "stale-1" "old work")
          (subagent/claim! "stale-1" "dead-worker" (- (System/currentTimeMillis) 1000000))
          (let [res (subagent/run-subagent!
                     {:prompt "fresh work"}
                     {:cwd tmp
                      :subagent/max-concurrent 1
                      :subagent/claim-ttl-ms 60000
                      :subagent/runner (fn [_ _] {:assistant/final "ok" :turn/ok true})})]
            (is (= :ok (:status res)))))

        (testing "schedule command-lane enforces :schedule/timeout-ms"
          (let [entry ((deref #'schedule/run-command-lane!)
                       {}
                       {:schedule/command "sleep 5" :schedule/timeout-ms 150 :cwd tmp}
                       "timeout-test"
                       (System/currentTimeMillis))]
            (is (= :failed (:status entry)))
            (is (= 124 (:command/exit entry))))))
      (finally
        (fs/delete-tree tmp)))))
