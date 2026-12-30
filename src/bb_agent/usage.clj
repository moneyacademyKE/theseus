(ns bb-agent.usage
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.io BufferedReader InputStreamReader]
           [java.nio.charset StandardCharsets]
           [java.time Instant DateTimeException]))

(def ^:private usage-cache (atom nil))
(def ^:private pending-tool-events (atom []))
(def ^:private flush-scheduled? (atom false))

(def ^:private max-hot-tool-events 4000)

;; One lock for the whole ledger: a reader that runs while a flush is in
;; flight must never observe the batch after it left the pending atom but
;; before its write landed — that window reads as "no telemetry at all".
(def ^:private usage-lock (Object.))

(defn usage-file []
  (fs/path (config/home) "state" "usage.edn"))

(defn usage-archive-file []
  (fs/path (config/home) "state" "usage-archive.edn"))

(defn- load-disk-events-at [p]
  (let [p-str (str p)]
    (if-not (fs/regular-file? p)
      []
      (let [mtime (.toMillis (fs/last-modified-time p))
            sz (fs/size p)
            cached @usage-cache]
        (if (and cached
                 (= p-str (:path cached))
                 (= mtime (:mtime cached))
                 (= sz (:size cached)))
          (:events cached)
          (let [raw (aio/read-edn-safe p [])
                evs (if (sequential? raw) (vec raw) [])]
            (reset! usage-cache {:path p-str :mtime mtime :size sz :events evs})
            evs))))))

(defn- load-disk-events []
  (load-disk-events-at (usage-file)))

(defn load-events []
  (locking usage-lock
    (let [disk (load-disk-events)
          p-str (str (usage-file))
          pending (filterv #(= p-str (:path %)) @pending-tool-events)]
      (if (seq pending)
        (into disk (map :entry pending))
        disk))))

(def ^:private created-at-re #":created/at\s+\"([^\"]+)\"")

(defn- in-instant-range? [ts ^Instant start ^Instant end]
  (when (string? ts)
    (try
      (let [^Instant at (Instant/parse ts)]
        (and (not (.isBefore at start)) (.isBefore at end)))
      (catch DateTimeException _ false))))

(defn- in-created-range? [line ^Instant start ^Instant end]
  (when-let [[_ ts] (re-find created-at-re line)]
    (in-instant-range? ts start end)))

(defn load-archived-tool-events-in-range
  "Stream archived :tool events with :created/at in [start, end) from
   usage-archive.edn.jsonl. Lines are read one at a time and only lines
   whose timestamp matches the requested range are EDN-parsed; the archive
   is never slurped as one 31k-event form."
  [start end]
  (let [^Instant s (if (instance? Instant start) start (Instant/parse start))
        ^Instant e (if (instance? Instant end) end (Instant/parse end))
        arch-path (str (usage-archive-file) ".jsonl")]
    (if-not (fs/regular-file? arch-path)
      []
      (with-open [r (BufferedReader. (InputStreamReader. (java.io.FileInputStream. arch-path) StandardCharsets/UTF_8))]
        (loop [line (.readLine r) acc (transient [])]
          (if (nil? line)
            (persistent! acc)
            (recur
             (.readLine r)
             (if (and (in-created-range? line s e)
                      (str/includes? line ":usage/event :tool"))
               (let [ev (try (edn/read-string line)
                             (catch Exception _ nil))]
                 (if (= :tool (:usage/event ev))
                   (conj! acc ev)
                   acc))
               acc))))))))

(defn load-events-in-range
  "All hot events plus archived :tool events in [start, end). Hot events
   stay untouched so provider/turn aggregates keep their existing meaning;
   RSI's before/after windows gain the archival tool outcomes they were
   structurally blind to."
  [start end]
  (into (load-events) (load-archived-tool-events-in-range start end)))

(defn- write-events-to! [events p]
  (aio/write-private-file! p (pr-str events))
  (when (fs/regular-file? p)
    (reset! usage-cache {:path (str p)
                         :mtime (.toMillis (fs/last-modified-time p))
                         :size (fs/size p)
                         :events events}))
  events)

(defn- write-events! [events]
  (write-events-to! events (usage-file)))

(defn- token-estimate [text]
  (long (Math/ceil (/ (count (or text "")) 4.0))))

(defn- pricing-file []
  (fs/path (config/home) "usage_pricing.edn"))

(def default-pricing
  {:openai [{:prefix "gpt-5" :input_per_m 1.25 :output_per_m 10.0}
            {:prefix "gpt-4" :input_per_m 30.0 :output_per_m 60.0}]
   :anthropic [{:prefix "claude-opus" :input_per_m 5.0 :output_per_m 25.0}
               {:prefix "claude-sonnet" :input_per_m 3.0 :output_per_m 15.0}
               {:prefix "claude-haiku" :input_per_m 1.0 :output_per_m 5.0}]
   :qwen [{:prefix "qwen3.6-plus" :input_per_m 0.50 :output_per_m 3.0}]
   :opencode [{:prefix "mimo-v2-pro" :input_per_m 1.0 :output_per_m 3.0}
              {:prefix "mimo-v2-omni" :input_per_m 0.40 :output_per_m 2.0}]})

(defn pricing []
  (let [custom (aio/read-edn-safe (pricing-file) nil)]
    (if (map? custom)
      (merge default-pricing custom)
      default-pricing)))

(defn normalize-model-name [model]
  (let [lower (-> (or model "")
                  (str/split #"/")
                  last
                  str/lower-case)
        base (reduce (fn [s suffix]
                       (if (str/ends-with? s suffix)
                         (subs s 0 (- (count s) (count suffix)))
                         s))
                     lower [":free" "-free" "-thinking"])
        base (or (second (re-matches #"claude-(.*)" base)) base)]
    (case base
      ("opus" "opus-4-6") "opus-4-6"
      ("sonnet" "sonnet-4-6") "sonnet-4-6"
      ("haiku" "haiku-4-5" "haiku-4-5-20251001") "haiku-4-5"
      ("qwen-3.6-plus" "qwen3.6-plus" "coder-model") "qwen3.6-plus"
      base)))

(defn price-entry
  "The catalog entry that prices one provider+model, or nil.

   Public on purpose: nil here is the measured difference between a dollar
   figure and the word `unpriced`, so any caller that sums costs must be able
   to ask. Live before this existed (2026-11-03): every event in
   state/usage.edn carried provider `:openai-compatible` across 7 models,
   `default-pricing` has keys :openai :anthropic :qwen :opencode, and
   $THESEUS_HOME/usage_pricing.edn does not exist — so this returned nil for
   all 773 events and the report printed `$0.0000 est` over 34,499,877 tokens:
   a confident zero for a number nobody could compute.

   Source of the rule: Akas333/TYSA
   https://github.com/Akas333/TYSA/blob/main/docs/compaction-accounting.md —
   missing models or required usage stay unpriced; no catalog limit means no
   invented denominator; records whose detail is lost are not reconstructed
   from totals."
  [provider model]
  (when provider
    (let [provider* (keyword (name provider))
          model* (str/lower-case (or model ""))]
      (some #(when (str/includes? model* (str/lower-case (:prefix %))) %)
            (get (pricing) provider*)))))

(defn- cost-estimate [provider model input output cache-read cache-write]
  (let [{:keys [input_per_m output_per_m cache_read_per_m cache_write_per_m]} (price-entry provider model)]
    (+ (* (/ input 1000000.0) (or input_per_m 0.0))
       (* (/ output 1000000.0) (or output_per_m 0.0))
       (* (/ cache-read 1000000.0) (or cache_read_per_m 0.0))
       (* (/ cache-write 1000000.0) (or cache_write_per_m input_per_m 0.0)))))

(defn event [{:keys [session-id provider model prompt final usage
                     fallback-tried fallback-served fallback-model
                     self-healed self-heal-attempts ok signals]}]
  (let [input (or (:tokens/input usage) (token-estimate prompt))
        output (or (:tokens/output usage) (token-estimate final))
        cache-read (or (:tokens/cache-read usage) 0)
        cache-write (or (:tokens/cache-write usage) 0)]
    (cond-> {:usage/event :turn
             :session/id session-id
             :provider provider
             :model (normalize-model-name model)
             :tokens/input input
             :tokens/output output
             :tokens/cache-read cache-read
             :tokens/cache-write cache-write
             :tokens/total (+ input output cache-read cache-write)
             :cost/estimate-usd (cost-estimate provider model input output cache-read cache-write)
             :created/at (str (java.time.Instant/now))}
      fallback-tried (assoc :fallback/tried fallback-tried)
      fallback-served (assoc :fallback/served fallback-served)
      fallback-model (assoc :fallback/model fallback-model)
      self-healed (assoc :turn/self-healed? true)
      (and self-healed self-heal-attempts) (assoc :turn/self-heal-attempts self-heal-attempts)
      (some? ok) (assoc :ok ok)
      (seq signals) (assoc :turn/signals signals))))

(defn compact-usage-file!
  "Keep all :turn events + the newest `keep-tool-events` :tool events in hot
   state/usage.edn, archiving excess :tool events losslessly to usage-archive.edn."
  ([] (compact-usage-file! {}))
  ([{:keys [keep-tool-events] :or {keep-tool-events max-hot-tool-events}}]
   (locking usage-lock
     (let [p (usage-file)]
       (if-not (fs/regular-file? p)
         {:compacted? false :before-bytes 0 :after-bytes 0 :archived 0}
         (let [before (fs/size p)
               events (load-events)
               tool-ev? #(= :tool (:usage/event %))
               tools (filterv tool-ev? events)
               keep-n (max 0 (long keep-tool-events))]
           (if (<= (count tools) keep-n)
             {:compacted? false :before-bytes before :after-bytes before :archived 0}
             (let [drop-n (- (count tools) keep-n)
                   non-tools (filterv (complement tool-ev?) events)
                   archived-tools (subvec tools 0 drop-n)
                   kept-tools (subvec tools drop-n)
                   arch-p (str (usage-archive-file) ".jsonl")
                   sb (StringBuilder.)
                   next-events (into non-tools kept-tools)]
               (fs/create-dirs (fs/parent arch-p))
               (doseq [ev archived-tools]
                 (.append sb (pr-str ev))
                 (.append sb \newline))
               (spit arch-p (.toString sb) :append true)
               (try (fs/set-posix-file-permissions arch-p "rw-------") (catch Exception _ nil))
               (write-events! next-events)
               {:compacted? true
                :before-bytes before
                :after-bytes (fs/size p)
                :kept (count next-events)
                :archived (count archived-tools)}))))))))

(defn flush-pending!
  "Persist all buffered :tool telemetry events for the current usage-file in one write."
  []
  (locking usage-lock
    (let [p (usage-file)
          p-str (str p)
          batch (atom [])]
      (swap! pending-tool-events
             (fn [xs]
               (let [{matching true other false} (group-by #(= p-str (:path %)) xs)]
                 (reset! batch (mapv :entry matching))
                 (vec (or other [])))))
      (when (seq @batch)
        (let [events (into (load-disk-events-at p) @batch)]
          (write-events-to! events p)
          (when (> (count events) (+ max-hot-tool-events 4000))
            (compact-usage-file!))))
      (count @batch))))

(defn- schedule-async-flush! []
  (when (compare-and-set! flush-scheduled? false true)
    (future
      (try
        (Thread/sleep 250)
        (flush-pending!)
        (finally
          (reset! flush-scheduled? false)
          (when (seq @pending-tool-events)
            (schedule-async-flush!)))))))

(defn append-event! [entry]
  (if (= :tool (:usage/event entry))
    (do
      (swap! pending-tool-events conj {:path (str (usage-file)) :entry entry})
      (schedule-async-flush!)
      (load-events))
    (locking usage-lock
      (flush-pending!)
      (let [events (conj (load-disk-events) entry)]
        (if (> (count events) (+ max-hot-tool-events 4000))
          (do (write-events! events)
              (compact-usage-file!)
              (load-disk-events))
          (write-events! events))))))

(defn turn-events
  "Usage events that are LLM turns. The ledger also carries :tool funnel
  events (see tool-event!) — telemetry about the tool surface, not usage.
  Aggregations that speak about providers or tokens filter through this."
  [events]
  (filter #(= :turn (:usage/event %)) events))

(defn tool-event!
  "Append one tool outcome to the usage ledger. This is THE single
  recording site for tool traffic — tool.clj/handle-tool-request is its
  only caller (the funnel; goal make-rsi-do-this pins exactly one
  non-usage src reference). Concurrency decision, made deliberately:
  append is a read-modify-write spit, so concurrent writers can race
  and lose an event; that is accepted — usage is telemetry, not the
  ledger-of-record, and a file lock serializing every tool call would
  tax the hot path to protect data nobody reconciles. Attribution is
  the price of admission: no session id, no event — an outcome that
  cannot be attributed is a fixture, not signal (this is also what
  keeps contextless unit-test calls out of the live ledger)."
  [{:keys [tool session-id status ok denial-source denial-rule denial-category denial-reason ms executed? recoverable?]}]
  (when session-id
    (append-event!
     (cond-> {:usage/event :tool
              :tool/name tool
              :ok (boolean ok)
              :tool/status status
              :denial/source denial-source
              :session/id session-id
              :created/at (str (java.time.Instant/now))}
       (some? denial-rule) (assoc :denial/rule denial-rule)
       (some? denial-category) (assoc :denial/category denial-category)
       (some? denial-reason) (assoc :denial/reason denial-reason)
       (some? executed?) (assoc :tool/executed? (boolean executed?))
       (some? recoverable?) (assoc :tool/recoverable? (boolean recoverable?))
       (number? ms) (assoc :tool/ms (max 0 (long ms)))))))

(defn tool-summary
  "Aggregate existing tool events without inventing a second ledger.
  Wall time is absent on events written before :tool/ms was introduced."
  [events]
  (->> events
       (filter #(= :tool (:usage/event %)))
       (group-by #(some-> (:tool/name %) name))
       (map (fn [[tool rows]]
              (let [timings (keep :tool/ms rows)]
                {:tool tool
                 :calls (count rows)
                 :ok (count (filter :ok rows))
                 :error (count (filter #(= :error (:tool/status %)) rows))
                 :denied (count (filter #(= :denied (:tool/status %)) rows))
                 :avg-ms (when (seq timings)
                           (long (/ (reduce + timings) (count timings))))
                 :max-ms (when (seq timings) (reduce max timings))})))
       (sort-by (juxt (comp - :calls) :tool))
       vec))

(defn render-tool-summary
  "Plain-text per-tool outcome table for scripts/tool_ledger.bb."
  [events]
  (let [header (format "%-24s %5s %5s %5s %6s %7s %7s"
                       "TOOL" "CALLS" "OK" "ERROR" "DENIED"
                       "AVG-MS" "MAX-MS")]
    (str/join
     "\n"
     (cons header
           (map (fn [{:keys [tool calls ok error denied avg-ms max-ms]}]
                  (format "%-24s %5d %5d %5d %6d %7s %7s"
                          tool calls ok error denied
                          (if (some? avg-ms) (str avg-ms) "-")
                          (if (some? max-ms) (str max-ms) "-")))
                (tool-summary events))))))


(defn- fallback-stats [events]
  (let [hits (filter :fallback/served events)
        total (count events)]
    {:hits (count hits)
     :rate (if (pos? total) (double (/ (count hits) total)) 0.0)
     :by-served (frequencies (map :fallback/served hits))}))

(defn cost-coverage
  "Split turn events into priced and unpriced by whether the catalog has a rate.

   Two rules, both from TYSA's compaction-accounting.md:
   * an unpriced event contributes NOTHING to the total — never 0.0, because a
     sum of zeros over unexamined events reads as a measured zero (the live
     defect: `$0.0000 est` over 773 events, 34.5M tokens);
   * nil for the total when nothing could be priced at all — not-found is not
     zero. Tokens and event counts still report; only the dollar figure is
     withheld."
  [events]
  (let [priceable? #(price-entry (:provider %) (:model %))
        priced (filterv priceable? events)
        unpriced (filterv (complement priceable?) events)]
    {:priced priced
     :unpriced unpriced
     :estimate (when (seq priced)
                 (reduce + 0.0 (map :cost/estimate-usd priced)))
     :unpriced-providers (->> unpriced
                              (keep #(some-> (:provider %) name))
                              distinct sort vec)}))

(defn report []
  (let [events (turn-events (load-events))
        total (reduce + 0 (map :tokens/total events))
        cov (cost-coverage events)]
    {:usage/events (count events)
     :tokens/total total
     :cost/estimate-usd (:estimate cov)
     :cost/priced-events (count (:priced cov))
     :cost/unpriced-events (count (:unpriced cov))
     :cost/unpriced-providers (:unpriced-providers cov)
     :by-provider (->> events
                       (group-by :provider)
                       (map (fn [[provider xs]]
                              [provider {:usage/events (count xs)
                                         :tokens/total (reduce + 0 (map :tokens/total xs))}]))
                       (into {}))
     :fallback (fallback-stats events)}))
