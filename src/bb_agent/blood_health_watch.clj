(ns bb-agent.blood-health-watch
  "Latency-drift and missing-binary regression checker over bb-agent.blood-bench reports.

  A baseline is one saved blood-bench report: the vector of bench-binary! maps
  compare-hybrid! returns, each row carrying {:label :bin :ok? :stats :error}.
  This namespace compares a fresh report against that baseline and answers two
  questions mechanically:

    - did a binary get slower by more than the allowed percentage?
    - did a binary that used to answer stop answering?

  The comparison is a pure function of two reports; everything that touches the
  disk lives in its own two functions. A baseline that is missing or corrupt is
  not an error - it is the state of a machine nobody has baselined yet - so
  load-baseline returns nil and compare-reports says 'no baseline' rather than
  failing.

  The metric is the p50 of the sample set: the same number blood-bench prints
  and the same number a latency story gets told in. Both lists are gated by
  the same materiality threshold, so a 0.1% wobble is neither an alert nor an
  improvement - the report answers 'what moved', not 'what moved today'."
  (:require [bb-agent.atomic-io :as atomic]
            [bb-agent.blood-bench :as bench]
            [clojure.string :as str]))

(def default-regression-pct
  "Percentage a p50 may grow before the drift is called a regression."
  25.0)

(def baseline-env-var
  "Environment override consulted for the saved latency baseline path."
  "BLOOD_BENCH_BASELINE")

(def baseline-relative-path
  "Where the baseline lives under the user's home directory when neither an
  explicit path nor $BLOOD_BENCH_BASELINE is supplied."
  ".theseus/blood_bench_baseline.edn")

(defn- non-blank-str
  "Return x when it is a non-blank string, else nil."
  [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn default-baseline-path
  "The configured baseline location on this machine: ~/.theseus/blood_bench_baseline.edn.
  Resolved at call time, not at load time, so a relocated home is honoured."
  []
  (str (or (System/getProperty "user.home")
           (System/getenv "HOME"))
       "/" baseline-relative-path))

(defn resolve-baseline-path
  "Resolve the baseline path. Precedence: (:baseline-path opts) or
  (:baseline opts) > $BLOOD_BENCH_BASELINE > (default-baseline-path).

  Blank overrides count as absent rather than as a path. The env map is
  injectable so the precedence is testable without mutating process state."
  ([] (resolve-baseline-path {} (System/getenv)))
  ([opts] (resolve-baseline-path opts (System/getenv)))
  ([opts env]
   (let [m (when (map? opts) opts)]
     (or (non-blank-str (:baseline-path m))
         (non-blank-str (:baseline m))
         (non-blank-str (get env baseline-env-var))
         (default-baseline-path)))))

;; --- pure helpers -----------------------------------------------------------

(defn- metric-ms
  "The p50 latency of one bench row, or nil when the row carries no usable
  sample - a failed run, or a run with no stats at all."
  [row]
  (let [p50 (get-in row [:stats :p50])]
    (when (number? p50) (double p50))))

(defn- label-of
  "The label of a bench row, or nil when the row carries no usable one."
  [row]
  (when (map? row)
    (let [l (:label row)]
      (when-not (str/blank? (str l)) (str l)))))

(defn- normalize-report
  "A report as a vector of bench rows. Accepts the raw vector, the
  {:reports [...]} map save-baseline! writes, or nil."
  [report]
  (cond
    (nil? report) []
    (map? report) (vec (or (:reports report) []))
    (sequential? report) (vec report)
    :else []))

(defn- index-by-label
  "Report rows keyed by label string."
  [rows]
  (reduce (fn [acc row]
            (if-let [label (label-of row)]
              (assoc acc label row)
              acc))
          {}
          rows))

(defn- threshold-of
  "The materiality threshold from opts, clamped at zero."
  [opts]
  (let [p (get (or opts {}) :max-regression-pct default-regression-pct)]
    (if (number? p)
      (max 0.0 (double p))
      default-regression-pct)))

;; --- comparison -------------------------------------------------------------

(defn compare-reports
  "Compare `current` against `baseline`, purely.

  baseline: a saved report (vector of bench rows) or the {:reports [...]} map
  that save-baseline! writes; nil or empty means 'no baseline'.
  current:  a bench report (vector of bench rows).
  opts:     {:max-regression-pct d} - how far a p50 may grow before the drift
            counts as a regression. Default 25.0.

  Returns {:ok? bool :regressions [...] :missing [...] :improved [...] :summary str}.

  A regression is a label whose p50 grew by MORE than the threshold. An
  improvement is a label whose p50 fell by MORE than the threshold - the same
  gate in the opposite direction, so neither list carries noise. A missing
  label is one the baseline carried and the current report cannot deliver: the
  row is gone, the binary failed, or the row carries no latency sample.

  :ok? is true only when there are no regressions and nothing is missing."
  ([baseline current] (compare-reports baseline current {}))
  ([baseline current opts]
   (let [threshold (threshold-of opts)
         base-rows (normalize-report baseline)
         cur-rows (normalize-report current)]
     (if (empty? base-rows)
       {:ok? true
        :regressions []
        :missing []
        :improved []
        :summary "no baseline - nothing to compare"}
       (let [base-idx (index-by-label base-rows)
             cur-idx (index-by-label cur-rows)
             entries
             (keep (fn [b-row]
                     (let [label (label-of b-row)
                           c-row (get cur-idx label)
                           b-ms (metric-ms b-row)
                           c-ms (when c-row (metric-ms c-row))]
                       (cond
                         (nil? label) nil
                         (nil? c-row) {:kind :missing :label label
                                       :reason :absent-from-report :baseline-ms b-ms}
                         (not (:ok? c-row)) {:kind :missing :label label
                                             :reason (or (:error c-row) :failed)
                                             :baseline-ms b-ms}
                         (nil? c-ms) {:kind :missing :label label
                                      :reason :no-latency-sample :baseline-ms b-ms}
                         (or (nil? b-ms) (not (pos? b-ms))) nil
                         :else (let [pct (* 100.0 (/ (- c-ms b-ms) b-ms))]
                                 (cond
                                   (> pct threshold) {:kind :regression :label label
                                                     :baseline-ms b-ms :current-ms c-ms
                                                     :regression-pct pct}
                                   (< pct (- threshold)) {:kind :improved :label label
                                                          :baseline-ms b-ms :current-ms c-ms
                                                          :improvement-pct (- pct)}
                                   :else nil)))))
                   base-rows)
             regressions (mapv #(dissoc % :kind)
                                (filter #(and (= :regression (:kind %)) %) entries))
             missing (mapv #(dissoc % :kind)
                           (filter #(and (= :missing (:kind %)) %) entries))
             improved (->> entries
                           (filter #(and (= :improved (:kind %)) %))
                           (sort-by :improvement-pct >)
                           (mapv #(dissoc % :kind)))
             new-labels (count (remove #(contains? base-idx %) (keys cur-idx)))
             ok? (and (empty? regressions) (empty? missing))
             summary (format "%s: %d regressions, %d missing, %d improved, %d new labels (max regression %.1f%%)"
                             (if ok? "healthy" "drift")
                             (count regressions)
                             (count missing)
                             (count improved)
                             new-labels
                             threshold)]
         {:ok? ok?
          :regressions regressions
          :missing missing
          :improved improved
          :summary summary})))))

;; --- baseline store ---------------------------------------------------------

(defn save-baseline!
  "Write `report` to `path` as EDN, atomically: temp file, fsync, rename, and
  owner-only permissions from birth, via bb-agent.atomic-io. A half-written
  baseline is worse than no baseline, so the write is all-or-nothing.
  Returns the path written."
  [path report]
  (let [payload {:saved-at (str (java.time.Instant/now))
                 :reports (normalize-report report)}]
    (atomic/write-private-file! (str path) (pr-str payload))
    (str path)))

(defn load-baseline
  "Read a saved baseline from `path`. Returns the saved map - {:saved-at ...
  :reports [...]} - or nil when the file is absent, blank, unreadable, or
  corrupt. A baseline we cannot read is indistinguishable from a baseline we
  never wrote, and both mean 'nothing to compare'."
  [path]
  (when (and path (not (str/blank? (str path))))
    (let [parsed (atomic/read-edn-safe (str path) nil)]
      (when (map? parsed) parsed))))

;; --- the live check ---------------------------------------------------------

(def ^:private forwarded-bool-keys
  [:include-scan? :include-brain? :include-codegraph? :include-coords?
   :include-file-search? :include-usage-stats? :include-shell-lexer?
   :include-all-kernels?])

(def ^:private forwarded-val-keys
  [:plan :bins
   :scan-bin :brain-bin :codegraph-bin :coords-bin
   :file-search-bin :usage-stats-bin :shell-lexer-bin
   :scan-args :brain-args :codegraph-args :coords-args
   :file-search-args :usage-stats-args :shell-lexer-args])

(defn- build-bench-opts [opts]
  (let [base {:n (long (or (:n opts) 5))}
        with-bools (reduce (fn [acc k]
                             (if (contains? opts k)
                               (assoc acc k (boolean (get opts k)))
                               acc))
                           base
                           forwarded-bool-keys)]
    (reduce (fn [acc k]
              (if (contains? opts k)
                (assoc acc k (get opts k))
                acc))
            with-bools
            forwarded-val-keys)))

(defn check!
  "Run the hybrid benchmark and compare it against the baseline stored at
  `baseline-path`.

  opts: :n (sample count, default 5), :plan / :bins (forwarded to
  blood-bench/compare-hybrid!), :include-scan? / :include-brain? /
  :include-codegraph? / :include-coords? / :include-file-search? /
  :include-usage-stats? / :include-shell-lexer? / :include-all-kernels?
  (forwarded opt-ins for the native kernels, so an operator can drift-watch
  all 9 native Blood binaries), plus explicit `*-bin` and `*-args` overrides,
  :max-regression-pct (threshold, default 25.0), :update-baseline? (when true
  and the check is healthy, the current report replaces the baseline - a drifted
  baseline is never overwritten, or the drift would be forgotten). With none of
  the kernel keys supplied the forwarded bench opts are exactly {:n n} - the
  default three-binary check is untouched.

  Returns the compare-reports result plus :current (the fresh report) and
  :baseline-path. Never throws: a benchmark that fails outright comes back as
  a failed result with the reason in :summary."
  ([baseline-path] (check! baseline-path {}))
  ([baseline-path opts]
   (let [opts (or opts {})
         threshold (threshold-of opts)
         bench-opts (build-bench-opts opts)
         baseline (load-baseline baseline-path)]
     (try
       (let [current (bench/compare-hybrid! bench-opts)
             result (compare-reports baseline current {:max-regression-pct threshold})]
         (when (and (:update-baseline? opts) (:ok? result))
           (save-baseline! baseline-path current))
         (assoc result :current current :baseline-path (str baseline-path)))
       (catch Throwable e
         {:ok? false
          :regressions []
          :missing []
          :improved []
          :summary (str "benchmark failed: " (or (ex-message e) (str e)))
          :baseline-path (str baseline-path)})))))

;; --- rendering --------------------------------------------------------------

(defn- fmt-ms
  "Milliseconds to two decimals; nil renders as a dash because nothing was timed."
  [d]
  (if (number? d) (format "%.2f" (double d)) "-"))

(defn- reason-text
  "Human-readable text for a missing-label reason."
  [reason]
  (cond
    (nil? reason) "unknown"
    (keyword? reason) (name reason)
    :else (str reason)))

(defn format-alerts
  "Render a compare-reports or check! result as plain text.

  One ALERT line per regression, one MISSING line per baseline binary the
  current report cannot deliver, one INFO line per material improvement, and
  a verdict line. opts: :include-improved? (default true) drops the INFO
  lines when false."
  ([result] (format-alerts result {}))
  ([result opts]
   (let [result (or result {})
         opts (or opts {})
         include-improved? (get opts :include-improved? true)
         regressions (vec (:regressions result))
         missing (vec (:missing result))
         improved (vec (:improved result))
         verdict (if (:ok? result) "healthy" "drift")
         lines (concat
                [(str "blood health watch: " verdict)]
                (map (fn [r]
                       (format "ALERT   %s: p50 %s ms -> %s ms (+%.1f%%)"
                               (:label r)
                               (fmt-ms (:baseline-ms r))
                               (fmt-ms (:current-ms r))
                               (:regression-pct r)))
                     regressions)
                (map (fn [m]
                       (format "MISSING %s: %s%s"
                               (:label m)
                               (reason-text (:reason m))
                               (if (number? (:baseline-ms m))
                                 (format " (baseline p50 %s ms)" (fmt-ms (:baseline-ms m)))
                                 "")))
                     missing)
                (when include-improved?
                  (map (fn [i]
                         (format "INFO    %s: p50 %s ms -> %s ms (-%.1f%%)"
                                 (:label i)
                                 (fmt-ms (:baseline-ms i))
                                 (fmt-ms (:current-ms i))
                                 (:improvement-pct i)))
                       improved))
                [(or (:summary result) "no summary")])]
     (str/join "\n" lines))))
