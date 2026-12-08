(ns bb-agent.v1101-brainfile-disciplines-test
  "Red/green TDD for v1.101.0 (ADR 0117): P0 + P1 researched harness brainfile
   disciplines — brain_verify anchor gate, live compaction retention probe,
   phantom-tool sticky-swap, ralph-loop criteria gate, Wilson skill trust &
   quarantine, in-place schedule update, and typed subagent role presets."
  (:require [babashka.fs :as fs]
            [bb-agent.beads :as beads]
            [bb-agent.brain-verify :as bv]
            [bb-agent.compression :as compression]
            [bb-agent.config :as config]
            [bb-agent.schedule :as schedule]
            [bb-agent.skill :as skill]
            [bb-agent.skill-trust :as st]
            [bb-agent.subagent :as subagent]
            [bb-agent.tool.file :as tf]
            [bb-agent.truncation :as trunc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest brain-verify-blocks-anchor-stripping-on-brain-writes
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1101-bv-"}))
        bdir (fs/path tmp "brain")
        kdir (fs/path bdir "knowledge")
        soul (str (fs/path bdir "00-soul.md"))
        kpage (str (fs/path kdir "ops.md"))
        regular (str (fs/path tmp "notes.md"))]
    (try
      (fs/create-dirs kdir)
      (spit soul "# Eileen\n\nIdentity body.\n")
      (spit kpage "# Ops\n\nOwns: operational checks.\n")
      (with-redefs [config/home (constantly tmp)]
        (testing "pure verifier rejects stripped H1 or Owns: under brain/"
          (is (false? (:ok? (bv/check-brain-write soul "No heading here"))))
          (is (true? (:ok? (bv/check-brain-write soul "# Eileen\n\nUpdated body.\n"))))
          (is (false? (:ok? (bv/check-brain-write kpage "# Ops\n\nDropped owns header.\n"))))
          (is (true? (:ok? (bv/check-brain-write kpage "# Ops\n\nOwns: still owned.\n"))))
          (is (true? (:ok? (bv/check-brain-write regular "plain file without heading")))))
        (testing "live write_file enforces brain_verify gate"
          (let [bad ((get tf/handlers "write_file") {:path kpage :content "# Ops\n\nNo owns line"})
                ok ((get tf/handlers "write_file") {:path kpage :content "# Ops\n\nOwns: updated ops\n"})]
            (is (= :error (:status bad)))
            (is (str/includes? (:error/message bad) "Owns:"))
            (is (= :ok (:status ok))))))
      (finally (fs/delete-tree tmp)))))

(deftest compression-live-retention-probe-recovers-dropped-anchors
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1101-comp-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (let [turns [{:turn/index 0 :user/input "Edit src/bb_agent/core.clj" :assistant/final "Updated src/bb_agent/core.clj and decided to keep zero deps"}
                     {:turn/index 1 :user/input "Now check test/bb_agent/core_test.clj" :assistant/final "All tests pass"}
                     {:turn/index 2 :user/input "Recent tail turn" :assistant/final (apply str (repeat 200 "tail "))}]
              ;; First compaction records a file + decision
              _ (compression/compress-session-turns!
                 "s-ret" (subvec turns 0 2)
                 {:tail-char-budget 50
                  :call-llm-fn (fn [_] (pr-str {:summary "t0" :files ["src/bb_agent/core.clj"] :decisions ["zero deps"] :facts [] :pending []}))})
              ;; Second compaction returns an amnesiac summary that drops the prior file & decision
              msgs (compression/compress-session-turns!
                    "s-ret" turns
                    {:tail-char-budget 100
                     :call-llm-fn (fn [_] (pr-str {:summary "t1" :files [] :decisions [] :facts [] :pending []}))})
              sys-msg (:content (first msgs))]
          (is (str/includes? sys-msg "src/bb_agent/core.clj") "dropped file anchor must be preserved")
          (is (str/includes? sys-msg "zero deps") "dropped decision anchor must be preserved")))
      (finally (fs/delete-tree tmp)))))

(deftest phantom-tool-signal-detects-xml-and-fake-stop-tools
  (testing "detects text-shaped <function_calls> / <invoke> blocks"
    (is (some? (trunc/phantom-tool-signal "<function_calls><invoke name=\"bash\"/></function_calls>" [] #{"shell"})))
    (is (nil? (trunc/phantom-tool-signal "Normal prose answer explaining XML." [] #{"shell"}))))
  (testing "detects hallucinated stop-tool names not in known-names"
    (is (some? (trunc/phantom-tool-signal "" [{:tool/name "STOP-LOOP-FINAL"}] #{"shell" "read_file"})))
    (is (some? (trunc/phantom-tool-signal "" [{:tool/name "done"}] #{"shell" "read_file"})))
    (is (some? (trunc/phantom-tool-signal "" [{:tool/name "halt-logging"}] #{"shell" "read_file"})))
    (is (nil? (trunc/phantom-tool-signal "" [{:tool/name "shell"}] #{"shell" "read_file"})))))

(deftest ralph-loop-criteria-gate-downgrades-unverified-and-enforces-strict
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1101-ralph-"}))]
    (try
      (let [b1 (beads/add-bead! tmp {:title "Ship parser" :acceptance-criteria ["bb test passes"]})
            b2 (beads/add-bead! tmp {:title "Ship linter" :acceptance-criteria ["bb lint 0/0"]})
            b3 (beads/add-bead! tmp {:title "Strict bead" :acceptance-criteria ["must verify"]})
            c1 (beads/close-bead! tmp (:id b1))
            c2 (beads/close-bead! tmp (:id b2) {:cmd "bb lint" :exit 0})]
        (is (= :uncertain (:verification/status c1)) "silence is not proof: missing witness downgrades to :uncertain")
        (is (= :verified (:verification/status c2)) "witnessed completion is :verified")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"acceptance criteria"
                              (beads/close-bead! tmp (:id b3) nil {:criteria-policy :strict}))))
      (finally (fs/delete-tree tmp)))))

(deftest wilson-skill-trust-tiers-and-quarantine
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1101-trust-"}))]
    (try
      (testing "95% Wilson lower bound matches OpenCrabs reference math"
        (let [w5 (st/wilson-lower-bound 5 5)
              w10 (st/wilson-lower-bound 10 10)]
          (is (< 0.56 w5 0.57) (str "5/5 Wilson should be ~0.5655, got " w5))
          (is (< 0.72 w10 0.73) (str "10/10 Wilson should be ~0.7225, got " w10)))
        (is (= :new (st/classify-tier 3 3)))
        (is (= :provisional (st/classify-tier 5 5)))
        (is (= :trusted (st/classify-tier 10 10)))
        (is (= :low (st/classify-tier 1 6))))
      (testing "outcome ledger persists and computes trust report"
        (with-redefs [config/home (constantly tmp)]
          (dotimes [_ 10] (st/record-outcome! "deploy" true "ok"))
          (let [rep (st/trust-report)]
            (is (= :trusted (get-in rep ["deploy" :tier]))))))
      (testing "skill/parse-skill preserves trust: quarantined"
        (let [sk (skill/parse-skill "---\nname: ext-skill\ndescription: imported\ntrust: quarantined\n---\nbody")]
          (is (= :quarantined (:trust sk)))
          (is (true? (st/quarantined? sk)))))
      (finally (fs/delete-tree tmp)))))

(deftest schedule-update-in-place-and-subagent-role-presets
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1101-sched-sub-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (testing "schedule/update-schedule! modifies fields in place preserving ID"
          (schedule/add-schedule! "hourly-check" "old prompt" "0 * * * *")
          (let [updated (schedule/update-schedule! "hourly-check"
                                                   {:schedule/prompt "new prompt"
                                                    :schedule/cron "*/30 * * * *"
                                                    :schedule/enabled? false})
                loaded (first (filter #(= "hourly-check" (:schedule/id %)) (schedule/load-schedules)))]
            (is (= "hourly-check" (:schedule/id updated)))
            (is (= "new prompt" (:schedule/prompt loaded)))
            (is (= "*/30 * * * *" (:schedule/cron loaded)))
            (is (false? (:schedule/enabled? loaded)))
            (is (nil? (schedule/update-schedule! "nonexistent" {:schedule/prompt "x"})))))
        (testing "subagent role presets enforce least-privilege :mode :plan for read-only roles"
          (let [captured-cfg (atom nil)
                captured-prompt (atom nil)
                res (subagent/run-subagent!
                     {:prompt "Audit auth.clj" :role "reviewer"}
                     {:cwd tmp
                      :subagent/runner (fn [c p]
                                         (reset! captured-cfg c)
                                         (reset! captured-prompt p)
                                         {:assistant/final "LGTM"})})]
            (is (= :ok (:status res)))
            (is (= :plan (:mode @captured-cfg)) "reviewer preset must force read-only :mode :plan")
            (is (str/includes? @captured-prompt "reviewer")))))
      (finally (fs/delete-tree tmp)))))
