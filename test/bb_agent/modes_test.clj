(ns bb-agent.modes-test
  "Red/green TDD suite for v1.14.0 Multi-Mode Personas & Role Model Router (30 features)."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.modes :as modes]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.tools :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- temp-home []
  (let [d (str (fs/temp-dir) "/theseus-modes-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest builtin-and-custom-modes-with-tool-fencing
  (let [home (temp-home)]
    (with-redefs [config/home (constantly home)]
      (is (= 7 (count modes/builtin-modes)))
      (testing "read-only modes block mutating tools"
        (is (false? (modes/tool-allowed? :architect "write_file")))
        (is (false? (modes/tool-allowed? :review "shell")))
        (is (true? (modes/tool-allowed? :architect "repo_map")))
        (is (true? (modes/tool-allowed? :code "write_file")))
        (let [arch-tools (modes/filter-tools-for-mode :architect tools/definitions)
              names (set (map #(get-in % [:function :name]) arch-tools))]
          (is (not (contains? names "write_file")))
          (is (contains? names "read_file"))))
      (testing "custom modes load from <home>/modes.edn and persist per session"
        (spit (str (fs/path home "modes.edn"))
              (pr-str {:sql {:label "SQL Analyst"
                             :read-only? true
                             :allowed-tools #{"read_file" "query_graph"}
                             :overlay "Focus on query plans."}}))
        (modes/set-session-mode! "s-1" :architect)
        (is (= :architect (modes/get-session-mode "s-1")))
        (is (= "SQL Analyst" (:label (modes/resolve-mode :sql))))
        (is (= :code (modes/suggest-next-mode :architect)))))))

(deftest complexity-budget-and-breaker-aware-model-router
  (let [cfg {:provider :anthropic
             :model "anthropic/claude-sonnet-4"
             :vision-model "google/gemini-2.5-pro"
             :models-by-tier {:reasoning "anthropic/claude-opus-4"
                              :balanced "anthropic/claude-sonnet-4"
                              :fast "openai/gpt-4o-mini"
                              :vision "google/gemini-2.5-pro"}}]
    (is (= :high (modes/prompt-complexity "Design the distributed Raft consensus architecture across core modules")))
    (is (= :low (modes/prompt-complexity "hi")))
    (let [r-arch (modes/route-model cfg {:mode :architect :prompt "Refactor core"})
          r-budget (modes/route-model cfg {:mode :architect :prompt "Design system" :spend-ratio 0.9})
          r-img (modes/route-model cfg {:mode :code :prompt "what is in screenshot" :has-images? true})
          r-cb (modes/route-model cfg {:mode :architect :prompt "Design system" :open-providers #{:anthropic}})]
      (is (= "anthropic/claude-opus-4" (:model r-arch)))
      (is (= "anthropic/claude-sonnet-4" (:model r-budget)) "budget pressure downgrades tier")
      (is (= "google/gemini-2.5-pro" (:model r-img)))
      (is (not= :anthropic (:provider r-cb)) "skips open circuit-breaker provider"))))

(deftest mode-command-wiring-and-cfg-overlay
  (let [home (temp-home)]
    (with-redefs [config/home (constantly home)]
      (is (= :modes (intake/chat-command "/modes")))
      (is (= :mode (intake/chat-command "/mode architect")))
      (let [switched (intake/handle-chat-command :mode "s-chat" "/mode debug" nil nil)
            listed (intake/handle-chat-command :modes "s-chat" "/modes" nil nil)
            applied (modes/apply-mode-to-cfg {:session/id "s-chat" :model "anthropic/claude-sonnet-4"} "investigate bug")]
        (is (str/includes? switched "debug"))
        (is (str/includes? listed "architect"))
        (is (= :debug (:mode/active applied)))
        (is (str/includes? (str (:mode/overlay applied)) "Debug"))))))
