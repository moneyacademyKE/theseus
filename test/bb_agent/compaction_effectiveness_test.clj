(ns bb-agent.compaction-effectiveness-test
  (:require [babashka.fs :as fs]
            [bb-agent.compression :as compression]
            [bb-agent.config :as config]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- with-tmp-home [f]
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-comp-eff-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(deftest extract-turn-artifacts-captures-mutated-files-and-failed-tools
  (let [turns [{:turn/index 0
                :user/input "Fix parser in src/bb_agent/parser.clj"
                :assistant/final "Tried running tests."
                :tool/requests [{:tool/name "read_file" :tool/args {:path "README.md"}}
                                {:tool/name "edit_file" :tool/args {:path "src/bb_agent/core.clj"}}
                                {:tool/name "clj_edit" :tool/args {:file "src/bb_agent/repl.clj"}}]
                :tool/results [{:tool/name "edit_file" :status :ok :output "ok"}
                               {:tool/name "shell" :status :error :error/message "bb test failed: AssertionError in parser-test"}
                               {:tool/name "shell" :status :denied :error/message "Policy denied rm -rf"}]}]
        art (compression/extract-turn-artifacts turns)]
    (is (some #(= "src/bb_agent/core.clj" %) (:files art)))
    (is (some #(= "src/bb_agent/repl.clj" %) (:files art)))
    (is (some #(= "src/bb_agent/parser.clj" %) (:files art)))
    (is (not (some #(= "README.md" %) (:files art))) "read-only read_file should not pollute modified files")
    (is (= 2 (count (:failed art))))
    (is (some #(str/includes? % "shell (error):") (:failed art)))
    (is (some #(str/includes? % "shell (denied):") (:failed art)))))

(deftest compress-session-turns-additively-preserves-files-and-failed-paths
  (with-tmp-home
    (fn [_]
      (let [turns [{:turn/index 0
                    :user/input "Refactor auth flow"
                    :assistant/final "Edited auth and hit a test failure."
                    :tool/requests [{:tool/name "write_file" :tool/args {:path "src/bb_agent/auth.clj"}}]
                    :tool/results [{:tool/name "shell" :status :error :error/message "auth_test failed: nil token"}]}
                   {:turn/index 1
                    :user/input (apply str (repeat 400 "x"))
                    :assistant/final (apply str (repeat 400 "y"))}]
            ;; Summarizer remembers only an older file and omits auth.clj + failed shell attempt
            fake-llm (fn [_]
                       (pr-str {:summary "Worked on auth"
                                :facts ["JWT verified"]
                                :decisions ["keep tokens short"]
                                :files ["src/bb_agent/old.clj"]
                                :pending ["re-run auth tests"]}))
            msgs (compression/compress-session-turns!
                  "sess-eff-1"
                  turns
                  {:tail-char-budget 820 :call-llm-fn fake-llm})
            cp (compression/load-checkpoint "sess-eff-1")
            comp-text (:content (first msgs))]
        (is (some #(= "src/bb_agent/old.clj" %) (get-in cp [:memory :files])))
        (is (some #(= "src/bb_agent/auth.clj" %) (get-in cp [:memory :files]))
            "additive merge preserves newly edited files even when summarizer returned non-empty :files")
        (is (seq (get-in cp [:memory :failed])))
        (is (str/includes? comp-text "src/bb_agent/auth.clj"))
        (is (str/includes? comp-text "Failed/Rejected:"))
        (is (str/includes? comp-text "auth_test failed"))))))

(deftest build-handoff-packet-preserves-must-items-under-tight-budget
  (let [cp {:tiers [{:from 0 :to 5 :text (apply str (repeat 300 "verbose-prose "))}]
            :memory {:facts [(apply str (repeat 200 "background-fact "))]
                     :decisions ["Use atomic EDN writes"]
                     :files ["src/bb_agent/compression.clj" "test/bb_agent/compaction_effectiveness_test.clj"]
                     :failed ["shell (error): old regex broke multiline"]
                     :pending ["Run bb certify"]}}
        pkt (compression/build-handoff-packet
             {:objective "Finish Pillar 4 compaction anti-amnesia"
              :checkpoint cp
              :max-chars 420})]
    (is (<= (:chars pkt) 420))
    (is (true? (:truncated? pkt)))
    (is (str/includes? (:text pkt) "Finish Pillar 4 compaction anti-amnesia"))
    (is (str/includes? (:text pkt) "src/bb_agent/compression.clj"))
    (is (str/includes? (:text pkt) "old regex broke multiline"))))
