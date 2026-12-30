(ns e2e.telegram-commands-test
  "Chat-level session commands: /new archives the session (fresh context),
   /usage reports tokens and cost. Both answer directly without an LLM
   turn."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.telegram-lifecycle :as telegram]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [org.httpkit.server :as server]))

(def owner-id 1608111860)

(defn- dm-message [update-id message-id text]
  {:update_id update-id
   :message {:message_id message-id
             :from {:id owner-id :is_bot false :first_name "moe"}
             :chat {:id owner-id :type "private"}
             :text text}})

(defn- run-poll
  ([updates] (run-poll updates nil nil))
  ([updates setup-fn] (run-poll updates setup-fn nil))
  ([updates setup-fn config-extra]
   (let [home (fs/create-temp-dir {:prefix "theseus-cmd-"})
         calls (atom [])
         stop-server
         (server/run-server
          (fn [req]
            (let [body (when-let [stream (:body req)] (slurp stream))]
              (swap! calls conj {:uri (:uri req) :body body})
              (case (:uri req)
                "/botTESTTOKEN/getMe"
                {:status 200 :headers {"content-type" "application/json"}
                 :body (json/generate-string {:ok true :result {:id 1 :username "eileenslybot" :is_bot true}})}
                "/botTESTTOKEN/getUpdates"
                {:status 200 :headers {"content-type" "application/json"}
                 :body (json/generate-string {:ok true :result updates})}
                "/botTESTTOKEN/sendMessage"
                {:status 200 :headers {"content-type" "application/json"}
                 :body (json/generate-string {:ok true :result {:message_id 90}})}
                {:status 200 :headers {"content-type" "application/json"}
                 :body (json/generate-string {:ok true :result true})})))
          {:port 0 :ip "127.0.0.1"})
         port (:local-port (meta stop-server))]
     (try
       (spit (str (fs/path home "config.edn"))
             (pr-str (merge {:provider :fake
                             :model "fake-deterministic"
                             :telegram {:token "TESTTOKEN"
                                        :base-url (str "http://127.0.0.1:" port)
                                        :react-ack false
                                        :typing-indicator false
                                        :allowed-user-ids [owner-id]}}
                            config-extra)))
       (when setup-fn (setup-fn home))
       (let [result (with-redefs [config/home (fn [] (str home))]
                      (telegram/poll-once!))]
         {:calls @calls :home (str home) :result result})
       (finally
         (stop-server))))))

(defn- replies [calls]
  (->> calls
       (filter #(str/includes? (:uri %) "sendMessage"))
       (mapv #(:text (json/parse-string (:body %) keyword)))))

(deftest new-archives-the-session
  (testing "a turn, then /new: session file is archived, next turn starts empty"
    (let [{:keys [home calls]} (run-poll [(dm-message 1 10 "remember the word quixotic")
                                          (dm-message 2 11 "/new")
                                          (dm-message 3 12 "what word?")])
          replies (replies calls)
          session-dir (fs/path home "state" "sessions")
          live-files (filter #(str/ends-with? (str %) ".edn") (fs/list-dir session-dir))
          archived (filter #(str/includes? (str %) "archived") (fs/list-dir session-dir))
          last-input (->> live-files
                          (map #(edn/read-string (slurp (str %))))
                          (mapcat identity)
                          (map :user/input)
                          last)]
      (try
        (is (some #(str/includes? % "Session reset") replies) "/new acknowledges")
        (is (seq archived) "old session archived, not deleted")
        (is (not (str/includes? (or last-input "") "quixotic"))
            "post-/new turn sees no prior history")
        (finally
          (fs/delete-tree home))))))

(deftest usage-reports-tokens
  (testing "/usage answers with token totals without an LLM turn"
    (let [{:keys [home calls]} (run-poll [(dm-message 1 20 "hello")
                                          (dm-message 2 21 "/usage")]
                                          (fn [home]
                                            (fs/create-dirs (fs/path home "state"))
                                            (spit (str (fs/path home "state" "usage.edn"))
                                                 (pr-str [{:usage/event :turn
                                                           :session/id "usage-test"
                                                           :provider :fake
                                                           :model "fake-deterministic"
                                                           :tokens/input 1
                                                           :tokens/output 1
                                                           :tokens/cache-read 0
                                                           :tokens/cache-write 0
                                                           :tokens/total 2
                                                           :cost/estimate-usd 0.0
                                                           :created/at "2026-11-09T00:00:00Z"}]))))
          replies (replies calls)
          usage-reply (last replies)]
      (try
        (is (str/includes? usage-reply "tokens") "usage reply mentions tokens")
        (is (str/includes? usage-reply "fake") "names the provider")
        (finally
          (fs/delete-tree home))))))

(deftest autonomy-reports-earned-vs-granted
  (testing "/autonomy answers from the outcomes ledger without an LLM turn"
    (let [{:keys [home calls]} (run-poll [(dm-message 1 40 "/autonomy")])
          [reply] (replies calls)]
      (try
        (is (str/includes? (or reply "") "earned: :propose") "earned tier present")
        (is (str/includes? (or reply "") "granted: :propose") "granted tier present")
        (is (str/includes? (or reply "") "insufficient evidence")
            "empty ledger refuses rates — small samples lie")
        (finally
          (fs/delete-tree home))))))

(deftest slash-command-triggers-skill
  (testing "typing /skill-name composes the skill prompt with input into the LLM turn"
    (let [{:keys [home]} (run-poll [(dm-message 1 30 "/explain recursion")]
                                   (fn [home]
                                     (let [sdir (fs/path home "skills" "explain")]
                                       (fs/create-dirs sdir)
                                       (spit (str (fs/path sdir "SKILL.md"))
                                             "---\nname: explain\ndescription: Explain concept\n---\nExplain concisely.\n"))))
          session-file (fs/path home "state" "sessions" "telegram-1608111860.edn")]
      (try
        (is (fs/regular-file? session-file) "session recorded")
        (let [turns (edn/read-string (slurp (str session-file)))
              turn (first turns)]
          (is (str/includes? (:user/input turn) "Explain concisely.") "contains skill body")
          (is (str/includes? (:user/input turn) "recursion") "contains user input"))
        (finally
          (fs/delete-tree home))))))

(deftest skills-command-lists-skills
  (testing "/skills lists native commands and discovered skills; empty home degrades honestly"
    (let [{:keys [home calls]} (run-poll [(dm-message 1 60 "/skills")]
                                          (fn [home]
                                            (let [sdir (fs/path home "skills" "explain")]
                                              (fs/create-dirs sdir)
                                              (spit (str (fs/path sdir "SKILL.md"))
                                                    "---\nname: explain\ndescription: Explain concepts concisely\n---\nExplain.\n"))))
          [reply] (replies calls)]
      (try
        (is (str/includes? (or reply "") "/plan") "native commands listed")
        (is (str/includes? (or reply "") "Skills (1)") "count present")
        (is (str/includes? (or reply "") "/explain — Explain concepts concisely")
            "skill name + description listed")
        (finally
          (fs/delete-tree home)))))
  (testing "no skills on disk → honest empty state"
    (let [{:keys [home calls]} (run-poll [(dm-message 1 61 "/skills")])
          [reply] (replies calls)]
      (try
        (is (str/includes? (or reply "") "No skills found.") "empty state is honest")
        (finally
          (fs/delete-tree home))))))

(deftest goal-seam-answers-in-chat
  (testing "ADR 0138: bare /goal explains retirement, /goal <task> routes to normal planned turn, /goals aliases /plan"
    (let [{:keys [home calls]} (run-poll [(dm-message 1 50 "/goal")
                                          (dm-message 2 51 "/goal build a hello world script")
                                          (dm-message 3 52 "/goals")])
          all-replies (replies calls)
          usage-reply (first all-replies)
          goals-reply (last all-replies)]
      (try
        (is (str/includes? (str/lower-case (or usage-reply "")) "retired")
            "bare /goal explains goal runner retirement")
        (is (str/includes? (or usage-reply "") "/plan")
            "bare /goal points to /plan")
        (is (some #(str/includes? (or % "") "fake:") all-replies)
            (str "/goal <task> executes through the normal LLM turn (Plan Engine v2), replies: " (pr-str all-replies)))
        (is (str/includes? (str/lower-case (or goals-reply "")) "plan")
            (str "/goals aliases /plan, got: " (pr-str goals-reply)))
        (finally
          (fs/delete-tree home))))))

(deftest build-verbs-auto-route-to-goal
  (testing "ADR 0138: build-verb messages flow directly to normal LLM turns (no detached goal hijack)"
    (let [{:keys [home calls]} (run-poll [(dm-message 1 60 "Build a hello world script")
                                          (dm-message 2 61 "tell me a joke")])
          [build-reply joke-reply] (replies calls)]
      (try
        (is (str/includes? (or build-reply "") "fake:")
            "build-verb message runs in normal turn with Plan Engine v2")
        (is (str/includes? (or joke-reply "") "fake:")
            "non-build text still gets the normal inline turn")
        (finally
          (fs/delete-tree home))))))

(deftest model-picker
  (testing "/model lists current + picker; /model <name> switches and persists"
    (let [{:keys [home calls]} (run-poll [(dm-message 1 70 "/model")
                                          (dm-message 2 71 "/model zai/glm-5.9")
                                          (dm-message 3 72 "/model badname")
                                          (dm-message 4 73 "/model")])
          [list-reply switch-reply bad-reply after-reply] (replies calls)]
      (is (str/includes? list-reply "fake-deterministic") "list shows current model")
      (is (str/includes? list-reply "/model &lt;provider/name&gt;") "list explains switching (HTML-escaped for Telegram parse_mode=HTML)")
      (is (str/includes? switch-reply "fake-deterministic") "switch names the old model")
      (is (str/includes? switch-reply "zai/glm-5.9") "switch names the new model")
      (is (str/includes? bad-reply "provider/name") "a bare name is refused with the shape it must have")
      (is (str/includes? after-reply "zai/glm-5.9") "the switch persisted — the next /model lists the new model")
      (let [cfg (edn/read-string (slurp (str home "/config.edn")))]
        (is (= "zai/glm-5.9" (:model cfg)) "config.edn on disk carries the new model"))))
  (testing "/model shows active per-session override and syncs it when switching"
    (let [{:keys [home calls]} (run-poll
                                [(dm-message 1 75 "/model")
                                 (dm-message 2 76 "/model oai/gpt-6.2-sol")
                                 (dm-message 3 77 "/model")]
                                (fn [h]
                                  (fs/create-dirs (fs/path h "state" "session-metadata"))
                                  (spit (str (fs/path h "state" "session-metadata" (str "telegram-" owner-id ".edn")))
                                        (pr-str {:model "ali/kimi-k3.1-pro"}))))
          [before-reply switch-reply after-reply] (replies calls)
          meta-after (edn/read-string (slurp (str home "/state/session-metadata/telegram-" owner-id ".edn")))]
      (try
        (is (str/includes? before-reply "ali/kimi-k3.1-pro")
            "bare /model surfaces the active per-session override")
        (is (str/includes? switch-reply "oai/gpt-6.2-sol")
            "switch reports the new model")
        (is (= "oai/gpt-6.2-sol" (:model meta-after))
            "per-session metadata override is updated alongside config.edn")
        (is (str/includes? after-reply "oai/gpt-6.2-sol")
            "subsequent /model reflects the synced session override")
        (finally
          (fs/delete-tree home))))))

(deftest models-command-routes-through-telegram
  (let [{:keys [home calls]} (run-poll [(dm-message 1 80 "/models")
                                         (dm-message 2 81 "/models default fake fake/fake-deterministic")])
        replies (replies calls)]
    (try
      (is (str/includes? (first replies) "Model routing"))
      (is (str/includes? (second replies) "Default set"))
      (is (= :fake (:provider (edn/read-string (slurp (str home "/config.edn"))))))
      (finally
        (fs/delete-tree home)))))

(defn- callback-update [update-id data]
  {:update_id update-id
   :callback_query {:id (str "cq-" update-id)
                    :data data
                    :from {:id owner-id :is_bot false :first_name "moe"}
                    :message {:message_id 90
                              :chat {:id owner-id :type "private"}}}})

(defn- api-bodies [calls uri-fragment]
  (->> calls
       (filter #(str/includes? (:uri %) uri-fragment))
       (mapv #(json/parse-string (:body %) keyword))))

(defn- markup-of
  "reply_markup arrives as a JSON string on sendMessage and as an object on
   editMessageText — both are valid Telegram payloads."
  [body]
  (let [m (:reply_markup body)]
    (if (string? m) (json/parse-string m keyword) m)))

(deftest model-picker-keyboard-and-taps
  (testing "bare /models draws provider buttons; a provider tap swaps the message
             to the model page; a model tap persists the session's model"
    (let [{:keys [home calls]}
          (run-poll [(dm-message 1 90 "/models")
                     (callback-update 2 "provider:infered-router")
                     (callback-update 3 "model:infered-router|m-two")]
                    nil
                    {:provider :infered-router
                     :model "m-one"
                     :providers {:infered-router {:base-url "http://127.0.0.1:1/v1"
                                                  :models ["m-one" "m-two"]}}})
          [send & _] (api-bodies calls "sendMessage")
          markup (markup-of send)
          [edit & _] (api-bodies calls "editMessageText")
          edit-markup (markup-of edit)
          session-models (fs/path home "state" "session-models")
          selections (when (fs/exists? session-models)
                       (mapv #(edn/read-string (slurp (str %))) (fs/list-dir session-models)))]
      (try
        (is (str/includes? (:text send) "Model routing")
            "the routing body survives — the keyboard is additive")
        (is (= ["✓ infered-router"] (mapv #(get-in % [0 :text]) (:inline_keyboard markup))))
        (is (= "provider:infered-router" (get-in markup [:inline_keyboard 0 0 :callback_data])))
        (is (str/includes? (:text edit) "infered-router models")
            "the provider tap edits the same message into step 2")
        (is (= ["✓ m-one" "m-two"] (mapv #(get-in % [0 :text]) (:inline_keyboard edit-markup))))
        (is (= "model:infered-router|m-two"
               (get-in edit-markup [:inline_keyboard 1 0 :callback_data])))
        (is (seq (api-bodies calls "answerCallbackQuery")) "every tap stops the spinner")
        (is (= [{:session/id (str "telegram-" owner-id)
                 :provider :infered-router
                 :model "m-two"}]
               selections)
            "the model tap wrote this session's selection")
        (finally
          (fs/delete-tree home))))))
