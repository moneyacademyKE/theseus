(ns bb-agent.blood-doctor-baseline-test
  "The optional baseline presence line in the doctor report.

  Baseline presence is a stat, not a probe. That distinction is the whole
  contract under test: it must never join a check row, never change a count, a
  verdict or the table's line arithmetic, and never make doctor! fail - an
  unbaselined machine is a normal machine, not a broken one. Every path is a
  temp file, so the real ~/.theseus is never written; the one test that stats
  the default location reads it and asserts only that the answer is boolean."
  (:require [bb-agent.blood-doctor :as doctor]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; ---------------------------------------------------------------------------
;; Fixtures. with-tmp takes a function rather than being a macro, matching the
;; convention already used across these suites, so the linter can resolve the
;; bound path (a macro-introduced binding reads as an unresolved symbol).
;; ---------------------------------------------------------------------------

(defn- with-tmp
  "Call `f` with a fresh temp dir path; delete the dir afterwards."
  [f]
  (let [dir (str (fs/create-temp-dir {:prefix "blood-doctor-baseline-"}))]
    (try
      (f dir)
      (finally
        (fs/delete-tree dir)))))

(defn- written
  "Create a file of `content` inside `dir`, returning its path string."
  [dir name content]
  (let [p (str (fs/path dir name))]
    (spit p content)
    p))

(defn- probes
  "One honest passing row. Latency is never faked: these thunks are timed for
  real so the report's arithmetic stays a measurement rather than an assertion."
  []
  [{:label "bloodbankai help"
    :available (constantly true)
    :probe (fn [] {:ok? true :out "bloodbankai memory\n"})}])

(defn- lines [s] (str/split-lines s))

;; --- resolve-baseline-path --------------------------------------------------

(deftest resolve-baseline-path-opts-beat-env-and-default
  (testing "precedence is :baseline-path > $BLOOD_BENCH_BASELINE > default"
    (is (= "/tmp/from-opts.edn"
           (doctor/resolve-baseline-path {:baseline-path "/tmp/from-opts.edn"}
                                         {"BLOOD_BENCH_BASELINE" "/tmp/from-env.edn"})))
    (is (= "/tmp/from-env.edn"
           (doctor/resolve-baseline-path {} {"BLOOD_BENCH_BASELINE" "/tmp/from-env.edn"})))
    (is (= "/tmp/from-env.edn"
           (doctor/resolve-baseline-path nil {"BLOOD_BENCH_BASELINE" "/tmp/from-env.edn"})))
    (is (= "/tmp/from-opts.edn"
           (doctor/resolve-baseline-path {:baseline-path "/tmp/from-opts.edn"} {})))))

(deftest resolve-baseline-path-blank-overrides-fall-through
  (testing "an empty env value means unset, not 'the empty path'"
    (let [env {"BLOOD_BENCH_BASELINE" "   "}]
      (doseq [opts [{} {:baseline-path ""} {:baseline-path "  "} {:baseline-path nil}]]
        (is (str/ends-with? (doctor/resolve-baseline-path opts env)
                            (str "/" doctor/baseline-relative-path))
            (str opts))))))

(deftest resolve-baseline-path-default-is-under-home
  (let [p (doctor/resolve-baseline-path {} {})
        home (System/getProperty "user.home")]
    (testing "the fallback is the file blood-health-watch writes"
      (is (str/starts-with? p home) p)
      (is (str/ends-with? p "/.theseus/blood_bench_baseline.edn") p)
      (is (= (str home "/.theseus/blood_bench_baseline.edn") p) p)
      (is (= p (doctor/default-baseline-path))))))

;; --- baseline-status --------------------------------------------------------

(deftest baseline-status-present-file-reports-path-and-size
  (with-tmp
    (fn [dir]
      (let [p (written dir "base.edn" "{:reports []}")
            s (doctor/baseline-status {:baseline-path p})]
        (testing "present, with a byte count, and exactly three keys"
          (is (= {:path p :present? true :bytes (long (count "{:reports []}"))}
                 (select-keys s [:path :present? :bytes])))
          (is (= #{:path :present? :bytes} (set (keys s)))))))))

(deftest baseline-status-empty-file-is-present-with-zero-bytes
  (with-tmp
    (fn [dir]
      (let [p (written dir "empty.edn" "")
            s (doctor/baseline-status {:baseline-path p})]
        (is (true? (:present? s)))
        (is (zero? (:bytes s)))))))

(deftest baseline-status-missing-file-is-absent-not-an-error
  (with-tmp
    (fn [dir]
      (let [p (str (fs/path dir "nowhere.edn"))
            s (doctor/baseline-status {:baseline-path p})]
        (is (false? (:present? s)))
        (is (= p (:path s)))
        (is (nil? (:bytes s)))))))

(deftest baseline-status-directory-is-not-a-baseline
  (with-tmp
    (fn [dir]
      (is (false? (:present? (doctor/baseline-status {:baseline-path dir})))))))

(deftest baseline-status-unreadable-path-never-throws
  (testing "resolution itself is inside the safety net"
    (with-redefs [doctor/resolve-baseline-path (fn [& _] (throw (ex-info "no home" {})))]
      (let [s (doctor/baseline-status {})]
        (is (false? (:present? s)))
        (is (nil? (:bytes s)))
        (is (= #{:path :present? :bytes} (set (keys s))))))))

(deftest baseline-status-reads-the-env-override
  (with-tmp
    (fn [dir]
      (let [p (written dir "env-baseline.edn" "hi")]
        (is (true? (:present? (doctor/baseline-status {} {"BLOOD_BENCH_BASELINE" p}))))
        (is (false? (:present? (doctor/baseline-status {}
                                                      {"BLOOD_BENCH_BASELINE"
                                                       (str (fs/path dir "gone.edn"))}))))))))

;; --- doctor! ----------------------------------------------------------------

(deftest doctor!-carries-no-baseline-key-unless-asked
  (testing "the old contract is byte-identical for a caller who wants nothing"
    (let [r (doctor/doctor! {:probes (probes)})]
      (is (not (contains? r :baseline)))
      (is (= #{:checks :total :ok :missing :fail :slowest-ms} (set (keys r)))))))

(deftest doctor!-baseline-opt-attaches-presence-without-touching-the-checks
  (with-tmp
    (fn [dir]
      (let [content "{:saved-at \"x\" :reports []}"
            p (written dir "b.edn" content)
            plain (doctor/doctor! {:probes (probes)})
            asked (doctor/doctor! {:probes (probes) :baseline? true :baseline-path p})
            ;; Each report times its own probe, so latency differs by nature.
            ;; The claim is that :baseline is strictly additive: compare the
            ;; reports with every measured figure stripped.
            strip (fn [r] (-> (dissoc r :baseline :slowest-ms)
                              (update :checks (fn [cs] (mapv #(dissoc % :latency-ms) cs)))))]
        (is (= {:path p :present? true :bytes (long (count content))} (:baseline asked)))
        (is (= (strip plain) (strip (dissoc asked :baseline))))
        (is (= (:total plain) (:total asked)))
        (is (= (map :label (:checks plain)) (map :label (:checks asked))))
        (is (= 1 (:ok asked)))
        (is (= 0 (:fail asked)) (str asked))))))

(deftest doctor!-absent-baseline-never-fails-the-report
  (with-tmp
    (fn [dir]
      (let [r (doctor/doctor! {:probes (probes)
                               :baseline? true
                               :baseline-path (str (fs/path dir "none.edn"))})]
        (testing "a machine with no baseline still reports a clean bill of health"
          (is (false? (:present? (:baseline r))))
          (is (= 1 (:total r)))
          (is (= 1 (:ok r)))
          (is (= 0 (:fail r)))
          (is (= 0 (:missing r)))
          (is (every? :ok? (:checks r)))
          (is (re-find #"->  OK$" (first (lines (doctor/format-report r))))))))))

(deftest doctor!-junk-baseline-is-still-not-an-error-row
  (with-tmp
    (fn [dir]
      (let [r (doctor/doctor! {:probes (probes) :baseline? true
                               :baseline-path (written dir "junk.edn" "not edn at all")})]
        (is (true? (:present? (:baseline r))))
        (is (= 1 (:ok r)))
        (is (= 0 (:fail r)))
        (is (= 1 (count (:checks r))))))))

(deftest doctor!-default-baseline-path-when-nothing-is-given
  (let [r (doctor/doctor! {:probes (probes) :baseline? true})]
    (is (= (doctor/default-baseline-path) (:path (:baseline r))))
    (is (boolean? (:present? (:baseline r))))))

(deftest doctor!-env-override-reaches-the-line
  (with-tmp
    (fn [dir]
      (let [p (written dir "envy.edn" "hi")
            r (with-redefs [doctor/resolve-baseline-path (fn [& _] p)]
                (doctor/doctor! {:probes (probes) :baseline? true}))]
        (is (= p (:path (:baseline r))))
        (is (true? (:present? (:baseline r))))
        (is (str/includes? (doctor/format-report r) p))))))

;; --- format-report ----------------------------------------------------------

(deftest format-report-omits-the-baseline-line-by-default
  (let [r (doctor/doctor! {:probes (probes)})
        text (doctor/format-report r)]
    (is (= (+ 4 (:total r)) (count (lines text))) text)
    (is (not (re-find #"(?i)baseline" text)) text)
    (is (re-find #"^total 1  " (last (lines text))) text)))

(deftest format-report-appends-the-baseline-line-when-the-report-carries-it
  (with-tmp
    (fn [dir]
      (let [p (written dir "b.edn" "abc")
            r (doctor/doctor! {:probes (probes) :baseline? true :baseline-path p})
            l (lines (doctor/format-report r))]
        (is (= 6 (count l)) (str/join "\n" l))
        (is (re-find #"^total 1  ok 1  fail 0  missing 0  " (nth l 4)) (str/join "\n" l))
        (is (str/starts-with? (last l) "baseline") (last l))
        (is (str/includes? (last l) p) (last l))))))

(deftest format-report-baseline-opt-stats-a-bare-row-seq
  (with-tmp
    (fn [dir]
      (let [p (written dir "b.edn" "x")
            rows [{:label "x" :ok? true :status :ok :latency-ms 1.0 :detail "d"}]
            text (doctor/format-report rows {:baseline? true :baseline-path p})]
        (is (str/includes? text p) text)
        (is (re-find #"\bpresent\b" text) text)
        (is (= 6 (count (lines text))) text)))))

(deftest format-report-explicit-false-suppresses-the-line
  (with-tmp
    (fn [dir]
      (let [p (written dir "b.edn" "x")
            r (doctor/doctor! {:probes (probes) :baseline? true :baseline-path p})
            text (doctor/format-report r {:baseline? false})]
        (is (= 5 (count (lines text))) text)
        (is (not (re-find #"(?i)baseline" text)) text)
        (is (re-find #"^total 1  " (last (lines text))) text)))))

(deftest format-report-baseline-line-wording
  (with-tmp
    (fn [dir]
      (let [present (written dir "b.edn" "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
            absent (str (fs/path dir "gone.edn"))
            lp (last (lines (doctor/format-report
                              (doctor/doctor! {:probes (probes) :baseline? true
                                               :baseline-path present}))))
            la (last (lines (doctor/format-report
                              (doctor/doctor! {:probes (probes) :baseline? true
                                               :baseline-path absent}))))]
        (is (re-find #"^baseline\s+" lp) lp)
        (is (str/includes? lp present) lp)
        (is (re-find #"\bpresent\b" lp) lp)
        (is (re-find #"\b42 bytes\b" lp) lp)
        (is (re-find #"\babsent\b" la) la)
        (is (str/includes? la absent) la)
        (is (re-find #"--save" la) la)
        (testing "absent baseline never borrows the table's word for a dead binary"
          (is (not (re-find #"MISSING" la)) la)
          (is (not (re-find #"bytes" la)) la))))))

(deftest format-report-baseline-line-changes-no-counts-or-verdicts
  (let [rows [{:label "x" :ok? false :status :fail :latency-ms 1.0 :detail "bad"}]
        plain (doctor/format-report {:checks rows})
        with (doctor/format-report {:checks rows :baseline {:path "/p" :present? false :bytes nil}})
        lines-plain (lines plain)
        lines-with (lines with)]
    (testing "the report is the old report with one line bolted on the end"
      (is (str/starts-with? with plain))
      (is (= (count lines-plain) (dec (count lines-with))))
      (is (= (butlast lines-with) lines-plain))
      (is (re-find #"->  DEGRADED$" (first lines-with)) (first lines-with))
      (is (re-find #"^total 1  ok 0  fail 1  missing 0  slowest 1\.00 ms$" (nth lines-with 4))
          (str/join "\n" lines-with)))))

(deftest format-report-tolerates-junk-even-with-the-baseline-line
  (with-tmp
    (fn [dir]
      (let [p (written dir "b.edn" "x")]
        (doseq [junk [nil {} "junk" [] 42]]
          (let [text (doctor/format-report junk {:baseline? true :baseline-path p})]
            (is (string? text) (str junk))
            (is (str/includes? text p) (str junk))
            (is (= 5 (count (lines text))) (str junk))))
        (doseq [junk [nil "junk" [] {}]]
          (is (string? (doctor/format-report junk))))))))
