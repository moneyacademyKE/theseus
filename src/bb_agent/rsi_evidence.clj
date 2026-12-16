(ns bb-agent.rsi-evidence
  "Windowed observational evidence for RSI. A missing observation is never a zero."
  (:require [babashka.fs :as fs]
            [bb-agent.action-receipts :as receipts]
            [bb-agent.atomic-io :as aio]
            [clojure.string :as str])
  (:import [java.time Instant ZoneId]
           [java.time.temporal ChronoUnit]))

(defn- fail-rate [{:keys [calls fail]}]
  (when (and (pos-int? calls) (int? fail) (<= 0 fail calls))
    (/ (double fail) calls)))

(defn- signature-sample [rows]
  {:tools (into {} (for [[tool rs] (group-by :tool rows)]
                     [tool {:calls (count rs)
                            :incomplete-receipts (count (remove #(or (true? (:ok? %))
                                                                     (and (false? (:ok? %))
                                                                          (string? (:failure/key %))
                                                                          (not (str/blank? (:failure/key %)))))
                                                               rs))}]))
   :counts (into {} (map (juxt :failure/key identity)) (receipts/cluster-failures rows))})

(defn- receipt-coverage? [sample tool]
  (let [{:keys [calls incomplete-receipts]} (get-in sample [:tools tool])]
    (and (pos-int? calls)
         (= calls (get-in sample [:usage-calls tool]))
         (= 0 incomplete-receipts))))

(defn- compare-signatures [before after]
  (let [b (:counts before)
        a (:counts after)
        ks (sort (into (set (keys b)) (keys a)))
        measured? (fn [tool] (and (receipt-coverage? before tool)
                                  (receipt-coverage? after tool)))]
    (reduce (fn [out k]
              (let [bc (get b k)
                    ac (get a k)
                    tool (:tool (or bc ac))]
                (cond
                  (not (measured? tool)) (update out :not-measured conj k)
                  (nil? ac) (update out :resolved conj k)
                  (nil? bc) (update out :new conj k)
                  (> (:count ac) (:count bc)) (update out :worsened conj k)
                  :else out)))
            {:measured? (boolean (some measured? (keys (:tools before))))
             :resolved [] :new [] :worsened [] :not-measured []}
            ks)))

(defn compare-digests
  "Compare observed hard error rates and full receipt counts. `:resolved`
   means not seen in the after window despite receipt coverage, not proven
   fixed. Top-10 display lists are never signature evidence."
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
        ;; tool must not make the fleet look healthier.
        overall (fn [rate-key]
                  (when (and (seq tools) (empty? unmeasured))
                    (/ (reduce + (map #(* (:before-calls %) (rate-key %)) (vals deltas)))
                       (reduce + (map :before-calls (vals deltas))))))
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

(defn- measure [start end tools receipt-rows complete? aggregate-tools]
  (let [window-tools (in-window tools start end)
        window-receipts (in-window receipt-rows start end)
        counts (aggregate-tools window-tools)
        complete-tools? (and (every? first tools)
                             (every? observed-tool-outcome? window-tools))]
    {:start (str start) :end (str end)
     :tools counts
     :tool-sample-complete? complete-tools?
     :signature-sample (when complete?
                         (assoc (signature-sample window-receipts)
                                :usage-calls (when complete-tools?
                                               (into {} (map (fn [[tool row]] [tool (:calls row)])) counts))))}))

(defn- compare-windows [^Instant cut snapshot]
  (let [before (snapshot (.minus cut 1 ChronoUnit/DAYS) cut)
        after (snapshot cut (.plus cut 1 ChronoUnit/DAYS))]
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
      (let [end (.plus cut 1 ChronoUnit/DAYS)
            result-path (fs/path dir "results" (fs/file-name path))]
        (if (.isBefore now end)
          (assoc marker :status :pending :ready-at (str end))
          (or (aio/read-edn-safe result-path nil)
              (let [result (merge marker {:status :measured-window} (compare-windows cut snapshot))]
                (if persist?
                  (aio/atomic-mutate-edn! result-path nil
                                         #(if % {:result %} {:state' result :result result}))
                  result)))))
      {:id (fs/file-name path) :status :invalid-marker})))

(defn- snapshot-fn [{:keys [tool-rows receipt-sample aggregate-tools]}]
  (let [tools (time-index #(parse-instant (:created/at %)) tool-rows)
        receipt-rows (time-index receipt-time (:rows receipt-sample))]
    #(measure %1 %2 tools receipt-rows (:complete? receipt-sample) aggregate-tools)))

(defn activation-report
  "Read-only matched 24-hour windows around a caller-supplied activation."
  [activation {:keys [^Instant now] :as inputs}]
  (let [cut (or (parse-instant activation)
                (throw (ex-info "Expected an ISO-8601 instant" {:invalid-activation? true})))
        ready (.plus cut 1 ChronoUnit/DAYS)]
    (if (.isBefore now ready)
      {:status :pending :ready-at (str ready)}
      (assoc (compare-windows cut (snapshot-fn inputs))
             :status :measured-window
             :interpretation "Observational only; receipt counts are not usage counts or proof of causation."))))

(defn collect!
  "Compare the last two complete Nairobi days plus any registered fix windows.
   Persist aggregate snapshots only; a finished fix keeps its original readout."
  [state-dir {:keys [^Instant now persist?] :as inputs}]
  (let [snapshot (snapshot-fn inputs)
        zone (ZoneId/of "Africa/Nairobi")
        day (.toLocalDate (.atZone now zone))
        end (.toInstant (.atStartOfDay day zone))
        dir (evidence-dir state-dir)
        daily (compare-windows (.minus end 1 ChronoUnit/DAYS) snapshot)
        fixes-dir (fs/path dir "fixes")
        paths (when (fs/directory? fixes-dir) (sort-by str (fs/glob fixes-dir "*.edn")))]
    (when persist?
      (save! (fs/path dir "daily" (str (.minusDays day 1) ".edn")) daily))
    {:daily daily :fixes (mapv #(fix-evidence dir now snapshot persist? %) paths)}))

(defn- eat-time [s]
  (str (.toLocalDateTime (.atZone ^Instant (Instant/parse s) (ZoneId/of "Africa/Nairobi"))) " EAT"))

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
                                           (count (:not-measured signature-deltas)) " not measured")
                                      "not measured"))))

(defn summary-lines [{:keys [daily fixes]}]
  (into [(str "Daily comparison: " (comparison-line daily))
         "These are observations, not proof that a deployment caused a change."]
        (map (fn [{:keys [id status ready-at] :as fix}]
               (str "Fix " id ": "
                    (case status
                      :pending (str "pending until " (eat-time ready-at))
                      :measured-window (comparison-line fix)
                      :invalid-marker "invalid activation record"))))
        fixes))
