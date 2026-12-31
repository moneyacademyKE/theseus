(ns bb-agent.blood-unison-progress-test
  "Parity, content-addressed hash receipt, graceful fallback, and warm latency
  tests for `bb-agent.blood-unison-progress`."
  (:require [bb-agent.blood-unison-progress :as buprog]
            [bb-agent.blood-unison-repl :as ur]
            [bb-agent.compression-budget :as comp]
            [bb-agent.progress-guard :as pg]
            [bb-agent.test-support :as sup]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures
  :each
  (fn [f]
    (try
      (f)
      (finally
        (buprog/close-all!)))))

(defn- hex64? [s]
  (boolean (and (string? s) (re-matches #"[0-9a-f]{64}" s))))

(deftest policy-hashes-deterministic-test
  (sup/live (ur/available?)
    (testing "both .bu modules load cleanly and return 64-hex content-addressed hashes"
      (let [h1 (buprog/policy-hashes)]
        (is (true? (:ok? h1)) (str "policy-hashes failed: " (pr-str h1)))
        (is (= :bloodunison (:engine h1)))
        (is (hex64? (get-in h1 [:hashes :progress-guard])))
        (is (hex64? (get-in h1 [:hashes :compression-budget])))
        (doseq [[mod-k mod-info] (:modules h1)
                [def-k digest] (:defs mod-info)]
          (is (hex64? digest) (str "expected 64-hex hash for " mod-k "/" def-k)))
        (testing "hashes are deterministic across close! + reload"
          (buprog/close!)
          (let [h2 (buprog/policy-hashes)]
            (is (true? (:ok? h2)))
            (is (= (:hashes h1) (:hashes h2)))
            (is (= (get-in h1 [:modules :progress-guard :defs])
                   (get-in h2 [:modules :progress-guard :defs])))
            (is (= (get-in h1 [:modules :compression-budget :defs])
                   (get-in h2 [:modules :compression-budget :defs])))))))))

(deftest progress-guard-classification-and-thrash-parity-test
  (sup/live (ur/available?)
    (testing "tool classification flags match progress_guard.clj"
      (let [c-edit (buprog/classify-tool "edit_file")
            c-clj (buprog/classify-tool "clj_edit")
            c-repl (buprog/classify-tool "repl_eval")
            c-deliv (buprog/classify-tool "telegram_send_file")
            c-read (buprog/classify-tool "read_file")]
        (is (= :bloodunison (:engine c-edit)))
        (is (= {:edit? true :syntax? false :delivery? false} (dissoc c-edit :engine)))
        (is (= {:edit? true :syntax? true :delivery? false} (dissoc c-clj :engine)))
        (is (= {:edit? false :syntax? true :delivery? false} (dissoc c-repl :engine)))
        (is (= {:edit? false :syntax? false :delivery? true} (dissoc c-deliv :engine)))
        (is (= {:edit? false :syntax? false :delivery? false} (dissoc c-read :engine)))))
    (testing "error-thrashing? exact rational boundaries"
      (is (false? (buprog/error-thrashing? {:syntax-streak 4 :err-n 5 :outcome-count 10})))
      (is (true? (buprog/error-thrashing? {:syntax-streak 5 :err-n 0 :outcome-count 0})))
      (is (true? (buprog/error-thrashing? {:syntax-streak 0 :err-n 6 :outcome-count 10})))
      (is (false? (buprog/error-thrashing? {:syntax-streak 0 :err-n 6 :outcome-count 9}))))))

(defn- assert-observe-parity!
  [label tracker reqs results round-opts]
  (let [expected (pg/observe-round tracker reqs results round-opts)
        actual (buprog/observe-round tracker reqs results round-opts)]
    (is (= :bloodunison (:engine actual)) (str label ": expected :bloodunison engine"))
    (is (= expected (dissoc actual :engine)) (str label ": observe-round parity mismatch"))
    actual))

(deftest progress-guard-observe-round-full-parity-test
  (sup/live (ur/available?)
    (let [t0 1000000
          base (pg/new-tracker t0)]
      (testing "normal ok round"
        (let [r (assert-observe-parity!
                 "normal-ok" base
                 [{:tool/name "read_file" :tool/args {:path "src/a.clj"}}]
                 [{:tool/name "read_file" :status :ok}]
                 {:now-ms (+ t0 1000)})]
          (is (= :ok (:verdict r)))
          (is (nil? (:reason r)))))

      (testing "repeated error signature nudge (3) and synthesize (5)"
        (let [req [{:tool/name "shell" :tool/args {:cmd "bb test"}}]
              res [{:tool/name "shell" :status :error :error/message "exit 1 at foo.clj:42"}]
              r3 (assert-observe-parity!
                  "rep-err-nudge"
                  (assoc base :err-sig (pg/error-signature "shell" "exit 1 at foo.clj:99")
                         :err-sig-streak 2)
                  req res {:now-ms (+ t0 5000)})
              r5 (assert-observe-parity!
                  "rep-err-stop"
                  (assoc (:tracker r3) :err-sig-streak 4)
                  req res {:now-ms (+ t0 9000)})]
          (is (= :nudge (:verdict r3)))
          (is (= :repeated-error-signature (:reason r3)))
          (is (= :synthesize (:verdict r5)))
          (is (= :repeated-error-signature (:reason r5)))))

      (testing "stagnant clock warning (5 min) and halt (8 min)"
        (let [req [{:tool/name "read_file" :tool/args {:path "README.md"}}]
              res [{:tool/name "read_file" :status :ok}]
              r-warn (assert-observe-parity!
                      "stagnant-warn" base req res
                      {:now-ms (+ t0 (* 5 60 1000))})
              r-stop (assert-observe-parity!
                      "stagnant-stop" (:tracker r-warn) req res
                      {:now-ms (+ t0 (* 8 60 1000))})]
          (is (= :nudge (:verdict r-warn)))
          (is (= :stagnant-clock (:reason r-warn)))
          (is (= :synthesize (:verdict r-stop)))
          (is (= :stagnant-clock (:reason r-stop)))))

      (testing "same-file edit churn nudge (6) and synthesize (10)"
        (let [req [{:tool/name "edit_file" :tool/args {:path "src/hot.clj"}}]
              res [{:tool/name "edit_file" :status :ok}]
              r-nudge (assert-observe-parity!
                       "churn-nudge"
                       (assoc base :file-edits {"src/hot.clj" 5})
                       req res {:now-ms (+ t0 10000)})
              r-stop (assert-observe-parity!
                      "churn-stop"
                      (assoc (:tracker r-nudge) :file-edits {"src/hot.clj" 9})
                      req res {:now-ms (+ t0 12000)})]
          (is (= :nudge (:verdict r-nudge)))
          (is (= :same-file-edit-churn (:reason r-nudge)))
          (is (= :synthesize (:verdict r-stop)))
          (is (= :same-file-edit-churn (:reason r-stop)))))

      (testing "error thrash nudge then synthesize"
        (let [req [{:tool/name "clj_edit" :tool/args {:path "src/x.clj"}}]
              res [{:tool/name "clj_edit" :status :error :error/message "syntax error"}]
              r-nudge (assert-observe-parity!
                       "thrash-nudge"
                       (assoc base :syntax-err-streak 4)
                       req res {:now-ms (+ t0 15000)})
              r-stop (assert-observe-parity!
                      "thrash-stop"
                      (:tracker r-nudge)
                      req res {:now-ms (+ t0 16000)})]
          (is (= :nudge (:verdict r-nudge)))
          (is (= :error-thrash (:reason r-nudge)))
          (is (= :synthesize (:verdict r-stop)))
          (is (= :error-thrash (:reason r-stop)))))

      (testing "stagnant plan nudge (25) and synthesize (40)"
        (let [req [{:tool/name "read_file" :tool/args {:path "a.clj"}}]
              res [{:tool/name "read_file" :status :ok}]
              r-nudge (assert-observe-parity!
                       "plan-nudge"
                       (assoc base :rounds-since-plan-progress 24)
                       req res {:plan-active? true :now-ms (+ t0 1000)})
              r-stop (assert-observe-parity!
                      "plan-stop"
                      (assoc (:tracker r-nudge) :rounds-since-plan-progress 39)
                      req res {:plan-active? true :now-ms (+ t0 2000)})]
          (is (= :nudge (:verdict r-nudge)))
          (is (= :stagnant-plan (:reason r-nudge)))
          (is (= :synthesize (:verdict r-stop)))
          (is (= :stagnant-plan (:reason r-stop)))))

      (testing "round-budget cliff nudge (16/24) and synthesize (22/24)"
        (let [req [{:tool/name "read_file" :tool/args {:path "a.clj"}}]
              res [{:tool/name "read_file" :status :ok}]
              r-nudge (assert-observe-parity!
                       "budget-nudge"
                       (assoc base :rounds-total 15)
                       req res {:plan-active? false :now-ms (+ t0 1000)})
              r-stop (assert-observe-parity!
                      "budget-stop"
                      (assoc (:tracker r-nudge) :rounds-total 21)
                      req res {:plan-active? false :now-ms (+ t0 2000)})]
          (is (= :nudge (:verdict r-nudge)))
          (is (= :round-budget (:reason r-nudge)))
          (is (= :synthesize (:verdict r-stop)))
          (is (= :round-budget (:reason r-stop)))))

      (testing "one-shot pacing nudge (10 min elapsed with recent progress)"
        (let [req [{:tool/name "read_file" :tool/args {:path "a.clj"}}]
              res [{:tool/name "read_file" :status :ok}]
              now (+ t0 (* 10 60 1000))
              t-fresh (assoc base :last-progress-ms (- now 60000))
              r-pace (assert-observe-parity!
                      "pacing-nudge" t-fresh req res {:now-ms now})
              r-after (assert-observe-parity!
                       "pacing-once" (:tracker r-pace) req res {:now-ms (+ now 1000)})]
          (is (= :nudge (:verdict r-pace)))
          (is (= :pacing-nudge (:reason r-pace)))
          (is (= :ok (:verdict r-after))))))))

(deftest compression-budget-full-parity-test
  (sup/live (ur/available?)
    (testing "model-context-tokens across all model families and edge cases"
      (doseq [m ["gemini-2.5-pro" "GEMINI-4-ULTRA" "gpt-6-preview" "grok-4"
                 "claude-3.5-sonnet" "combo/fast" "opencrabs-v2"
                 "infered/auto" "gpt-5" "gpt-4.1-mini" "gpt-4o" "o3-mini" "o4-mini"
                 "glm-5" "kimi-k2" "minimax-m1" "muse-spark"
                 "deepseek-r1" "qwen-2.5" "llama-3.3-70b"
                 "unknown-custom-model" "" nil]]
        (is (= (comp/model-context-tokens m)
               (buprog/model-context-tokens m))
            (str "model-context-tokens mismatch for " (pr-str m)))))

    (testing "bounded-output-tokens across caps, floors, and nil defaults"
      (doseq [[m req] [["gemini-2.5-pro" 80000]
                       ["claude-3.5-sonnet" 4096]
                       ["claude-3.5-sonnet" nil]
                       ["deepseek-v3" 100]
                       ["unknown" 10000]
                       ["unknown" 256]]]
        (is (= (comp/bounded-output-tokens m req)
               (buprog/bounded-output-tokens m req))
            (str "bounded-output-tokens mismatch for " (pr-str [m req])))))

    (testing "calibrate-token-report across nil, floor, under-report, over-report, and credible"
      (doseq [[rep est] [[nil 1200]
                         [5 1200]
                         [9 50]
                         [10 50]
                         [99 500]
                         [100 500]
                         [199 1000]
                         [200 1000]
                         [10001 1000]
                         [10000 1000]
                         [40001 10000]
                         [40000 10000]
                         [15000 12000]
                         [0 0]]]
        (is (= (comp/calibrate-token-report rep est)
               (buprog/calibrate-token-report rep est))
            (str "calibrate-token-report mismatch for " (pr-str [rep est])))))

    (testing "history-budget-chars and estimate-tokens parity"
      (doseq [[cfg ov] [[{:model "claude-3.5-sonnet"} 0]
                        [{:model "claude-3.5-sonnet"} 12000]
                        [{:model "claude-3.5-sonnet"} 95000]
                        [{:model "unknown-small"} 28000]
                        [{:model "claude-3.5-sonnet" :history-budget-chars 42000} 99999]]]
        (is (= (comp/history-budget-chars cfg ov)
               (buprog/history-budget-chars cfg ov))
            (str "history-budget-chars mismatch for " (pr-str [cfg ov]))))
      (let [msgs [{:role :user :content "hello"}
                  {:role :assistant :content "world!"}
                  {:role :tool :content "output" :tool/results [{:status :ok :output "1234567"}]}]]
        (is (= (comp/estimate-tokens msgs) (buprog/estimate-tokens msgs)))
        (is (= 0 (buprog/estimate-tokens [])))
        (is (= 1 (buprog/estimate-tokens 1)))
        (is (= 1 (buprog/estimate-tokens 4)))
        (is (= 2 (buprog/estimate-tokens 5)))))

    (testing "pruning boundary arithmetic and composite evaluate-compression-budget"
      (is (= 0 (buprog/prune-old-count 3 3)))
      (is (= 2 (buprog/prune-old-count 5 3)))
      (is (= 5 (buprog/prune-old-count 5 0)))
      (is (= {:engine :bloodunison :mode :drop-oldest :drop-n 3 :keep-n 0 :head-n 0 :tail-n 0}
             (buprog/emergency-trim-plan 6 100)))
      (is (= {:engine :bloodunison :mode :truncate-content :drop-n 0 :keep-n 6000 :head-n 3000 :tail-n 3000}
             (buprog/emergency-trim-plan 2 12000)))
      (is (= {:engine :bloodunison :mode :noop :drop-n 0 :keep-n 0 :head-n 0 :tail-n 0}
             (buprog/emergency-trim-plan 2 8000)))
      (is (= {:engine :bloodunison :cutoff 16 :min-idx 6 :eligible-span 10}
             (buprog/selective-prune-window 20 {:protect-recent 4 :cache-prefix-end 6})))
      (is (= {:engine :bloodunison :cutoff 16 :min-idx 0 :eligible-span 16}
             (buprog/selective-prune-window 20 {:protect-recent 4 :cache-prefix-end 6 :allow-cache-bust? true})))
      (let [ev (buprog/evaluate-compression-budget
                {:model "claude-3.5-sonnet"
                 :requested-max-tokens 50000
                 :overhead-chars 12000
                 :total-chars 100000
                 :reported-tokens 26000})]
        (is (= :bloodunison (:engine ev)))
        (is (= 200000 (:model-context-tokens ev)))
        (is (= 40000 (:bounded-output-tokens ev)))
        (is (= 84000 (:history-budget-chars ev)))
        (is (= 25000 (:estimated-tokens ev)))
        (is (= 26000 (:calibrated-tokens ev)))
        (is (true? (:over-budget? ev)))
        (is (true? (:compaction-trigger? ev)))
        (is (= 0 (:remaining-chars ev)))))))

(deftest graceful-babashka-fallback-test
  (testing "missing bloodunison binary falls back transparently to Babashka implementations"
    (let [missing {:bin "/nonexistent/bloodunison-not-installed"}
          h (buprog/policy-hashes missing)]
      (is (false? (:ok? h)))
      (is (= :babashka-fallback (:engine h)))
      (is (empty? (:hashes h)))
      (is (= {:engine :babashka-fallback :edit? true :syntax? true :delivery? false}
             (buprog/classify-tool "clj_edit" missing)))
      (is (true? (buprog/error-thrashing? {:syntax-streak 5} missing)))
      (let [t0 1000000
            tr (assoc (pg/new-tracker t0) :rounds-total 15)
            req [{:tool/name "read_file" :tool/args {:path "a.clj"}}]
            res [{:tool/name "read_file" :status :ok}]
            expected (pg/observe-round tr req res {:plan-active? false :now-ms (+ t0 1000)})
            actual (buprog/observe-round tr req res (assoc missing :plan-active? false :now-ms (+ t0 1000)))]
        (is (= :babashka-fallback (:engine actual)))
        (is (= expected (dissoc actual :engine))))
      (is (= (comp/model-context-tokens "claude-3.5-sonnet")
             (buprog/model-context-tokens "claude-3.5-sonnet" missing)))
      (is (= (comp/bounded-output-tokens "claude-3.5-sonnet" 50000)
             (buprog/bounded-output-tokens "claude-3.5-sonnet" 50000 missing)))
      (is (= (comp/calibrate-token-report 26000 25000)
             (buprog/calibrate-token-report 26000 25000 missing)))
      (is (= (comp/history-budget-chars {:model "claude-3.5-sonnet"} 12000)
             (buprog/history-budget-chars {:model "claude-3.5-sonnet"} 12000 missing)))
      (is (= 25000 (buprog/estimate-tokens 100000 missing)))
      (let [ev (buprog/evaluate-compression-budget
                {:model "claude-3.5-sonnet" :overhead-chars 12000 :total-chars 50000}
                missing)]
        (is (= :babashka-fallback (:engine ev)))
        (is (false? (:over-budget? ev)))
        (is (= 34000 (:remaining-chars ev)))))))

(deftest warm-persistent-latency-test
  (sup/live (ur/available?)
    (testing "50 warm calls over the persistent --json session complete rapidly"
      (let [h (buprog/policy-hashes)]
        (is (true? (:ok? h))))
      (let [n 50
            t0-ms 1000000
            tr (pg/new-tracker t0-ms)
            req [{:tool/name "read_file" :tool/args {:path "src/a.clj"}}]
            res [{:tool/name "read_file" :status :ok}]
            timings-ms
            (vec
             (for [i (range n)]
               (let [s0 (System/nanoTime)
                     _ (if (even? i)
                         (buprog/observe-round tr req res {:now-ms (+ t0-ms (* i 1000))})
                         (buprog/evaluate-compression-budget
                          {:model "claude-3.5-sonnet"
                           :requested-max-tokens 16384
                           :overhead-chars (* i 500)
                           :total-chars (* i 2000)
                           :reported-tokens (* i 510)}))
                     s1 (System/nanoTime)]
                 (/ (double (- s1 s0)) 1000000.0))))
            sorted (vec (sort timings-ms))
            median-ms (nth sorted (quot n 2))
            p95-ms (nth sorted (int (* 0.95 (dec n))))
            min-ms (first sorted)
            max-ms (last sorted)]
        (println (format "[blood_unison_progress] warm latency (%d calls): median=%.3fms p95=%.3fms min=%.3fms max=%.3fms"
                         n median-ms p95-ms min-ms max-ms))
        (is (< median-ms 100.0)
            (str "expected warm persistent median latency < 100ms, got " median-ms "ms"))))))
