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
  [session-id]
  (let [s (str session-id)]
    (boolean (some #(str/starts-with? s %) (excluded-session-prefixes)))))

(defn- tool-events [events]
  (filter #(= :tool (:usage/event %)) events))

(defn tool-signal
  "The tool events RSI is allowed to reason about. One filter, one place:
   tools-aggregate builds from this, so every tool opportunity downstream
   inherits the same exclusion with no second implementation to drift.
   Event counts stay honest — only the tool table and its signals filter."
  [events]
  (remove #(probe-session? (:session/id %)) (tool-events events)))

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
       (filter #(and (= :turn (:usage/event %)) (true? (:ok %))))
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
   (let [turns (filter #(= :turn (:usage/event %)) events)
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
      :failure-clusters (try (receipts/failure-clusters {:limit 10})
                             (catch Exception e
                               (binding [*out* *err*]
                                 (println (str "[rsi] failure-clusters read failed: " (.getMessage e))))
                               []))
      :unverified-fallback-tags (- (count (filter :fallback/served events))
                                   (count rescues))
      :providers providers})))

(defn digest-dir []
  (fs/path (config/home) "state" "rsi"))

(defn write-digest!
  "Write the digest as readable markdown; returns the path."
  ([] (write-digest! (digest)))
  ([{:keys [events self-heals providers tools wins failure-clusters unverified-fallback-tags]}]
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
                      "| failure-key | tool | count |\n"
                      "|---|---|---|\n"
                      (str/join "\n"
                                (map (fn [{:keys [tool count] fkey :failure/key}]
                                       (format "| %s | %s | %s |" fkey tool count))
                                     failure-clusters))
                      "\n"))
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
  "Compute empirical before/after deltas across two RSI digest snapshots:
   per-tool failure-rate changes and PII-free failure-signature diffs."
  [before after]
  (let [b-tools (or (:tools before) {})
        a-tools (or (:tools after) {})
        all-tools (sort (distinct (concat (keys b-tools) (keys a-tools))))
        rate-of (fn [m]
                  (let [c (long (or (:calls m) 0))
                        f (long (or (:fail m) 0))]
                    (if (pos? c) (/ (double f) (double c)) 0.0)))
        tool-deltas (into {}
                          (for [t all-tools
                                :let [br (rate-of (get b-tools t))
                                      ar (rate-of (get a-tools t))
                                      d (- ar br)]]
                            [t {:before-fail-rate br
                                :after-fail-rate ar
                                :delta-fail-rate d
                                :improved? (< d -0.001)
                                :regressed? (> d 0.001)}]))
        improved (vec (for [[t m] tool-deltas :when (:improved? m)] t))
        regressed (vec (for [[t m] tool-deltas :when (:regressed? m)] t))
        b-total-calls (reduce + 0 (map #(long (or (:calls %) 0)) (vals b-tools)))
        b-total-fail (reduce + 0 (map #(long (or (:fail %) 0)) (vals b-tools)))
        a-total-calls (reduce + 0 (map #(long (or (:calls %) 0)) (vals a-tools)))
        a-total-fail (reduce + 0 (map #(long (or (:fail %) 0)) (vals a-tools)))
        b-overall (if (pos? b-total-calls) (/ (double b-total-fail) b-total-calls) 0.0)
        a-overall (if (pos? a-total-calls) (/ (double a-total-fail) a-total-calls) 0.0)
        b-sigs (into {} (map (juxt :failure/key :count) (:failure-clusters before)))
        a-sigs (into {} (map (juxt :failure/key :count) (:failure-clusters after)))
        resolved (vec (sort (remove #(contains? a-sigs %) (keys b-sigs))))
        new-sigs (vec (sort (remove #(contains? b-sigs %) (keys a-sigs))))
        worsened (vec (sort (for [[k ac] a-sigs
                                  :let [bc (get b-sigs k)]
                                  :when (and bc (> (long ac) (long bc)))]
                              k)))]
    {:tool-deltas tool-deltas
     :improved-tools improved
     :regressed-tools regressed
     :before-overall-fail-rate b-overall
     :after-overall-fail-rate a-overall
     :overall-fail-rate-delta (- a-overall b-overall)
     :net-improved? (< (- a-overall b-overall) -0.001)
     :signature-deltas {:resolved resolved
                        :new new-sigs
                        :worsened worsened}}))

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
  [events]
  (let [total (count events)
        hits (->> events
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
  [events]
  (let [turns (filter #(= :turn (:usage/event %)) events)
        n (count turns)]
    (when (>= n min-provider-turns)
      (let [corrections (count (filter #(get-in % [:signals :correction?]) turns))
            repeats (count (filter #(get-in % [:signals :repeated-prompt?]) turns))
            shorter (count (filter #(= :shorter (get-in % [:signals :brevity])) turns))]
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

(defn analyze
  "Derive opportunities from the usage ledger. Blocked below :min-events —
   small samples make liars of rates. Returns {:blocked msg} or
   {:opportunities [...]}."
  ([]
   (analyze {}))
  ([{:keys [min-events events]}]
   (let [min-events* (or min-events default-min-events)
         events (or events (usage/load-events))
         summary (digest events)
         n (:events summary)]
     (if (< n min-events*)
       {:blocked (format "blocked: need %s more usage events (have %s of %s)"
                         (- min-events* n) n min-events*)}
       (let [opportunities (->> (map provider-failure-opportunity (:providers summary))
                                (remove nil?)
                                (concat (fallback-pressure-opportunity events))
                                (concat (keep tool-failure-opportunity (:tools summary)))
                                (concat (friction-signal-opportunities events))
                                (vec))]
         {:opportunities opportunities})))))

(defn- improvements-path []
  (fs/path (config/home) "brain" "improvements.md"))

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
  ([]
   (propose! {}))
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

(defn cycle!
  "One full RSI pass — digest, analyze, propose — data in, ledger out.
   A quiet cycle is a result, not a failure: when nothing crosses a
   threshold the summary carries :nearest-signals instead of silence."
  [{:keys [min-events propose?] :or {propose? true}}]
  (let [events (usage/load-events)
        summary (digest events)
        digest-path (str (write-digest! summary))
        analysis (analyze {:min-events min-events :events events})]
    (if (:blocked analysis)
      {:digest-path digest-path :blocked (:blocked analysis)}
      (let [{:keys [added skipped]}
            (if propose?
              (propose! {:min-events min-events :events events})
              {:added 0 :skipped 0})
            ops (:opportunities analysis)]
        (cond-> {:digest-path digest-path
                 :events (:events summary)
                 :tools (:tools summary)
                 :opportunities (count ops)
                 :added added :skipped skipped}
          (pos? (:unverified-fallback-tags summary))
          (assoc :unverified-fallback-tags (:unverified-fallback-tags summary))
          (zero? (count ops))
          (assoc :nearest-signals (nearest-signals summary)))))))
