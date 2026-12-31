(ns bb-agent.blood-unison-policies-test
  "Parity, content-addressed hash receipt, graceful fallback, and warm latency
  tests for `bb-agent.blood-unison-policies`."
  (:require [bb-agent.blood-unison-policies :as bup]
            [bb-agent.blood-unison-repl :as ur]
            [bb-agent.context-budget :as cb]
            [bb-agent.flow-orb :as orb]
            [bb-agent.test-support :refer [live]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures
  :each
  (fn [f]
    (try
      (f)
      (finally
        (bup/close-all!)))))

(defn- hex64? [s]
  (boolean (and (string? s) (re-matches #"[0-9a-f]{64}" s))))

(deftest policy-hashes-deterministic-test
  (live (ur/available?)
    (testing "both .bu modules load cleanly and return non-blank 64-hex content-addressed hashes"
      (let [h1 (bup/policy-hashes)]
        (is (true? (:ok? h1)) (str "policy-hashes failed: " (pr-str h1)))
        (is (= :bloodunison (:engine h1)))
        (is (hex64? (get-in h1 [:hashes :flow-orb])))
        (is (hex64? (get-in h1 [:hashes :context-budget])))
        (doseq [[mod-k mod-info] (:modules h1)
                [def-k digest] (:defs mod-info)]
          (is (hex64? digest) (str "expected 64-hex hash for " mod-k "/" def-k)))
        (testing "hashes are deterministic across close! + reload"
          (bup/close!)
          (let [h2 (bup/policy-hashes)]
            (is (true? (:ok? h2)))
            (is (= (:hashes h1) (:hashes h2)))
            (is (= (get-in h1 [:modules :flow-orb :defs])
                   (get-in h2 [:modules :flow-orb :defs])))
            (is (= (get-in h1 [:modules :context-budget :defs])
                   (get-in h2 [:modules :context-budget :defs])))))))))

(deftest flow-orb-full-parity-test
  (live (ur/available?)
    (testing "100% parity across all mapped tools in bb-agent.flow-orb"
      (let [tools (sort (orb/mapped-tools))]
        (is (pos? (count tools)))
        (doseq [t tools]
          (is (= (orb/phase-of t) (bup/tool-phase t))
              (str "tool-phase mismatch for " t))
          (is (= (orb/phase-of t) (bup/orb-phase t :running))
              (str "orb-phase running mismatch for " t))
          (is (= (orb/row-glyph t :running) (bup/row-glyph t :running))
              (str "row-glyph running mismatch for " t))
          (is (= (orb/row-glyph t :ok) (bup/row-glyph t :ok))
              (str "row-glyph ok mismatch for " t))
          (is (= (orb/row-glyph t :failed) (bup/row-glyph t :failed))
              (str "row-glyph failed mismatch for " t))
          (is (= (orb/reaction-glyph t :running) (bup/reaction-glyph t :running))
              (str "reaction-glyph running mismatch for " t)))))
    (testing "unmapped tools, terminal states, and tripped override"
      (is (nil? (bup/tool-phase "unregistered_tool_xyz")))
      (is (= :working (bup/orb-phase "unregistered_tool_xyz" :running)))
      (is (= :idle (bup/orb-phase nil :running)))
      (is (= :idle (bup/orb-phase "" :running)))
      (is (= :idle (bup/orb-phase "read_file" :idle)))
      (is (= :listening (bup/orb-phase "read_file" :listening)))
      (is (= :tripped (bup/orb-phase "read_file" :tripped)))
      (is (= :tripped (bup/orb-phase "read_file" :failed)))
      (is (= :tripped (bup/orb-phase "read_file" :settled-fail)))
      (is (= :tripped (bup/orb-phase "read_file" :running {:tripped? true})))
      (is (= (orb/reaction-glyph "read_file" :settled-ok)
             (bup/reaction-glyph "read_file" :settled-ok)))
      (is (= (orb/reaction-glyph "read_file" :settled-fail)
             (bup/reaction-glyph "read_file" :settled-fail)))
      (is (= (orb/reaction-glyph "generate_image" :running)
             (bup/reaction-glyph "generate_image" :running))))))

(deftest context-budget-full-parity-test
  (live (ur/available?)
    (testing "100% parity on rot-health-score across normal, warning, critical, and rounding boundaries"
      (let [cases [{:total-tokens 0      :window-tokens 200000 :turns 0}
                   {:total-tokens 50000  :window-tokens 200000 :turns 5}
                   {:total-tokens 70000  :window-tokens 200000 :turns 10}
                   {:total-tokens 100000 :window-tokens 200000 :turns 12}
                   {:total-tokens 100000 :window-tokens 200000 :turns 13}
                   {:total-tokens 100000 :window-tokens 200000 :turns 14}
                   {:total-tokens 100000 :window-tokens 200000 :turns 20}
                   {:total-tokens 150000 :window-tokens 200000 :turns 25}
                   {:total-tokens 170000 :window-tokens 200000 :turns 35}
                   {:total-tokens 180000 :window-tokens 200000 :turns 40}
                   {:total-tokens 200000 :window-tokens 200000 :turns 60}
                   {:total-tokens 250000 :window-tokens 200000 :turns 90}
                   {:total-tokens 33333  :window-tokens 128000 :turns 17}
                   {:total-tokens 99999  :window-tokens 128000 :turns 33}]]
        (doseq [m cases]
          (let [expected (cb/rot-health-score m)
                actual (bup/budget-status m)]
            (is (= :bloodunison (:engine actual)))
            (is (= (:score expected) (:score actual))
                (str "score mismatch for " (pr-str m)))
            (is (= (:band expected) (:band actual))
                (str "band mismatch for " (pr-str m)))
            (is (= (case (:band expected)
                     :healthy :ok
                     :warning :warn
                     :critical)
                   (:status actual)))
            (is (== (:utilization expected) (:utilization actual)))
            (is (= (max 0 (- (:window-tokens m) (:total-tokens m)))
                   (:remaining-tokens actual)))))))
    (testing "100% parity on 7-slot evaluate-budget against account-slots + rot-health-score"
      (let [slot-map {:system "Theseus core system prompt with stable instructions."
                      :rules "Zero new deps; keep files cohesive."
                      :tools "read_file write_file edit_file shell repl_eval plan"
                      :repo-map "src/bb_agent/flow_orb.clj src/bb_agent/context_budget.clj"
                      :memory "Episodic memory notes from prior turns."
                      :history (repeat 20 "user: check status / assistant: all green")
                      :scratchpad "working notes"}
            opts {:window-tokens 1000 :turns 22}
            acct (cb/account-slots slot-map {:window-tokens 1000})
            rot (cb/rot-health-score {:total-tokens (:total-tokens acct)
                                      :window-tokens (:window-tokens acct)
                                      :turns 22})
            actual (bup/evaluate-budget slot-map opts)]
        (is (= :bloodunison (:engine actual)))
        (is (= (:total-tokens acct) (:total-tokens actual)))
        (is (= (:prefix-tokens acct) (:prefix-tokens actual)))
        (is (= (- (:total-tokens acct) (:prefix-tokens acct)) (:dynamic-tokens actual)))
        (is (= (:window-tokens acct) (:window-tokens actual)))
        (is (= (max 0 (- (:window-tokens acct) (:total-tokens acct)))
               (:remaining-tokens actual)))
        (is (== (:utilization acct) (:utilization actual)))
        (is (= (:score rot) (:score actual)))
        (is (= (:band rot) (:band actual)))))))

(deftest graceful-babashka-fallback-test
  (testing "missing bloodunison binary falls back transparently to Babashka implementations"
    (let [missing-opts {:bin "/nonexistent/bloodunison-not-installed"}
          h (bup/policy-hashes missing-opts)]
      (is (false? (:ok? h)))
      (is (= :babashka-fallback (:engine h)))
      (is (empty? (:hashes h)))
      (is (= (orb/phase-of "read_file") (bup/tool-phase "read_file" missing-opts)))
      (is (= :searching (bup/orb-phase "read_file" :running missing-opts)))
      (is (= :tripped (bup/orb-phase "read_file" :running (assoc missing-opts :tripped? true))))
      (is (= (orb/row-glyph "write_file" :running)
             (bup/row-glyph "write_file" :running missing-opts)))
      (is (= (orb/reaction-glyph "generate_image" :running)
             (bup/reaction-glyph "generate_image" :running missing-opts)))
      (let [m {:total-tokens 160000 :window-tokens 200000 :turns 35}
            expected (cb/rot-health-score m)
            actual (bup/budget-status m missing-opts)]
        (is (= :babashka-fallback (:engine actual)))
        (is (= (:score expected) (:score actual)))
        (is (= (:band expected) (:band actual))))
      (let [slots {:system "sys" :rules "rules" :tools "tools" :repo-map "repo"
                   :memory "mem" :history "hist" :scratchpad "scratch"}
            acct (cb/account-slots slots {:window-tokens 500})
            actual (bup/evaluate-budget slots (assoc missing-opts :window-tokens 500 :turns 15))]
        (is (= :babashka-fallback (:engine actual)))
        (is (= (:total-tokens acct) (:total-tokens actual)))
        (is (= (:prefix-tokens acct) (:prefix-tokens actual)))))))

(deftest warm-persistent-latency-test
  (live (ur/available?)
    (testing "50 warm calls over the persistent --json session complete rapidly"
      ;; Warm up session + load modules once
      (let [h (bup/policy-hashes)]
        (is (true? (:ok? h))))
      (let [n 50
            timings-ms
            (vec
             (for [i (range n)]
               (let [t0 (System/nanoTime)
                     _ (if (even? i)
                         (bup/orb-phase "read_file" :running)
                         (bup/budget-status {:total-tokens (* 2000 i)
                                             :window-tokens 200000
                                             :turns i}))
                     t1 (System/nanoTime)]
                 (/ (double (- t1 t0)) 1000000.0))))
            sorted (vec (sort timings-ms))
            median-ms (nth sorted (quot n 2))
            p95-ms (nth sorted (int (* 0.95 (dec n))))
            min-ms (first sorted)
            max-ms (last sorted)]
        (println (format "[blood_unison_policies] warm latency (%d calls): median=%.3fms p95=%.3fms min=%.3fms max=%.3fms"
                         n median-ms p95-ms min-ms max-ms))
        (is (< median-ms 100.0)
            (str "expected warm persistent median latency < 100ms, got " median-ms "ms"))))))
