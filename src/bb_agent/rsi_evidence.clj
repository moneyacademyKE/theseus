(ns bb-agent.rsi-evidence
  "Windowed observational evidence for RSI. A missing observation is never a zero."
  (:require [babashka.fs :as fs]
            [bb-agent.action-receipts :as receipts]
            [bb-agent.atomic-io :as aio]
            [bb-agent.blood-rsi-evidence :as blood-rsi]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.time Instant ZoneId]
           [java.time.temporal ChronoUnit]))

(defn- fail-rate [row]
  (let [{:keys [calls fail]} (or row {})
        calls (long (or calls 0))
        fail (long (or fail 0))]
    (when (and (<= 0 calls) (<= 0 fail calls))
      (when (pos? calls) (/ (double fail) calls)))))

(defn- signature-sample [rows]
  {:tools (into {} (for [[tool rs] (group-by :tool rows)]
                     [tool {:calls (count rs)
                            :incomplete-receipts (count (remove #(or (true? (:ok? %))
                                                                     (and (false? (:ok? %))
                                                                          (string? (:failure/key %))
                                                                          (not (str/blank? (:failure/key %)))))
                                                               rs))}]))
   :counts (into {} (map (juxt :failure/key identity)) (receipts/cluster-failures rows))
   :signature-owners (reduce (fn [owners {:keys [tool ok?] signature :failure/key}]
                               (if (and (false? ok?) (string? signature))
                                 (update owners signature (fnil conj (sorted-set)) tool)
                                 owners))
                             (sorted-map) rows)})

(defn- coverage-for [{:keys [tools usage-calls receipt-source-complete? receipt-chain-ok?]} tool]
  (let [{:keys [calls incomplete-receipts]} (get tools tool)
        observed (get usage-calls tool 0)]
    {:usage-calls observed
     :receipt-calls (or calls 0)
     :status (cond
               (false? receipt-chain-ok?) :receipt-chain-tampered
               (not receipt-source-complete?) :receipt-source-incomplete
               (nil? usage-calls) :usage-source-incomplete
               (not= observed (or calls 0)) :count-mismatch
               (zero? observed) :no-exposure
               (pos? incomplete-receipts) :incomplete-receipts
               :else :matched)}))

(defn- outcome-key [session ok?]
  [(when (and (string? session) (not (str/blank? session))) session) ok?])

(defn- outcome-counts [rows tool-key ok-key]
  (reduce (fn [counts row]
            (update-in counts [(tool-key row) (outcome-key (:session/id row) (ok-key row))]
                       (fnil inc 0)))
          {} rows))

(defn- reconcile-receipts-from-ledger [sample window-tools ledger]
  (let [usage (outcome-counts window-tools :tool/name :ok)]
    (into (sorted-map)
          (for [tool (into (set (keys usage)) (keys ledger))
                :let [{:keys [status] :as coverage} (coverage-for sample tool)
                      u (get usage tool)
                      r (get ledger tool)]]
            [tool (cond-> coverage
                    (and (= :matched status)
                         (or (some (fn [[session ok?]] (or (nil? session) (not (boolean? ok?)))) (keys u))
                             (not= u r)))
                    (assoc :status :attribution-mismatch))]))))

(defn- reconcile-receipts [sample window-tools window-receipts]
  (reconcile-receipts-from-ledger sample window-tools (outcome-counts window-receipts :tool :ok?)))

(defn- compare-signatures [before after]
  (let [b (:counts before)
        a (:counts after)
        ks (sort (into (set (keys b)) (keys a)))
        cov (into (sorted-map)
                  (for [tool (into (set (keys (:coverage before))) (keys (:coverage after)))]
                    [tool {:before (get-in before [:coverage tool] (coverage-for before tool))
                           :after (get-in after [:coverage tool] (coverage-for after tool))}]))
        measured? (fn [tool] (= :matched (get-in cov [tool :before :status])
                                         (get-in cov [tool :after :status]))) ]
    (reduce (fn [out k]
              (let [bc (get b k)
                    ac (get a k)
                    tool (:tool (or bc ac))]
                (if-not (and (measured? tool) (= tool (:tool bc tool) (:tool ac tool)))
                  (update out :not-measured conj k)
                  (let [bn (get-in before [:tools tool :calls])
                        an (get-in after [:tools tool :calls])
                        bf (:count bc 0)
                        af (:count ac 0)
                        br (/ bf bn)
                        ar (/ af an)
                        direction (cond (nil? ac) :resolved
                                        (nil? bc) :new
                                        (< ar br) :improved
                                        (> ar br) :worsened
                                        :else :unchanged)]
                    (-> out
                        (update direction conj k)
                        (assoc-in [:by-signature k]
                                  {:tool tool :before-count bf :before-calls bn
                                   :after-count af :after-calls an
                                   :delta-fail-rate (double (- ar br))
                                   :direction direction}))))))
            {:measured? (boolean (some measured? (keys (:tools before))))
             :resolved [] :new [] :improved [] :worsened [] :unchanged []
             :not-measured [] :by-signature (sorted-map) :coverage-by-tool cov}
            ks)))

(defn compare-digests
  "Compare observed hard error rates and full receipt counts. `:resolved`
   means not seen in the after window despite receipt coverage, not proven
   fixed. Persistent signatures are compared per call of the owning tool.
   Top-10 display lists are never signature evidence."
  [before after]
  (let [b-tools (:tools before)
        a-tools (:tools after)
        tools (sort (into (set (keys b-tools)) (keys a-tools)))
        deltas (into (sorted-map)
                     (for [t tools
                           :let [br (when-not (false? (:tool-sample-complete? before))
                                      (fail-rate (get b-tools t)))
                                 ar (when-not (false? (:tool-sample-complete? after))
                                      (fail-rate (get a-tools t)))
                                 d (when (and br ar) (- ar br))]]
                       [t {:before-fail-rate br :after-fail-rate ar :delta-fail-rate d
                           :before-calls (get-in b-tools [t :calls] 0)
                           :after-calls (get-in a-tools [t :calls] 0)
                           :improved? (boolean (and d (< d -0.001)))
                           :regressed? (boolean (and d (> d 0.001)))}]))
        unmeasured (filterv #(nil? (get-in deltas [% :delta-fail-rate])) tools)
        ;; Hold the mix fixed. Changing only the share of calls to an easy
        ;; tool must not make the fleet look healthier. A tool with zero
        ;; calls in one window has zero exposure there — an observation of
        ;; no failures, not a missing observation.
        overall (fn [rate-key]
                  (when (and (seq tools) (empty? unmeasured))
                    (let [denom (reduce + (map :before-calls (vals deltas)))]
                      (if (pos? denom)
                        (/ (reduce + (map #(* (:before-calls %) (rate-key %)) (vals deltas)))
                           denom)
                        nil))))
        br (overall :before-fail-rate)
        ar (overall :after-fail-rate)
        d (when (and br ar) (- ar br))]
    {:tool-deltas deltas
     :not-measured-tools unmeasured
     :improved-tools (filterv #(get-in deltas [% :improved?]) tools)
     :regressed-tools (filterv #(get-in deltas [% :regressed?]) tools)
     :before-overall-fail-rate br :after-overall-fail-rate ar
     :overall-fail-rate-delta d :net-improved? (boolean (and d (< d -0.001)))
     :signature-deltas (compare-signatures (:signature-sample before) (:signature-sample after))}))

(defn- parse-instant [s]
  (when (string? s)
    (try (Instant/parse s)
         (catch java.time.DateTimeException _ nil))))

(defn- receipt-time [{:keys [at]}]
  (when (and (int? at) (pos? at)) (Instant/ofEpochMilli at)))

(defn- time-index [timestamp rows]
  (into [] (map (juxt timestamp identity)) rows))

(defn- in-window [indexed ^Instant start ^Instant end]
  (into [] (keep (fn [[^Instant at row]]
                   (when (and at (not (.isBefore at start)) (.isBefore at end)) row)))
        indexed))

(defn- observed-tool-outcome? [{tool :tool/name status :tool/status}]
  ;; These tools return the state of the *job* in the same field as
  ;; invocation status. A successful poll is a call, not a job success.
  (or (contains? #{:ok :error :denied} status)
      (case tool
        "shell" (= :running status)
        "job_output" (contains? #{:running :done :killed :finished-no-exit-code} status)
        "job_kill" (contains? #{:killed :not-running} status)
        false)))

(defn- measure [start end tools receipt-rows complete? chain-ok? aggregate-tools]
  (let [window-tools (in-window tools start end)
        window-receipts (in-window receipt-rows start end)
        counts (aggregate-tools window-tools)
       complete-tools? (and (every? first tools)
                            (every? observed-tool-outcome? window-tools))
       sample (assoc (when (and complete? chain-ok?) (signature-sample window-receipts))
                     :receipt-source-complete? complete?
                     :receipt-chain-ok? chain-ok?
                     :usage-calls (when complete-tools?
                                    (into {} (map (fn [[tool row]] [tool (:calls row)])) counts)))]
   {:start (str start) :end (str end)
    :tools counts
    :tool-sample-complete? complete-tools?
    :signature-sample (assoc sample :coverage (reconcile-receipts sample window-tools window-receipts))}))

(defn- compare-day-pair [^Instant before-end ^Instant after-start snapshot]
  (let [before (snapshot (.minus before-end 1 ChronoUnit/DAYS) before-end)
        after (snapshot after-start (.plus after-start 1 ChronoUnit/DAYS))]
    {:before before :after after :comparison (compare-digests before after)}))

(defn- compare-windows [cut snapshot]
  (compare-day-pair cut cut snapshot))

(defn- compare-window-until [cut ^Instant end snapshot]
  (let [before (snapshot (.minus cut 1 ChronoUnit/DAYS) cut)
        after (snapshot cut end)]
    {:before before :after after :comparison (compare-digests before after)}))

(defn- evidence-dir [state-dir]
  (fs/path state-dir "evidence"))

(defn- save! [path data]
  (aio/write-private-file! path (str (pr-str data) "\n"))
  data)

(defn track-fix!
  "Record the actual activation time, not the commit or release date."
  [state-dir id deployed-at ^Instant now]
  (when-not (and (string? id) (re-matches #"[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}" id))
    (throw (ex-info "Fix ID must be 1–80 letters, digits, dots, dashes or underscores (start with a letter or digit)" {})))
  (let [^Instant at (parse-instant deployed-at)]
    (when (or (nil? at) (.isAfter at now))
      (throw (ex-info "Supply an ISO-8601 timestamp for when the fix went live; it cannot be in the future" {})))
    (let [path (fs/path (evidence-dir state-dir) "fixes" (str id ".edn"))
          marker {:id id :deployed-at (str at)}]
      (aio/atomic-mutate-edn!
       path nil
       (fn [existing]
         (cond
           (= marker existing) {:result marker}
           (fs/exists? path) (throw (ex-info (str "Fix ID already recorded: " id) {}))
           :else {:state' marker :result marker}))))))

(defn- fix-evidence [dir ^Instant now snapshot persist? path]
  (let [{:keys [id deployed-at] :as marker} (aio/read-edn-safe path nil)
        ^Instant cut (parse-instant deployed-at)]
    (if (and id cut)
      (let [full-end (.plus cut 1 ChronoUnit/DAYS)
            min-end (.plus cut 30 ChronoUnit/MINUTES)
            result-path (fs/path dir "results" (fs/file-name path))
            cached (aio/read-edn-safe result-path nil)
            full-ready? (not (.isBefore now full-end))]
        (cond
          (and full-ready? (:window-complete? cached) cached) cached
          (not (.isBefore now min-end))
          (let [result (merge marker
                              {:status :measured-window
                               :window-complete? full-ready?
                               :ready-at (when-not full-ready? (str full-end))}
                              (if full-ready?
                                (compare-windows cut snapshot)
                                (compare-window-until cut now snapshot)))]
            (if persist?
              (aio/atomic-mutate-edn! result-path nil
                                     #(if (and % (:window-complete? %)) {:result %} {:state' result :result result}))
              result))
          :else (assoc marker :status :pending :ready-at (str min-end))))
      {:id (fs/file-name path) :status :invalid-marker})))

(defn- snapshot-fn [{:keys [tool-rows receipt-sample aggregate-tools]}]
  (let [tools (time-index #(parse-instant (:created/at %)) tool-rows)
        receipt-rows (time-index receipt-time (:rows receipt-sample))
        chain-ok? (not (false? (:chain-ok? receipt-sample)))]
    #(measure %1 %2 tools receipt-rows (:complete? receipt-sample) chain-ok? aggregate-tools)))

(defn- measure-from-precomputed [start end tools precomputed complete? chain-ok? aggregate-tools]
  (let [window-tools (in-window tools start end)
        counts (aggregate-tools window-tools)
        complete-tools? (and (every? first tools)
                             (every? observed-tool-outcome? window-tools))
        sample (assoc (when (and complete? chain-ok?) (:signature-sample precomputed))
                      :receipt-source-complete? complete?
                      :receipt-chain-ok? chain-ok?
                      :usage-calls (when complete-tools?
                                     (into {} (map (fn [[tool row]] [tool (:calls row)])) counts)))]
    {:start (str start) :end (str end)
     :tools counts
     :tool-sample-complete? complete-tools?
     :signature-sample (assoc sample :coverage (reconcile-receipts-from-ledger
                                                sample window-tools
                                                (or (:ledger-outcomes precomputed) {})))}))

(defn- excluded-session? [prefixes session-id]
  (when (seq prefixes)
    (let [s (str session-id)]
      (boolean (some #(str/starts-with? s %) prefixes)))))

(defn scan-receipt-windows-bb
  "Pure-Babashka multi-file receipt JSONL window scanner matching
   `blood-rsi-evidence` output."
  ([receipts-dir windows] (scan-receipt-windows-bb receipts-dir windows {}))
  ([receipts-dir windows {:keys [exclude-prefixes]}]
   (let [prefixes (vec (remove str/blank? (or exclude-prefixes [])))
         wins (if (seq windows)
                (mapv (fn [[s e]] [(long s) (long e)]) windows)
                [[0 Long/MAX_VALUE]])
         paths (if (fs/directory? receipts-dir)
                 (->> (fs/glob receipts-dir "*.jsonl")
                      (remove #(str/starts-with? (fs/file-name %) "."))
                      (sort-by str)
                      vec)
                 [])
         state (reduce
                (fn [acc p]
                  (reduce
                   (fn [st line]
                     (if (str/blank? line)
                       st
                       (let [st (update st :total-lines inc)
                             parsed (try
                                      (let [m (json/parse-string line true)]
                                        (when (map? m) m))
                                      (catch Exception _ nil))]
                         (if-not parsed
                           (update st :corrupt-lines inc)
                           (let [st (update st :valid-rows inc)
                                 at (:at parsed)
                                 at-ok? (and (integer? at) (pos? at))
                                 st (if at-ok? st (update st :undated-rows inc))]
                             (if (excluded-session? prefixes (:session/id parsed))
                               (update st :excluded-rows inc)
                               (if at-ok?
                                 (update st :rows conj parsed)
                                 st)))))))
                   acc
                   (str/split-lines (slurp (str p)))))
                {:files-scanned (count paths)
                 :total-lines 0 :valid-rows 0 :excluded-rows 0
                 :corrupt-lines 0 :undated-rows 0 :rows []}
                paths)
         rows (:rows state)
         out-wins (mapv (fn [[s e]]
                          (let [wr (filterv (fn [r]
                                              (let [at (:at r)]
                                                (and (<= s at) (< at e))))
                                            rows)]
                            {:start-ms s
                             :end-ms e
                             :total-receipts (count wr)
                             :signature-sample (signature-sample wr)
                             :ledger-outcomes (outcome-counts wr :tool :ok?)}))
                        wins)]
     {:engine :babashka
      :files-scanned (:files-scanned state)
      :total-lines (:total-lines state)
      :valid-rows (:valid-rows state)
      :excluded-rows (:excluded-rows state)
      :corrupt-lines (:corrupt-lines state)
      :undated-rows (:undated-rows state)
      :complete? (and (zero? (:corrupt-lines state))
                      (zero? (:undated-rows state)))
      :windows out-wins})))

(defn scan-receipt-windows
  "Scan `receipts-dir` (`*.jsonl`) across `windows` (`[[start-ms end-ms] ...]`).
   Uses the native Blood `blood-rsi-evidence` kernel when available (unless
   `:use-blood? false`), transparently falling back to pure Babashka when
   the binary is absent or fails."
  ([receipts-dir windows] (scan-receipt-windows receipts-dir windows {}))
  ([receipts-dir windows {:keys [use-blood? blood-opts exclude-prefixes] :as opts}]
   (let [bopts (cond-> (or blood-opts {})
                 (seq exclude-prefixes) (assoc :exclude-prefixes exclude-prefixes))]
     (if-let [res (when (and (not (false? use-blood?))
                             (blood-rsi/available? bopts))
                    (let [r (blood-rsi/scan-windows! receipts-dir windows bopts)]
                      (when (:ok? r) r)))]
       (assoc (:data res) :engine :blood)
       (scan-receipt-windows-bb receipts-dir windows opts)))))

(defn- snapshot-fn-for-windows
  [{:keys [tool-rows receipt-sample receipts-dir receipt-chain-ok?
           exclude-prefixes aggregate-tools use-blood? blood-opts] :as inputs}
   windows]
  (if (and receipts-dir (nil? receipt-sample) (seq windows))
    (let [tools (time-index #(parse-instant (:created/at %)) tool-rows)
          win-ms (mapv (fn [[^Instant s ^Instant e]] [(.toEpochMilli s) (.toEpochMilli e)]) windows)
          scanned (scan-receipt-windows receipts-dir win-ms
                                        {:exclude-prefixes exclude-prefixes
                                         :use-blood? use-blood?
                                         :blood-opts blood-opts})
          by-win (into {} (map (fn [w] [[(:start-ms w) (:end-ms w)] w])) (:windows scanned))
          complete? (:complete? scanned)
          chain-ok? (not (false? receipt-chain-ok?))]
      (fn [^Instant start ^Instant end]
        (let [pre (or (get by-win [(.toEpochMilli start) (.toEpochMilli end)])
                      {:signature-sample {:tools {} :counts {} :signature-owners (sorted-map)}
                       :ledger-outcomes {}})]
          (measure-from-precomputed start end tools pre complete? chain-ok? aggregate-tools))))
    (snapshot-fn inputs)))

(defn- activation-cut [activation]
  (or (parse-instant activation)
      (throw (ex-info "Expected an ISO-8601 instant" {:invalid-activation? true}))))

(defn activation-report
  "Read-only matched 24-hour windows around a caller-supplied activation."
  [activation {:keys [^Instant now] :as inputs}]
  (let [^Instant cut (activation-cut activation)
        ready (.plus cut 1 ChronoUnit/DAYS)]
    (if (.isBefore now ready)
      {:status :pending :ready-at (str ready)}
      (let [windows [[(.minus cut 1 ChronoUnit/DAYS) cut] [cut ready]]]
        (assoc (compare-windows cut (snapshot-fn-for-windows inputs windows))
               :status :measured-window
               :interpretation "Observational only; receipt counts are not usage counts or proof of causation.")))))

(defn- signature-coverage [sample tool]
  (or (get-in sample [:coverage tool]) (coverage-for sample tool)))

(defn- matched-signature-day [signature tool {:keys [day status before after]}]
  (let [base {:day day}]
    (cond
      (= :pending status) (assoc base :status :pending)
      (nil? tool) (assoc base :status :not-measured :reason :ambiguous-tool)
      :else
      (let [b (:signature-sample before)
            a (:signature-sample after)
            bc (signature-coverage b tool)
            ac (signature-coverage a tool)]
        (if (= :matched (:status bc) (:status ac))
          (assoc base :status :matched
                 :before-count (get-in b [:counts signature :count] 0)
                 :before-calls (:usage-calls bc)
                 :after-count (get-in a [:counts signature :count] 0)
                 :after-calls (:usage-calls ac))
          (assoc base :status :not-measured
                 :before-coverage (:status bc) :after-coverage (:status ac)))))))

(defn- matched-signature-summary [days]
  (let [matched (filterv #(= :matched (:status %)) days)
        n (count matched)
        total (fn [k] (transduce (map k) + matched))
        ;; Equal weight per matched day on both sides, not independent pooled
        ;; rates: a shift in which day gets the calls must not create a win.
        deltas (mapv (fn [{:keys [before-count before-calls after-count after-calls]}]
                       (- (/ after-count after-calls) (/ before-count before-calls)))
                     matched)]
    {:pair-statuses (frequencies (map :status days))
     :before-count (total :before-count) :before-calls (total :before-calls)
     :after-count (total :after-count) :after-calls (total :after-calls)
     :mean-paired-rate-delta (when (pos? n) (double (/ (reduce + deltas) n)))
     :pair-directions (frequencies (map #(cond (neg? %) :lower
                                              (pos? %) :higher
                                              :else :equal)
                                       deltas))}))

(defn matched-signature-evidence
  "Pairwise evidence for one observed signature; unmeasured pairs contribute no calls."
  [pairs signature tool]
  (let [days (mapv #(matched-signature-day signature tool %) pairs)]
    {:matched-days days :matched-summary (matched-signature-summary days)}))

(defn- signature-follow-through [pairs]
  (let [samples (mapcat (juxt #(get-in % [:before :signature-sample :signature-owners])
                             #(get-in % [:after :signature-sample :signature-owners])) pairs)
        owners (reduce #(merge-with into %1 %2) (sorted-map) samples)]
    (into (sorted-map)
          (for [[k tools] owners
                :let [tool (first tools)
                      seen-before? (and (= 1 (count tools))
                                        (some (fn [pair]
                                                (let [sample (get-in pair [:before :signature-sample])]
                                                  (and (= :matched (get-in sample [:coverage tool :status]))
                                                       (contains? (:counts sample) k))))
                                              pairs))
                      days (mapv (fn [{:keys [day status after]}]
                                   (let [sample (:signature-sample after)
                                         {:keys [usage-calls] coverage :status}
                                         (get-in sample [:coverage tool] (coverage-for sample tool))
                                         n (get-in sample [:counts k :count] 0)]
                                     (cond
                                       (= :pending status) {:day day :status :pending}
                                       (< 1 (count tools)) {:day day :status :not-measured :reason :ambiguous-tool}
                                       (not= :matched coverage) {:day day :status :not-measured :reason coverage}
                                       :else {:day day :status (if (pos? n) :observed :not-seen)
                                              :count n :calls usage-calls})))
                                 pairs)]]
            [k {:tool (when (= 1 (count tools)) tool)
                :after-days days
                :return-days (:returns
                              (reduce (fn [{:keys [seen? quiet?] :as acc} {:keys [day status]}]
                                        (case status
                                          :not-seen (assoc acc :quiet? seen?)
                                          :observed (cond-> (assoc acc :seen? true :quiet? false)
                                                      quiet? (update :returns conj day))
                                          acc))
                                      {:seen? (boolean seen-before?) :returns []} days))}]))))

(defn activation-series
  "Compare up to seven non-overlapping pairs of 24-hour windows, at equal
   distances from activation. Keep unmeasured and pending pairs visible."
  [activation days {:keys [^Instant now] :as inputs}]
  (when-not (and (integer? days) (<= 1 days 7))
    (throw (ex-info "--days must be an integer from 1 to 7" {:invalid-days? true})))
  (let [^Instant cut (activation-cut activation)
        needed-windows (into []
                             (mapcat (fn [offset]
                                       (let [before-end (.minus cut offset ChronoUnit/DAYS)
                                             after-start (.plus cut offset ChronoUnit/DAYS)
                                             end (.plus after-start 1 ChronoUnit/DAYS)]
                                         (when-not (.isBefore now end)
                                           [[(.minus before-end 1 ChronoUnit/DAYS) before-end]
                                            [after-start end]]))))
                             (range days))
        snapshot (delay (snapshot-fn-for-windows inputs needed-windows))
        pairs (mapv (fn [offset]
                      (let [before-end (.minus cut offset ChronoUnit/DAYS)
                            after-start (.plus cut offset ChronoUnit/DAYS)
                            end (.plus after-start 1 ChronoUnit/DAYS)
                            pair {:day (inc offset) :ready-at (str end)}]
                        (if (.isBefore now end)
                          (assoc pair :status :pending)
                          (merge pair {:status :complete}
                                 (compare-day-pair before-end after-start @snapshot)))))
                    (range days))
        deltas (map #(get-in % [:comparison :tool-deltas]) pairs)
        tools (into (sorted-set) (mapcat keys) deltas)]
    {:activation (str cut)
     :requested-pairs days
     :completed-pairs (count (filter #(= :complete (:status %)) pairs))
     :pairs pairs
     :by-tool (into (sorted-map)
                    (for [tool tools]
                      [tool (frequencies
                             (map (fn [pair day-deltas]
                                    (let [{:keys [delta-fail-rate improved? regressed?]} (get day-deltas tool)]
                                      (cond
                                        (= :pending (:status pair)) :pending
                                        (nil? delta-fail-rate) :not-measured
                                        improved? :improved
                                        regressed? :regressed
                                        :else :unchanged)))
                                  pairs deltas))]))
     :by-signature (signature-follow-through pairs)
     :interpretation "Equal-distance day pairs, not matched weekdays or proof of causation; tool tallies count pairs. A signature return requires a covered sighting, a covered zero, then another covered sighting; intervening unmeasured days are not evidence of absence."}))

(defn collect!
  "Compare the last two complete Nairobi days plus any registered fix windows.
   Persist aggregate snapshots only; a finished fix keeps its original readout."
  [state-dir {:keys [^Instant now persist?] :as inputs}]
  (let [zone (ZoneId/of "Africa/Nairobi")
        day (.toLocalDate (.atZone now zone))
        end (.toInstant (.atStartOfDay day zone))
        dir (evidence-dir state-dir)
        daily-cut (.minus end 1 ChronoUnit/DAYS)
        fixes-dir (fs/path dir "fixes")
        paths (when (fs/directory? fixes-dir) (sort-by str (fs/glob fixes-dir "*.edn")))
        fix-windows (into []
                          (mapcat (fn [p]
                                    (let [{:keys [id deployed-at]} (aio/read-edn-safe p nil)
                                          ^Instant cut (parse-instant deployed-at)]
                                      (when (and id cut)
                                        (let [full-end (.plus cut 1 ChronoUnit/DAYS)
                                              min-end (.plus cut 30 ChronoUnit/MINUTES)
                                              cached (aio/read-edn-safe (fs/path dir "results" (fs/file-name p)) nil)
                                              full-ready? (not (.isBefore now full-end))]
                                          (when (and (not (and full-ready? (:window-complete? cached) cached))
                                                     (not (.isBefore now min-end)))
                                            [[(.minus cut 1 ChronoUnit/DAYS) cut]
                                             [cut (if full-ready? full-end now)]]))))))
                          paths)
        all-windows (into [[(.minus daily-cut 1 ChronoUnit/DAYS) daily-cut]
                           [daily-cut end]]
                          fix-windows)
        snapshot (snapshot-fn-for-windows inputs all-windows)
        daily (compare-windows daily-cut snapshot)]
    (when persist?
      (save! (fs/path dir "daily" (str (.minusDays day 1) ".edn")) daily))
    {:daily daily :fixes (mapv #(fix-evidence dir now snapshot persist? %) paths)}))

(defn- eat-time [s]
  (str (.toLocalDateTime (.atZone ^Instant (Instant/parse s) (ZoneId/of "Africa/Nairobi"))) " EAT"))

(defn- signature-watch [{:keys [by-signature]}]
  (let [watches (->> by-signature
                     (filter (fn [[_ {:keys [direction]}]] (#{:new :worsened} direction)))
                     (sort-by (fn [[k {:keys [delta-fail-rate]}]] [(- delta-fail-rate) k])))
        remaining (- (count watches) 3)]
    (when (seq watches)
      (str " | signature watch: "
           (str/join "; " (for [[k {:keys [before-count before-calls after-count after-calls delta-fail-rate]}]
                               (take 3 watches)]
                           (format "%s %d/%d → %d/%d (%+.2f pp)"
                                   k before-count before-calls after-count after-calls
                                   (* 100.0 delta-fail-rate))))
           (when (pos? remaining) (str "; " remaining " more in evidence"))))))

(defn- coverage-line [{:keys [coverage-by-tool]}]
  (when (seq coverage-by-tool)
    (let [matched (count (filter (fn [[_ {:keys [before after]}]]
                                   (= :matched (:status before) (:status after)))
                                 coverage-by-tool))]
      (str " | receipt coverage: " matched "/" (count coverage-by-tool) " tools matched"))))

(defn- comparison-line [{:keys [before after comparison]}]
  (let [{:keys [overall-fail-rate-delta improved-tools regressed-tools not-measured-tools signature-deltas]} comparison]
    (str (eat-time (:start before)) " → " (eat-time (:end after))
         " | overall hard-error change: " (if overall-fail-rate-delta
                                              (format "%+.2f pp" (* 100.0 overall-fail-rate-delta))
                                              "not measured")
         " | tools: " (count improved-tools) " lower, " (count regressed-tools) " higher, "
         (count not-measured-tools) " not measured"
         " | receipt signatures: " (if (:measured? signature-deltas)
                                      (str (count (:resolved signature-deltas)) " not seen after, "
                                           (count (:new signature-deltas)) " new, "
                                           (count (:improved signature-deltas)) " lower rate, "
                                           (count (:worsened signature-deltas)) " higher rate, "
                                           (count (:unchanged signature-deltas)) " unchanged rate, "
                                           (count (:not-measured signature-deltas)) " not measured")
                                      "not measured")
         (coverage-line signature-deltas)
         (signature-watch signature-deltas))))

(defn summary-lines [{:keys [daily fixes]}]
  (into [(str "Daily comparison: " (comparison-line daily))
         "These are observations, not proof that a deployment caused a change."]
        (map (fn [{:keys [id status ready-at window-complete?] :as fix}]
               (str "Fix " id ": "
                    (case status
                      :pending (str "pending until " (eat-time ready-at))
                      :measured-window (str (when-not window-complete? "partial ")
                                            (comparison-line fix))
                      :invalid-marker "invalid activation record"))))
        fixes))
