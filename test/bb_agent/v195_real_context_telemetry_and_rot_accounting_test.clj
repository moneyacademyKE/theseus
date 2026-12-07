(ns bb-agent.v195-real-context-telemetry-and-rot-accounting-test
  "Red/green TDD suite for v1.95.0 (ADR 0111):
   1. enrich-turn-context accounts for real active tool definitions (not integer
      count -> 1 token), prompt text, and model-aware context window.
   2. core/run-turn! records real 7-slot :context/telemetry including system,
      tools, history, and turn-depth rot scoring."
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.tools :as tools]
            [clojure.test :refer [deftest is testing]]))

(deftest enrich-turn-context-accounts-real-tool-schemas-prompt-and-model-window
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v195-enrich-"}))
        active-tools (tools/active-definitions {})]
    (try
      (fs/create-dirs (fs/path tmp "brain"))
      (spit (str (fs/path tmp "brain" "SOUL.md"))
            (apply str (repeat 40 "You are Theseus, an autonomous coding agent. ")))
      (with-redefs [config/home (constantly tmp)]
        (let [prep (aw/enrich-turn-context {:session/id "s-v195-1"
                                            :model "infered/auto"
                                            :hooks/enabled? false}
                                           (apply str (repeat 100 "analyze gleamunison codebase "))
                                           active-tools)
              acct (get-in prep [:telemetry :account])]
          (testing "tools slot measures real tool schemas, not (count tools) -> 1"
            (is (> (get-in acct [:slots :tools :tokens]) 200)
                (str "expected >200 tool schema tokens, got: " (get-in acct [:slots :tools]))))
          (testing "history slot accounts for prompt text"
            (is (> (get-in acct [:slots :history :tokens]) 100)))
          (testing "window-tokens reflects model context window (infered/auto = 128000)"
            (is (= 128000 (:window-tokens acct))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest core-run-turn-persists-real-7-slot-telemetry-and-grows-with-history
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v195-core-"}))
        cfg {:provider :fake
             :model "deepseek-chat"
             :session/id "s-v195-core"
             :hooks/enabled? false
             :fake/responses [{:assistant/content (apply str (repeat 200 "detailed answer "))}
                              {:assistant/content "follow-up ok"}]}]
    (try
      (fs/create-dirs (fs/path tmp "brain"))
      (spit (str (fs/path tmp "brain" "SOUL.md"))
            (apply str (repeat 40 "You are Theseus, an autonomous coding agent. ")))
      (with-redefs [config/home (constantly tmp)]
        (let [t1 (core/run-turn! cfg (apply str (repeat 100 "first prompt context ")))
              t2 (core/run-turn! (assoc cfg :fake/responses [{:assistant/content "second ok"}])
                                 "second turn")
              a1 (get-in t1 [:context/telemetry :account])
              a2 (get-in t2 [:context/telemetry :account])]
          (is (= 64000 (:window-tokens a1)) "deepseek model window = 64000")
          (is (> (get-in a1 [:slots :system :tokens]) 50) "system slot accounts for real system prompt")
          (is (> (get-in a1 [:slots :tools :tokens]) 200) "tools slot accounts for real tool definitions")
          (is (> (get-in a1 [:slots :history :tokens]) 100) "history slot accounts for prompt")
          (is (> (get-in a2 [:slots :history :tokens])
                 (get-in a1 [:slots :history :tokens]))
              "turn 2 history tokens grow when prior turn is in session history")
          (is (> (:total-tokens a1) 500))
          (is (> (:utilization a1) 0.005))))
      (finally
        (fs/delete-tree tmp)))))
