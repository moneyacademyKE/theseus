(ns bb-agent.blood-health-watch-kernels-test
  "Tests for the kernel opt-in forwarding in blood-health-watch/check!.

  Two seams are under test:

    - the forwarding seam: :include-scan? / :include-brain? / :scan-bin /
      :brain-bin reach blood-bench/compare-hybrid! (captured with with-redefs),
      while a default check! forwards exactly {:n n} - no kernel key at all;
    - the live seam: with the real compare-hybrid! and /bin/echo standing in for
      all five binaries, a five-row baseline is saved and a drifted kernel row
      is caught."
  (:require [bb-agent.blood-bench :as bench]
            [bb-agent.blood-health-watch :as watch]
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

(def ^:private kernel-labels
  ["blood-session-scan" "blood-brain-search"])

(def ^:private three-labels ["theseus" "bloodbankai" "bloodunison"])

(defn- rows-for [labels p50]
  (mapv #(row % p50) labels))

(def ^:private rows-3 (rows-for three-labels 10.0))

(def ^:private rows-5 (rows-for (into three-labels kernel-labels) 10.0))

(def ^:private echo-bins
  {"theseus" {:bin "/bin/echo" :args ["hi"]}
   "bloodbankai" {:bin "/bin/echo" :args ["help"]}
   "bloodunison" {:bin "/bin/echo" :args ["version"]}})

(defn- kernel-check-opts
  "Live check! opts that benchmark all five hybrid binaries using /bin/echo as
  every binary, so the test never depends on a native build being present."
  [extra]
  (merge {:n 1
          :bins echo-bins
          :include-scan? true
          :include-brain? true
          :scan-bin "/bin/echo"
          :brain-bin "/bin/echo"}
         extra))

(def ^:private tmp-dirs (atom []))

(defn- tmp-dir []
  (let [d (fs/create-temp-dir {:prefix "blood-watch-kernels"})]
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

(defn- capture-check!
  "Run check! with compare-hybrid! stubbed by `rows`, recording the bench opts
  check! forwarded. Returns {:opts ... :result ...}."
  ([path opts rows] (capture-check! path opts rows nil))
  ([path opts rows baseline]
   (let [seen (atom nil)]
     (when baseline (watch/save-baseline! path baseline))
     (with-redefs [bench/compare-hybrid! (fn [bench-opts]
                                           (reset! seen bench-opts)
                                           rows)]
       (let [result (watch/check! path opts)]
         {:opts @seen :result result})))))

;; --- forwarding seam: what reaches compare-hybrid! --------------------------

(deftest check!-default-forwards-exactly-n-and-nothing-else
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        {:keys [opts result]} (capture-check! path {:n 2} rows-3)]
    (t/is (= {:n 2} opts))
    (t/is (not (contains? opts :include-scan?)))
    (t/is (not (contains? opts :include-brain?)))
    (t/is (not (contains? opts :scan-bin)))
    (t/is (not (contains? opts :brain-bin)))
    (t/is (not (contains? opts :plan)))
    (t/is (not (contains? opts :bins)))
    ;; The default path still reports on the three-binary report.
    (t/is (= 3 (count (:current result))))
    (t/is (true? (:ok? result)))
    (t/is (= path (:baseline-path result)))))

(deftest check!-defaults-n-to-five-when-absent
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        {:keys [opts]} (capture-check! path {} rows-3)]
    (t/is (= {:n 5} opts))))

(deftest check!-forwards-the-scan-opt-in-and-scan-bin
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        {:keys [opts result]}
        (capture-check! path {:n 3
                              :include-scan? true
                              :scan-bin "/opt/bin/blood-session-scan"}
                        (rows-for (conj three-labels "blood-session-scan") 10.0))]
    (t/is (true? (:include-scan? opts)))
    (t/is (= "/opt/bin/blood-session-scan" (:scan-bin opts)))
    (t/is (= 3 (:n opts)))
    (t/is (not (contains? opts :include-brain?)))
    (t/is (not (contains? opts :brain-bin)))
    (t/is (= 4 (count (:current result))))
    (t/is (= "blood-session-scan" (:label (last (:current result)))))))

(deftest check!-forwards-the-brain-opt-in-and-brain-bin
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        {:keys [opts result]}
        (capture-check! path {:n 1
                              :include-brain? true
                              :brain-bin "/opt/bin/blood-brain-search"}
                        (rows-for (conj three-labels "blood-brain-search") 10.0))]
    (t/is (true? (:include-brain? opts)))
    (t/is (= "/opt/bin/blood-brain-search" (:brain-bin opts)))
    (t/is (not (contains? opts :include-scan?)))
    (t/is (not (contains? opts :scan-bin)))
    (t/is (= 4 (count (:current result))))
    (t/is (= "blood-brain-search" (:label (last (:current result)))))))

(deftest check!-forwards-both-kernel-opt-ins-alongside-plan-and-bins
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        plan {"theseus" {:bin "/bin/echo" :args ["a"]}}
        bins {"theseus" {:bin "/bin/echo" :args ["b"]}}
        {:keys [opts result]}
        (capture-check! path {:n 4
                              :plan plan
                              :bins bins
                              :include-scan? true
                              :include-brain? true
                              :scan-bin "/opt/scan"
                              :brain-bin "/opt/brain"}
                        rows-5)]
    (t/is (= plan (:plan opts)))
    (t/is (= bins (:bins opts)))
    (t/is (= 4 (:n opts)))
    (t/is (true? (:include-scan? opts)))
    (t/is (true? (:include-brain? opts)))
    (t/is (= "/opt/scan" (:scan-bin opts)))
    (t/is (= "/opt/brain" (:brain-bin opts)))
    (t/is (= (into three-labels kernel-labels) (mapv :label (:current result))))))

(deftest check!-normalizes-nil-kernel-opt-ins-to-false
  ;; A nil :include-scan? must not be forwarded as nil and must not turn the
  ;; default three-binary check into a kernel check.
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        {:keys [opts]} (capture-check! path {:n 2 :include-scan? nil :include-brain? nil}
                                       rows-3)]
    (t/is (false? (:include-scan? opts)))
    (t/is (false? (:include-brain? opts)))
    (t/is (= 2 (:n opts)))))

(deftest check!-forwards-scan-bin-even-when-the-flag-is-false
  ;; The bin override is forwarded as given; compare-hybrid! decides whether it
  ;; is consulted. Nothing is silently dropped at this seam.
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        {:keys [opts]} (capture-check! path {:n 2
                                             :include-brain? false
                                             :brain-bin "/opt/brain"}
                                       rows-3)]
    (t/is (false? (:include-brain? opts)))
    (t/is (= "/opt/brain" (:brain-bin opts)))))

;; --- five-row comparison semantics ------------------------------------------

(deftest check!-detects-a-kernel-regression-against-a-five-row-baseline
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        drifted (mapv (fn [r]
                        (if (= "blood-brain-search" (:label r)) (row "blood-brain-search" 200.0) r))
                      rows-5)
        {:keys [result]} (capture-check! path {:n 1
                                               :include-scan? true
                                               :include-brain? true
                                               :scan-bin "/opt/scan"
                                               :brain-bin "/opt/brain"}
                                         drifted rows-5)]
    (t/is (false? (:ok? result)))
    (t/is (= 1 (count (:regressions result))))
    (t/is (= "blood-brain-search" (:label (first (:regressions result)))))
    (t/is (= 1900.0 (:regression-pct (first (:regressions result)))))
    (t/is (= [] (:missing result)))))

(deftest check!-reports-a-missing-kernel-binary
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        broken (mapv (fn [r]
                       (if (= "blood-session-scan" (:label r))
                         (row "blood-session-scan" 10.0 false)
                         r))
                     rows-5)
        {:keys [result]} (capture-check! path {:n 1 :include-scan? true} broken rows-5)]
    (t/is (false? (:ok? result)))
    (t/is (= 1 (count (:missing result))))
    (t/is (= "blood-session-scan" (:label (first (:missing result)))))
    (t/is (= :binary-missing (:reason (first (:missing result)))))))

(deftest check!-counts-kernel-rows-as-new-labels-when-they-were-not-baselined
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        {:keys [result]} (capture-check! path {:n 1 :include-scan? true :include-brain? true}
                                         rows-5 rows-3)]
    (t/is (true? (:ok? result)))
    (t/is (= [] (:regressions result)))
    (t/is (= [] (:missing result)))
    (t/is (str/includes? (:summary result) "2 new labels"))))

;; --- live seam: the real compare-hybrid! over all five binaries -------------

(deftest check!-benchmarks-all-five-binary-rows-live
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        res (watch/check! path (kernel-check-opts {}))]
    (t/is (true? (:ok? res)))
    (t/is (str/includes? (:summary res) "no baseline"))
    (t/is (= (into three-labels kernel-labels) (mapv :label (:current res))))
    (t/is (every? :ok? (:current res)))
    (t/is (every? #(number? (get-in % [:stats :p50])) (:current res)))))

(deftest check!-default-live-path-still-produces-exactly-three-rows
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        res (watch/check! path {:n 1 :bins echo-bins})]
    (t/is (true? (:ok? res)))
    (t/is (= three-labels (mapv :label (:current res))))))

(deftest check!-updates-a-five-row-baseline-when-healthy
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")]
    (watch/save-baseline! path (rows-for (into three-labels kernel-labels) 100000.0))
    (let [res (watch/check! path (kernel-check-opts {:update-baseline? true}))]
      (t/is (true? (:ok? res)))
      (t/is (= 5 (count (:current res))))
      (let [loaded (watch/load-baseline path)
            p50s (mapv #(get-in % [:stats :p50]) (:reports loaded))]
        (t/is (= 5 (count (:reports loaded))))
        (t/is (= (into three-labels kernel-labels)
                 (mapv :label (:reports loaded))))
        (t/is (every? #(< % 100000.0) p50s))))))

(deftest check!-flags-a-regressed-kernel-against-a-fast-baseline-live
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        fast (mapv (fn [r]
                     (if (= "blood-brain-search" (:label r))
                       (row "blood-brain-search" 0.001)
                       r))
                   (rows-for (into three-labels kernel-labels) 100000.0))]
    (watch/save-baseline! path fast)
    (let [res (watch/check! path (kernel-check-opts {}))]
      (t/is (false? (:ok? res)))
      (t/is (= 1 (count (:regressions res))))
      (t/is (= "blood-brain-search" (:label (first (:regressions res)))))
      ;; Drift means the baseline is left untouched even with :update-baseline?.
      (let [before (slurp path)
            res2 (watch/check! path (kernel-check-opts {:update-baseline? true}))]
        (t/is (false? (:ok? res2)))
        (t/is (= before (slurp path)))))))

(deftest format-alerts-names-the-drifted-kernel
  (let [dir (tmp-dir)
        path (tmp-file dir "baseline.edn")
        fast (mapv (fn [r]
                     (if (= "blood-session-scan" (:label r))
                       (row "blood-session-scan" 0.001)
                       r))
                   (rows-for (into three-labels kernel-labels) 100000.0))]
    (watch/save-baseline! path fast)
    (let [out (watch/format-alerts (watch/check! path (kernel-check-opts {})))]
      (t/is (str/includes? out "blood health watch: drift"))
      (t/is (str/includes? out "ALERT"))
      (t/is (str/includes? out "blood-session-scan")))))
