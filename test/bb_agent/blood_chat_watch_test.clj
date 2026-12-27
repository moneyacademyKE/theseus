(ns bb-agent.blood-chat-watch-test
  "Unit tests for the `/blood watch` chat surface.

  Parsing is tested purely; the health watch and the benchmark are reached
  through with-redefs, so no test ever spawns a real binary, writes a real
  baseline, or touches a real home directory."
  (:require [bb-agent.blood-bench :as bench]
            [bb-agent.blood-chat :as chat]
            [bb-agent.blood-health-watch :as watch]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; ---------------------------------------------------------------------------
;; Fakes: every seam is reached through a redefined var, never a binary.
;; ---------------------------------------------------------------------------

(defn- check-says
  "Run the handler with a fake health watch; returns [text seen]."
  [result text opts]
  (let [seen (atom nil)]
    (with-redefs [watch/check! (fn [path o]
                                 (reset! seen [path o])
                                 result)]
      [(chat/handle-command! text opts) @seen])))

(defn- save-says
  "Run the handler with fake bench + save seams.
  Returns [text bench-opts-seen save-args-seen]."
  [report text opts]
  (let [bench-seen (atom nil)
        save-seen (atom nil)]
    (with-redefs [bench/compare-hybrid! (fn [o] (reset! bench-seen o) report)
                  watch/save-baseline! (fn [path rep]
                                         (reset! save-seen [path rep])
                                         path)]
      [(chat/handle-command! text opts) @bench-seen @save-seen])))

;; ---------------------------------------------------------------------------
;; parse-command: pure
;; ---------------------------------------------------------------------------

(deftest parse-command-reads-the-watch-subcommand
  (testing "a bare watch is a check, not a save"
    (is (= {:command :watch :save? false :args []}
           (chat/parse-command "/blood watch"))))
  (testing "--save flips it"
    (is (= {:command :watch :save? true :args []}
           (chat/parse-command "/blood watch --save"))))
  (testing "the flag is case-insensitive and the rest stays as args"
    (is (= {:command :watch :save? true :args ["now"]}
           (chat/parse-command "/blood watch --SAVE now"))))
  (testing "--save and --apply are different switches"
    (is (= {:command :watch :save? false :args ["--apply"]}
           (chat/parse-command "/blood watch --apply"))))
  (testing "watch is not confused with a near-miss subcommand"
    (is (= :unknown (:command (chat/parse-command "/blood watchx"))))
    (is (= :unknown (:command (chat/parse-command "/blood watcher")))))
  (testing "a @bot suffix does not change the parse"
    (is (= {:command :watch :save? true :args []}
           (chat/parse-command "/blood@theseus_bot watch --save")))))

(deftest usage-text-lists-the-watch-subcommand
  (let [usage (chat/usage-text)]
    (is (str/includes? usage "/blood watch"))
    (is (str/includes? usage "--save"))))

;; ---------------------------------------------------------------------------
;; handle-command!: watch (check)
;; ---------------------------------------------------------------------------

(deftest watch-checks-against-the-saved-baseline
  (let [[out seen] (check-says {:ok? true
                                 :regressions [] :missing [] :improved []
                                 :summary "healthy: 0 regressions, 0 missing, 0 improved, 0 new labels (max regression 25.0%)"}
                                "/blood watch"
                                {:baseline "/tmp/w8-baseline.edn"})]
    (is (str/includes? out "clean"))
    (is (not (str/includes? out "ALERT")))
    (is (= "/tmp/w8-baseline.edn" (first seen)))
    (is (= {} (second seen)))))

(deftest watch-uses-the-default-baseline-path-when-none-is-named
  (let [[_ seen] (check-says {:ok? true :summary "healthy: 0 regressions"}
                              "/blood watch" {})]
    (is (str/ends-with? (first seen) "/.theseus/blood_bench_baseline.edn"))))

(deftest watch-renders-drift-with-the-alert-table
  (let [[out _] (check-says {:ok? false
                             :regressions [{:label "bloodbankai"
                                            :baseline-ms 10.0
                                            :current-ms 40.0
                                            :regression-pct 300.0}]
                             :missing [] :improved []
                             :summary "drift: 1 regressions, 0 missing, 0 improved, 0 new labels (max regression 25.0%)"}
                            "/blood watch"
                            {:baseline "/tmp/w8-drift.edn"})]
    (is (str/includes? out "ALERT"))
    (is (str/includes? out "bloodbankai"))
    (is (str/includes? out "drift"))))

(deftest watch-reports-a-missing-binary-as-a-missing-row
  (let [[out _] (check-says {:ok? false
                             :regressions []
                             :missing [{:label "bloodbankai"
                                        :reason :binary-missing
                                        :baseline-ms 12.0}]
                             :improved []
                             :summary "drift: 0 regressions, 1 missing, 0 improved, 0 new labels (max regression 25.0%)"}
                            "/blood watch"
                            {:baseline "/tmp/w8-missing.edn"})]
    (is (str/includes? out "MISSING"))
    (is (str/includes? out "bloodbankai"))
    (is (not (str/includes? out "Exception")))))

(deftest watch-with-no-baseline-says-so-instead-of-claiming-health
  (let [[out _] (check-says {:ok? true :regressions [] :missing [] :improved []
                             :summary "no baseline - nothing to compare"}
                            "/blood watch"
                            {:baseline "/tmp/w8-none.edn"})]
    (is (str/includes? out "no baseline"))
    (is (str/includes? out "--save"))
    (is (not (str/includes? out "clean")))))

;; ---------------------------------------------------------------------------
;; handle-command!: watch --save
;; ---------------------------------------------------------------------------

(deftest watch-save-records-a-fresh-benchmark-as-the-baseline
  (let [rows [{:label "theseus" :ok? true :stats {:p50 100.0} :error nil}
              {:label "bloodbankai" :ok? true :stats {:p50 5.0} :error nil}]
        [out bench-seen save-seen]
        (save-says rows "/blood watch --save"
                   {:baseline "/tmp/w8-save.edn" :watch {:n 3}})]
    (is (str/includes? out "Baseline saved"))
    (is (str/includes? out "/tmp/w8-save.edn"))
    (is (str/includes? out "2 rows"))
    (is (= {:n 3} bench-seen))
    (is (= "/tmp/w8-save.edn" (first save-seen)))
    (is (= rows (second save-seen)))))

(deftest watch-save-uses-the-default-baseline-path
  (let [[_ _ save-seen] (save-says [] "/blood watch --save" {})]
    (is (str/ends-with? (first save-seen) "/.theseus/blood_bench_baseline.edn"))))

(deftest watch-save-benchmarks-once
  (let [calls (atom 0)]
    (with-redefs [bench/compare-hybrid! (fn [_] (swap! calls inc) [])
                  watch/save-baseline! (fn [_ _] "/tmp/w8-once.edn")]
      (chat/handle-command! "/blood watch --save" {:baseline "/tmp/w8-once.edn"}))
    (is (= 1 @calls))))

;; ---------------------------------------------------------------------------
;; handle-command!: watch never throws at the operator
;; ---------------------------------------------------------------------------

(deftest watch-survives-a-throwing-check
  (let [out (with-redefs [watch/check! (fn [_ _] (throw (ex-info "watch died" {})))]
              (chat/handle-command! "/blood watch" {}))]
    (is (str/includes? out "watch died"))
    (is (not (str/includes? out "Exception")))))

(deftest watch-survives-a-throwing-benchmark
  (let [out (with-redefs [bench/compare-hybrid! (fn [_] (throw (ex-info "bench died" {})))]
              (chat/handle-command! "/blood watch --save" {}))]
    (is (str/includes? out "bench died"))
    (is (not (str/includes? out "Exception")))))

(deftest watch-survives-a-throwing-save
  (let [out (with-redefs [bench/compare-hybrid! (fn [_] [])
                           watch/save-baseline! (fn [_ _]
                                                  (throw (ex-info "save died" {})))]
              (chat/handle-command! "/blood watch --save" {}))]
    (is (str/includes? out "save died"))
    (is (not (str/includes? out "Exception")))))
