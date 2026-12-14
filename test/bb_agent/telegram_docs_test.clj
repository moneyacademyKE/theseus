(ns bb-agent.telegram-docs-test
  (:require [bb-agent.model-commands :as models]
            [bb-agent.plan :as plan]
            [bb-agent.telegram-intake :as intake]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- command-block [readme]
  (second (re-find #"(?ms)^## Telegram (?:command reference|goals from chat)\R(.*?)(?=^## |\z)" readme)))

(defn- command-supported? [example]
  (let [route (intake/chat-command example)]
    (cond
      (= "/goal <task>" example)
      (boolean (intake/goal-command->plan-prompt "/goal Draft a release checklist"))

      ;; The generic task rewrite is not a native control, nor is the retirement reply.
      (or (nil? route) (= :goal-retired route)) false
      (= :models route) (not= :help (:op (models/parse example)))
      (= :plan route) (not= :unknown (intake/plan-action example))
      :else true)))

(defn- unsupported-examples [block]
  (into [] (comp (map second) (remove command-supported?) (distinct))
        (re-seq #"`(/[a-z][^`\r\n]*)`" block)))

(deftest active-telegram-command-reference-matches-runtime
  (let [block (command-block (slurp "README.md"))]
    (is (seq block) "README.md: missing Telegram command reference")
    (let [unsupported (unsupported-examples (or block ""))]
      (is (empty? unsupported)
          (str "README.md: not live Telegram controls: " (str/join ", " unsupported)))))
  (testing "a retired subcommand cannot pass just because /goal rewrites arbitrary tasks"
    (is (= ["/goal status" "/goal cancel" "/plan delete" "/models bogus"]
           (unsupported-examples "`/goal <task>` `/goal status` `/goal cancel` `/plan delete` `/models bogus`")))))

(deftest documented-plan-actions-do-what-they-say
  (let [cleared (atom [])]
    (with-redefs [plan/load-plan (constantly {:title "Active example"})
                  plan/list-archived-plans (constantly [{:title "Archived example"}])
                  plan/clear-plan! #(swap! cleared conj %)]
      (letfn [(reply [text]
                (intake/handle-chat-command (intake/chat-command text) "docs-test" text nil nil))]
        (is (str/includes? (reply "/plan") "Active example"))
        (is (str/includes? (reply "/plan archive") "Archived example"))
        (is (empty? @cleared))
        (is (str/includes? (reply "/plan clear") "cleared"))
        (is (= ["docs-test"] @cleared))))))
