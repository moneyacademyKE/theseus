(ns bb-agent.blood-doctor
  "Operator health and latency diagnostics for the Babashka x Blood hybrid.

  Two native binaries sit underneath the Blood tooling: bloodbankai, the task
  store, and bloodunison, the compiler bridge. Before anyone blames a wrapper,
  two questions need answering: is the binary actually there, and what does one
  round trip cost? This namespace answers both, as data.

  The seam is deliberate. check-binary! takes two thunks - an availability
  predicate and a probe - so every path in the report is exercisable with no
  binary on disk, and doctor! accepts :probes to replace the real set wholesale.
  A missing binary is a :missing row, never an exception; a probe that throws is
  a :fail row, because a doctor that dies on the patient cannot finish the
  report.

  One measured quirk: bloodbankai has no version verb - both --version and
  version exit 1 with a usage blob - so its identity ping is help, whose first
  line names the tool. bloodunison version does exist and is used verbatim."
  (:require [babashka.process :as p]
            [bb-agent.blood-bankai :as bankai]
            [bb-agent.blood-brain-search :as brain-search]
            [bb-agent.blood-codegraph :as codegraph]
            [bb-agent.blood-coords :as coords]
            [bb-agent.blood-file-search :as file-search]
            [bb-agent.blood-health-watch :as watch]
            [bb-agent.blood-session-scan :as session-scan]
            [bb-agent.blood-shell-lexer :as shell-lexer]
            [bb-agent.blood-unison :as unison]
            [bb-agent.blood-usage-stats :as usage-stats]
            [clojure.string :as str]))

(def ^:private ns-per-ms 1e6)

(def bankai-identity-args
  "argv for the bloodbankai identity ping. Chosen over a version verb because
  the binary rejects --version and version with exit 1; help exits 0 and names
  the tool on its first line."
  ["help"])

(defn measure-call
  "Time exactly one zero-arg call. Returns {:ms double :result val}.

  The clock wraps only f, so :ms is that call's wall-clock latency and nothing
  else - no clock priming, no report formatting. Exceptions propagate: timing is
  one idea, error policy belongs to the caller."
  [f]
  (let [t0 (System/nanoTime)
        v (f)
        t1 (System/nanoTime)]
    {:ms (double (/ (- t1 t0) ns-per-ms))
     :result v}))

(defn- non-blank
  "A string worth printing, else nil."
  [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn- first-line
  "First non-blank trimmed line of a string, else nil."
  [s]
  (when-let [s (non-blank s)]
    (some non-blank (map str/trim (str/split s #"\r?\n")))))

(defn- ok-for
  "Did the probe succeed? Receipt maps carry :ok?; any other value counts as
  present-and-usable, nil as a failure."
  [result]
  (if (map? result)
    (boolean (:ok? result))
    (some? result)))

(defn- detail-for
  "One line of human-legible detail from a probe result. A probe may state its
  own :detail; otherwise stdout wins, then stderr, then the machine :error key,
  then a shape of the parsed payload, then the exit code. Total by construction:
  there is always exactly one line."
  [result]
  (if-not (map? result)
    (str/trim (str result))
    (or (first-line (:detail result))
        (first-line (:out result))
        (first-line (:err result))
        (when-let [e (:error result)] (str "error " e))
        (when (coll? (:data result)) (str (count (:data result)) " items"))
        (when (some? (:data result)) (str (:data result)))
        (when (some? (:exit result)) (str "exit " (:exit result)))
        "no detail")))

(def missing-detail
  "Report copy for a binary that is not installed where we looked."
  "binary not found - install it or point :bin / BLOODBANKAI_BIN / BLOODUNISON_BIN at it")

(defn check-binary!
  "Run one labelled health probe.

  available-fn is a zero-arg predicate answering 'is the binary here'; probe-fn
  is a zero-arg thunk returning the probe result, an adapter receipt map or any
  value. Returns a map with :label str, :ok? bool, :status kw, :latency-ms
  double-or-nil and :detail str.

  :status is :missing - nothing to call, so the probe never runs and latency is
  nil - else :ok or :fail. An availability check that itself throws counts as
  :missing rather than poisoning the report."
  [label available-fn probe-fn]
  (let [label (str label)]
    (if-not (try (boolean (available-fn)) (catch Throwable _ false))
      {:label label
       :ok? false
       :status :missing
       :latency-ms nil
       :detail missing-detail}
      (try
        (let [{:keys [ms result]} (measure-call probe-fn)
              ok? (ok-for result)]
          {:label label
           :ok? ok?
           :status (if ok? :ok :fail)
           :latency-ms ms
           :detail (detail-for result)})
        (catch Throwable t
          {:label label
           :ok? false
           :status :fail
           :latency-ms nil
           :detail (str "probe threw: " (or (ex-message t) (str t)))})))))

(defn- probe-version-bin
  "Run `<bin> --version` under a bounded timeout."
  [bin opts]
  (let [timeout-ms (long (or (:timeout-ms opts) 5000))
        proc (p/process {:out :string :err :string} bin "--version")
        res (deref proc timeout-ms ::timeout)]
    (if (= ::timeout res)
      (do (p/destroy-tree proc)
          {:ok? false :error :timeout :err "timed out"})
      {:ok? (zero? (long (or (:exit res) 1)))
       :out (:out res)
       :err (:err res)
       :exit (:exit res)})))

(defn- kernel-probe
  "Build one version-probe entry for a native Blood kernel adapter.

  `resolve-info-fn`, when supplied, returns the binary path plus which lever
  picked it (:opt / :env / :default). The row keeps that provenance so the
  report can say out loud when a deploy-time env toggle is what pointed the
  hybrid at a given binary - a lever nobody can see is not a lever."
  [label available-fn resolve-fn kopts & [resolve-info-fn]]
  (cond-> {:label label
           :available #(available-fn (or kopts {}))
           :probe #(probe-version-bin (resolve-fn (or kopts {})) (or kopts {}))}
    resolve-info-fn (assoc :resolve-info #(resolve-info-fn (or kopts {})))))

(defn default-probes
  "The checks doctor! runs when :probes is not supplied: an identity ping per
  binary plus one real feature verb, formula presets, on the store. Each row is
  {:label :available :probe}; :bankai, :unison, :scan, :brain, :codegraph,
  :coords, :file-search, :usage-stats, and :shell-lexer in opts are forwarded as
  run opts.

  Opt-in kernel probes:
    :include-scan?        blood-session-scan
    :include-brain?       blood-brain-search
    :include-codegraph?   blood-codegraph
    :include-coords?      blood-coords
    :include-file-search? blood-file-search
    :include-usage-stats? blood-usage-stats
    :include-shell-lexer? blood-shell-lexer
    :include-all-kernels? enables all seven native kernel probes (9 binaries total)

  All kernel probes are opt-in, so the default set stays the three probes above."
  [opts]
  (let [opts (or opts {})
        all? (boolean (:include-all-kernels? opts))
        bo (:bankai opts)
        uo (:unison opts)
        base [{:label "bloodbankai help"
               :available #(bankai/available? bo)
               :probe #(bankai/run-cmd! bankai-identity-args bo)}
              {:label "bloodbankai presets"
               :available #(bankai/available? bo)
               :probe #(bankai/formula-presets bo)}
              {:label "bloodunison version"
               :available #(unison/available? uo)
               :probe #(unison/version uo)}]]
    (cond-> base
      (or all? (:include-scan? opts))
      (conj (kernel-probe "blood-session-scan version"
                          session-scan/available? session-scan/resolve-bin (:scan opts) session-scan/resolve-info))

      (or all? (:include-brain? opts))
      (conj (kernel-probe "blood-brain-search version"
                          brain-search/available? brain-search/resolve-bin (:brain opts) brain-search/resolve-info))

      (or all? (:include-codegraph? opts))
      (conj (kernel-probe "blood-codegraph version"
                          codegraph/available? codegraph/resolve-bin (:codegraph opts) codegraph/resolve-info))

      (or all? (:include-coords? opts))
      (conj (kernel-probe "blood-coords version"
                          coords/available? coords/resolve-bin (:coords opts) coords/resolve-info))

      (or all? (:include-file-search? opts))
      (conj (kernel-probe "blood-file-search version"
                          file-search/available? file-search/resolve-bin (:file-search opts) file-search/resolve-info))

      (or all? (:include-usage-stats? opts))
      (conj (kernel-probe "blood-usage-stats version"
                          usage-stats/available? usage-stats/resolve-bin (:usage-stats opts) usage-stats/resolve-info))

      (or all? (:include-shell-lexer? opts))
      (conj (kernel-probe "blood-shell-lexer version"
                          shell-lexer/available? shell-lexer/resolve-bin (:shell-lexer opts) shell-lexer/resolve-info)))))

;; --- baseline presence (informational, never a check) -----------------------

(def baseline-env-var
  "Environment override consulted for the saved latency baseline path.
  Owned by bb-agent.blood-health-watch."
  watch/baseline-env-var)

(def baseline-relative-path
  "Relative baseline path under the user's home directory.
  Owned by bb-agent.blood-health-watch."
  watch/baseline-relative-path)

(defn default-baseline-path
  "The configured baseline location on this machine: ~/.theseus/blood_bench_baseline.edn.
  Delegates to bb-agent.blood-health-watch/default-baseline-path."
  []
  (watch/default-baseline-path))

(defn resolve-baseline-path
  "Resolve the baseline path via bb-agent.blood-health-watch/resolve-baseline-path.
  Precedence: (:baseline-path opts) > $BLOOD_BENCH_BASELINE > (default-baseline-path)."
  ([opts] (watch/resolve-baseline-path opts))
  ([opts env] (watch/resolve-baseline-path opts env)))

(defn- stat-file
  "Existence and size of `path` as a regular file, returned as [present? bytes].
  Never throws: an unreadable or bizarre path reads as absent. Stats only - the
  file is never parsed, so a corrupt baseline still reports present with its
  byte count, which is the honest answer to 'is there something to compare'."
  [path]
  (try
    (let [f (java.io.File. ^String (str path))]
      (if (and (.exists f) (.isFile f))
        [true (long (.length f))]
        [false nil]))
    (catch Throwable _ [false nil])))

(defn baseline-status
  "Is there a saved latency baseline where we are configured to look?

  Returns {:path string :present? bool :bytes int-or-nil}. This is a stat, not a
  probe: it joins no check row, counts toward no total, and cannot make a doctor
  report fail. A machine nobody has baselined yet is a normal state, described
  rather than diagnosed."
  ([opts] (baseline-status opts (System/getenv)))
  ([opts env]
   (let [path (try (resolve-baseline-path opts env) (catch Throwable _ nil))
         [present? bytes] (stat-file path)]
     {:path path :present? present? :bytes bytes})))

(defn- summarize
  "Counts and worst-case latency derived from the rows themselves, so a report
  cannot disagree with its own evidence."
  [checks]
  (let [statuses (frequencies (map :status checks))
        latencies (keep :latency-ms checks)]
    {:checks checks
     :total (count checks)
     :ok (get statuses :ok 0)
     :missing (get statuses :missing 0)
     :fail (get statuses :fail 0)
     :slowest-ms (when (seq latencies) (double (apply max latencies)))}))

(defn- provenance-of
  "Env-lever provenance: label -> resolve-info, kept only when a
  deploy-time env var is what picked the binary. Nothing set means
  nothing to report, so an unremarkable machine prints the same
  table it always printed."
  [probes]
  (into {}
        (keep (fn [{:keys [label resolve-info]}]
                (when resolve-info
                  (let [info (try (resolve-info) (catch Throwable _ nil))]
                    (when (and (map? info) (= :env (:source info)))
                      [label info])))))
        probes))

(defn doctor!
  "The operator health report for the Babashka x Blood hybrid.

  Opts: :bankai and :unison (plus per-kernel opts :scan, :brain, :codegraph,
  :coords, :file-search, :usage-stats, :shell-lexer and their :include-*? /
  :include-all-kernels? flags), run opts forwarded to each adapter; :probes, a
  seq of {:label :available :probe} replacing default-probes entirely - that is
  the test seam and the extension point for another binary; :baseline?, when
  true, attaches a :baseline presence map (also honouring :baseline-path and
  $BLOOD_BENCH_BASELINE) that format-report renders as one extra line. The
  baseline is informational: absent it stays silent, present or not it changes
  no count and no verdict.

  Returns the summarize map with :checks, :total, :ok, :missing, :fail and
  :slowest-ms, plus :baseline when asked for. Never throws for an absent or
  misbehaving binary, and never throws for an absent baseline."
  ([] (doctor! {}))
  ([opts]
   (let [opts (or opts {})
         probes (or (:probes opts) (default-probes opts))
         checks (mapv (fn [{:keys [label available probe]}]
                        (check-binary! label available probe))
                      probes)]
     (cond-> (summarize checks)
       (:baseline? opts) (assoc :baseline (baseline-status opts))
       (seq (provenance-of probes)) (assoc :provenance (provenance-of probes))))))

(defn- fmt-ms
  "Latency to two decimals; nil renders as a dash because nothing was timed."
  [ms]
  (if (nil? ms) "-" (format "%.2f" (double ms))))

(defn- dashes
  "A run of n dashes, for the header rule."
  [n]
  (apply str (repeat (max 0 (int n)) "-")))

(defn- status-cell
  "Upper-case verdict for one row. :missing and :fail are deliberately distinct:
  absent, versus present and answering badly, are different errands."
  [row]
  (case (:status row)
    :missing "MISSING"
    :fail "FAIL"
    :ok "OK"
    (if (:ok? row) "OK" "FAIL")))

(def ^:private label-w-min 22)
(def ^:private status-w 7)
(def ^:private latency-w 8)

(defn- checks-of
  "Rows from either a doctor! report map or a bare seq of rows."
  [report]
  (cond (map? report) (:checks report)
        (sequential? report) report
        :else []))

(defn- baseline-for
  "The baseline data to render, or nil when there is nothing to render.

  opts :baseline? is the explicit switch - true stats the configured path even
  for a bare row seq, false suppresses a :baseline the report already carries.
  With no switch, presence of a :baseline key in the report is what decides, so
  a report that never asked for one prints exactly the table it always printed."
  [report opts]
  (let [switch (:baseline? opts)
        carried (when (map? report) (:baseline report))]
    (if (some? switch)
      (when switch (or carried (baseline-status opts)))
      carried)))

(defn- baseline-line
  "One legible line about the baseline. :present? false says 'absent', never
  'MISSING', because the table above reserves MISSING for a binary that should
  have answered and did not - two different errands must not share one word."
  [b]
  (if (:present? b)
    (format "baseline      %s  present  %s bytes" (or (:path b) "?") (or (:bytes b) "-"))
    (format "baseline      %s  absent  nothing saved yet - record one with /blood watch --save"
            (or (:path b) "?"))))

(defn format-report
  "Compact plain-text status table: label, OK/FAIL/MISSING, latency in ms, one
  line of detail, then a summary footer, then - only when baseline data is
  available or asked for - one baseline presence line. Accepts a doctor! report
  map or a bare seq of rows, and recomputes the totals from those rows so the
  footer cannot drift from the table above it. Total on empty or junk input.

  opts: :baseline? true|false and :baseline-path, forwarded to baseline-status
  when the report itself carries no :baseline. The extra line is appended below
  the footer and alters neither the verdict nor any count."
  ([report] (format-report report {}))
  ([report opts]
   (let [opts (or opts {})
         checks (vec (checks-of report))
         label-w (max label-w-min (reduce max 0 (map (comp count :label) checks)))
         row-fmt (str "%-" label-w "s  %-" status-w "s  %-" latency-w "s  %s")
         verdict (if (every? :ok? checks) "OK" "DEGRADED")
         counts (frequencies (map :status checks))
         latencies (keep :latency-ms checks)
         slowest (when (seq latencies) (fmt-ms (apply max latencies)))]
     (str/join "\n"
               (concat
                [(str "blood-doctor report (Babashka x Blood hybrid)  ->  " verdict)]
                [(format row-fmt "LABEL" "STATUS" "MS" "DETAIL")
                 (format row-fmt (dashes label-w) (dashes status-w)
                         (dashes latency-w) (dashes 6))]
                (map (fn [row]
                       (format row-fmt (str (:label row)) (status-cell row)
                               (fmt-ms (:latency-ms row)) (str (:detail row))))
                     checks)
                [(str "total " (count checks)
                      "  ok " (get counts :ok 0)
                      "  fail " (get counts :fail 0)
                      "  missing " (get counts :missing 0)
                      "  slowest " (or slowest "-") " ms")]
                (when-let [b (baseline-for report opts)]
                  [(baseline-line b)])
                (map (fn [[label {:keys [bin env-var]}]]
                       (str "bin-override  " label "  <- $" env-var " = " bin))
                     (sort-by key (or (:provenance report) {}))))))))
