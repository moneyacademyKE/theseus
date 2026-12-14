(ns bb-agent.goal-retirement-wiring-test
  "ADR 0138: Goal Runner retirement & unified Plan Engine v2 wiring across
   Telegram intake/boot, Web Deck, LLM tool surface, and Doctor."
  (:require [babashka.fs :as fs]
            [bb-agent.bot-commands :as bot-commands]
            [bb-agent.config :as config]
            [bb-agent.doctor :as doctor]
            [bb-agent.plan :as plan]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.telegram-lifecycle :as lifecycle]
            [bb-agent.tool :as tool]
            [bb-agent.tools :as tools]
            [bb-agent.web-data :as web-data]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [dir (str (fs/create-temp-dir {:prefix "goal-retire-"}))]
    (try
      (with-redefs [config/home (fn [] dir)]
        (f dir))
      (finally
        (fs/delete-tree dir)))))

(deftest build-verbs-and-goal-command-flow-to-plan-engine
  (testing "build-verb prompts no longer hijack to :build-goal"
    (is (nil? (intake/chat-command "build a hello world script")))
    (is (nil? (intake/chat-command "create a CLI tool for parsing CSVs"))))

  (testing "/goal <task> flows to normal turns via goal-command->plan-prompt"
    (is (nil? (intake/chat-command "/goal build a fast parser")))
    (let [rewritten (intake/goal-command->plan-prompt "/goal build a fast parser")]
      (is (string? rewritten))
      (is (str/includes? rewritten "build a fast parser"))
      (is (str/includes? (str/lower-case rewritten) "plan")))
    (is (nil? (intake/goal-command->plan-prompt "normal prompt"))))

  (testing "bare /goal explains retirement and points to /plan"
    (is (= :goal-retired (intake/chat-command "/goal")))
    (let [reply (intake/handle-chat-command :goal-retired "s1" "/goal" nil nil)]
      (is (str/includes? (str/lower-case reply) "retired"))
      (is (str/includes? reply "/plan"))))

  (testing "bot_commands menu advertises /plan instead of retired /goal /goals"
    (let [cmd-names (set (map first bot-commands/native-commands))]
      (is (contains? cmd-names "plan"))
      (is (not (contains? cmd-names "goal")))
      (is (not (contains? cmd-names "goals"))))))

(deftest launch-goal-is-unadvertised-and-fails-closed
  (let [names (set (map #(get-in % [:function :name]) tools/definitions))]
    (is (not (contains? names "launch_goal"))
        "retired launch_goal must not be advertised to the LLM"))
  (let [res (tool/handle-tool-request
             {:tool/name "launch_goal"
              :tool/args {"spec" "build something"}
              :approval/policy :auto-all}
             {})]
    (is (= :error (:status res)))
    (is (str/includes? (str/lower-case (str (:error/message res))) "retired"))
    (is (str/includes? (str/lower-case (str (:error/message res))) "plan"))))

(deftest plan-slash-command-and-goals-alias-inspect-plans
  (with-temp-home
   (fn [_dir]
     (is (= :plan (intake/chat-command "/plan")))
     (is (= :plan (intake/chat-command "/plan archive")))
     (is (= :plan (intake/chat-command "/plans")))
     (is (= :plan (intake/chat-command "/goals")))
     (plan/init-plan! "s-cmd" "Ship unified wiring" ["Step one" "Step two"])
     (plan/complete-step! "s-cmd" 1 {})
     (let [reply (intake/handle-chat-command :plan "s-cmd" "/plan" nil nil)]
       (is (str/includes? reply "Ship unified wiring"))
       (is (str/includes? reply "Step two")))
     (let [cleared (intake/handle-chat-command :plan "s-cmd" "/plan clear" nil nil)]
       (is (str/includes? (str/lower-case cleared) "cleared"))
       (is (nil? (plan/load-plan "s-cmd")))))))

(deftest telegram-boot-plan-recovery-parses-lanes-and-deduplicates
  (testing "telegram-session-lane parses DM and forum topic session IDs"
    (is (= [12345 nil] (lifecycle/telegram-session-lane "telegram-12345")))
    (is (= [-100999 42] (lifecycle/telegram-session-lane "telegram--100999-42")))
    (is (= [-1004253270604 161]
           (lifecycle/telegram-session-lane "telegram--1004253270604-topic-161")))
    (is (nil? (lifecycle/telegram-session-lane "web-session-1"))))

  (with-temp-home
   (fn [_dir]
     (plan/init-plan! "telegram-111" "DM plan" ["A"])
     (plan/init-plan! "telegram--100222-7" "Topic plan" ["B"])
     (plan/init-plan! "web-333" "Web plan" ["C"])
     ;; Simulate telegram-111 already being resumed by pending-turns
     (let [items (lifecycle/collect-resumable-plan-turns #{"telegram-111"})]
       (is (= 1 (count items))
           "should skip pending-turns duplicate and non-Telegram web session")
       (let [item (first items)]
         (is (= "telegram--100222-7" (:session/id item)))
         (is (= -100222 (:chat-id item)))
         (is (= 7 (:thread-id item)))
         (is (str/includes? (:prompt item) "Topic plan"))
         (is (= 1 (:resume-count (plan/load-plan "telegram--100222-7")))))))))

(deftest web-data-plan-rows-and-doctor-plan-health
  (with-temp-home
   (fn [dir]
     (plan/init-plan! "s-active" "Active Plan" ["One" "Two"])
     (plan/complete-step! "s-active" 1 {})
     (let [rows (web-data/plan-rows)
           row (first rows)]
       (is (= 1 (count rows)))
       (is (= "s-active" (:session/id row)))
       (is (= "Active Plan" (:title row)))
       (is (= :active (:status row)))
       (is (= 1 (:done row)))
       (is (= 2 (:total row))))
     (let [ok-check (doctor/check-plan-health)]
       (is (= :plan-health (:check ok-check)))
       (is (true? (:ok? ok-check))))
     ;; Corrupt plan EDN triggers doctor failure
     (spit (str (fs/path dir "state" "plans" "broken.edn")) "{:unclosed")
     (let [bad-check (doctor/check-plan-health)]
       (is (false? (:ok? bad-check)))
       (is (str/includes? (str/lower-case (:message bad-check)) "corrupt"))))))
