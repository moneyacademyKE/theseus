(ns bb-agent.blood-bench-test
  (:require [bb-agent.test-support :refer [live]]
            [bb-agent.blood-bench :as bench]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest]]))

;; --- summarize (pure) -------------------------------------------------------

(deftest summarize-on-empty-is-nil
  (t/is (nil? (bench/summarize [])))
  (t/is (nil? (bench/summarize nil)))
  (t/is (nil? (bench/summarize [nil]))))

(deftest summarize-computes-stats
  (let [s (bench/summarize [10 20 30 40 50])]
    (t/is (= 5 (:samples s)))
    (t/is (= 10.0 (:min s)))
    (t/is (= 30.0 (:p50 s)))
    (t/is (= 50.0 (:p95 s)))
    (t/is (= 50.0 (:max s)))
    (t/is (= 30.0 (:mean s)))
    (t/is (every? double? [(:min s) (:p50 s) (:p95 s) (:max s) (:mean s)]))))

(deftest summarize-sorts-unsorted-input
  (let [s (bench/summarize [50 10 30])]
    (t/is (= 10.0 (:min s)))
    (t/is (= 30.0 (:p50 s)))
    (t/is (= 50.0 (:max s)))
    (t/is (= 30.0 (:mean s)))))

(deftest summarize-nearest-rank-percentiles
  ;; n=20: p95 lands on the 19th smallest value, not on the max.
  (let [s (bench/summarize (range 1 21))]
    (t/is (= 20 (:samples s)))
    (t/is (= 1.0 (:min s)))
    (t/is (= 10.0 (:p50 s)))
    (t/is (= 19.0 (:p95 s)))
    (t/is (= 20.0 (:max s)))
    (t/is (= 10.5 (:mean s)))))

(deftest summarize-is-pure
  (let [samples [3.5 1.25 9.0]]
    (t/is (= (bench/summarize samples) (bench/summarize samples)))
    (t/is (= [3.5 1.25 9.0] samples))))

;; --- sample-call ------------------------------------------------------------

(deftest sample-call-returns-n-doubles
  (let [r (bench/sample-call 3 (fn [] (Thread/sleep 1)))]
    (t/is (= 3 (count r)))
    (t/is (every? double? r))
    (t/is (every? #(>= % 0.0) r))))

(deftest sample-call-measures-elapsed-time
  (let [r (bench/sample-call 2 (fn [] (Thread/sleep 5)))]
    (t/is (= 2 (count r)))
    (t/is (every? #(> % 0.0) r))))

(deftest sample-call-with-zero-samples-is-empty
  (t/is (= [] (bench/sample-call 0 (fn [] (throw (ex-info "must not run" {})))))))

;; --- bench-binary! ----------------------------------------------------------

(deftest bench-binary-missing-is-graceful
  (let [r (bench/bench-binary! "ghost" "/nonexistent/definitely-not-here" [] 2)]
    (t/is (= "ghost" (:label r)))
    (t/is (= "/nonexistent/definitely-not-here" (:bin r)))
    (t/is (false? (:ok? r)))
    (t/is (nil? (:stats r)))
    (t/is (= :binary-missing (:error r)))))

(deftest bench-binary-missing-name-on-path-is-graceful
  (let [r (bench/bench-binary! "ghost" "definitely-not-a-real-binary-name-xyz" [] 2)]
    (t/is (false? (:ok? r)))
    (t/is (= :binary-missing (:error r)))))

(deftest bench-binary-runs-a-real-binary
  ;; /bin/echo is the cheapest real process on the box: a smoke test of the
  ;; process seam that does not depend on the hybrid binaries being installed.
  (live (bench/available? "/bin/echo")
    (let [r (bench/bench-binary! "echo" "/bin/echo" ["hello"] 2)]
      (t/is (true? (:ok? r)))
      (t/is (nil? (:error r)))
      (t/is (= 2 (:samples (:stats r))))
      (t/is (pos? (:min (:stats r))))
      (t/is (<= (:min (:stats r)) (:max (:stats r)))))))

;; --- compare-hybrid! (live smoke, guarded by availability) -------------------

(deftest compare-hybrid-lives-or-reports-missing
  (let [results (bench/compare-hybrid! {:n 2})]
    (t/is (= 3 (count results)))
    (t/is (= ["theseus" "bloodbankai" "bloodunison"] (mapv :label results)))
    (t/is (every? #(contains? % :stats) results))
    (t/is (every? #(contains? % :error) results))
    ;; A missing binary is reported, never thrown.
    (t/is (every? #(or (:ok? %) (some? (:error %))) results))
    ;; If the binary is on disk, we must not claim it is missing.
    (t/is (every? #(not= :binary-missing (:error %))
                  (filter #(bench/available? (:bin %)) results)))
    (when (every? :ok? results)
      (t/is (every? #(= 2 (:samples (:stats %))) results))
      (t/is (every? #(pos? (:min (:stats %))) results)))))

;; --- format-comparison ------------------------------------------------------

(deftest format-comparison-renders-table-with-speedup
  (let [results [{:label "theseus" :bin "theseus" :ok? true
                  :stats {:samples 3 :min 10.0 :p50 12.0 :p95 14.0 :max 15.0 :mean 12.3}
                  :error nil}
                 {:label "bloodbankai" :bin "bloodbankai" :ok? true
                  :stats {:samples 3 :min 1.0 :p50 2.0 :p95 2.5 :max 3.0 :mean 2.1}
                  :error nil}]
        out (bench/format-comparison results)]
    (t/is (str/includes? out "theseus"))
    (t/is (str/includes? out "bloodbankai"))
    (t/is (str/includes? out "speedup"))
    (t/is (str/includes? out "p50"))
    ;; theseus vs itself = 1.00x; 12.0 / 2.0 = 6.00x
    (t/is (str/includes? out "1.00x"))
    (t/is (str/includes? out "6.00x"))
    ;; title + header + one line per result
    (t/is (= 4 (count (str/split-lines out))))))

(deftest format-comparison-shows-error-rows
  (let [out (bench/format-comparison
             [{:label "ghost" :bin "/nope" :ok? false :stats nil :error :binary-missing}])]
    (t/is (str/includes? out "ghost"))
    (t/is (str/includes? out "error: binary-missing"))
    (t/is (nil? (re-find #"\d+\.\d+x" out)))))

(deftest format-comparison-without-baseline-has-no-ratio
  (let [out (bench/format-comparison
             [{:label "bloodbankai" :bin "bloodbankai" :ok? true
               :stats {:samples 2 :min 1.0 :p50 2.0 :p95 2.0 :max 2.0 :mean 2.0}
               :error nil}])]
    (t/is (str/includes? out "bloodbankai"))
    (t/is (nil? (re-find #"\d+\.\d+x" out)))))

(deftest format-comparison-on-empty-results
  (t/is (string? (bench/format-comparison [])))
  (t/is (str/includes? (bench/format-comparison []) "no benchmark results")))

(deftest format-comparison-renders-live-comparison
  (let [out (bench/format-comparison (bench/compare-hybrid! {:n 2}))]
    (t/is (str/includes? out "theseus"))
    (t/is (str/includes? out "bloodbankai"))
    (t/is (str/includes? out "bloodunison"))))
