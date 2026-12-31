(ns bb-agent.blood-unison-routing-test
  "Parity, content-addressed hash receipt, graceful fallback, and warm latency
  tests for `bb-agent.blood-unison-routing` (`routing_policy.bu` + `taste_recall.bu`)."
  (:require [bb-agent.blood-unison-repl :as ur]
            [bb-agent.blood-unison-routing :as bur]
            [bb-agent.error-classifier :as ec]
            [bb-agent.fallback :as fb]
            [bb-agent.retry :as retry]
            [bb-agent.taste-recall :as tr]
            [bb-agent.test-support :as sup]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures
  :each
  (fn [f]
    (try
      (f)
      (finally
        (fb/clear-cooldowns!)
        (bur/close-all!)))))

(defn- hex64? [s]
  (boolean (and (string? s) (re-matches #"[0-9a-f]{64}" s))))

(deftest policy-hashes-deterministic-test
  (sup/live (ur/available?)
    (testing "both Wave 2 .bu modules load cleanly and return 64-hex content-addressed hashes"
      (let [h1 (bur/policy-hashes)]
        (is (true? (:ok? h1)) (str "policy-hashes failed: " (pr-str h1)))
        (is (= :bloodunison (:engine h1)))
        (is (hex64? (get-in h1 [:hashes :routing-policy])))
        (is (hex64? (get-in h1 [:hashes :taste-recall])))
        (doseq [[mod-k mod-info] (:modules h1)
                [def-k digest] (:defs mod-info)]
          (is (hex64? digest) (str "expected 64-hex hash for " mod-k "/" def-k)))
        (testing "hashes are deterministic across close! + reload"
          (bur/close!)
          (let [h2 (bur/policy-hashes)]
            (is (true? (:ok? h2)))
            (is (= (:hashes h1) (:hashes h2)))
            (is (= (get-in h1 [:modules :routing-policy :defs])
                   (get-in h2 [:modules :routing-policy :defs])))
            (is (= (get-in h1 [:modules :taste-recall :defs])
                   (get-in h2 [:modules :taste-recall :defs])))))))))

(deftest retry-classification-and-decision-parity-test
  (sup/live (ur/available?)
    (testing "100% parity on error classification, retryable?, and context-overflow?"
      (let [errors ["HTTP 401 Unauthorized: invalid api key"
                    "HTTP 403 Forbidden"
                    "HTTP 402 Payment Required: credit balance is too low"
                    "insufficient_quota on account"
                    "HTTP 429 Too Many Requests"
                    "Per-minute quota exceeded, retry shortly"
                    "HTTP 503 Service Unavailable: overloaded"
                    "Read timed out after 30000ms"
                    "Connection reset by peer (ECONNRESET)"
                    "SSLHandshakeException: remote host terminated"
                    "HTTP 400 Bad Request: invalid model foo-99"
                    "model not found"
                    "context_length_exceeded: maximum context length 128000"
                    "completely novel cosmic ray fault"]]
        (doseq [raw errors]
          (let [expected (ec/classify raw)
                actual (bur/classify-error raw)]
            (is (= expected actual) (str "classify mismatch for: " raw))
            (is (= (ec/retryable? expected) (bur/retryable? actual))
                (str "retryable? mismatch for: " raw))
            (is (= (ec/context-overflow? raw) (bur/context-overflow? raw))
                (str "context-overflow? mismatch for: " raw))))))
    (testing "retry-decision distinguishes non-retryable, retry, and exhausted"
      (let [d-auth (bur/retry-decision "401 Unauthorized" 1 3)
            d-bill (bur/retry-decision "402 insufficient quota" 1 3)
            d-429-1 (bur/retry-decision "429 rate limit" 1 3)
            d-429-3 (bur/retry-decision "429 rate limit" 3 3)
            d-503-2 (bur/retry-decision "503 overloaded" 2 3)
            d-400 (bur/retry-decision "400 invalid model" 1 3)]
        (is (= :bloodunison (:engine d-auth)))
        (is (= :non-retryable (:action d-auth)))
        (is (false? (:retryable? d-auth)))
        (is (= :billing (:kind d-bill)))
        (is (= :non-retryable (:action d-bill)))
        (is (= :retry (:action d-429-1)))
        (is (= 2 (:next-attempt d-429-1)))
        (is (= :exhausted (:action d-429-3)))
        (is (= 3 (:next-attempt d-429-3)))
        (is (= :retry (:action d-503-2)))
        (is (= 3 (:next-attempt d-503-2)))
        (is (= :non-retryable (:action d-400)))))))

(deftest retry-backoff-bounds-parity-test
  (sup/live (ur/available?)
    (testing "100% parity with retry/backoff-ms across attempts, jitter, rand, and clamp bounds"
      (let [cases [{:base-ms 750 :max-ms 15000 :jitter 0.0 :r 0.5 :attempt 1}
                   {:base-ms 750 :max-ms 15000 :jitter 0.5 :r 0.0 :attempt 1}
                   {:base-ms 750 :max-ms 15000 :jitter 0.5 :r 0.5 :attempt 1}
                   {:base-ms 750 :max-ms 15000 :jitter 0.5 :r 0.9999 :attempt 1}
                   {:base-ms 750 :max-ms 15000 :jitter 0.5 :r 0.25 :attempt 2}
                   {:base-ms 750 :max-ms 15000 :jitter 0.5 :r 0.75 :attempt 3}
                   {:base-ms 750 :max-ms 15000 :jitter 0.5 :r 0.8 :attempt 5}
                   {:base-ms 750 :max-ms 15000 :jitter 0.5 :r 0.99 :attempt 10}
                   {:base-ms 750 :max-ms 15000 :jitter 1.0 :r 0.0 :attempt 4}
                   {:base-ms 750 :max-ms 15000 :jitter 1.0 :r 1.0 :attempt 4}
                   {:base-ms 100 :max-ms 500   :jitter 0.3 :r 0.6 :attempt 4}
                   {:base-ms 0   :max-ms 5000  :jitter 0.5 :r 0.7 :attempt 2}
                   {:base-ms 500 :max-ms 0     :jitter 0.5 :r 0.7 :attempt 2}]]
        (doseq [{:keys [base-ms max-ms jitter r attempt]} cases]
          (let [ropts {:base-ms base-ms :max-ms max-ms :jitter jitter :rand (constantly r)}
                expected (retry/backoff-ms ropts attempt)
                actual (bur/backoff-ms ropts attempt)]
            (is (= expected actual)
                (str "backoff-ms mismatch for " (pr-str {:base-ms base-ms :max-ms max-ms
                                                         :jitter jitter :r r :attempt attempt})))
            (is (<= 0 actual (max 0 max-ms)))))))))

(deftest fallback-ordering-and-guard-parity-test
  (sup/live (ur/available?)
    (testing "guard-model-leak 100% parity with bb-agent.fallback/guard-model-leak"
      (let [cfg {:openai-compatible {:default-model "gpt-4.1"}
                 :anthropic-compatible {:default-model "claude-sonnet-4-5"}
                 :gemini {}}
            cases [[{:provider :openai-compatible :model "claude-3-7-sonnet"} :anthropic-compatible]
                   [{:provider :openai-compatible :model "CLAUDE-opus-4"} :anthropic-compatible]
                   [{:provider :openai-compatible :model "claude-3-7-sonnet"} :openai-compatible]
                   [{:provider :anthropic-compatible :model "gpt-4o"} :openai-compatible]
                   [{:provider :anthropic-compatible :model "o3-mini"} :openai-compatible]
                   [{:provider :anthropic-compatible :model "o4-mini"} :openai-compatible]
                   [{:provider :anthropic-compatible :model "claude-sonnet-4-5"} :openai-compatible]
                   [{:provider :openai-compatible :model ""} :anthropic-compatible]
                   [{:provider :openai-compatible :model "claude-3-5"} :anthropic-compatible]]]
        (doseq [[step primary] cases]
          (is (= (fb/guard-model-leak step primary cfg)
                 (bur/guard-model-leak step primary cfg)))
          (is (= (fb/guard-model-leak step primary {})
                 (bur/guard-model-leak step primary {}))))))
    (testing "reorder-avoiding-cooldowns 100% parity with bb-agent.fallback"
      (let [now 1000000
            chain [{:provider :p1 :model "m1"}
                   {:provider :p2 :model "m2"}
                   {:provider :p3 :model "m3"}
                   {:provider :p4 :model "m4"}]]
        (fb/clear-cooldowns!)
        (fb/record-rate-limit! :p1 "m1" 25000 now)
        (fb/record-rate-limit! :p3 "m3" 5000 now)
        (let [active (fb/cooldown-status now)
              expected (fb/reorder-avoiding-cooldowns chain now)
              actual (bur/reorder-avoiding-cooldowns chain active)]
          (is (= expected actual))
          (is (= [:p2 :p4 :p3 :p1] (mapv :provider actual))))))
    (testing "reorder-with-sticky 100% parity with bb-agent.fallback"
      (let [now 2000000
            sticky (atom {})
            chain [{:provider :p1 :model "m1"}
                   {:provider :p2 :model "m2"}
                   {:provider :p3 :model "m3"}]]
        (dotimes [i 4]
          (fb/record-rescue! sticky "sess-1" {:provider :p3 :model "m3"} (+ now i)))
        (let [expected (fb/reorder-with-sticky sticky "sess-1" chain (+ now 10))
              actual (bur/reorder-with-sticky chain [:p3 "m3"])]
          (is (= expected actual))
          (is (= [:p3 :p1 :p2] (mapv :provider actual))))))
    (testing "rate-limit cooldown bounds and trigger predicate"
      (is (= 15000 (bur/rate-limit-cooldown-ms 0)))
      (is (= 1000 (bur/rate-limit-cooldown-ms 250)))
      (is (= 300000 (bur/rate-limit-cooldown-ms 999999)))
      (is (= 42000 (bur/rate-limit-cooldown-ms 42000)))
      (is (true? (bur/should-record-rate-limit? 429 :unknown 0)))
      (is (true? (bur/should-record-rate-limit? 500 :rate-limit 0)))
      (is (true? (bur/should-record-rate-limit? 503 :infra 3000)))
      (is (false? (bur/should-record-rate-limit? 503 :infra 0))))))

(deftest taste-recall-full-parity-test
  (sup/live (ur/available?)
    (testing "word-boundary term-present? parity including adjacent and punctuation edge cases"
      (let [cases [["Use Babashka, not python." "babashka"]
                   ["Use Babashka, not python." "python"]
                   ["Use Babashka, not python." "bash"]
                   ["barbar" "bar"]
                   ["bar bar" "bar"]
                   ["foo_bar baz" "bar"]
                   ["foo-bar baz" "bar"]
                   ["(npm) is banned" "npm"]
                   ["unplugged" "npm"]
                   ["----" "--"]]]
        (doseq [[text term] cases]
          (is (= (tr/term-present? text term) (bur/term-present? text term))
              (str "term-present? mismatch for text=" (pr-str text) " term=" (pr-str term))))))
    (testing "half-life-days parity across pinned, explicit, distilled, and cap"
      (let [rules [{:pinned? true :source :explicit :reinforcements 1}
                   {:pinned? false :source :explicit :reinforcements 1}
                   {:pinned? false :source :explicit :reinforcements 4}
                   {:pinned? false :source :explicit :reinforcements 20}
                   {:pinned? false :source :distilled :reinforcements 1}
                   {:pinned? false :source :distilled :reinforcements 3}
                   {:pinned? false :source :distilled :reinforcements 15}]]
        (doseq [r rules]
          (is (= (tr/half-life-days r) (bur/half-life-days r))
              (str "half-life-days mismatch for " (pr-str r))))))
    (testing "rank-eligible, score-output, and rank-outputs 100% parity with bb-agent.taste-recall"
      (let [active [{:id "r-pin"
                     :rule "Always use Babashka instead of python"
                     :domain :tooling :polarity :prefer
                     :pinned? true :confidence 0.9
                     :prefer-terms ["babashka"] :avoid-terms ["python"]
                     :examples {:bad ["import subprocess"]}}
                    {:id "r-cue"
                     :rule "Never use npm in scripts"
                     :domain :tooling :polarity :avoid
                     :confidence 0.85
                     :recall-terms ["script" "package"]
                     :prefer-terms ["bb"] :avoid-terms ["npm"]}
                    {:id "r-term-a"
                     :rule "Prefer concise markdown tables"
                     :domain :style :polarity :prefer
                     :confidence 0.8
                     :prefer-terms ["table" "concise"] :avoid-terms ["wall"]}
                    {:id "r-term-b"
                     :rule "Avoid verbose prose walls"
                     :domain :style :polarity :avoid
                     :confidence 0.8
                     :prefer-terms ["concise"] :avoid-terms ["verbose"]}
                    {:id "r-excl"
                     :rule "Skip when legacy mode"
                     :domain :tooling :polarity :avoid
                     :confidence 0.9
                     :exclude-terms ["legacy"]
                     :avoid-terms ["python"]}
                    {:id "r-req"
                     :rule "Require docker context"
                     :domain :ops :polarity :prefer
                     :confidence 0.95
                     :require-terms ["docker"]
                     :prefer-terms ["alpine"] :avoid-terms ["ubuntu"]}]
            query "Write a concise script using table layout without legacy docker"
            expected-elig (vec (tr/rank-eligible active query))
            actual-elig (bur/rank-eligible active query)]
        (is (= expected-elig actual-elig))
        (let [draft "Use babashka and bb for a concise table, avoiding verbose python."
              exp-global (tr/score-output draft active nil)
              act-global (bur/score-output draft active nil)
              exp-task (tr/score-output draft active query)
              act-task (bur/score-output draft active query)]
          (is (= :bloodunison (:engine act-global)))
          (is (= exp-global (dissoc act-global :engine)))
          (is (= :bloodunison (:engine act-task)))
          (is (= exp-task (dissoc act-task :engine))))
        (let [cands ["Use python with import subprocess and npm"
                     "Use babashka and bb with a concise table"
                     "Use babashka with a concise table"
                     "Use babashka with a concise table"]
              exp-rank (tr/rank-outputs cands active query)
              act-rank (bur/rank-outputs cands active query)
              exp-tie (tr/rank-outputs [(nth cands 2) (nth cands 3)] active query)
              act-tie (bur/rank-outputs [(nth cands 2) (nth cands 3)] active query)]
          (is (= :bloodunison (:engine act-rank)))
          (is (= exp-rank (dissoc act-rank :engine)))
          (is (= 2 (:winner-index act-rank)))
          (is (false? (:tie? act-rank)))
          (is (= exp-tie (dissoc act-tie :engine)))
          (is (true? (:tie? act-tie))))))))

(deftest graceful-babashka-fallback-test
  (testing "missing bloodunison binary falls back transparently to Babashka implementations"
    (let [missing-opts {:bin "/nonexistent/bloodunison-not-installed"}
          h (bur/policy-hashes missing-opts)]
      (is (false? (:ok? h)))
      (is (= :babashka-fallback (:engine h)))
      (is (empty? (:hashes h)))
      (is (= (ec/classify "HTTP 429 rate limit")
             (bur/classify-error "HTTP 429 rate limit" missing-opts)))
      (is (true? (bur/retryable? {:kind :rate-limit} missing-opts)))
      (let [d (bur/retry-decision "429 rate limit" 1 3 missing-opts)]
        (is (= :babashka-fallback (:engine d)))
        (is (= :retry (:action d))))
      (is (= (retry/backoff-ms {:base-ms 500 :max-ms 5000 :jitter 0.5 :rand (constantly 0.5)} 2)
             (bur/backoff-ms {:base-ms 500 :max-ms 5000 :jitter 0.5 :rand (constantly 0.5)} 2 missing-opts)))
      (is (= (fb/guard-model-leak {:provider :openai-compatible :model "claude-3-5"}
                                  :anthropic-compatible
                                  {:openai-compatible {:default-model "gpt-4o"}})
             (bur/guard-model-leak {:provider :openai-compatible :model "claude-3-5"}
                                   :anthropic-compatible
                                   {:openai-compatible {:default-model "gpt-4o"}}
                                   missing-opts)))
      (is (true? (bur/term-present? "use babashka" "babashka" missing-opts)))
      (is (false? (bur/term-present? "barbar" "bar" missing-opts)))
      (let [rules [{:id "r1" :rule "Use babashka" :pinned? true :confidence 0.8
                    :prefer-terms ["babashka"] :avoid-terms ["python"]}]
            s (bur/score-output "Use babashka" rules nil missing-opts)
            r (bur/rank-outputs ["Use python" "Use babashka"] rules nil missing-opts)]
        (is (= :babashka-fallback (:engine s)))
        (is (= 100 (:score s)))
        (is (= :babashka-fallback (:engine r)))
        (is (= 2 (:winner-index r)))))))

(deftest warm-persistent-latency-test
  (sup/live (ur/available?)
    (testing "50 warm calls over the persistent --json session complete rapidly"
      (let [h (bur/policy-hashes)]
        (is (true? (:ok? h))))
      (let [rules [{:id "r1" :rule "Prefer babashka" :pinned? true :confidence 0.8
                    :prefer-terms ["babashka"] :avoid-terms ["python"]}]
            n 50
            timings-ms
            (vec
             (for [i (range n)]
               (let [t0 (System/nanoTime)
                     _ (if (even? i)
                         (bur/retry-decision "HTTP 429 rate limit" (inc (mod i 3)) 3)
                         (bur/score-output "Use babashka for scripts" rules nil))
                     t1 (System/nanoTime)]
                 (/ (double (- t1 t0)) 1000000.0))))
            sorted (vec (sort timings-ms))
            median-ms (nth sorted (quot n 2))
            p95-ms (nth sorted (int (* 0.95 (dec n))))
            min-ms (first sorted)
            max-ms (last sorted)]
        (println (format "[blood_unison_routing] warm latency (%d calls): median=%.3fms p95=%.3fms min=%.3fms max=%.3fms"
                         n median-ms p95-ms min-ms max-ms))
        (is (< median-ms 100.0)
            (str "expected warm persistent median latency < 100ms, got " median-ms "ms"))))))
