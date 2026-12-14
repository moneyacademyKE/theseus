(ns bb-agent.inline-model-switch-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.model :as model]
            [bb-agent.provider :as provider]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-home [f]
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-inline-model-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(deftest extract-inline-model-matches-endpoints-and-rejects-false-positives
  (testing "positive model endpoints"
    (is (= "cx/gpt-6.2-sol" (model/extract-inline-model "cx/gpt-6.2-sol" {})))
    (is (= "cx/gpt-6.2-sol" (model/extract-inline-model "use `cx/gpt-6.2-sol` to review this diff" {})))
    (is (= "cx/gpt-6.2-sol" (model/extract-inline-model "switch from infered/auto to cx/gpt-6.2-sol please" {})))
    (is (= "openrouter/anthropic/claude-3.7-sonnet"
           (model/extract-inline-model "run openrouter/anthropic/claude-3.7-sonnet on this" {})))
    (is (= "mycustom/v2-fast"
           (model/extract-inline-model "try mycustom/v2-fast" {:models ["mycustom/v2-fast"]}))))
  (testing "negative guards reject paths, URLs, code fences, English slashes, and group history"
    (is (nil? (model/extract-inline-model "edit src/bb_agent/core.clj and docs/adr/0135.md" {})))
    (is (nil? (model/extract-inline-model "read /Users/moe/cx/gpt-6.2-sol" {})))
    (is (nil? (model/extract-inline-model "open cx/notes.md" {})))
    (is (nil? (model/extract-inline-model "check https://example.com/cx/gpt-6.2-sol" {})))
    (is (nil? (model/extract-inline-model "```\ncx/gpt-6.2-sol\n```" {})))
    (is (nil? (model/extract-inline-model "red/green tdd yes/no input/output" {})))
    (let [tg-wrapped (str "[Telegram group \"slysly\" — from moe (@designpoa), ID 1]\n"
                          "[Recent group history (2 messages) — prior context:\n"
                          "moe: cx/gpt-6.2-sol\n"
                          "--- end history ---]\n\n"
                          "just run tests please")]
      (is (nil? (model/extract-inline-model tg-wrapped {}))))))

(deftest run-turn-auto-switches-session-model-bare-and-inline
  (with-tmp-home
    (fn [tmp]
      (let [seen-models (atom [])
            cfg {:provider :fake :model "infered/auto-plus"
                 :session/id "inline-s1" :cwd tmp :hooks/enabled? false}]
        (with-redefs [provider/complete (fn [_ req]
                                          (swap! seen-models conj (:model req))
                                          {:content "ok" :tool/requests []})]
          (testing "bare model endpoint switches immediately with zero LLM calls"
            (let [t (core/run-turn! cfg "cx/gpt-6.2-sol")]
              (is (empty? @seen-models))
              (is (= "cx/gpt-6.2-sol" (:model (model/load-session-model "inline-s1"))))
              (is (str/includes? (:assistant/final t) "cx/gpt-6.2-sol"))))
          (testing "inline model endpoint switches AND executes the turn on the new model"
            (let [t (core/run-turn! cfg "zai/glm-5.4 explain this diff")]
              (is (= ["zai/glm-5.4"] @seen-models))
              (is (= "zai/glm-5.4" (:model (model/load-session-model "inline-s1"))))
              (is (= "ok" (:assistant/final t)))))
          (testing "subsequent turn in same session stays on persisted model"
            (let [_ (core/run-turn! cfg "follow up question")]
              (is (= ["zai/glm-5.4" "zai/glm-5.4"] @seen-models)))))))))
