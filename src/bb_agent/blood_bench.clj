(ns bb-agent.blood-bench
  "Cold-startup latency benchmarking for the hybrid runtime trio and native
  Blood kernels.

  `theseus` is a Babashka-hosted binary: every invocation pays the bb/JVM
  startup tax. `bloodbankai`, `bloodunison`, and the seven native Blood kernels
  are compiled native binaries and do not. This namespace measures that
  difference as wall-clock samples on one machine - a number, not a claim.

  Layered so the interesting parts stay pure and testable:

    summarize          pure stats over a vector of elapsed-ms samples
    sample-call        time n invocations of a thunk
    bench-binary!      time n cold invocations of a real binary
    compare-hybrid!    the fixed three-binary comparison (+ opt-in native kernels)
    bench-session-scan!  cold-start of blood-session-scan
    bench-brain-search!  cold-start of blood-brain-search
    bench-codegraph!     cold-start of blood-codegraph
    bench-coords!        cold-start of blood-coords
    bench-file-search!   cold-start of blood-file-search
    bench-usage-stats!   cold-start of blood-usage-stats
    bench-shell-lexer!   cold-start of blood-shell-lexer
    format-comparison  plain-text table with speedup vs theseus"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-brain-search :as bbrain]
            [bb-agent.blood-codegraph :as bgraph]
            [bb-agent.blood-coords :as bcoords]
            [bb-agent.blood-file-search :as bsearch]
            [bb-agent.blood-session-scan :as bscan]
            [bb-agent.blood-shell-lexer :as blex]
            [bb-agent.blood-usage-stats :as bstats]
            [clojure.string :as str]))

(def default-timeout-ms
  "Wall-clock ceiling for one benchmarked invocation."
  30000)

(def default-plan
  "The hybrid trio: label -> {:bin :args}. Map order is the render order."
  (array-map
   "theseus" {:bin "theseus" :args ["--version"]}
   "bloodbankai" {:bin "bloodbankai" :args ["help"]}
   "bloodunison" {:bin "bloodunison" :args ["version"]}))

;; --- pure helpers -----------------------------------------------------------

(defn summarize
  "Summary statistics over `samples-ms` (elapsed milliseconds).

  Returns {:samples n :min d :p50 d :p95 d :max d :mean d} - every duration a
  double, :samples a count - or nil when there is nothing to summarise.
  Percentiles use the nearest-rank method: p50 of [10 20 30 40 50] is 30,
  p95 is 50."
  [samples-ms]
  (let [xs (vec (sort (map double (remove nil? samples-ms))))]
    (when (seq xs)
      (let [n (count xs)
            pct (fn [p]
                  (let [idx (dec (int (Math/ceil (/ (* (double p) n) 100.0))))]
                    (nth xs (max 0 (min (dec n) idx)))))]
        {:samples n
         :min (first xs)
         :p50 (pct 50)
         :p95 (pct 95)
         :max (last xs)
         :mean (/ (reduce + 0.0 xs) n)}))))

(defn sample-call
  "Invoke `f` n times, returning a vector of n elapsed-millisecond doubles."
  [n f]
  (vec (for [_ (range (max 0 (long n)))]
         (let [start (System/nanoTime)]
           (f)
           (/ (double (- (System/nanoTime) start)) 1000000.0)))))

;; --- process seam -----------------------------------------------------------

(defn- executable? [path]
  (let [f (java.io.File. ^String (str path))]
    (and (.exists f) (.isFile f) (.canExecute f))))

(defn resolve-bin
  "Resolve `bin` to an executable path: a value containing \"/\" is used as
  given, a bare name is looked up on PATH. nil when nothing executable is found."
  [bin]
  (when (and bin (not (str/blank? (str bin))))
    (let [s (str bin)]
      (if (str/includes? s "/")
        (when (executable? s) s)
        (some (fn [dir]
                (when-not (str/blank? dir)
                  (let [c (str (fs/path dir s))]
                    (when (executable? c) c))))
              (str/split (or (System/getenv "PATH") "") #":"))))))

(defn available?
  "True when `bin` resolves to an executable file."
  [bin]
  (some? (resolve-bin bin)))

(defn- invoke!
  "Run `path` with `args` once, under a hard deadline. Never throws: a
  timeout or a spawn failure comes back as a keyword exit code."
  [path args timeout-ms]
  (let [start (System/nanoTime)
        elapsed (fn [] (/ (double (- (System/nanoTime) start)) 1000000.0))]
    (try
      (let [proc (p/process (into [path] (map str args))
                             {:out :string :err :string :continue true})
            res (deref proc timeout-ms ::timeout)]
        (if (identical? ::timeout res)
          (do (try (p/destroy-tree proc) (catch Exception _ nil))
              {:ms (elapsed) :exit :timeout})
          {:ms (elapsed) :exit (or (:exit res) 1)}))
      (catch Throwable _
        {:ms (elapsed) :exit :spawn-failed}))))

(defn bench-binary!
  "Cold-start `bin` with `args`, n times, and summarise the wall clock.

  Returns {:label :bin :ok? :stats :error}. A binary that is not on disk is a
  value, not an exception: {:ok? false :stats nil :error :binary-missing}."
  [label bin args n]
  (let [bin (str bin)
        n (max 1 (long n))
        path (resolve-bin bin)]
    (if (nil? path)
      {:label (str label) :bin bin :ok? false :stats nil :error :binary-missing}
      (let [runs (mapv (fn [_] (invoke! path args default-timeout-ms)) (range n))
            exits (mapv :exit runs)
            ok? (every? #(and (number? %) (zero? %)) exits)
            stats (summarize (mapv :ms runs))]
        {:label (str label)
         :bin bin
         :ok? ok?
         :stats stats
         :error (when-not ok?
                  (cond
                    (some #{:timeout} exits) :timeout
                    (some #{:spawn-failed} exits) :spawn-failed
                    :else :nonzero-exit))}))))

;; --- native kernel benchmarks ----------------------------------------------

(defn- non-blank [s]
  (when (and (string? s) (not (str/blank? s))) s))

(defn- resolve-kernel-bin [opts bin-key adapter-resolve]
  (or (non-blank (get (when (map? opts) opts) bin-key))
      (adapter-resolve (select-keys (when (map? opts) opts) [:bin]))))

(defn- bench-kernel! [label bin-fn args-key default-args opts]
  (let [opts (or opts {})
        n (max 1 (long (or (:n opts) (:samples opts) 5)))
        bin (bin-fn opts)
        args (if (contains? opts args-key)
               (vec (get opts args-key))
               default-args)]
    (bench-binary! label bin args n)))

(def default-scan-args
  "Cold-start probe for the native Blood session scanner."
  ["--version"])

(defn bench-session-scan-bin
  "Resolve the blood-session-scan binary: (:scan-bin opts) when non-blank, else
  blood-session-scan/resolve-bin ($BLOOD_SESSION_SCAN_BIN >
  ~/.local/bin/blood-session-scan)."
  [opts]
  (resolve-kernel-bin opts :scan-bin bscan/resolve-bin))

(defn bench-session-scan!
  "Cold-start benchmark of the native Blood `blood-session-scan` binary."
  ([] (bench-session-scan! {}))
  ([opts]
   (bench-kernel! "blood-session-scan" bench-session-scan-bin :scan-args default-scan-args opts)))

(def default-brain-args
  "Cold-start probe for the native Blood brain search kernel."
  ["--version"])

(defn bench-brain-search-bin
  "Resolve the blood-brain-search binary: (:brain-bin opts) when non-blank, else
  blood-brain-search/resolve-bin ($BLOOD_BRAIN_SEARCH_BIN >
  ~/.local/bin/blood-brain-search)."
  [opts]
  (resolve-kernel-bin opts :brain-bin bbrain/resolve-bin))

(defn bench-brain-search!
  "Cold-start benchmark of the native Blood `blood-brain-search` binary."
  ([] (bench-brain-search! {}))
  ([opts]
   (bench-kernel! "blood-brain-search" bench-brain-search-bin :brain-args default-brain-args opts)))

(def default-codegraph-args
  "Cold-start probe for the native Blood codegraph kernel."
  ["--version"])

(defn bench-codegraph-bin
  "Resolve the blood-codegraph binary: (:codegraph-bin opts) when non-blank, else
  blood-codegraph/resolve-bin ($BLOOD_CODEGRAPH_BIN > ~/.local/bin/blood-codegraph)."
  [opts]
  (resolve-kernel-bin opts :codegraph-bin bgraph/resolve-bin))

(defn bench-codegraph!
  "Cold-start benchmark of the native Blood `blood-codegraph` binary."
  ([] (bench-codegraph! {}))
  ([opts]
   (bench-kernel! "blood-codegraph" bench-codegraph-bin :codegraph-args default-codegraph-args opts)))

(def default-coords-args
  "Cold-start probe for the native Blood coordinate auditor kernel."
  ["--version"])

(defn bench-coords-bin
  "Resolve the blood-coords binary: (:coords-bin opts) when non-blank, else
  blood-coords/resolve-bin ($BLOOD_COORDS_BIN > ~/.local/bin/blood-coords)."
  [opts]
  (resolve-kernel-bin opts :coords-bin bcoords/resolve-bin))

(defn bench-coords!
  "Cold-start benchmark of the native Blood `blood-coords` binary."
  ([] (bench-coords! {}))
  ([opts]
   (bench-kernel! "blood-coords" bench-coords-bin :coords-args default-coords-args opts)))

(def default-file-search-args
  "Cold-start probe for the native Blood file search kernel."
  ["--version"])

(defn bench-file-search-bin
  "Resolve the blood-file-search binary: (:file-search-bin opts) when non-blank, else
  blood-file-search/resolve-bin ($BLOOD_FILE_SEARCH_BIN > ~/.local/bin/blood-file-search)."
  [opts]
  (resolve-kernel-bin opts :file-search-bin bsearch/resolve-bin))

(defn bench-file-search!
  "Cold-start benchmark of the native Blood `blood-file-search` binary."
  ([] (bench-file-search! {}))
  ([opts]
   (bench-kernel! "blood-file-search" bench-file-search-bin :file-search-args default-file-search-args opts)))

(def default-usage-stats-args
  "Cold-start probe for the native Blood usage stats aggregator kernel."
  ["--version"])

(defn bench-usage-stats-bin
  "Resolve the blood-usage-stats binary: (:usage-stats-bin opts) when non-blank, else
  blood-usage-stats/resolve-bin ($BLOOD_USAGE_STATS_BIN > ~/.local/bin/blood-usage-stats)."
  [opts]
  (resolve-kernel-bin opts :usage-stats-bin bstats/resolve-bin))

(defn bench-usage-stats!
  "Cold-start benchmark of the native Blood `blood-usage-stats` binary."
  ([] (bench-usage-stats! {}))
  ([opts]
   (bench-kernel! "blood-usage-stats" bench-usage-stats-bin :usage-stats-args default-usage-stats-args opts)))

(def default-shell-lexer-args
  "Cold-start probe for the native Blood shell lexer kernel."
  ["--version"])

(defn bench-shell-lexer-bin
  "Resolve the blood-shell-lexer binary: (:shell-lexer-bin opts) when non-blank, else
  blood-shell-lexer/resolve-bin ($BLOOD_SHELL_LEXER_BIN > ~/.local/bin/blood-shell-lexer)."
  [opts]
  (resolve-kernel-bin opts :shell-lexer-bin blex/resolve-bin))

(defn bench-shell-lexer!
  "Cold-start benchmark of the native Blood `blood-shell-lexer` binary."
  ([] (bench-shell-lexer! {}))
  ([opts]
   (bench-kernel! "blood-shell-lexer" bench-shell-lexer-bin :shell-lexer-args default-shell-lexer-args opts)))

;; --- comparison -------------------------------------------------------------

(defn compare-hybrid!
  "Benchmark the hybrid trio: Babashka-hosted `theseus` (--version), native
  `bloodbankai` (help), native `bloodunison` (version).

  Opts: :n (sample count, default 5), :plan (label -> {:bin :args}, replaces
  the default plan wholesale), :bins (label -> {:bin :args} overrides for
  individual labels), plus opt-in native kernel flags:
    :include-scan?        (honouring :scan-bin / :scan-args)
    :include-brain?       (honouring :brain-bin / :brain-args)
    :include-codegraph?   (honouring :codegraph-bin / :codegraph-args)
    :include-coords?      (honouring :coords-bin / :coords-args)
    :include-file-search? (honouring :file-search-bin / :file-search-args)
    :include-usage-stats? (honouring :usage-stats-bin / :usage-stats-args)
    :include-shell-lexer? (honouring :shell-lexer-bin / :shell-lexer-args)
    :include-all-kernels? (enables all seven native kernels -> 10 rows total)

  All kernel rows are opt-in, so the default plan stays the three rows above.
  Returns a vector of bench-binary! maps in plan order."
  ([] (compare-hybrid! {}))
  ([opts]
   (let [opts (or opts {})
         all? (boolean (:include-all-kernels? opts))
         n (max 1 (long (or (:n opts) (:samples opts) 5)))
         plan (or (:plan opts) default-plan)
         overrides (or (:bins opts) {})
         rows (mapv (fn [[label spec]]
                      (let [o (get overrides label {})
                            bin (or (:bin o) (:bin spec))
                            args (if (contains? o :args) (vec (:args o)) (vec (:args spec)))]
                        (bench-binary! label bin args n)))
                    plan)
         kopts (assoc opts :n n)]
     (cond-> rows
       (or all? (:include-scan? opts)) (conj (bench-session-scan! kopts))
       (or all? (:include-brain? opts)) (conj (bench-brain-search! kopts))
       (or all? (:include-codegraph? opts)) (conj (bench-codegraph! kopts))
       (or all? (:include-coords? opts)) (conj (bench-coords! kopts))
       (or all? (:include-file-search? opts)) (conj (bench-file-search! kopts))
       (or all? (:include-usage-stats? opts)) (conj (bench-usage-stats! kopts))
       (or all? (:include-shell-lexer? opts)) (conj (bench-shell-lexer! kopts))))))

(defn- fmt-ms [d]
  (if (number? d) (format "%.2f" (double d)) "-"))

(defn- err-text [err]
  (if (keyword? err) (name err) (str err)))

(defn format-comparison
  "Render `results` (bench-binary! maps) as a plain-text table.

  The speedup column is theseus' p50 divided by the row's p50 - how many times
  faster that row is than theseus. Rows that failed show their error instead
  of a ratio."
  [results]
  (let [rows (vec results)]
    (if (empty? rows)
      "no benchmark results"
      (let [baseline (some (fn [r]
                             (when (and (= "theseus" (str (:label r)))
                                        (:ok? r)
                                        (:stats r))
                               r))
                           rows)
            base-p50 (get-in baseline [:stats :p50])
            row-line (fn [r]
                       (let [stats (:stats r)
                             err (:error r)
                             p50 (get stats :p50)
                             speed (cond
                                     err (str "error: " (err-text err))
                                     (and (number? base-p50) (number? p50)
                                          (pos? (double p50)))
                                     (format "%.2fx" (/ (double base-p50) (double p50)))
                                     :else "-")]
                         (format "%-18s %5s %9s %9s %9s %9s %16s"
                                 (str (:label r))
                                 (or (:samples stats) "-")
                                 (fmt-ms (:min stats))
                                 (fmt-ms p50)
                                 (fmt-ms (:p95 stats))
                                 (fmt-ms (:max stats))
                                 speed)))
            header (format "%-18s %5s %9s %9s %9s %9s %16s"
                            "label" "n" "min" "p50" "p95" "max" "speedup")
            title (str "Cold-startup latency (ms per invocation; "
                       "speedup = theseus p50 / row p50)")]
        (str/join "\n" (cons title (cons header (map row-line rows))))))))
