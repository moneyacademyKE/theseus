(ns bb-agent.archetype-live-wiring-test
  "ADR 0142: Live archetype auto-routing in core/run-turn!, Code Mode
   child agents in workflow.clj, and /archetype slash command."
  (:require [babashka.fs :as fs]
            [bb-agent.archetypes :as arch]
            [bb-agent.bot-commands :as bot-commands]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.provider :as provider]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.workflow :as workflow]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-arch-"}))]
    (try
      (with-redefs [config/home (fn [] dir)]
        (f dir))
      (finally
        (fs/delete-tree dir)))))

(deftest infer-archetype-routes-engineering-intents-and-spares-casual-chat
  (is (= :security-auditor (:id (arch/infer-archetype "audit this endpoint for SSRF and prompt injection"))))
  (is (= :scientific-debugger (:id (arch/infer-archetype "debug this flaky race condition and stacktrace"))))
  (is (= :spec-auditor (:id (arch/infer-archetype "review PR #47 diff and check edge cases"))))
  (is (= :hammock-architect (:id (arch/infer-archetype "design the architecture and gap analysis for userbot"))))
  (is (= :dataflow-optimizer (:id (arch/infer-archetype "profile latency and optimize throughput"))))
  (is (= :repl-scientist (:id (arch/infer-archetype "probe this clojure macro in babashka nREPL"))))
  (is (nil? (arch/infer-archetype "hey how is your morning going?"))
      "casual chat must stay plain Eileen"))

(deftest core-run-turn-injects-archetype-directive-and-emits-event
  (with-temp-home
   (fn [dir]
     (let [seen-msgs (atom nil)
           events (atom [])]
       (with-redefs [provider/complete
                     (fn [_prov req]
                       (reset! seen-msgs (:messages req))
                       {:content "Diagnosed the race." :usage {:input 10 :output 5}})]
         (let [turn (core/run-turn!
                     {:provider :fake
                      :model "m"
                      :cwd dir
                      :react-ack false
                      :status/emit #(swap! events conj %)}
                     "debug this flaky race condition and stacktrace")]
           (is (= :scientific-debugger (:turn/archetype turn)))
           (is (some #(and (= :system (:role %))
                           (str/includes? (str (:content %)) "Archetype:"))
                     @seen-msgs)
               "resolved archetype directive must be injected into system messages")
           (is (some #(= :archetype/active (:status %)) @events)
               "status emitter must receive :archetype/active"))))))

  (testing ":archetype/mode :off disables auto-routing"
    (with-temp-home
     (fn [dir]
       (with-redefs [provider/complete
                     (fn [_prov _req]
                       {:content "Plain reply." :usage {:input 10 :output 5}})]
         (let [turn (core/run-turn!
                     {:provider :fake :model "m" :cwd dir :react-ack false :archetype/mode :off}
                     "debug this flaky race condition")]
           (is (nil? (:turn/archetype turn)))))))))

(deftest archetype-slash-command-pins-lists-and-disables
  (is (contains? (set (map first bot-commands/native-commands)) "archetype"))
  (with-temp-home
   (fn [_dir]
     (config/write-config! {:provider :fake :model "m"})
     (is (= :archetype (intake/chat-command "/archetype")))
     (is (= :archetype (intake/chat-command "/archetype hammock-architect")))
     (is (= :archetype (intake/chat-command "/archetype off")))
     (is (= :archetype (intake/chat-command "/archetype auto")))
     (let [r-pin (intake/handle-chat-command :archetype "s1" "/archetype hammock-architect" nil nil)]
       (is (= :hammock-architect (:archetype/mode (config/load-config))))
       (is (str/includes? (str/lower-case r-pin) "hammock-architect")))
     (let [r-off (intake/handle-chat-command :archetype "s1" "/archetype off" nil nil)]
       (is (= :off (:archetype/mode (config/load-config))))
       (is (str/includes? (str/lower-case r-off) "off")))
     (let [r-auto (intake/handle-chat-command :archetype "s1" "/archetype auto" nil nil)]
       (is (= :auto (:archetype/mode (config/load-config))))
       (is (str/includes? (str/lower-case r-auto) "auto"))))))

(deftest workflow-child-agent-resolves-role-as-archetype
  (with-temp-home
   (fn [dir]
     (let [seen-msgs (atom nil)]
       (with-redefs [provider/complete
                     (fn [_prov req]
                       (reset! seen-msgs (:messages req))
                       {:content "Delimited problem and non-goals." :usage {:input 10 :output 5}})]
         (let [res (workflow/run-workflow!
                    {:script "(agent \"hello\" {:role \"hammock-architect\"})"}
                    {:provider :fake :model "m" :cwd dir :react-ack false})]
           (is (= :ok (:status res)))
           (is (some #(and (= :system (:role %))
                           (str/includes? (str (:content %)) "Archetype: Hammock Architect"))
                     @seen-msgs)
               "Code Mode child agent role must resolve to full archetype directive")))))))
