(ns bb-agent.blood-doctor-test
  "Health and latency diagnostics for the Babashka x Blood hybrid.

  The interesting paths - absent binary, misbehaving binary, report rendering -
  are all reachable through injected thunks, so they run unconditionally. The
  live-binary pass is guarded by availability: it asserts shape and arithmetic,
  never a specific version string or millisecond figure."
  (:require [bb-agent.test-support :refer [live]]
            [bb-agent.blood-bankai :as bankai]
            [bb-agent.blood-doctor :as doctor]
            [bb-agent.blood-unison :as unison]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; measure-call

(deftest measure-call-returns-ms-and-result
  (testing "the value passes through untouched and :ms is a real double"
    (let [r (doctor/measure-call #(+ 1 2))]
      (is (= #{:ms :result} (set (keys r))))
      (is (= 3 (:result r)))
      (is (double? (:ms r)))
      (is (<= 0.0 (:ms r))))))

(deftest measure-call-measures-the-call-it-wraps
  (testing "a slept call costs roughly what was slept, never zero"
    (let [r (doctor/measure-call #(Thread/sleep 60))]
      (is (nil? (:result r)))
      (is (<= 40.0 (:ms r)) (str "expected >=40ms, got " (:ms r))))))

(deftest measure-call-lets-exceptions-escape
  (testing "timing carries no error policy, the caller owns it"
    (is (thrown? Exception (doctor/measure-call #(throw (Exception. "boom")))))))

;; check-binary! with mocked seams

(deftest check-binary!-missing-skips-the-probe
  (testing "no binary means :missing, nil latency, and a probe that never runs"
    (let [calls (atom 0)
          r (doctor/check-binary! "ghost" (constantly false) #(swap! calls inc))]
      (is (= "ghost" (:label r)))
      (is (false? (:ok? r)))
      (is (= :missing (:status r)))
      (is (nil? (:latency-ms r)))
      (is (re-find #"binary not found" (:detail r)))
      (is (zero? @calls)))))

(deftest check-binary!-ok-records-latency-and-detail
  (let [r (doctor/check-binary! "bankai" (constantly true)
                                (fn [] {:ok? true :exit 0 :out "bloodbankai memory\nstore ok\n"}))]
    (testing ":status :ok with a measured double"
      (is (true? (:ok? r)))
      (is (= :ok (:status r)))
      (is (double? (:latency-ms r)))
      (is (<= 0.0 (:latency-ms r))))
    (testing "detail is the first non-blank stdout line"
      (is (= "bloodbankai memory" (:detail r))))))

(deftest check-binary!-false-ok?-is-a-fail-not-a-missing
  (let [r (doctor/check-binary! "bankai" (constantly true)
                                (fn [] {:ok? false :exit 127 :err "bad flag" :out ""}))]
    (is (false? (:ok? r)))
    (is (= :fail (:status r)))
    (is (some? (:latency-ms r)))
    (is (= "bad flag" (:detail r)))))

(deftest check-binary!-prefers-an-explicit-detail
  (let [r (doctor/check-binary! "x" (constantly true)
                                (fn [] {:ok? true :out "[a,b,c]" :detail "3 presets"}))]
    (is (= "3 presets" (:detail r)))))

(deftest check-binary!-falls-back-through-err-error-data-exit
  (testing "one legible line whatever the receipt shape"
    (let [d (fn [m] (:detail (doctor/check-binary! "x" (constantly true) #(identity m))))]
      (is (= "kaboom" (d {:ok? false :err "kaboom"})))
      (is (= "error :binary-missing" (d {:ok? false :error :binary-missing})))
      (is (= "3 items" (d {:ok? true :data [1 2 3]})))
      (is (= "exit 2" (d {:ok? false :exit 2})))
      (is (= "no detail" (d {:ok? true :out ""}))))))

(deftest check-binary!-non-map-result-is-coerced
  (let [r (doctor/check-binary! "x" (constantly true) #(identity "hello"))]
    (is (true? (:ok? r)))
    (is (= :ok (:status r)))
    (is (= "hello" (:detail r)))))

(deftest check-binary!-nil-result-is-a-fail
  (let [r (doctor/check-binary! "x" (constantly true) #(identity nil))]
    (is (false? (:ok? r)))
    (is (= :fail (:status r)))))

(deftest check-binary!-throwing-probe-becomes-a-fail-row
  (let [r (doctor/check-binary! "x" (constantly true)
                                #(throw (ex-info "spawn died" {})))]
    (is (false? (:ok? r)))
    (is (= :fail (:status r)))
    (is (nil? (:latency-ms r)))
    (is (re-find #"spawn died" (:detail r)))))

(deftest check-binary!-throwing-availability-is-missing
  (let [r (doctor/check-binary! "x" #(throw (Exception. "no env"))
                                (constantly {:ok? true}))]
    (is (= :missing (:status r)))
    (is (nil? (:latency-ms r)))))

(deftest check-binary!-reports-the-full-key-set
  (let [r (doctor/check-binary! "u" (constantly true) #(identity {:ok? true :out "u 0.1.0"}))]
    (is (= #{:label :ok? :status :latency-ms :detail} (set (keys r))))))

;; doctor!

(defn- fake-probes
  "Three stand-in rows; the first `missing` of them report no binary. Latency is
  never faked, these rows are timed for real."
  [& {:keys [missing] :or {missing 1}}]
  (let [rows [{:label "bloodbankai help" :probe (fn [] {:ok? true :out "bloodbankai memory\n"})}
              {:label "bloodbankai presets" :probe (fn [] {:ok? true :data [{:name "a"} {:name "b"}]})}
              {:label "bloodunison version" :probe (fn [] {:ok? true :out "bloodunison 0.1.0\n"})}]]
    (map-indexed (fn [i row] (assoc row :available (constantly (>= i missing)))) rows)))

(deftest doctor!-aggregates-mocked-probes
  (let [r (doctor/doctor! {:probes (fake-probes)})]
    (is (= 3 (:total r)))
    (is (= 2 (:ok r)))
    (is (= 1 (:missing r)))
    (is (= 0 (:fail r)))
    (is (= ["bloodbankai help" "bloodbankai presets" "bloodunison version"]
           (map :label (:checks r))))
    (is (= :missing (:status (first (:checks r)))))
    (is (nil? (:latency-ms (first (:checks r)))))
    (is (every? (comp some? :latency-ms) (rest (:checks r))))
    (is (double? (:slowest-ms r)))
    (is (= (:slowest-ms r) (double (apply max (keep :latency-ms (:checks r))))))))

(deftest doctor!-all-binaries-absent
  (testing "a machine with neither binary still gets a complete, calm report"
    (let [r (doctor/doctor! {:probes (fake-probes :missing 3)})]
      (is (= 3 (:missing r)))
      (is (= 0 (:ok r)))
      (is (= 0 (:fail r)))
      (is (every? #(= :missing (:status %)) (:checks r)))
      (is (every? nil? (map :latency-ms (:checks r))))
      (is (nil? (:slowest-ms r)))
      (is (every? #(re-find #"binary not found" (:detail %)) (:checks r))))))

(deftest doctor!-empty-probe-set-is-not-a-crash
  (let [r (doctor/doctor! {:probes []})]
    (is (= 0 (:total r)))
    (is (= [] (:checks r)))
    (is (nil? (:slowest-ms r)))))

(deftest doctor!-default-probes-cover-both-binaries
  (let [ps (doctor/default-probes {})]
    (is (= 3 (count ps)))
    (is (= #{"bloodbankai help" "bloodbankai presets" "bloodunison version"}
           (set (map :label ps))))
    (is (every? #(every? fn? [(:available %) (:probe %)]) ps))
    (is (= ["help"] doctor/bankai-identity-args)))
  (testing "the store is pinged with help because it has no version verb"
    (is (= 2 (count (filter #(re-find #"^bloodbankai" (:label %)) (doctor/default-probes {})))))
    (is (= 1 (count (filter #(re-find #"^bloodunison" (:label %)) (doctor/default-probes {})))))))

(deftest doctor!-bin-override-reaches-both-adapters
  (testing "run opts flow through to availability, so no real binary is invoked"
    (let [r (doctor/doctor! {:bankai {:bin "/definitely/not/a/binary"}
                             :unison {:bin "/definitely/not/a/binary"}})]
      (is (= 3 (:total r)))
      (is (= 3 (:missing r)))
      (is (= 0 (:ok r))))))

(deftest doctor!-a-throwing-probe-cannot-kill-the-report
  (let [rows [{:label "explodes" :available (constantly true) :probe #(throw (Exception. "segfault-ish"))}
              {:label "fine" :available (constantly true) :probe (fn [] {:ok? true :out "fine"})}]
        r (doctor/doctor! {:probes rows})]
    (is (= 2 (:total r)))
    (is (= 1 (:fail r)))
    (is (= 1 (:ok r)))
    (is (re-find #"segfault-ish" (:detail (first (:checks r)))))
    (is (re-find #"->  DEGRADED" (doctor/format-report r)))))

;; format-report, pure

(deftest format-report-renders-statuses-latencies-and-summary
  (let [r (doctor/doctor! {:probes (fake-probes)})
        text (doctor/format-report r)
        lines (str/split-lines text)]
    (is (= (+ 4 (:total r)) (count lines)) text)
    (is (re-find #"blood-doctor report" (first lines)))
    (is (re-find #"->  DEGRADED$" (first lines)))
    (is (re-find #"^LABEL\s+STATUS\s+MS\s+DETAIL$" (second lines)))
    (is (re-find #"^-{22}  -{7}  -{8}  -{6}$" (nth lines 2)) (nth lines 2))
    (is (re-find #"bloodbankai help\s+MISSING\s+-\s+binary not found" text))
    (is (re-find #"bloodbankai presets\s+OK\s+\d+\.\d+\s+2 items" text))
    (is (re-find #"bloodunison version\s+OK\s+\d+\.\d+\s+bloodunison 0\.1\.0" text))
    (is (re-find #"^total 3  ok 2  fail 0  missing 1  slowest \d+\.\d+ ms$" (last lines)))))

(deftest format-report-verdict-is-ok-when-everything-passes
  (let [text (doctor/format-report (doctor/doctor! {:probes (fake-probes :missing 0)}))
        lines (str/split-lines text)]
    (is (re-find #"->  OK$" (first lines)))
    (is (re-find #"^total 3  ok 3  fail 0  missing 0  slowest \d+\.\d+ ms$" (last lines)))
    (is (not (re-find #"MISSING" text)))))

(deftest format-report-shows-fail-rows
  (let [text (doctor/format-report [{:label "bloodunison version" :ok? false :status :fail
                                     :latency-ms 7.5 :detail "exit 1"}])
        lines (str/split-lines text)]
    (is (re-find #"bloodunison version\s+FAIL\s+7\.50\s+exit 1" text))
    (is (re-find #"->  DEGRADED$" (first lines)))
    (is (re-find #"^total 1  ok 0  fail 1  missing 0  slowest 7\.50 ms$" (last lines)))))

(deftest format-report-pads-label-columns-consistently
  (testing "both data rows put their status cell in the same vertical band"
    (let [col (fn [line] (count (re-find #"^\s*\S+\s+" line)))
          rows [{:label "short" :ok? true :status :ok :latency-ms 1.0 :detail "a"}
                {:label "a-very-long-binary-name" :ok? false :status :missing :latency-ms nil :detail "b"}]
          lines (take 2 (drop 3 (str/split-lines (doctor/format-report {:checks rows}))))]
      (is (= 2 (count lines)) (str/join "\n" lines))
      (is (= (col (first lines)) (col (second lines))) (str/join "\n" lines))
      (is (<= 24 (col (first lines))) (str/join "\n" lines)))))

(deftest format-report-renders-latency-to-two-decimals
  (let [text (doctor/format-report {:checks [{:label "x" :ok? true :status :ok
                                              :latency-ms 12.5 :detail "d"}]})
        row (nth (str/split-lines text) 3)]
    (is (re-find #"^\s*x\s+OK\s+12\.50\s+d$" row) row)))

(deftest format-report-tolerates-empty-and-malformed-input
  (testing "an empty report still renders a header and a zero footer"
    (let [lines (str/split-lines (doctor/format-report {:checks []}))]
      (is (= 4 (count lines)))
      (is (re-find #"blood-doctor report" (first lines)))
      (is (re-find #"->  OK$" (first lines)))
      (is (re-find #"^total 0  ok 0  fail 0  missing 0  slowest - ms$" (last lines)))))
  (is (string? (doctor/format-report nil)))
  (is (string? (doctor/format-report {})))
  (is (string? (doctor/format-report "junk"))))

;; live binaries on this machine, guarded by availability

(deftest live-check-when-bloodbankai-is-present
  (live (bankai/available?)
    (testing "the installed bloodbankai answers both doctor probes"
      (let [rows [{:label "live bankai help" :probe #(bankai/run-cmd! doctor/bankai-identity-args {})}
                  {:label "live bankai presets" :probe #(bankai/formula-presets)}]]
        (doseq [{:keys [label probe]} rows]
          (let [r (doctor/check-binary! label #(bankai/available?) probe)]
            (is (= #{:label :ok? :status :latency-ms :detail} (set (keys r))) label)
            (is (not= :missing (:status r)) label)
            (when (= :ok (:status r))
              (is (double? (:latency-ms r)) label)
              (is (<= 0.0 (:latency-ms r)) label))
            (is (and (string? (:detail r)) (not (str/blank? (:detail r)))) label)))))))

(deftest live-check-when-bloodunison-is-present
  (live (unison/available?)
    (testing "the installed bloodunison answers the version probe"
      (let [r (doctor/check-binary! "live unison version" #(unison/available?) #(unison/version))]
        (is (not= :missing (:status r)))
        (is (= #{:label :ok? :status :latency-ms :detail} (set (keys r))))
        (when (= :ok (:status r))
          (is (double? (:latency-ms r)))
          (is (<= 0.0 (:latency-ms r))))
        (is (string? (:detail r)))))))

(deftest live-doctor-report-renders-on-this-machine
  (live (or (bankai/available?) (unison/available?))
    (let [report (doctor/doctor!)
          text (doctor/format-report report)]
      (is (= 3 (:total report)))
      (is (every? #{:ok :fail :missing} (map :status (:checks report))))
      (is (= (:total report) (+ (:ok report) (:missing report) (:fail report))))
      (is (= (+ 4 (:total report)) (count (str/split-lines text))))
      (is (str/starts-with? text "blood-doctor report")))))
