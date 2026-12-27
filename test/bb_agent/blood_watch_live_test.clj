(ns bb-agent.blood-watch-live-test
  "Live smoke test for the `bb blood:watch` task.

   The unit-level health-watch tests stub the benchmark seam, so they cannot
   tell you whether the task itself still runs. This suite drives the real
   task as a subprocess, against the real hybrid binaries, with
   BLOOD_BENCH_BASELINE pointed at a scratch file inside a temp directory
   that is deleted in a finally - the developer's own baseline is never read
   or written.

   What it proves: the benchmark produces rows for the whole plan, the
   baseline lands on disk as valid EDN with the shape the watcher reads back,
   and the check run prints a verdict and a summary an operator can act on."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]))

(def ^:dynamic *tmp-dir* nil)

(use-fixtures :each
  (fn [f]
    (let [dir (fs/create-temp-dir {:prefix "blood-watch-live-"})]
      (binding [*tmp-dir* dir]
        (try
          (f)
          (finally
            (fs/delete-tree dir)))))))

(def expected-labels
  "The default bench plan: the Babashka-hosted binary and the two native ones."
  #{"theseus" "bloodbankai" "bloodunison"})

(defn- repo-root
  "Nearest ancestor of the working directory that holds bb.edn and src/."
  []
  (loop [dir (str (fs/absolutize (fs/cwd)))]
    (let [parent (str (fs/parent dir))]
      (cond
        (and (fs/exists? (fs/path dir "bb.edn"))
             (fs/exists? (fs/path dir "src" "bb_agent")))
        dir
        (= parent dir) nil
        :else (recur parent)))))

(defn- baseline-path
  "Path of the scratch baseline inside this test's temp directory."
  []
  (str (fs/path *tmp-dir* "blood_bench_baseline.edn")))

(defn- run-watch
  "Run `bb blood:watch` as a subprocess with BLOOD_BENCH_BASELINE pointing at
   `baseline`."
  [{:keys [args baseline]}]
  (let [root (repo-root)
        bb-bin (some-> (fs/which "bb") str)]
    (when-not bb-bin
      (throw (ex-info "bb executable not found on PATH" {})))
    (let [proc (apply p/process
                      {:out :string :err :string :dir root :continue true
                       :extra-env {"BLOOD_BENCH_BASELINE" (str baseline)}}
                      bb-bin "blood:watch" (or args []))
          r (deref proc 180000 :timeout)]
      {:out (or (:out r) "") :err (or (:err r) "") :exit (or (:exit r) :timeout)})))

(defn- summary-text
  "The text after the task's `summary: ` marker, or nil when there is none."
  [out]
  (some (fn [line]
          (when (str/starts-with? line "summary: ")
            (str/trim (subs line (count "summary: ")))))
        (str/split-lines out)))

(defn- read-baseline
  "Parse the baseline file as EDN. Throws when the file is not valid EDN,
   which is itself the failure this suite exists to catch."
  [path]
  (edn/read-string (slurp (str path))))

(deftest blood-watch-save-writes-a-valid-baseline-test
  (let [baseline (baseline-path)
        r (run-watch {:args ["--save" "--n" "2"] :baseline baseline})]
    (is (= 0 (:exit r)) (str (:out r) (:err r)))
    (is (fs/exists? baseline) "the baseline file must exist after --save")
    (is (str/includes? (:out r) "baseline saved:") "the task must report the save")
    (is (str/includes? (:out r) baseline)
        "BLOOD_BENCH_BASELINE must decide where the baseline lands")
    (let [parsed (read-baseline baseline)]
      (is (map? parsed) "the baseline must be an EDN map")
      (is (string? (:saved-at parsed)) "the baseline must carry a saved-at stamp")
      (let [reports (:reports parsed)]
        (is (vector? reports) "the baseline must carry a :reports vector")
        (is (= (count expected-labels) (count reports))
            "every planned binary must appear in the baseline")
        (is (= expected-labels (set (map :label reports)))
            "the baseline must carry the three planned labels")
        (is (every? :ok? reports) "every benchmarked binary must have succeeded")
        (is (every? #(number? (get-in % [:stats :p50])) reports)
            "every row must carry a p50 latency sample")
        (is (every? #(pos? (get-in % [:stats :p50])) reports)
            "a p50 latency must be positive")))
    (is (not (str/blank? (str (summary-text (:out r)))))
        "the task must print a non-empty summary")))

(deftest blood-watch-check-against-the-saved-baseline-test
  (let [baseline (baseline-path)
        save (run-watch {:args ["--save" "--n" "2"] :baseline baseline})]
    (is (= 0 (:exit save)) (str (:out save) (:err save)))
    (let [r (run-watch {:args ["--n" "2"] :baseline baseline})
          summary (summary-text (:out r))]
      (is (not= :timeout (:exit r)) "the check run must finish")
      (is (contains? #{0 1} (:exit r))
          "the check run exits 0 (healthy) or 1 (drift)")
      (is (str/includes? (:out r) "blood health watch:")
          "the check run must print a verdict line")
      (is (not (str/blank? (str summary)))
          "the check run must print a non-empty summary")
      (if (= 0 (:exit r))
        (do
          (is (str/includes? (:out r) "healthy")
              "a clean check must read healthy")
          (is (str/starts-with? (str summary) "healthy:")
              "a clean check summary must read healthy"))
        (do
          (is (str/includes? (:out r) "drift")
              "a drifting check must read drift")
          (is (or (str/includes? (:out r) "ALERT")
                  (str/includes? (:out r) "MISSING"))
              "a drifting check must name the drifting rows")
          (is (str/starts-with? (str summary) "drift:")
              "a drifting check summary must read drift"))))))

(deftest blood-watch-check-leaves-the-baseline-intact-test
  (let [baseline (baseline-path)
        save (run-watch {:args ["--save" "--n" "2"] :baseline baseline})]
    (is (= 0 (:exit save)) (str (:out save) (:err save)))
    (let [before (read-baseline baseline)
          saved-at (:saved-at before)
          report-count (count (:reports before))]
      (run-watch {:args ["--n" "2"] :baseline baseline})
      (let [after (read-baseline baseline)]
        (is (= saved-at (:saved-at after))
            "a check run must not rewrite the baseline it compared against")
        (is (= report-count (count (:reports after)))
            "a check run must not drop rows from the baseline")
        (is (= expected-labels (set (map :label (:reports after))))
            "the baseline must still carry every planned label")))))
