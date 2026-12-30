(ns bb-agent.rsi
  "RSI v1 — ported from OpenCrabs' recursive self-improvement loop, minus
   the autonomy. OpenCrabs' ten Rust modules around this loop are almost
   entirely burn scars: a backoff ladder because hourly cycles with zero
   improvements burned quota, a headless default-off because unattended
   runs looked like hangs, a 50-entry minimum because small samples lied.

   Theseus keeps the lessons as functions, not daemons: `digest` aggregates
   the usage ledger, `analyze` derives opportunities with an honest minimum
   sample, and `propose!` appends deduplicated suggestions to
   brain/improvements.md for the OWNER to review and apply. No LLM writes
   brain files unattended in v1 — the proposal ledger earns that autonomy."
  (:require [babashka.fs :as fs]
            [bb-agent.action-receipts :as receipts]
            [bb-agent.config :as config]
            [bb-agent.knowledge-usage :as ku]
            [bb-agent.rsi-evidence :as evidence]
            [bb-agent.taste-loop :as taste-loop]
            [bb-agent.usage :as usage]
            [clojure.string :as str]))

(def ^:private default-min-events 50)
(def ^:private min-provider-turns 2)
(def flag-rate 0.3)

(defn excluded-providers
  "Providers kept out of RSI signal entirely — test doubles like :fake,
   whose failures are e2e fixtures rather than a fact about the world. A
   noisy provider is a proposal generator that never ships anything real:
   the ledger holds 6 synthetic :fake failures, already 27% against a 30%
   flag. Exclusion is config, not a hardcode, so :rsi/exclude-providers
   can silence any future stand-in. Event counts stay honest — only the
   per-provider table and the signals derived from it are filtered."
  []
  (set (or (:rsi/exclude-providers (config/load-config)) #{:fake})))

(def ^:private default-excluded-session-prefixes
  "Session families that are machinery probing the machinery, not the world.
   Every prefix below is produced by a chaos probe, a test fixture, or a
   dogfood run — verified against the source that mints them:

     chaos*            chaos harness
     c-stale-/c-staleed-/c-mt-/c-pag-   chaos_probes_ops.clj
     s-                chaos_harness.clj
     sess-             test fixtures (sess-v149-, sess-v172-, sess-tt)
     probe-            probe jobs
     dogfood-          the agent editing its own repo: maintenance, not a
                       reusable pitfall (brain/knowledge/self-noise-boundary.md)

   Measured 2026-12-11 before this existed: these families were 31.5% of all
   hard tool failures, which is why every cycle for five days read '0 added,
   5 skipped' — the only signals it could see were its own fixtures."
  #{"chaos" "c-stale-" "c-staleed-" "c-mt-" "c-pag-" "s-" "sess-" "probe-" "dogfood-"})

(defn excluded-session-prefixes
  "Config-driven like excluded-providers: :rsi/exclude-session-prefixes in
   config.edn replaces the default set outright."
  []
  (set (or (:rsi/exclude-session-prefixes (config/load-config))
           default-excluded-session-prefixes)))

(defn- probe-session?
  [prefixes session-id]
  (let [s (str session-id)]
    (boolean (some #(str/starts-with? s %) prefixes))))

(defn- tool-events [events]
  (filter #(= :tool (:usage/event %)) events))

(defn tool-signal
  "The tool events RSI is allowed to reason about. One filter, one place:
   tools-aggregate builds from this, so every tool opportunity downstream
   inherits the same exclusion with no second implementation to drift.
   Event counts stay honest — only the tool table and its signals filter."
  [events]
  (let [prefixes (excluded-session-prefixes)]
    (remove #(probe-session? prefixes (:session/id %)) (tool-events events))))

(defn provider-signal
  "The per-provider aggregate that RSI is allowed to reason about. One
   filter, one place: digest builds its table from this, so analyze,
   nearest-signals, and every opportunity derived downstream inherit the
   same exclusion with no second implementation to drift out of sync."
  [providers]
  (let [excluded (excluded-providers)]
    (reduce-kv (fn [acc p s] (if (excluded p) acc (assoc acc p s)))
               {} providers)))

(defn verified-rescue?
  "A rescue requires a failure behind it. :fallback/served on its own is
   what try-chain used to stamp on a first-step success — the chain's
   head IS the primary, so every healthy turn looked rescued. The live
   ledger held 63 such phantoms against 1 real failover, and the
   pressure signal built on them read 31% instead of 0.5%. Requiring
   :fallback/tried keeps old entries honest without rewriting them."
  [event]
  (boolean (and (:fallback/served event) (seq (:fallback/tried event)))))

(defn tools-aggregate
  "Per-tool outcome counts from the funnel's :usage/event :tool entries.
  :fail counts non-recoverable :error results only — a :denied call is a policy
  outcome, and a :tool/recoverable? error (environmental shell miss, stale edit
  anchor) stays queryable in :recoverable without poisoning the tool-defect rate."
  [events]
  (->> (tool-signal events)
       (group-by :tool/name)
       (map (fn [[t xs]]
              [t {:calls (count xs)
                  :ok (count (filter :ok xs))
                  :fail (count (filter #(and (= :error (:tool/status %))
                                             (not (:tool/recoverable? %)))
                                       xs))
                  :recoverable (count (filter #(and (= :error (:tool/status %))
                                                    (boolean (:tool/recoverable? %)))
                                              xs))
                  :denied (count (filter #(= :denied (:tool/status %)) xs))}]))
       (into {})))

(defn wins-aggregate
  "Verified win-ledger aggregate (ADR 0143): groups successful `:turn` events
   by `[:turn/archetype :tools/mode]` and computes count, average tool calls,
   and average latency so RSI measures what wins, not only what fails."
  [events]
  (->> events
       usage/turn-events
       (filter #(true? (:ok %)))
       (group-by (fn [e]
                   [(or (:turn/archetype e) :plain)
                    (or (:tools/mode e) :classic)]))
       (map (fn [[k xs]]
              (let [n (count xs)
                    tc-vals (keep :tool/calls xs)
                    ms-vals (keep :ms xs)]
                [k (cond-> {:wins n}
                     (seq tc-vals) (assoc :avg-tool-calls (/ (double (reduce + 0 tc-vals)) (double (count tc-vals))))
                     (seq ms-vals) (assoc :avg-ms (/ (double (reduce + 0 ms-vals)) (double (count ms-vals)))))])))
       (into {})))

(defn digest
  "Per-provider aggregate over the usage ledger. :fallback-hits counts
   verified rescues only (see verified-rescue?). :unverified-fallback-tags
   reports the legacy tags that were excluded, so the discarded noise is
   visible rather than silently dropped. :tools aggregates the funnel's
   :usage/event :tool entries — what the TOOLS did, separate from what
   the providers did."
  ([]
   (digest (usage/load-events)))
  ([events]
   (let [turns (usage/turn-events events)
         rescues (filter verified-rescue? turns)
         providers (->> turns
                        (group-by :provider)
                        (map (fn [[p xs]]
                               [p {:turns (count xs)
                                   :ok (count (filter :ok xs))
                                   :fail (count (remove :ok xs))
                                   :fallback-hits (count (filter #(= p (:fallback/served %)) rescues))}]))
                        (into {})
                        provider-signal)]
     {:events (count turns)
      :self-heals (count (filter :turn/self-healed? turns))
      :tools (tools-aggregate events)
      :wins (wins-aggregate events)
      :knowledge-usage (try (ku/aggregate) (catch Exception _ {}))
      :failure-clusters (try (let [prefixes (excluded-session-prefixes)
                                   rows (remove #(probe-session? prefixes (:session/id %))
                                                (:rows (receipts/read-receipt-sample)))]
                               (vec (take 10 (receipts/cluster-failures rows))))
                             (catch Exception e
                               (binding [*out* *err*] (println "[rsi] failure-clusters read failed:" (.getMessage e)))
                               []))
      :unverified-fallback-tags (- (count (filter :fallback/served turns))
                                   (count rescues))
      :providers providers})))

(defn digest-dir []
  (fs/path (config/home) "state" "rsi"))

(defn write-digest!
  "Write the digest as readable markdown; returns the path."
  ([] (write-digest! (digest)))
  ([{:keys [events self-heals providers tools wins failure-clusters unverified-fallback-tags evidence-lines]}]
  (let [unverified (or unverified-fallback-tags 0)
        heals (or self-heals 0)
        path (fs/path (digest-dir) "digest.md")]
    (fs/create-dirs (fs/parent path))
    (spit (str path)
          (str "# RSI digest — " (java.time.Instant/now) "\n\n"
               "events: " events "\n\n"
               "self-heals: " heals "\n\n"
               "unverified fallback tags excluded: " unverified "\n\n"
               "| provider | turns | ok | fail | fallback-hits |\n"
               "|---|---|---|---|---|\n"
               (str/join "\n"
                         (map (fn [[p s]]
                                (format "| %s | %s | %s | %s | %s |"
                                        p (:turns s) (:ok s) (:fail s) (:fallback-hits s)))
                              (sort-by key providers)))
               "\n"
               (when (seq tools)
                 (str "\n| tool | calls | ok | fail | denied |\n"
                      "|---|---|---|---|---|\n"
                      (str/join "\n"
                                (map (fn [[t s]]
                                       (format "| %s | %s | %s | %s | %s |"
                                               t (:calls s) (:ok s) (:fail s) (:denied s)))
                                     (sort-by key tools)))
                      "\n"))
               (when (seq failure-clusters)
                 (str "\n## Top Failure Signatures\n\n"
                      "| failure-key | tool | count | label |\n"
                      "|---|---|---|---|\n"
                      (str/join "\n"
                                (map (fn [{:keys [tool count] fkey :failure/key flabel :failure/label}]
                                       (format "| %s | %s | %s | %s |" fkey tool count (or flabel "-")))
                                     failure-clusters))
                      "\n"))
               (when (seq evidence-lines)
                 (str "\n## Before / after evidence\n\n"
                      (str/join "\n" (map #(str "- " %) evidence-lines)) "\n"))
               (when (seq wins)
                 (str "\n## Verified Wins\n\n"
                      "| archetype | tools-mode | wins | avg-tools | avg-ms |\n"
                      "|---|---|---|---|---|\n"
                      (str/join "\n"
                                (map (fn [[[arch mode] {:keys [wins avg-tool-calls avg-ms]}]]
                                       (format "| %s | %s | %s | %s | %s |"
                                               (name arch) (name mode) wins
                                               (if avg-tool-calls (format "%.1f" avg-tool-calls) "-")
                                               (if avg-ms (format "%.0f" avg-ms) "-")))
                                     (sort-by (comp :wins val) > wins)))
                      "\n"))))
    path)))

(defn compare-digests
  "Compare measured tool rates and full, covered receipt signatures."
  [before after]
  (evidence/compare-digests before after))

(defn- provider-failure-opportunity [[p s]]
  (when (and (>= (:turns s) min-provider-turns)
             (pos? (:fail s))
             (>= (/ (double (:fail s)) (:turns s)) flag-rate))
    {:kind :provider-failures
     :provider p
     :detail (format "%s failed %s/%s turns (%.0f%%)"
                     p (:fail s) (:turns s)
                     (* 100.0 (/ (double (:fail s)) (:turns s))))
     :suggestion (format "provider-failures: %s fails often — check its breaker threshold and its position in :provider/fallbacks" p)}))

(def ^:private min-tool-calls 5)
(def ^:private tool-flag-rate 0.2)

(defn- tool-failure-opportunity
  "A tool erroring on ≥20% of ≥5 calls is a named failure, not noise. The
  funnel's :usage/event :tool entries are the evidence; :fail counts
  :error results only — policy denials are decisions, not defects."
  [[t s]]
  (when (and (>= (:calls s) min-tool-calls)
             (pos? (:fail s))
             (>= (/ (double (:fail s)) (:calls s)) tool-flag-rate))
    {:kind :tool-failures
     :tool t
     :detail (format "%s errored on %s/%s calls (%.0f%%)"
                     t (:fail s) (:calls s)
                     (* 100.0 (/ (double (:fail s)) (:calls s))))
     :suggestion (format "tool-failures: %s errors on at least 20%% of its calls — inspect its handler and what the failures share" t)}))

(defn- fallback-pressure-opportunity
  "Grouped by provider AND model. The live chain is model-level — every
   step is :openai-compatible with a different model on the tail — so a
   provider-granular signal produced 'consider promoting
   :openai-compatible' while :openai-compatible was already the primary.
   A recommendation has to name something that can actually move."
  [turns]
  (let [total (count turns)
        hits (->> turns
                  (filter verified-rescue?)
                  (map (juxt :fallback/served :fallback/model))
                  frequencies)]
    (->> hits
         (keep (fn [[[p model] n]]
                 (when (>= (/ (double n) total) flag-rate)
                   (let [who (if model (str p "/" model) (str p))]
                     {:kind :fallback-pressure
                      :provider p
                      :model model
                      :detail (format "%s served %s/%s turns as the fallback" who n total)
                      :suggestion (format "fallback-pressure: %s keeps rescuing turns — consider promoting it to primary or fixing the model it replaces" who)}))))
         (seq))))

(defn- friction-signal-opportunities
  "Aggregate behavioural friction cues logged by turn_signals.clj into
   actionable RSI opportunities when correction/repeat/brevity rates exceed flag-rate."
  [turns]
  (let [n (count turns)]
    (when (>= n min-provider-turns)
      (let [corrections (count (filter #(get-in % [:turn/signals :correction?]) turns))
            repeats (count (filter #(get-in % [:turn/signals :repeated-prompt?]) turns))
            shorter (count (filter #(= :shorter (get-in % [:turn/signals :brevity])) turns))]
        (cond-> []
          (>= (/ (double corrections) n) flag-rate)
          (conj {:kind :friction-signals
                 :signal :corrections
                 :detail (format "user corrections on %s/%s turns (%.0f%%)"
                                 corrections n (* 100.0 (/ (double corrections) n)))
                 :suggestion "friction-signals: high user correction rate — review recent failures and tighten system/skill instructions"})

          (>= (/ (double repeats) n) flag-rate)
          (conj {:kind :friction-signals
                 :signal :repeated-prompts
                 :detail (format "repeated prompts on %s/%s turns (%.0f%%)"
                                 repeats n (* 100.0 (/ (double repeats) n)))
                 :suggestion "friction-signals: users are repeating prompts — check tool completion and silent-turn handling"})

          (>= (/ (double shorter) n) flag-rate)
          (conj {:kind :friction-signals
                 :signal :brevity-shorter
                 :detail (format "brevity requests (:shorter) on %s/%s turns (%.0f%%)"
                                 shorter n (* 100.0 (/ (double shorter) n)))
                 :suggestion "friction-signals: frequent requests for shorter replies — tighten response conciseness in SOUL/AGENTS"}))))))

(def ^:private default-min-signature-count 3)

(defn- failure-signature-opportunities
  "Promote recurring PII-free action-receipt failure clusters (>= min-count)
   into concrete RSI opportunities (ADR 0193) so `analyze`, `propose!`, and
   `cycle!` name the recurring signature even when aggregate tool rates stay
   below 20%."
  [clusters min-count]
  (->> clusters
       (filter (fn [{:keys [count] fkey :failure/key}]
                 (and (string? fkey) (not (str/blank? fkey))
                      (number? count) (>= count min-count))))
       (sort-by (juxt (comp - :count) :failure/key))
       (take 5)
       (mapv (fn [{:keys [tool count] fkey :failure/key flabel :failure/label}]
               (let [t (or tool "unknown")
                     tag (if flabel (str fkey " (\"" flabel "\")") fkey)]
                 (cond-> {:kind :failure-signature :tool tool :signature fkey :count count
                          :detail (format "%s hit failure signature %s %d times" t tag count)
                          :suggestion (format "failure-signature: %s recurred %d times on %s — run `bb rsi evidence <activation> --signature %s` and fix the defect class"
                                              tag count t fkey)}
                   flabel (assoc :label flabel)))))))

(defn evidence-regression-opportunities
  "Pure: convert measured post-fix regressions (`:status :measured-window` with
   regressed tools or worsened/new receipt signatures) into `:fix-regression`
   RSI opportunities. Ignores `:pending` and `:invalid-marker`."
  [observed]
  (->> (:fixes observed)
       (filter #(= :measured-window (:status %)))
       (keep (fn [{:keys [id comparison]}]
               (let [reg-tools (vec (sort (:regressed-tools comparison)))
                     {:keys [worsened new]} (:signature-deltas comparison)
                     worsened* (vec (sort worsened))
                     new* (vec (sort new))
                     parts (remove nil?
                                   [(when (seq reg-tools) (str "regressed tools: " (str/join ", " reg-tools)))
                                    (when (seq worsened*) (str "worsened signatures: " (str/join ", " (take 3 worsened*))))
                                    (when (seq new*) (str "new signatures: " (str/join ", " (take 3 new*))))])]
                 (when (seq parts)
                   (let [summary-txt (str/join "; " parts)]
                     {:kind :fix-regression :fix/id id
                      :regressed-tools reg-tools :worsened-signatures worsened* :new-signatures new*
                      :detail (str "fix " id " observed regression (" summary-txt ")")
                      :suggestion (str "fix-regression: " id " — " summary-txt
                                       " (observed window, not proof of causation; inspect diff or consider rollback)")})))))
       vec))

(defn analyze
  "Derive opportunities from the usage ledger, recurring action-receipt
   failure signatures, and optional measured post-fix evidence regressions.
   Blocked below :min-events — small samples make liars of rates.
   Returns {:blocked msg} or {:opportunities [...]}."
  ([] (analyze {}))
  ([{:keys [min-events events failure-clusters min-signature-count evidence taste-compliance]}]
   (let [min-events* (or min-events default-min-events)
         min-sig* (or min-signature-count default-min-signature-count)
         events (or events (usage/load-events))
         summary (digest events)
         n (:events summary)
         clusters (if (some? failure-clusters) failure-clusters (:failure-clusters summary))
         t-comp (if (some? taste-compliance) taste-compliance (taste-loop/compliance-report))]
     (if (< n min-events*)
       {:blocked (format "blocked: need %s more usage events (have %s of %s)"
                         (- min-events* n) n min-events*)}
       (let [turns (usage/turn-events events)
             chain (receipts/verify-chain)
             chain-opp (when-not (:ok? chain)
                         [{:kind :receipt-integrity :breaks (count (:breaks chain))
                           :suggestion "receipt-integrity: SHA-256 receipt chain verification failed — inspect tampered state/receipts/*.jsonl before trusting RSI deltas"}])
             opportunities (vec (concat (remove nil? (map provider-failure-opportunity (:providers summary)))
                                        (fallback-pressure-opportunity turns)
                                        (keep tool-failure-opportunity (:tools summary))
                                        (failure-signature-opportunities clusters min-sig*)
                                        (evidence-regression-opportunities evidence)
                                        (taste-loop/taste-drift-opportunities t-comp)
                                        (friction-signal-opportunities turns)
                                        chain-opp))]
         {:opportunities opportunities})))))

(defn- improvements-path [] (fs/path (config/home) "brain" "improvements.md"))

(defn- existing-lines [path]
  (if (fs/regular-file? path)
    (->> (str/split-lines (slurp (str path)))
         (map #(str/replace % #"^- " ""))
         set)
    #{}))

(defn propose!
  "Append deduplicated suggestions to brain/improvements.md. Suggestions
   already present (by exact line) are skipped — repetition is the signal
   that a proposal was reviewed and refused, not that it should nag."
  ([] (propose! {}))
  ([opts]
   (let [analysis (analyze opts)]
     (if (:blocked analysis)
       analysis
       (let [path (improvements-path)
             known (existing-lines path)
             suggestions (map :suggestion (:opportunities analysis))
             fresh (remove known suggestions)
             skipped (- (count suggestions) (count fresh))]
         (when (seq fresh)
           (fs/create-dirs (fs/parent path))
           (spit (str path)
                 (str (if (fs/regular-file? path) "\n" "")
                      (str/join "\n"
                                (map (fn [s]
                                       (str "## " (java.time.Instant/now) "\n- " s))
                                     fresh))
                      "\n")
                 :append (fs/regular-file? path)))
         {:added (count fresh)
          :skipped skipped})))))

(defn nearest-signals
  "The strongest below-threshold signals, so a quiet cycle can show its
   work instead of going mute. Sorted by the max rate per provider."
  ([] (nearest-signals (digest)))
  ([{:keys [events providers]}]
    (->> (for [[p s] providers
               :let [fail-rate (if (pos? (:turns s))
                                 (/ (double (:fail s)) (:turns s)) 0.0)
                     fallback-rate (if (pos? events)
                                     (/ (double (:fallback-hits s)) events) 0.0)]]
           {:provider p :fail-rate fail-rate :fallback-rate fallback-rate})
         (sort-by (fn [s] (max (:fail-rate s) (:fallback-rate s))) >))))

(defn track-fix! [id deployed-at]
  (evidence/track-fix! (digest-dir) id deployed-at (java.time.Instant/now)))

(defn- evidence-inputs [events now]
  (let [prefixes (excluded-session-prefixes)]
    {:now now :tool-rows (tool-signal events) :aggregate-tools tools-aggregate
     :receipt-sample (update (receipts/read-receipt-sample) :rows
                             #(remove (fn [row] (probe-session? prefixes (:session/id row))) %))}))

(defn activation-report
  ([activation] (activation-report activation (java.time.Instant/now)))
  ([activation now]
   (let [^java.time.Instant cut (java.time.Instant/parse activation)
         events (usage/load-events-in-range
                 (.minus cut 1 java.time.temporal.ChronoUnit/DAYS)
                 (.plus cut 1 java.time.temporal.ChronoUnit/DAYS))]
     (evidence/activation-report activation (assoc (evidence-inputs events now) :now now)))))

(defn activation-series
  ([activation days] (activation-series activation days (java.time.Instant/now)))
  ([activation days now]
   (when-not (and (integer? days) (<= 1 days 7))
     (throw (ex-info "--days must be an integer from 1 to 7" {:invalid-days? true})))
   (let [^java.time.Instant cut (java.time.Instant/parse activation)
         events (usage/load-events-in-range
                 (.minus cut days java.time.temporal.ChronoUnit/DAYS)
                 (.plus cut (inc days) java.time.temporal.ChronoUnit/DAYS))]
     (evidence/activation-series activation days (assoc (evidence-inputs events now) :now now)))))

(defn focus-signature [series signature]
  (assoc (select-keys series [:activation :requested-pairs :completed-pairs])
         :signature signature
         :follow-through (if-let [observed (get-in series [:by-signature signature])]
                           (merge observed (evidence/matched-signature-evidence (:pairs series) signature (:tool observed)))
                           {:status :not-in-sample})))

(defn cycle!
  "Digest, analyze, report evidence, and optionally record proposals."
  [{:keys [min-events propose? now] :or {propose? true}}]
  (let [now (or now (java.time.Instant/now))
        zone (java.time.ZoneId/of "Africa/Nairobi")
        day (.toLocalDate (.atZone now zone))
        end (.toInstant (.atStartOfDay day zone))
        events (usage/load-events-in-range (.minus end 2 java.time.temporal.ChronoUnit/DAYS) now)
        observed (evidence/collect! (digest-dir)
                                    (assoc (evidence-inputs events now) :persist? propose?))
        summary (digest events)
        evidence-lines (evidence/summary-lines observed)
        base (cond-> {:evidence observed :evidence-lines evidence-lines}
               propose? (assoc :digest-path (str (write-digest! (assoc summary :evidence-lines evidence-lines)))))
        analysis (analyze {:min-events min-events :events events :evidence observed})]
    (if-let [blocked (:blocked analysis)]
      (assoc base :blocked blocked)
      (let [{:keys [added skipped]} (if propose? (propose! {:min-events min-events :events events :evidence observed}) {:added 0 :skipped 0})
            ops (:opportunities analysis)
            fix-regs (count (filter #(= :fix-regression (:kind %)) ops))
            t-drifts (count (filter #(= :taste-drift (:kind %)) ops))]
        (cond-> (merge base {:events (:events summary) :tools (:tools summary) :opportunities (count ops)
                             :fix-regressions fix-regs :taste-drifts t-drifts :added added :skipped skipped})
          (pos? (:unverified-fallback-tags summary)) (assoc :unverified-fallback-tags (:unverified-fallback-tags summary))
          (empty? ops) (assoc :nearest-signals (nearest-signals summary)))))))
