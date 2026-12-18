(ns e2e.cli-agent-test
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [org.httpkit.server :as server]))

(defn- test-env [home]
  (zipmap ["THESEUS_HOME" "HOME" "USERPROFILE"] (repeat (str home))))

(defn- shell! [home & args]
  (apply p/shell {:out :string
                  :err :string
                  :continue true
                  :extra-env (test-env home)}
         "bb" args))

(defn- run-agent [home prompt]
  (shell! home "agent" prompt))

(deftest named-cli-thread-replays-only-its-own-history
  (let [home (fs/create-temp-dir {:prefix "theseus-cli-thread-"})
        workspace (fs/create-dirs (fs/path home "workspace"))
        other-workspace (fs/create-dirs (fs/path home "other-workspace"))
        requests (atom [])
        stop-server (server/run-server
                     (fn [req]
                       (swap! requests conj (:messages (json/parse-string (slurp (:body req)) true)))
                       {:status 200 :headers {"content-type" "application/json"}
                        :body (json/generate-string {:choices [{:message {:role "assistant"
                                                                         :content "ack"}}]})})
                     {:port 0 :ip "127.0.0.1"})
        port (:local-port (meta stop-server))]
    (try
      (let [cfg {:provider :openai-compatible :model "test-model"
                 :outbox-root (str (fs/path home "outbox"))
                 :providers {:openai-compatible {:base-url (str "http://127.0.0.1:" port "/v1")
                                                 :api-key "test-key"}}}
            config-file (str (fs/path home "config.edn"))]
        (spit config-file (pr-str (assoc cfg :cwd (str workspace))))
        (is (= 0 (:exit (shell! home "agent" "--thread" "review" "first review"))))
        (spit config-file (pr-str (assoc cfg :cwd (str other-workspace)))))
      (is (= [0 0 0 2 2]
             (mapv (fn [args] (:exit (apply shell! home "agent" args)))
                   [["--thread" "other" "other work"]
                    ["--thread" "review" "resume review"] ["plain control"]
                    ["--thread" "review"] ["--thread" "not/a/name" "rejected"]])))
      (is (= [["first review"] ["other work"] ["first review" "resume review"] ["plain control"]]
             (mapv (fn [messages] (mapv :content (filter #(= "user" (:role %)) messages)))
                   @requests)))
      (fs/delete workspace)
      (is (= 1 (:exit (shell! home "agent" "--thread" "review" "stale workspace"))))
      (is (= 4 (count @requests)) "invalid or stale thread inputs never reach the provider")
      (finally
        (stop-server)
        (fs/delete-tree home)))))

(deftest named-cli-thread-keeps-relative-tool-paths-in-its-workspace
  (let [home (fs/create-temp-dir {:prefix "theseus-cli-thread-path-"})
        workspace (fs/create-dirs (fs/path home "workspace"))
        other-workspace (fs/create-dirs (fs/path home "other-workspace"))
        config-file (str (fs/path home "config.edn"))
        cfg {:provider :fake :outbox-root (str (fs/path home "outbox"))}]
    (try
      (spit (str (fs/path workspace "marker.txt")) "original-workspace-marker")
      (spit (str (fs/path other-workspace "marker.txt")) "other-workspace-marker")
      (spit config-file (pr-str (assoc cfg :cwd (str workspace))))
      (is (= 0 (:exit (shell! home "agent" "--thread" "review" "say pong"))))
      (spit config-file (pr-str (assoc cfg :cwd (str other-workspace))))
      (let [resumed (shell! home "agent" "--thread" "review" "try approved read_file marker.txt")
            fresh (shell! home "agent" "--thread" "other" "try approved read_file marker.txt")]
        (is (= [0 0] (mapv :exit [resumed fresh])))
        (is (str/includes? (:out resumed) "original-workspace-marker") (:out resumed))
        (is (str/includes? (:out fresh) "other-workspace-marker") (:out fresh)))
      (finally
        (fs/delete-tree home)))))

(deftest named-cli-history-inspects-saved-dialogue-offline
  (let [home (fs/create-temp-dir {:prefix "theseus-cli-history-"})
        sessions (fs/create-dirs (fs/path home "state" "sessions"))
        history (str (fs/path sessions "cli-thread-review.edn"))
        raw (pr-str (mapv (fn [i] {:user/input (str (if (odd? i) "NeEdLe" "routine") " " i)
                                  :assistant/final (if (zero? i) "assistant-only" "ack")
                                  :tool/results ["hidden-tool-marker"]}) (range 24)))
        run #(apply shell! home "session" "history" %&)
        page (fn [& args]
               (let [{:keys [exit out]} (apply run "review" args)]
                 (is (= 0 exit))
                 (when (zero? exit) (edn/read-string out))))
        indices #(mapv :turn/index (:turns %))]
    (try
      (spit (str (fs/path home "config.edn"))
            (pr-str {:provider :fake :outbox-root (str (fs/path home "outbox"))}))
      (spit history raw)
      (spit (str (fs/path sessions "cli-thread-other.edn")) "[{:user/input \"needle other thread\"}]")
      (let [tail (page)
            first-match (page "--query" "needle" "--limit" "2")
            rest-match (page "--query" "needle" "--from" "4")
            first-turn (page "--from" "0" "--limit" "1")]
        (is (= {:thread "review" :total-turns 24} (select-keys tail [:thread :total-turns])))
        (is (= (vec (range 4 24)) (indices tail)))
        (is (= [[1 3] 4] [(indices first-match) (:next-from first-match)]))
        (is (= (vec (range 5 24 2)) (indices rest-match)))
        (is (not (contains? rest-match :next-from)))
        (is (= 1 (:next-from first-turn)))
        (is (= [{:turn/index 0 :user/input "routine 0" :assistant/final "assistant-only"}]
               (:turns first-turn)))
        (is (= [0] (indices (page "--query" "ASSISTANT-ONLY"))))
        (is (= [] (indices (page "--query" "hidden-tool-marker"))))
        (is (= [] (indices (page "--from" "9223372036854775807")))))
      (is (= [1 2 2 2] (mapv (comp :exit #(apply run %))
                              [["missing"] ["not/a/thread"] ["review" "--limit" "0"]
                               ["review" "--from" "0" "--from" "1"]])))
      (is (= raw (slurp history)))
      (spit history "[{:user/input")
      (is (= 1 (:exit (run "review"))))
      (is (= "[{:user/input" (slurp history)))
      (is (= #{"cli-thread-review.edn" "cli-thread-other.edn"}
             (set (map fs/file-name (fs/list-dir sessions)))))
      (is (not (fs/exists? (fs/path home "outbox"))))
      (finally (fs/delete-tree home)))))

(deftest named-cli-find-recovers-unknown-threads-offline
  (let [home (fs/create-temp-dir {:prefix "theseus-cli-find-"})
        sessions (fs/create-dirs (fs/path home "state" "sessions"))
        files {"cli-thread-alpha.edn" [{:user/input "routine"}
                                       {:assistant/final "Needle" :tool/results ["internal"]}
                                       {:user/input "needle again"}]
               "cli-thread-beta.edn" [{:user/input "NEEDLE"}]
               "cli-thread-tools.edn" [{:tool/results ["needle internal"]}]
               "telegram-1.edn" [{:user/input "needle"}]}
        run #(apply shell! home "session" "find" %&)
        page (fn [& args]
               (let [{:keys [out exit err]} (apply run args)]
                 (is (= 0 exit) err)
                 (when (zero? exit) (edn/read-string out))))]
    (try
      (spit (str (fs/path home "config.edn"))
            (pr-str {:provider :fake :outbox-root (str (fs/path home "outbox"))}))
      (doseq [[file turns] files]
        (spit (str (fs/path sessions file)) (pr-str turns)))
      (spit (str (fs/path sessions "cli-thread-broken.edn")) "[")
      (fs/create-dir (fs/path sessions "cli-thread-directory.edn"))
      (when-not platform/windows?
        (fs/create-sym-link (fs/path sessions "cli-thread-linked.edn")
                            (fs/path sessions "telegram-1.edn")))
      (let [first-page (page "needle" "--limit" "1")]
        (is (= {:matches [{:thread "alpha" :turn/index 1}]
                :next-after "alpha" :unreadable-threads 0} first-page))
        (is (= {:matches [{:thread "beta" :turn/index 0}] :unreadable-threads 1}
               (page "needle" "--after" (or (:next-after first-page) "alpha")))))
      (let [{:keys [exit out]} (shell! home "session" "history" "alpha" "--from" "1" "--limit" "1")]
        (is (= 0 exit))
        (is (= [{:assistant/final "Needle" :turn/index 1}] (:turns (edn/read-string out)))))
      (is (= {:matches [] :unreadable-threads 1} (page "internal")))
      (is (= [2 2 2 2] (mapv (comp :exit #(apply run %))
                              [[] ["needle" "--limit" "0"] ["needle" "--after" "../alpha"]
                               ["needle" "--limit" "1" "--limit" "2"]])))
      (doseq [[file turns] files]
        (is (= (pr-str turns) (slurp (str (fs/path sessions file))))))
      (is (= "[" (slurp (str (fs/path sessions "cli-thread-broken.edn")))))
      (is (not (fs/exists? (fs/path home "outbox"))))
      (finally (fs/delete-tree home)))))

(deftest fake-provider-persists-session-turn
  (let [home (fs/create-temp-dir {:prefix "theseus-e2e-"})
        result (run-agent home "say pong")
        session-file (fs/path home "state" "sessions" "default.edn")]
    (try
      (is (= 0 (:exit result)) (:err result))
      (is (= "pong" (str/trim (:out result))))
      (is (fs/regular-file? session-file))
      (let [turns (edn/read-string (slurp (str session-file)))]
        (is (= 1 (count turns)))
        (is (= {:session/id "default"
                :user/input "say pong"
                :provider :fake
                :model "fake-deterministic"
                :assistant/final "pong"}
               (select-keys (first turns)
                            [:session/id :user/input :provider :model :assistant/final]))))
      (finally
        (fs/delete-tree home)))))

(deftest openai-compatible-provider-persists-session-turn
  (let [home (fs/create-temp-dir {:prefix "theseus-http-e2e-"})
        captured (promise)
        stop-server (server/run-server
                     (fn [req]
                       (deliver captured req)
                       {:status 200
                        :headers {"content-type" "application/json"}
                         :body (json/generate-string
                                {:choices [{:message {:role "assistant"
                                                      :content "pong-http"}}]
                                 :usage {:prompt_tokens 11
                                         :completion_tokens 7}})})
                     {:port 0 :ip "127.0.0.1"})
        port (:local-port (meta stop-server))
        config-file (fs/path home "config.edn")
        session-file (fs/path home "state" "sessions" "http-provider.edn")]
    (try
      (fs/create-dirs home)
      (spit (str config-file)
            (pr-str {:provider :openai-compatible
                     :model "test-model"
                     :session/id "http-provider"
                     :providers {:openai-compatible
                                 {:base-url (str "http://127.0.0.1:" port "/v1")
                                  :api-key "test-key"}}}))
      (let [result (run-agent home "say pong")
            req (deref captured 1000 nil)]
        (is (= 0 (:exit result)) (:err result))
        (is (= "pong-http" (str/trim (:out result))))
        (is (= :post (:request-method req)))
        (is (= "/v1/chat/completions" (:uri req)))
        (is (= "Bearer test-key" (get-in req [:headers "authorization"])))
        (let [body (json/parse-string (slurp (:body req)) keyword)]
          (is (= "test-model" (:model body)))
          (is (= "say pong" (get-in body [:messages 0 :content]))))
        (let [turns (edn/read-string (slurp (str session-file)))
              usage-events (edn/read-string (slurp (str (fs/path home "state" "usage.edn"))))
              turn (first turns)]
          (is (= 1 (count turns)))
          (is (= "http-provider" (:session/id turn)))
          (is (= :openai-compatible (:provider turn)))
          (is (= "test-model" (:model turn)))
          (is (= "pong-http" (:assistant/final turn)))
          (is (= 11 (:tokens/input (first usage-events))))
          (is (= 7 (:tokens/output (first usage-events))))))
      (finally
        (stop-server)
        (fs/delete-tree home)))))

(deftest openai-compatible-provider-renders-clear-errors
  (let [home (fs/create-temp-dir {:prefix "theseus-http-error-e2e-"})
        stop-server (server/run-server
                     (fn [_req]
                       {:status 500
                        :headers {"content-type" "application/json"}
                        :body (json/generate-string {:error {:message "boom"}})})
                     {:port 0 :ip "127.0.0.1"})
        port (:local-port (meta stop-server))
        config-file (fs/path home "config.edn")]
    (try
      (fs/create-dirs home)
      (spit (str config-file)
            (pr-str {:provider :openai-compatible
                     :model "test-model"
                     :providers {:openai-compatible
                                 {:base-url (str "http://127.0.0.1:" port "/v1")
                                  :api-key "test-key"}}}))
      (let [result (run-agent home "say pong")]
        (is (= 1 (:exit result)))
        (is (= "" (:out result)))
        (is (re-find #"Error: Provider request failed with status 500" (:err result))))
      (finally
        (stop-server)
        (fs/delete-tree home)))))

(deftest openai-compatible-provider-parses-tool-calls
  (let [home (fs/create-temp-dir {:prefix "theseus-http-tools-e2e-"})
        calls (atom 0)
        stop-server (server/run-server
                     (fn [_req]
                       (let [n (swap! calls inc)]
                         {:status 200
                          :headers {"content-type" "application/json"}
                          :body (json/generate-string
                                 (if (= 1 n)
                                   {:choices [{:message
                                               {:role "assistant"
                                                :tool_calls
                                                [{:function
                                                  {:name "read_file"
                                                   :arguments (json/generate-string
                                                               {:path (str (fs/path home "note.txt"))})}}]}}]}
                                   {:choices [{:message {:role "assistant"
                                                         :content "read complete"}}]}))}))
                     {:port 0 :ip "127.0.0.1"})
        port (:local-port (meta stop-server))
        config-file (fs/path home "config.edn")
        session-file (fs/path home "state" "sessions" "http-tools.edn")]
    (try
      (fs/create-dirs home)
      (spit (str (fs/path home "note.txt")) "hello from tool")
      (spit (str config-file)
            (pr-str {:provider :openai-compatible
                     :model "test-model"
                     :session/id "http-tools"
                     :providers {:openai-compatible
                                 {:base-url (str "http://127.0.0.1:" port "/v1")
                                  :api-key "test-key"}}}))
      (let [result (run-agent home "read note")
            turn (first (edn/read-string (slurp (str session-file))))]
        (is (= 0 (:exit result)) (:err result))
        ;; No approver in a plain `bb agent` run, so the call is refused rather
        ;; than executed. Since 2026-12-08 (aadeeb4) that refusal is sourced
        ;; :no-approver, not :approval: a detached lane has nobody to wait for,
        ;; so the turn CONTINUES and the model is told to carry on without the
        ;; call (deny-result's docstring, 2026-09-11 incident). Ending the turn
        ;; with "needs your approval" would be a dead end nobody can act on.
        (is (= ["read_file"] (mapv :tool/name (:tool/requests turn))))
        (is (= [:denied] (mapv :status (:tool/results turn))))
        (is (= [:no-approver] (mapv :denial/source (:tool/results turn)))
            "no human is attached, so the denial names that, not a pending approval")
        (is (= false (get-in turn [:tool/results 0 :executed?]))
            "a refused read never touches the file")
        (is (= 2 @calls) "the turn continues past the refusal instead of dead-ending")
        (is (= "read complete" (:assistant/final turn)))
        (is (not (str/includes? (:out result) "needs your approval"))
            "the pending-approval prompt is for a human who is actually there"))
       (finally
         (stop-server)
         (fs/delete-tree home)))))

(deftest openai-compatible-provider-continues-when-text-accompanies-tool-calls
  (let [home (fs/create-temp-dir {:prefix "theseus-http-mixed-tools-e2e-"})
        calls (atom 0)
        stop-server (server/run-server
                     (fn [_req]
                       (let [n (swap! calls inc)]
                         {:status 200
                          :headers {"content-type" "application/json"}
                          :body (json/generate-string
                                 (if (= 1 n)
                                   {:choices [{:message
                                               {:role "assistant"
                                                :content "Checking the file now."
                                                :tool_calls
                                                [{:function
                                                  {:name "read_file"
                                                   :arguments (json/generate-string
                                                               {:path (str (fs/path home "note.txt"))})}}]}}]}
                                   {:choices [{:message {:role "assistant"
                                                         :content "read complete after tool"}}]}))}))
                     {:port 0 :ip "127.0.0.1"})
        port (:local-port (meta stop-server))
        config-file (fs/path home "config.edn")
        session-file (fs/path home "state" "sessions" "http-mixed-tools.edn")]
    (try
      (fs/create-dirs home)
      (spit (str (fs/path home "note.txt")) "hello from mixed tool response")
      (spit (str config-file)
            (pr-str {:provider :openai-compatible
                     :model "test-model"
                     :session/id "http-mixed-tools"
                     :approval/mode :auto-all
                     :providers {:openai-compatible
                                 {:base-url (str "http://127.0.0.1:" port "/v1")
                                  :api-key "test-key"}}}))
      (let [result (run-agent home "read note with explanation")
            turn (first (edn/read-string (slurp (str session-file))))]
        (is (= 0 (:exit result)) (:err result))
        (is (= "read complete after tool" (str/trim (:out result))))
        (is (= 2 @calls))
        (is (= ["read_file"] (mapv :tool/name (:tool/requests turn))))
        (is (= [:ok] (mapv :status (:tool/results turn))))
        (is (= "read complete after tool" (:assistant/final turn))))
      (finally
        (stop-server)
        (fs/delete-tree home)))))

(deftest session-metadata-and-usage-report-are-persisted
  (let [home (fs/create-temp-dir {:prefix "theseus-session-usage-"})
        workspace (fs/path home "workspace")]
    (try
      (fs/create-dirs workspace)
      (let [agent (run-agent home "say pong")
            current (shell! home "session" "current")
            list-result (shell! home "session" "list")
            set-cwd (shell! home "session" "set-cwd" "default" (str workspace))
            usage-result (shell! home "usage" "report")]
        (is (= 0 (:exit agent)) (:err agent))
        (is (= 0 (:exit current)) (:err current))
        (is (= 0 (:exit list-result)) (:err list-result))
        (is (= 0 (:exit set-cwd)) (:err set-cwd))
        (is (= 0 (:exit usage-result)) (:err usage-result))
        (is (str/includes? (:out current) ":provider :fake"))
        (is (str/includes? (:out list-result) ":session/id \"default\""))
        ;; Compare canonical forms: on macOS a temp dir lives under /var, which
        ;; is a symlink to /private/var, so a raw string compare fails there and
        ;; passes on Linux. The question is "does the session record the cwd it
        ;; was given", not "did the OS spell it the same way twice".
        (is (= (str (fs/canonicalize workspace))
               (str (fs/canonicalize (fs/path (:cwd (edn/read-string (:out set-cwd))))))))
        (let [report (edn/read-string (:out usage-result))]
          (is (zero? (:usage/events report))
              "the fake provider is a fixture, not a billable turn")
          (is (zero? (:tokens/total report))
              "test-double tokens must not contaminate usage metrics")))
      (finally
        (fs/delete-tree home)))))

(deftest interactive-approval-via-ask-flag
  (let [home (fs/create-temp-dir {:prefix "theseus-ask-"})
        side-effect-file (fs/path home "approved")
        command (str "touch " (platform/posix-slashes side-effect-file))]
    (try
      (let [result (p/process ["bb" "agent" "--ask" (str "try denied shell " command)]
                              {:out :string
                               :err :string
                               :in "y\n"
                               :continue true
                               :extra-env (test-env home)})
            completed @result]
        (is (= 0 (:exit completed)) (:err completed))
        (is (fs/exists? side-effect-file))
        (is (str/includes? (:err completed) "Tool request: shell")))
      (finally
        (fs/delete-tree home)))))
