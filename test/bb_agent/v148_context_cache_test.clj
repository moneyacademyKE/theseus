(ns bb-agent.v148-context-cache-test
  "v1.48.0 (ADR 0064) Red/Green TDD tests:
   1. 2026 & Infered router model context windows (infered/auto >= 128k, not 32k fallback)
   2. Target-preserving observation masking (:path, :cmd, :query, :url in pruned breadcrumbs)
   3. Canonical lexicographical tool schema sorting in tools/active-definitions"
  (:require [bb-agent.compression :as comp]
            [bb-agent.tools :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest infered-and-2026-model-context-windows-scale-history-budget
  (testing "infered/* and 2026 frontier models resolve to >= 128k tokens instead of 32k fallback"
    (is (= 128000 (comp/model-context-tokens "infered/auto")))
    (is (= 128000 (comp/model-context-tokens "infered/auto-budget")))
    (is (= 256000 (comp/model-context-tokens "grok/grok-4.7")))
    (is (= 256000 (comp/model-context-tokens "cx/gpt-6-luna")))
    (is (= 256000 (comp/model-context-tokens "ag/gemini-4-carbon")))
    (is (= 128000 (comp/model-context-tokens "cb/glm-5.3-flash")))
    (is (= 128000 (comp/model-context-tokens "moon/kimi-k3")))
    (is (= 128000 (comp/model-context-tokens "mm/MiniMax-M2.7")))
    (is (= 128000 (comp/model-context-tokens "mai/muse-spark-1.3"))))

  (testing "infered/auto history budget is 72k chars (not clamped to 8k) with 24k system overhead"
    (is (= 72000 (comp/history-budget-chars {:model "infered/auto"} 24000)))))

(deftest observation-masking-preserves-path-and-cmd-provenance
  (testing "prune-old-tool-results keeps [path=...] and [cmd=...] in masked breadcrumbs"
    (let [msgs [{:role :user :content "inspect"}
                {:role :tool :tool/results [{:tool/name "read_file" :status :ok
                                             :path "data/receipts/may.csv"
                                             :content (apply str (repeat 200 "row\n"))}]}
                {:role :tool :tool/results [{:tool/name "shell" :status :ok
                                             :cmd "bb -cp . ledger_test.clj"
                                             :stdout "Ran 2 tests"}]}
                {:role :tool :tool/results [{:tool/name "read_file" :status :ok
                                             :path "latest.clj" :content "fresh"}]}]
          pruned (comp/prune-old-tool-results msgs 1)
          b1 (:content (nth pruned 1))
          b2 (:content (nth pruned 2))]
      (is (str/includes? b1 "path=data/receipts/may.csv"))
      (is (str/includes? b2 "cmd=bb -cp . ledger_test.clj")))))

(deftest active-definitions-are-canonically-sorted-for-kv-cache-stability
  (testing "tool definitions are strictly sorted by :function :name across default and deferred configs"
    (let [names-default (mapv #(get-in % [:function :name]) (tools/active-definitions nil))
          names-opt (mapv #(get-in % [:function :name])
                          (tools/active-definitions {:tools/enable-optional [:web_search :browser_read]
                                                     :tools/defer-optional true}))]
      (is (= (vec (sort names-default)) names-default))
      (is (= (vec (sort names-opt)) names-opt)))))
