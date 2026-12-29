(ns bb-agent.test-support
  "Honest skips for live-gated tests (bd-66bd).

  A test body gated on an external binary used to read

      (when (some-binary/available?) ...assertions...)

  With the binary missing the body vanishes and clojure.test still reports
  \"Ran 12 tests containing 0 assertions, 0 failures\" — indistinguishable from
  real coverage. That is a green lie, and this namespace closes the class.

  `live` keeps the skip (a missing binary is not a red on a box that lacks it)
  but counts it and prints it, so an untested body reads as untested. Runners
  call `reset-skips!` before a run and read `skip-count` after; the unit runner
  appends the tally to its summary."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(def ^:private skips* (atom []))

(defn record-skip!
  "Count and announce one skipped live-gated body. Public because `live` expands
  to this call from other namespaces."
  [where reason]
  (let [entry {:where where :reason reason}]
    (swap! skips* conj entry)
    (println (str "SKIP " where " " reason))
    entry))

(defn skips
  "Vector of {:where :reason} for every skip recorded since the last reset."
  []
  @skips*)

(defn skip-count
  "Number of skipped live-gated bodies since the last reset."
  []
  (count @skips*))

(defn reset-skips!
  "Zero the counter. Call immediately before a test run."
  []
  (reset! skips* [])
  (skip-count))

(defn- ns-source-path
  "On-disk path for a namespace name. Babashka binds *file* to NO_SOURCE_PATH
  for classpath-loaded namespaces, so a skip recovers its file from the source
  tree rather than pretending the location is unknown."
  [ns-name]
  (when ns-name
    (let [p (-> (str ns-name) (str/replace "." "/") (str/replace "-" "_"))]
      (some #(when (.exists (io/file %)) %)
            [(str "test/" p ".clj")
             (str "src/" p ".clj")
             (str (System/getProperty "user.dir") "/test/" p ".clj")]))))

(defn- running-test-ns-name
  "The namespace of the test var currently executing, or nil outside a test run
  (clojure.test root-binds *testing-vars* to nil, so no catch is needed)."
  []
  (when-let [v (resolve (quote clojure.test/*testing-vars*))]
    (when-let [vs (var-get v)]
      (:ns (meta (first vs))))))

(defn skip-where
  "file:line of a skipped gate. The line always comes from the gate form's
  metadata; the file prefers a real *file* binding, then falls back to the
  running test var's namespace resolved on disk."
  [line]
  (let [real-file (when (and *file* (not= "NO_SOURCE_PATH" *file*)) *file*)
        src (or real-file (ns-source-path (running-test-ns-name)))]
    (str (or src "unknown-source") ":" line)))

(defmacro live
  "Like `when`, but the false branch is a counted, printed skip instead of
  silence. Use for every gate on an external binary or live service."
  [gate & body]
  `(if ~gate
     (do ~@body)
     (record-skip!
       (skip-where ~(:line (meta &form)))
       (str "gate false: " (pr-str '~gate)))))

(defn skip-suffix
  "Summary fragment naming the skips."
  [n]
  (str n " skipped (live gate)"))

(defn silent-gate-sites
  "Test files under dir still gating on a binary with a bare silent `when`
  instead of `live`. The mechanical absence gate: any new hit is a regression.
  Line-anchored on purpose — prose about the old shape inside a docstring must
  not count as a finding."
  [dir]
  (let [gate-re (re-pattern "(?m)^[ \\t]*\\(when \\([^\\n]*available[^\\n]*\\)")]
    (->> (file-seq (io/file (str dir)))
         (filter #(.isFile ^java.io.File %))
         (filter #(str/ends-with? (.getName ^java.io.File %) "_test.clj"))
         (mapv (fn [^java.io.File f]
                 (let [hits (re-seq gate-re (slurp f))]
                   {:file (.getPath f) :count (count hits)})))
         (filter (fn [m] (pos? (:count m)))))))

(defn total-silent-gates
  "Sum of bare silent gates under dir."
  [dir]
  (reduce + 0 (map :count (silent-gate-sites dir))))
