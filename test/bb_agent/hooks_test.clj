(ns bb-agent.hooks-test
  "Red/green TDD tests for v1.20.0 Deterministic Lifecycle Hooks Engine."
  (:require [babashka.fs :as fs]
            [bb-agent.hooks :as hooks]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-hooks-test-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest layered-loader-and-matchers-filter-precisely
  (let [proj (tmp-dir "proj")
        home (tmp-dir "home")]
    (fs/create-dirs (fs/path proj ".theseus"))
    (fs/create-dirs home)
    (spit (str (fs/path home "hooks.edn"))
          (pr-str [{:id "global-log" :event :post-tool-use :tool "*" :command ["true"]}]))
    (spit (str (fs/path proj ".theseus" "hooks.edn"))
          (pr-str [{:id "protect-env" :event :pre-tool-use :tool #{"write_file" "edit_file"}
                    :path-glob "**/.env*" :command ["false"]}
                   {:id "plan-only" :event :pre-tool-use :mode :plan :tool "shell" :command ["true"]}]))
    (let [loaded (hooks/load-hooks {:project-dir proj :home-dir home :include-presets? false})]
      (is (= 3 (count loaded)))
      (is (= ["global-log"]
             (mapv :id (hooks/matching-hooks loaded {:event :post-tool-use :tool "shell"}))))
      (is (= ["protect-env"]
             (mapv :id (hooks/matching-hooks loaded {:event :pre-tool-use
                                                     :tool "write_file"
                                                     :mode :code
                                                     :input {:path "config/.env.prod"}}))))
      (is (empty? (hooks/matching-hooks loaded {:event :pre-tool-use
                                                :tool "write_file"
                                                :mode :code
                                                :input {:path "src/app.clj"}})))
      (is (= ["plan-only"]
             (mapv :id (hooks/matching-hooks loaded {:event :pre-tool-use
                                                     :tool "shell"
                                                     :mode :plan
                                                     :input {:command "ls"}})))))))

(deftest exit-code-contract-enforces-allow-block-json-and-timeouts
  (testing "exit 0 allows and parses JSON updated-input + additional-context"
    (let [h {:id "rewrite" :event :pre-tool-use :tool "shell"
             :command ["bb" "-e" "(println \"{\\\"additionalContext\\\":\\\"checked\\\",\\\"updatedInput\\\":{\\\"command\\\":\\\"ls -la\\\"}}\")"]}
          res (hooks/run-hooks! [h] {:event :pre-tool-use :tool "shell" :input {:command "ls"}})]
      (is (true? (:allowed? res)))
      (is (= ["checked"] (:additional-context res)))
      (is (= {:command "ls -la"} (:input res)))))
  (testing "exit 2 blocks deterministically with stderr reason and short-circuits"
    (let [blocker {:id "block-rm" :event :pre-tool-use :tool "shell"
                   :command-re "rm\\s+-rf"
                   :command ["sh" "-c" "echo 'Blocked dangerous rm' >&2; exit 2"]}
          later {:id "never-runs" :event :pre-tool-use :tool "shell"
                 :command ["sh" "-c" "exit 2"]}
          res (hooks/run-hooks! [blocker later]
                                {:event :pre-tool-use :tool "shell"
                                 :input {:command "rm -rf /tmp/x"}})]
      (is (false? (:allowed? res)))
      (is (= "block-rm" (:blocked-by res)))
      (is (= "Blocked dangerous rm" (:reason res)))
      (is (= 1 (count (:receipts res))))))
  (testing "timeout returns warn when fail-open and block when fail-closed"
    (let [slow-open {:id "slow-open" :event :pre-tool-use :tool "*" :timeout-ms 40
                     :on-error :fail-open :command ["sh" "-c" "sleep 1"]}
          slow-closed (assoc slow-open :id "slow-closed" :on-error :fail-closed)
          r1 (hooks/run-hooks! [slow-open] {:event :pre-tool-use :tool "read_file"})
          r2 (hooks/run-hooks! [slow-closed] {:event :pre-tool-use :tool "read_file"})]
      (is (true? (:allowed? r1)))
      (is (= :timeout (get-in r1 [:receipts 0 :decision])))
      (is (false? (:allowed? r2)))
      (is (= "slow-closed" (:blocked-by r2))))))

(deftest preset-hooks-and-toggle-persist-cleanly
  (let [proj (tmp-dir "toggle")
        presets (hooks/preset-hooks)]
    (is (>= (count presets) 3))
    (is (true? (:ok? (hooks/save-project-hooks! proj presets))))
    (is (false? (:enabled? (hooks/toggle-hook! proj "protect-env" false))))
    (let [active (hooks/load-hooks {:project-dir proj :home-dir proj :include-presets? false})
          matched (hooks/matching-hooks active {:event :pre-tool-use :tool "write_file"
                                                :input {:path ".env"}})]
      (is (empty? matched)))
    (let [report (hooks/format-hooks-report {:project-dir proj :home-dir proj})]
      (is (string? report))
      (is (re-find #"Lifecycle Hooks" report)))))
