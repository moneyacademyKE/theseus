(ns bb-agent.blood-health-watch-test
  "Tests for the blood health watcher: pure comparison arithmetic, plus
  temp-file round trips for the baseline store and live checks."
  (:require [bb-agent.blood-health-watch :as watch]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest]]))

;; --- helpers ----------------------------------------------------------------

(defn- row
  "One bench row carrying a fixed p50. ok? false simulates a failed binary."
  ([label p50] (row label p50 true))
  ([label p50 ok?]
   {:label label
    :bin label
    :ok? ok?
    :stats (when ok? {:samples 5 :min p50 :p50 p50 :p95 p50 :max p50 :mean p50})
    :error (when-not ok? :binary-missing)}))

(def ^:private tmp-dirs (atom []))

(defn- tmp-dir []
  (let [d (fs/create-temp-dir {:prefix "blood-health-watch"})]
    (swap! tmp-dirs conj d)
    d))

(defn- tmp-file [dir name]
  (str (fs/path (str dir) name)))

(t/use-fixtures :once
  (fn [f]
    (try
      (f)
      (finally
        (doseq [d @tmp-dirs]
          (try (fs/delete-tree d) (catch Exception _ nil)))
        (reset! tmp-dirs [])))))

;; --- compare-reports: the pure core -----------------------------------------

(deftest compare-reports-identical-reports-are-healthy
  (let [r (row "theseus" 10.0)
        res (watch/compare-reports [r] [r])]
    (t/is (true? (:ok? res)))
    (t/is (= [] (:regressions res)))
    (t/is (= [] (:missing res)))
    (t/is (= [] (:improved res)))
    (t/is (string? (:summary res)))))

(deftest compare-reports-flags-regression-beyond-threshold
  (let [res (watch/compare-reports [(row "theseus" 100.0)] [(row "theseus" 200.0)])]
    (t/is (false? (:ok? res)))
    (t/is (= 1 (count (:regressions res))))
    (let [reg (first (:regressions res))]
      (t/is (= "theseus" (:label reg)))
      (t/is (= 100.0 (:baseline-ms reg)))
      (t/is (= 200.0 (:current-ms reg)))
      (t/is (= 100.0 (:regression-pct reg))))))

(deftest compare-reports-does-not-flag-a-drift-at-the-threshold
  ;; 100 -> 125 is exactly +25.0%: at the limit, not over it.
  (let [res (watch/compare-reports [(row "theseus" 100.0)] [(row "theseus" 125.0)])]
    (t/is (true? (:ok? res)))
    (t/is (= [] (:regressions res))))
  ;; One basis point over the limit does trip it.
  (let [res (watch/compare-reports [(row "theseus" 100.0)] [(row "theseus" 125.01)])]
    (t/is (false? (:ok? res)))
    (t/is (= 1 (count (:regressions res))))
    (t/is (< (Math/abs (- 25.01 (:regression-pct (first (:regressions res))))) 0.001))))

(deftest compare-reports-honours-a-custom-threshold
  ;; +10% is noise at the default 25% gate...
  (let [res (watch/compare-reports [(row "theseus" 100.0)] [(row "theseus" 110.0)])]
    (t/is (true? (:ok? res)))
    (t/is (= [] (:regressions res))))
  ;; ...and a regression at a 5% gate.
  (let [res (watch/compare-reports [(row "theseus" 100.0)]
                                   [(row "theseus" 110.0)]
                                   {:max-regression-pct 5.0})]
    (t/is (false? (:ok? res)))
    (t/is (= 1 (count (:regressions res))))
    (t/is (= 10.0 (:regression-pct (first (:regressions res)))))))

(deftest compare-reports-detects-a-missing-binary
  ;; The row is simply gone from the current report.
  (let [res (watch/compare-reports [(row "theseus" 10.0)] [])]
    (t/is (false? (:ok? res)))
    (t/is (= 1 (count (:missing res))))
    (let [m (first (:missing res))]
      (t/is (= "theseus" (:label m)))
      (t/is (= :absent-from-report (:reason m)))
      (t/is (= 10.0 (:baseline-ms m))))))

(deftest compare-reports-detects-a-binary-that-failed
  (let [res (watch/compare-reports [(row "bloodbankai" 4.0)]
                                   [(row "bloodbankai" 4.0 false)])]
    (t/is (false? (:ok? res)))
    (t/is (= 1 (count (:missing res))))
    (t/is (= :binary-missing (:reason (first (:missing res)))))))

(deftest compare-reports-detects-a-row-without-a-latency-sample
  (let [broken {:label "bloodunison" :bin "bloodunison" :ok? true :stats nil :error nil}
        res (watch/compare-reports [(row "bloodunison" 3.0)] [broken])]
    (t/is (false? (:ok? res)))
    (t/is (= :no-latency-sample (:reason (first (:missing res)))))))

(deftest compare-reports-records-material-improvements
  (let [res (watch/compare-reports [(row "bloodunison" 100.0)] [(row "bloodunison" 25.0)])]
    (t/is (true? (:ok? res)))
    (t/is (= 1 (count (:improved res))))
    (let [imp (first (:improved res))]
      (t/is (= "bloodunison" (:label imp)))
      (t/is (= 100.0 (:baseline-ms imp)))
      (t/is (= 25.0 (:current-ms imp)))
      (t/is (= 75.0 (:improvement-pct imp))))))

(deftest compare-reports-ignores-an-immaterial-improvement
  ;; The gate is symmetric and strict: exactly -25.0% sits ON the limit, so it
  ;; is neither an alert nor an improvement, exactly as +25.0% is neither.
  (let [res (watch/compare-reports [(row "theseus" 100.0)] [(row "theseus" 99.0)])]
    (t/is (true? (:ok? res)))
    (t/is (= [] (:improved res))))
  (let [res (watch/compare-reports [(row "theseus" 100.0)] [(row "theseus" 75.0)])]
    (t/is (true? (:ok? res)))
    (t/is (= [] (:improved res))))
  ;; One basis point past the limit is an improvement.
  (let [res (watch/compare-reports [(row "theseus" 100.0)] [(row "theseus" 74.99)])]
    (t/is (true? (:ok? res)))
    (t/is (= 1 (count (:improved res))))
    (t/is (< (Math/abs (- 25.01 (:improvement-pct (first (:improved res))))) 0.001))))

(deftest compare-reports-without-a-baseline-is-healthy-and-says-so
  (doseq [baseline [nil [] {}]]
    (let [res (watch/compare-reports baseline [(row "theseus" 10.0)])]
      (t/is (true? (:ok? res)))
      (t/is (= [] (:regressions res)))
      (t/is (= [] (:missing res)))
      (t/is (= [] (:improved res)))
      (t/is (str/includes? (:summary res) "no baseline")))))

(deftest compare-reports-accepts-a-saved-baseline-map
  (let [res (watch/compare-reports {:saved-at "2026-12-13T00:00:00Z"
                                    :reports [(row "theseus" 100.0)]}
                                   [(row "theseus" 400.0)])]
    (t/is (false? (:ok? res)))
    (t/is (= 1 (count (:regressions res))))))

(deftest compare-reports-is-pure
  (let [base [(row "theseus" 100.0)]
        cur [(row "theseus" 400.0)]
        base-snapshot (pr-str base)
        cur-snapshot (pr-str cur)]
    (watch/compare-reports base cur)
    (t/is (= base-snapshot (pr-str base)))
    (t/is (= cur-snapshot (pr-str cur)))))

(deftest compare-reports-skips-a-zero-baseline-latency
  ;; A zero baseline cannot carry a percentage; it must not blow up or fire.
  (let [res (watch/compare-reports [(row "theseus" 0.0)] [(row "theseus" 5.0)])]
    (t/is (true? (:ok? res)))
    (t/is (= [] (:regressions res)))
    (t/is (= [] (:improved res)))))

(deftest compare-reports-counts-labels-the-baseline-never-had
  (let [res (watch/compare-reports [(row "theseus" 100.0)]
                                   [(row "theseus" 100.0)
                                    (row "bloodbankai" 4.0)])]
    (t/is (true? (:ok? res)))
    (t/is (str/includes? (:summary res) "1 new labels"))))

(deftest compare-reports-summary-states-the-counts
  (let [res (watch/compare-reports [(row "theseus" 100.0) (row "bloodbankai" 4.0)]
                                   [(row "theseus" 400.0)])]
    (t/is (str/includes? (:summary res) "drift"))
    (t/is (str/includes? (:summary res) "1 regressions"))
    (t/is (str/includes? (:summary res) "1 missing"))
    (t/is (str/includes? (:summary res) "25.0%"))))

(deftest compare-reports-ignores-rows-without-a-label
  (let [res (watch/compare-reports [{:label nil :ok? true :stats {:p50 1.0}}]
                                   [{:label nil :ok? true :stats {:p50 1.0}}])]
    (t/is (true? (:ok? res)))
    (t/is (= [] (:regressions res)))
    (t/is (= [] (:missing res)))))

(deftest compare-reports-with-an-empty-current-report-marks-everything-missing
  (let [res (watch/compare-reports [(row "theseus" 10.0) (row "bloodbankai" 4.0)] [])]
    (t/is (false? (:ok? res)))
    (t/is (= 2 (count (:missing res))))
    (t/is (= #{"theseus" "bloodbankai"} (set (map :label (:missing res)))))))

;; --- baseline store: temp-file round trips ----------------------------------

(deftest save-and-load-round-trip
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        reports [(row "theseus" 10.5) (row "bloodbankai" 2.25)]]
    (t/is (= path (watch/save-baseline! path reports)))
    (t/is (fs/exists? path))
    (let [loaded (watch/load-baseline path)]
      (t/is (map? loaded))
      (t/is (= 2 (count (:reports loaded))))
      (t/is (= 10.5 (get-in loaded [:reports 0 :stats :p50])))
      (t/is (= "theseus" (get-in loaded [:reports 0 :label])))
      (t/is (string? (:saved-at loaded))))))

(deftest save-baseline-leaves-no-temp-debris-behind
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")]
    (watch/save-baseline! path [(row "theseus" 10.0)])
    (t/is (= ["baseline.edn"] (mapv #(str (fs/file-name %))
                                   (fs/list-dir (str dir)))))))

(deftest load-baseline-on-a-missing-file-is-nil
  (let [dir (tmp-dir)
        path (tmp-file dir "never-written.edn")]
    (t/is (nil? (watch/load-baseline path)))
    (t/is (nil? (watch/load-baseline nil)))
    (t/is (nil? (watch/load-baseline "")))))

(deftest load-baseline-on-a-corrupt-file-is-nil
  (let [dir (tmp-dir)
        path (tmp-file dir "corrupt.edn")]
    (spit path "{:this is not edn at all")
    (t/is (nil? (watch/load-baseline path)))))

(deftest load-baseline-on-a-blank-file-is-nil
  (let [dir (tmp-dir)
        path (tmp-file dir "blank.edn")]
    (spit path "   \n")
    (t/is (nil? (watch/load-baseline path)))))

(deftest load-baseline-on-a-non-map-payload-is-nil
  (let [dir (tmp-dir)
        path (tmp-file dir "vector.edn")]
    (spit path "[1 2 3]")
    (t/is (nil? (watch/load-baseline path)))))

(deftest save-baseline-creates-the-parent-directory
  (let [dir (tmp-dir)
        path (tmp-file dir "nested/deeper/baseline.edn")]
    (watch/save-baseline! path [(row "theseus" 10.0)])
    (t/is (fs/exists? path))
    (t/is (= 1 (count (:reports (watch/load-baseline path)))))))

;; --- check!: the live path --------------------------------------------------

(deftest check!-is-healthy-against-a-slow-baseline
  ;; The baseline claims 100s; the live measurement is a couple of milliseconds.
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")]
    (t/is (fs/exists? "/bin/echo"))
    (watch/save-baseline! path [(row "theseus" 100000.0)])
    (let [res (watch/check! path {:n 2
                                  :bins {"theseus" {:bin "/bin/echo" :args ["hi"]}}})]
      (t/is (true? (:ok? res)))
      (t/is (= [] (:regressions res)))
      (t/is (= [] (:missing res)))
      (t/is (= path (:baseline-path res)))
      (t/is (vector? (:current res))))))

(deftest check!-flags-a-regression-against-a-fast-baseline
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")]
    (watch/save-baseline! path [(row "theseus" 0.001)])
    (let [res (watch/check! path {:n 2
                                  :bins {"theseus" {:bin "/bin/echo" :args ["hi"]}}})]
      (t/is (false? (:ok? res)))
      (t/is (= 1 (count (:regressions res))))
      (t/is (= "theseus" (:label (first (:regressions res))))))))

(deftest check!-flags-a-missing-binary
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")]
    (watch/save-baseline! path [(row "theseus" 10.0)])
    (let [res (watch/check! path {:n 2
                                  :bins {"theseus" {:bin "/nonexistent/definitely-not-here"
                                                    :args []}}})]
      (t/is (false? (:ok? res)))
      (t/is (= 1 (count (:missing res))))
      (t/is (= :binary-missing (:reason (first (:missing res))))))))

(deftest check!-without-a-baseline-is-healthy
  (let [dir (tmp-dir)
        path (tmp-file dir "absent.edn")
        res (watch/check! path {:n 2
                                :bins {"theseus" {:bin "/bin/echo" :args ["hi"]}}})]
    (t/is (not (fs/exists? path)))
    (t/is (true? (:ok? res)))
    (t/is (str/includes? (:summary res) "no baseline"))
    (t/is (= [] (:regressions res)))
    (t/is (= [] (:missing res)))))

(deftest check!-updates-the-baseline-only-when-healthy
  (let [dir (tmp-dir)
        healthy-path (tmp-file dir "healthy.edn")
        drifted-path (tmp-file dir "drifted.edn")]
    ;; Healthy check: the baseline is rewritten with the fresh measurement.
    (watch/save-baseline! healthy-path [(row "theseus" 100000.0)])
    (let [res (watch/check! healthy-path {:n 2
                                          :update-baseline? true
                                          :bins {"theseus" {:bin "/bin/echo" :args ["hi"]}}})]
      (t/is (true? (:ok? res)))
      (let [p50 (get-in (watch/load-baseline healthy-path) [:reports 0 :stats :p50])]
        (t/is (number? p50))
        (t/is (< p50 100000.0))))
    ;; Drifted check: the baseline is left exactly as it was, so the drift is
    ;; remembered instead of being overwritten by the bad measurement.
    (watch/save-baseline! drifted-path [(row "theseus" 0.001)])
    (let [before (slurp drifted-path)
          res (watch/check! drifted-path {:n 2
                                          :update-baseline? true
                                          :bins {"theseus" {:bin "/bin/echo" :args ["hi"]}}})]
      (t/is (false? (:ok? res)))
      (t/is (= before (slurp drifted-path))))))

;; --- format-alerts ----------------------------------------------------------

(deftest format-alerts-renders-alert-missing-and-info-lines
  (let [res {:ok? false
             :regressions [{:label "theseus" :baseline-ms 100.0 :current-ms 200.0
                            :regression-pct 100.0}]
             :missing [{:label "bloodbankai" :reason :binary-missing :baseline-ms 5.0}]
             :improved [{:label "bloodunison" :baseline-ms 4.0 :current-ms 1.0
                         :improvement-pct 75.0}]
             :summary "drift: 1 regressions, 1 missing, 1 improved, 0 new labels (max regression 25.0%)"}
        out (watch/format-alerts res)]
    (t/is (string? out))
    (t/is (str/includes? out "blood health watch: drift"))
    (t/is (str/includes? out "ALERT"))
    (t/is (str/includes? out "theseus"))
    (t/is (str/includes? out "+100.0%"))
    (t/is (str/includes? out "MISSING"))
    (t/is (str/includes? out "binary-missing"))
    (t/is (str/includes? out "INFO"))
    (t/is (str/includes? out "-75.0%"))
    (t/is (str/includes? out "max regression 25.0%"))))

(deftest format-alerts-can-drop-the-improved-lines
  (let [res {:ok? true
             :regressions []
             :missing []
             :improved [{:label "bloodunison" :baseline-ms 4.0 :current-ms 1.0
                         :improvement-pct 75.0}]
             :summary "healthy: 0 regressions, 0 missing, 1 improved, 0 new labels (max regression 25.0%)"}]
    (t/is (str/includes? (watch/format-alerts res) "INFO"))
    (t/is (not (str/includes? (watch/format-alerts res {:include-improved? false}) "INFO")))
    (t/is (str/includes? (watch/format-alerts res {:include-improved? false}) "blood health watch: healthy"))))

(deftest format-alerts-survives-an-empty-result
  (t/is (string? (watch/format-alerts nil)))
  (t/is (string? (watch/format-alerts {})))
  (t/is (str/includes? (watch/format-alerts {}) "no summary")))

(deftest resolve-baseline-path-precedence
  (t/is (= "/opt/explicit.edn"
           (watch/resolve-baseline-path
            {:baseline-path "/opt/explicit.edn" :baseline "/opt/alt.edn"}
            {watch/baseline-env-var "/opt/env.edn"})))
  (t/is (= "/opt/alt.edn"
           (watch/resolve-baseline-path
            {:baseline-path "   " :baseline "/opt/alt.edn"}
            {watch/baseline-env-var "/opt/env.edn"})))
  (t/is (= "/opt/env.edn"
           (watch/resolve-baseline-path
            {:baseline "  "}
            {watch/baseline-env-var "/opt/env.edn"})))
  (t/is (= (watch/default-baseline-path)
           (watch/resolve-baseline-path {} {watch/baseline-env-var "  "}))))
