(ns bb-agent.component-wiring-test
  "Red/green TDD suite for all 6 component wiring fixes:
   1. :plan read-only mode fencing + archetype :mode propagation in subagent.clj
   2. clj_edit mutating ops guarded by direction rules, checkpoints, and anti-slop
   3. repl_eval output scrubbed by Secret Firewall (:value/:stdout/:stderr)
   4. Global runtime atoms use defonce so live nREPL reloads preserve state
   5. enrich-turn-context supports :skip-telemetry? to avoid double telemetry in core.clj
   6. Unified :mode / :mode/active resolution across modes.clj and autonomy_wiring.clj"
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.cli :as cli]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.modes :as modes]
            [bb-agent.subagent :as sub]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest plan-mode-enforces-read-only-fencing-test
  (testing ":plan resolves to a read-only mode and blocks mutating tools"
    (let [spec (modes/resolve-mode :plan)]
      (is (true? (:read-only? spec)))
      (is (not= :code (:id spec)))
      (is (false? (modes/tool-allowed? :plan "write_file")))
      (is (false? (modes/tool-allowed? :plan "edit_file")))
      (is (false? (modes/tool-allowed? :plan "clj_edit")))
      (is (false? (modes/tool-allowed? :plan "shell")))
      (is (true? (modes/tool-allowed? :plan "read_file")))))

  (testing "pre-tool-gate blocks write_file under :mode :plan and :mode/active :review"
    (let [g1 (aw/pre-tool-gate {:tool/name "write_file" :tool/args {:path "a.clj" :content "x"}}
                               {:mode :plan :hooks/enabled? false})
          g2 (aw/pre-tool-gate {:tool/name "shell" :tool/args {:cmd "ls"}}
                               {:mode/active :review :hooks/enabled? false})]
      (is (true? (:blocked? g1)))
      (is (= :mode-fence (:source g1)))
      (is (true? (:blocked? g2)))
      (is (= :mode-fence (:source g2))))))

(deftest subagent-propagates-rw-archetype-mode-test
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-sub-mode-"}))
        seen (atom nil)]
    (try
      (with-redefs [config/home (constantly tmp)]
        (let [res (sub/run-subagent!
                   {:prompt "Isolate race" :role "scientific-debugger"}
                   {:cwd tmp
                    :subagent/runner (fn [child-cfg _prompt]
                                       (reset! seen child-cfg)
                                       {:assistant/final "ok" :turn/ok true})})]
          (is (= :ok (:status res)))
          (is (= :debug (:mode @seen)))))
      (finally
        (fs/delete-tree tmp)))))

(deftest clj-edit-mutating-ops-wired-into-autonomy-guards-test
  (testing "post-tool-pipeline runs anti-slop advisory on mutating clj_edit, skips list_forms"
    (let [mut-res (aw/post-tool-pipeline
                   {:tool/name "clj_edit"
                    :tool/args {:path "src/foo.clj"
                                :op "replace_form"
                                :symbol "foo"
                                :form "(defn foo []\n  (identity 1)\n  (identity 1)\n)"}}
                   {:status :ok :tool/name "clj_edit"}
                   {:hooks/enabled? false :tool-breaker/enabled? false})
          ro-res (aw/post-tool-pipeline
                  {:tool/name "clj_edit"
                   :tool/args {:path "src/foo.clj" :op "list_forms"}}
                  {:status :ok :tool/name "clj_edit"}
                  {:hooks/enabled? false :tool-breaker/enabled? false})]
      (is (seq (:anti-slop/warnings mut-res)))
      (is (nil? (:anti-slop/warnings ro-res))))))

(deftest repl-eval-output-scrubbed-by-secret-firewall-test
  (let [fake-key (str "sk-" "ant-api03-1234567890abcdefghijklmnopqrstuvwxyz1234567890")
        res (aw/post-tool-pipeline
             {:tool/name "repl_eval" :tool/args {:code "(env)"}}
             {:status :ok :tool/name "repl_eval"
              :value (str "{:key \"" fake-key "\"}")
              :stdout (str "token=" fake-key)}
             {:hooks/enabled? false :tool-breaker/enabled? false})]
    (is (not (str/includes? (str (:value res)) fake-key)))
    (is (not (str/includes? (str (:stdout res)) fake-key)))
    (is (pos? (long (or (:security/redacted-secrets res) 0))))))

(deftest global-runtime-atoms-use-defonce-test
  (testing "hot-reloadable namespaces declare stateful atoms with defonce, not def"
    (let [targets [["src/bb_agent/repl_session.clj" "managed-servers"]
                   ["src/bb_agent/repl_session.clj" "nrepl-sessions"]
                   ["src/bb_agent/tool/file_io.clj" "fully-read-paths"]
                   ["src/bb_agent/tool/file_io.clj" "read-line-ranges"]
                   ["src/bb_agent/tool/file_search_cache.clj" "search-text-cache"]
                   ["src/bb_agent/telegram_intake.clj" "active-turn-cancels"]
                   ["src/bb_agent/core.clj" "sticky-fallbacks"]
                   ["src/bb_agent/provider.clj" "connect-clients"]
                   ["src/bb_agent/telegram_lifecycle.clj" "last-poll-error"]
                   ["src/bb_agent/datalog.clj" "cache"]]]
      (doseq [[path sym] targets]
        (let [src (slurp path)
              pat (re-pattern (str "\\(defonce\\s+(\\^:private\\s+)?" sym "\\b"))]
          (is (some? (re-find pat src))
              (str path " should define " sym " with defonce")))))))

(deftest enrich-turn-context-skip-telemetry-and-unified-mode-keys-test
  (testing "enrich-turn-context 4-arity skips redundant telemetry when :skip-telemetry? true"
    (let [e (aw/enrich-turn-context {:mode :code :hooks/enabled? false} "hi" [] {:skip-telemetry? true})]
      (is (nil? (:telemetry e)))))

  (testing "apply-mode-to-cfg reads :mode and sets both :mode and :mode/active"
    (let [applied (modes/apply-mode-to-cfg {:mode :review :model "anthropic/claude-sonnet-4"} "audit")]
      (is (= :review (:mode applied)))
      (is (= :review (:mode/active applied))))))

(deftest cli-agent-cwd-default-and-stale-metadata-guard-test
  (testing "cli/resolve-agent-cwd defaults to user.dir when absent and preserves explicit :cwd"
    (is (= (System/getProperty "user.dir") (:cwd (cli/resolve-agent-cwd {}))))
    (is (= "/tmp/explicit" (:cwd (cli/resolve-agent-cwd {:cwd "/tmp/explicit"})))))

  (testing "core/resolve-turn-cwd ignores deleted metadata :cwd and prefers explicit cfg :cwd"
    (let [live-dir (System/getProperty "user.dir")
          dead-dir "/tmp/definitely-does-not-exist-theseus-cwd-xyz"]
      (is (= live-dir (core/resolve-turn-cwd {:cwd live-dir} {:cwd dead-dir})))
      (is (nil? (core/resolve-turn-cwd {} {:cwd dead-dir})))
      (is (= live-dir (core/resolve-turn-cwd {} {:cwd live-dir}))))))
