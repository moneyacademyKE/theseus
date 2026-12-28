(ns bb-agent.blood-chat
  "Chat-facing `/blood` command surface for Telegram and the CLI.

  One concern: turn one chat line into plain text. The heavy lifting stays in
  bb-agent.blood-doctor, bb-agent.blood-bankai, bb-agent.blood-unison,
  bb-agent.blood-repl, and the native Blood kernel adapters; this namespace
  only parses the line, picks the delegate, and renders the receipt as
  something a human can read on a phone.

  Parsing is pure (parse-command), rendering is total (handle-command! never
  throws), and every delegate is reached through a plain var so tests can
  with-redefs it instead of shelling out to a real binary."
  (:require [bb-agent.blood-bankai :as bankai]
            [bb-agent.blood-bankai-sync :as sync]
            [bb-agent.blood-bench :as bench]
            [bb-agent.blood-brain-search :as bbs]
            [bb-agent.blood-coords :as bcoords]
            [bb-agent.blood-doctor :as doctor]
            [bb-agent.blood-file-search :as bsearch]
            [bb-agent.blood-health-watch :as watch]
            [bb-agent.blood-repl :as repl]
            [bb-agent.blood-session-scan :as bscan]
            [bb-agent.blood-shell-lexer :as blex]
            [bb-agent.blood-unison :as unison]
            [bb-agent.blood-unison-repl :as unison-repl]
            [bb-agent.blood-usage-stats :as bstats]
            [bb-agent.config :as config]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Parsing (pure)
;; ---------------------------------------------------------------------------

(def ^:private blood-line
  "A /blood command line: the literal prefix, an optional @bot suffix, and an
  optional remainder."
  #"^/blood(?:@[A-Za-z0-9_]+)?(?:\s+(.*))?$")

(defn- tokens
  "Whitespace-separated tokens of a command tail; empty for a blank tail."
  [s]
  (if (str/blank? (str s))
    []
    (vec (remove str/blank? (str/split (str s) #"\s+")))))

(defn- apply-flag?
  "True for the `--apply` switch, in any casing."
  [tok]
  (and (string? tok) (= "--apply" (str/lower-case (str/trim tok)))))

(defn- save-flag?
  "True for the `--save` switch, in any casing."
  [tok]
  (and (string? tok) (= "--save" (str/lower-case (str/trim tok)))))

(defn parse-command
  "Parse one chat line into a plain map. Never throws, never calls out.

  :command is one of

    :help      bare `/blood`, `/blood help`, or `/blood` plus whitespace only
    :doctor    `/blood doctor`
    :bankai    `/blood bankai <args...>`         (:args holds the argv)
    :unison    `/blood unison <args...>`         (:args holds the argv)
    :unison-repl `/blood unison-repl <expr>`     (:expr holds the whole remainder)
    :repl      `/blood repl <expr>`              (:expr holds the whole remainder)
    :sync      `/blood sync [--apply]`           (:apply? is true when --apply is given)
    :watch     `/blood watch [--save]`           (:save? is true when --save is given)
    :scan      `/blood scan [path]`              (:path is the target, nil when absent)
    :brain     `/blood brain <query>`            (:query holds the whole remainder)
    :coords    `/blood coords [brain] [repo]`    (:brain-dir and :repo-root, nil when absent)
    :search    `/blood search <dir> <pattern>`   (:dir first token, :pattern remainder)
    :stats     `/blood stats [usage-path]`       (:path is the target, nil when absent)
    :lex       `/blood lex <cmd>`                (:cmd holds the whole remainder)
    :unknown   a subcommand we do not own (:subcommand holds it)
    :not-blood the line is not a /blood command at all

  The expression after `repl`, query after `brain`, pattern after `search <dir>`,
  and command after `lex` keep their internal spaces."
  [text]
  (let [s (str/trim (str (or text "")))
        m (re-matches blood-line s)]
    (if-not m
      {:command :not-blood :text s}
      (let [tail (str/trim (or (nth m 1 nil) ""))
            [sub & more] (tokens tail)
            raw-sub (str sub)
            sub (some-> sub str/lower-case)]
        (cond
          (str/blank? (str sub)) {:command :help :args []}
          (= "help" sub) {:command :help :args []}
          (= "doctor" sub) {:command :doctor :args []}
          (= "bankai" sub) {:command :bankai :args (vec more)}
          (= "unison" sub) {:command :unison :args (vec more)}
          (= "unison-repl" sub) {:command :unison-repl
                                 :expr (str/trim (subs tail (count raw-sub)))}
          (= "repl" sub) {:command :repl
                          :expr (str/trim (subs tail (count raw-sub)))}
          (= "sync" sub) {:command :sync
                          :apply? (boolean (some apply-flag? more))
                          :args (vec (remove apply-flag? more))}
          (= "watch" sub) {:command :watch
                           :save? (boolean (some save-flag? more))
                           :args (vec (remove save-flag? more))}
          (= "scan" sub) {:command :scan
                          :path (first more)
                          :args (vec (rest more))}
          (= "brain" sub) {:command :brain
                           :query (str/trim (subs tail (count raw-sub)))}
          (= "coords" sub) {:command :coords
                            :brain-dir (first more)
                            :repo-root (second more)
                            :args (vec (drop 2 more))}
          (= "search" sub) (let [rest-tail (str/trim (subs tail (count raw-sub)))
                                 [_ dir pat] (re-matches #"(\S+)(?:\s+(.*))?" rest-tail)]
                             {:command :search
                              :dir dir
                              :pattern (str/trim (or pat ""))})
          (= "stats" sub) {:command :stats
                           :path (first more)
                           :args (vec (rest more))}
          (= "lex" sub) {:command :lex
                         :cmd (str/trim (subs tail (count raw-sub)))}
          :else {:command :unknown :subcommand sub :args (vec more)})))))

;; ---------------------------------------------------------------------------
;; Usage
;; ---------------------------------------------------------------------------

(defn usage-text
  "The `/blood` usage block, as plain text."
  []
  (str/join
   "\n"
   ["/blood - Blood toolchain from chat"
    ""
    "  /blood doctor                      health + latency report for the Blood toolchain"
    "  /blood bankai <args...>            run the bloodbankai task-store binary"
    "  /blood unison <args...>            run the bloodunison compiler bridge"
    "  /blood unison-repl <expr>          evaluate expression(s) in the bloodunison NDJSON REPL"
    "  /blood repl <expr>                 evaluate a Blood expression; the session persists"
    "                                     meta: :defs :reset :vm :native :help"
    "  /blood sync [--apply]              sync Beads tasks into the BloodBankai store"
    "  /blood watch [--save]              latency-drift watch against the saved baseline"
    "  /blood scan [path]                 forensic counts over session .edn logs"
    "                                     (default: <theseus home>/state/sessions)"
    "  /blood brain <query>               ranked full-text search over the brain corpus"
    "                                     (default: <theseus home>/brain)"
    "  /blood coords [brain] [repo]       audit brain markdown file:line coordinates"
    "  /blood search <dir> <pattern>      fast literal search over workspace files"
    "  /blood stats [usage-path]          aggregate usage.edn token/cost telemetry"
    "  /blood lex <cmd>                   lex shell command into tokens, segments & safety flags"
    "  /blood help                        show this message"
    ""
    "Examples:"
    "  /blood doctor"
    "  /blood bankai list --human"
    "  /blood unison version"
    "  /blood unison-repl (+ 40 2)"
    "  /blood repl assert triple(4) == 12"
    "  /blood repl :defs"
    "  /blood sync"
    "  /blood sync --apply"
    "  /blood watch"
    "  /blood watch --save"
    "  /blood scan"
    "  /blood scan /path/to/session.edn"
    "  /blood brain task plane"
    "  /blood coords"
    "  /blood search src blood-coords"
    "  /blood stats"
    "  /blood lex git status | wc -l"]))

;; ---------------------------------------------------------------------------
;; Rendering (total)
;; ---------------------------------------------------------------------------

(defn- non-blank [s]
  (when (and (string? s) (not (str/blank? s))) s))

(defn- safe
  "Run f and turn any throw into a one-line message. Never throws."
  [label f]
  (try
    (f)
    (catch Throwable t
      (str label " failed: " (or (ex-message t) (str t))))))

(defn- render-receipt
  "Render one adapter receipt as plain text.

  A missing binary is a graceful sentence, not a stack trace. A failed run
  shows its stderr and exit code; a successful run shows stdout."
  [receipt binary]
  (let [bin (str (:bin receipt))
        err (str/trim (str (:err receipt)))
        out (str/trim (str (:out receipt)))]
    (cond
      (= :binary-missing (:error receipt))
      (str binary " binary not found"
           (when-not (str/blank? bin) (str " at " bin))
           ". Install it, or point the environment at it.")

      (:ok? receipt)
      (cond
        (not (str/blank? out)) out
        (some? (:data receipt)) (pr-str (:data receipt))
        :else "(no output)")

      :else
      (let [lines (cond-> []
                    (not (str/blank? err)) (conj err)
                    (some? (:exit receipt)) (conj (str "exit " (:exit receipt))))]
        (if (seq lines)
          (str/join "\n" lines)
          (str binary " command failed"))))))

(defn- doctor-opts
  "Doctor shares the binary run opts with the adapters it probes."
  [opts]
  (merge (select-keys opts [:bankai :unison :scan :brain :codegraph :coords
                            :file-search :usage-stats :shell-lexer
                            :include-scan? :include-brain? :include-codegraph?
                            :include-coords? :include-file-search?
                            :include-usage-stats? :include-shell-lexer?
                            :include-all-kernels? :probes])
         (:doctor opts)))

(defn- doctor-text [opts]
  (safe "blood doctor"
        (fn []
          (doctor/format-report (doctor/doctor! (doctor-opts opts))))))

(defn- bankai-text [parsed opts]
  (let [args (vec (:args parsed))]
    (if (empty? args)
      (str "Usage: /blood bankai <args...>\n\n" (usage-text))
      (safe "blood bankai"
            (fn []
              (render-receipt (bankai/run-cmd! args (or (:bankai opts) {}))
                              "bloodbankai"))))))

(defn- count-label
  "A count with a pluralized noun: 1 task, 3 tasks."
  [n noun]
  (str n " " noun (when (not= 1 n) "s")))

(defn- render-sync
  "Render one sync result as plain text.

  A missing binary is a graceful sentence; a failed create says how many of
  the planned tasks actually landed. Every summary carries the same three
  counts - to create, created, skipped - so a reader on a phone never has to
  guess which number moved."
  [result apply?]
  (let [planned (count (:planned result))
        created (count (:created result))
        skipped (count (:skipped result))
        dry? (if (contains? result :dry-run?)
               (boolean (:dry-run? result))
               (not apply?))
        counts (str (count-label planned "task") " to create, "
                    (count-label created "task") " created, "
                    (count-label skipped "task") " skipped")]
    (cond
      (= :binary-missing (:error result))
      "bloodbankai binary not found. Install it, or point the environment at it."

      (= :list-failed (:error result))
      "blood sync could not read the existing task store. Nothing was created."

      (= :create-failed (:error result))
      (str "Applied: " created " of " planned " created, "
           (max 0 (- planned created)) " failed, "
           (count-label skipped "task") " skipped.")

      (not (:ok? result))
      "blood sync failed."

      dry?
      (str "Dry run: " counts ". Nothing written - re-run with --apply.")

      :else
      (str "Applied: " counts "."))))

(defn- sync-text [parsed opts]
  (let [apply? (boolean (:apply? parsed))
        beads (or (:beads opts) [])
        sync-opts (merge (:sync opts) {:dry-run? (not apply?)})]
    (safe "blood sync"
          (fn []
            (render-sync (sync/sync! beads sync-opts) apply?)))))

(defn- unison-text [parsed opts]
  (let [args (vec (:args parsed))]
    (if (empty? args)
      (str "Usage: /blood unison <args...>\n\n" (usage-text))
      (safe "blood unison"
            (fn []
              (render-receipt (unison/run-cmd! args (or (:unison opts) {}))
                              "bloodunison"))))))

(defn- render-unison-repl-result [res]
  (if (:ok res)
    (let [out (str/trim (str (:output res)))
          typ (str/trim (str (:type res)))]
      (cond
        (and (not (str/blank? out))
             (= "eval" (:kind res))
             (not (str/blank? typ)))
        (str out " : " typ)

        (not (str/blank? out))
        out

        :else "(ok)"))
    (str "error: " (or (non-blank (str/trim (str (:error res))))
                       "evaluation failed"))))

(defn- unison-repl-text [parsed opts]
  (let [expr (str (:expr parsed))]
    (if (str/blank? expr)
      (str "Usage: /blood unison-repl <expr>\n"
           "Example: /blood unison-repl (+ 40 2)")
      (safe "blood unison-repl"
            (fn []
              (let [lines (->> (str/split-lines expr)
                               (remove str/blank?)
                               vec)
                    r (unison-repl/eval-session! lines (or (:unison-repl opts) {}))
                    bin (str (:bin r))
                    err (str/trim (str (:err r)))]
                (cond
                  (= :binary-missing (:error r))
                  (str "bloodunison binary not found"
                       (when-not (str/blank? bin) (str " at " bin))
                       ". Install it, or point the environment at it.")

                  (:ok? r)
                  (let [results (:results r)]
                    (if (seq results)
                      (str/join "\n" (map render-unison-repl-result results))
                      "(no output)"))

                  (not (str/blank? err))
                  (if (some? (:exit r))
                    (str err "\nexit " (:exit r))
                    err)

                  :else "blood unison-repl failed")))))))

(defn- repl-session
  "Resolve the REPL session.

  An atom is dereferenced (and written back after a run, so definitions
  persist), a map is used as it stands, and nothing at all means a fresh
  session."
  [opts]
  (let [rs (:repl-session opts)]
    (cond
      (instance? clojure.lang.Atom rs)
      {:atom rs :session (or @rs (repl/new-session {}))}

      (map? rs)
      {:atom nil :session rs}

      :else
      {:atom nil :session (repl/new-session {})})))

(defn- repl-text [parsed opts]
  (let [expr (str (:expr parsed))]
    (if (str/blank? expr)
      (str "Usage: /blood repl <expr>\n"
           "Example: /blood repl assert triple(4) == 12")
      (safe "blood repl"
            (fn []
              (let [{:keys [atom session]} (repl-session opts)
                    receipt (repl/handle-command! session expr (or (:repl opts) {}))]
                (when (and atom (some? (:session receipt)))
                  (reset! atom (:session receipt)))
                (let [out (str/trim (str (:out receipt)))
                      err (str/trim (str (:err receipt)))]
                  (cond
                    (:ok? receipt) (if (str/blank? out) "(no output)" out)
                    (= :binary-missing (:error receipt))
                    (str "blood binary not found"
                         (when-not (str/blank? err) (str ": " err))
                         ". Install it, or point the environment at it.")
                    (not (str/blank? err)) err
                    :else "blood repl failed"))))))))

(defn- watch-baseline-path
  "The baseline file for the health watch via the shared resolver:
  :baseline / :baseline-path > $BLOOD_BENCH_BASELINE > ~/.theseus/blood_bench_baseline.edn."
  [opts]
  (watch/resolve-baseline-path opts))

(defn- watch-row-count
  "How many bench rows a report carries."
  [report]
  (count (if (map? report) (or (:reports report) []) (or report []))))

(defn- watch-save-text
  "Benchmark the hybrid trio and write the report as the new baseline.

  A save is a measurement, not a judgement: it records what this machine does
  today, so every later watch has something honest to compare against."
  [opts]
  (safe "blood watch"
        (fn []
          (let [path (watch-baseline-path opts)
                report (bench/compare-hybrid! (or (:watch opts) {}))]
            (watch/save-baseline! path report)
            (str "Baseline saved: " path
                 " (" (watch-row-count report) " rows).")))))

(defn- watch-clean-text
  "One line for a healthy watch.

  A machine with no baseline yet is not a healthy machine - it is an
  unmeasured one - so it gets its own sentence."
  [result]
  (let [summary (str (or (:summary result) "healthy"))]
    (if (str/starts-with? summary "no baseline")
      (str "blood health watch: no baseline yet - run /blood watch --save "
           "to record one.")
      (str "blood health watch: clean - " summary))))

(defn- watch-check-text
  "Run the health watch against the saved baseline and render the result.

  Drift renders the alert table; a healthy machine renders one clean line."
  [opts]
  (safe "blood watch"
        (fn []
          (let [path (watch-baseline-path opts)
                result (watch/check! path (or (:watch opts) {}))]
            (if (:ok? result)
              (watch-clean-text result)
              (watch/format-alerts result))))))

(defn- scan-target
  "Resolve what /blood scan reads.

  The explicit path wins, then the caller's :scan-path, then the default
  session-log directory under the Theseus home. A blank path is not a path."
  [parsed opts]
  (or (non-blank (:path parsed))
      (non-blank (:scan-path opts))
      (str (config/home) "/state/sessions")))

(defn- scan-text [parsed opts]
  (safe "blood scan"
        (fn []
          (bscan/format-summary (bscan/scan! (scan-target parsed opts))))))

(defn- brain-dir
  "Where /blood brain reads: the caller's :brain-dir, else <theseus home>/brain."
  [opts]
  (or (non-blank (:brain-dir opts))
      (str (config/home) "/brain")))

(defn- brain-text [parsed opts]
  (let [query (str (:query parsed))]
    (if (str/blank? query)
      (str "Usage: /blood brain <query>\n\n" (usage-text))
      (safe "blood brain"
            (fn []
              (bbs/format-results
               (bbs/search! (brain-dir opts) query
                            {:limit (or (:brain-limit opts) 10)})))))))

(defn- coords-targets
  "Resolve [brain-dir repo-root] for /blood coords."
  [parsed opts]
  [(or (non-blank (:brain-dir parsed))
       (non-blank (:coords-brain-dir opts))
       (non-blank (:brain-dir opts))
       (str (config/home) "/brain"))
   (or (non-blank (:repo-root parsed))
       (non-blank (:repo-root opts))
       (System/getProperty "user.dir"))])

(defn- coords-text [parsed opts]
  (safe "blood coords"
        (fn []
          (let [[bdir rroot] (coords-targets parsed opts)]
            (bcoords/format-report
             (bcoords/audit! bdir rroot (or (:coords opts) {})))))))

(defn- search-text [parsed opts]
  (let [dir (non-blank (:dir parsed))
        pat (non-blank (:pattern parsed))]
    (if-not (and dir pat)
      (str "Usage: /blood search <dir> <pattern>\n\n" (usage-text))
      (safe "blood search"
            (fn []
              (bsearch/format-results
               (bsearch/search! dir pat
                                (merge {:limit (or (:search-limit opts) 20)}
                                       (:search opts)))))))))

(defn- stats-target
  "Resolve what /blood stats reads: explicit path > :usage-path > <home>/state/usage.edn."
  [parsed opts]
  (or (non-blank (:path parsed))
      (non-blank (:usage-path opts))
      (str (config/home) "/state/usage.edn")))

(defn- stats-text [parsed opts]
  (safe "blood stats"
        (fn []
          (bstats/format-summary
           (bstats/aggregate! (stats-target parsed opts) (or (:stats opts) {}))))))

(defn- lex-text [parsed opts]
  (let [cmd (str (:cmd parsed))]
    (if (str/blank? cmd)
      (str "Usage: /blood lex <cmd>\n\n" (usage-text))
      (safe "blood lex"
            (fn []
              (blex/format-summary
               (blex/lex! cmd (or (:lex opts) {}))))))))

(defn- unknown-text [parsed]
  (str "Unknown /blood subcommand: " (:subcommand parsed)
       "\n\n" (usage-text)))

;; ---------------------------------------------------------------------------
;; Entry point
;; ---------------------------------------------------------------------------

(defn handle-command!
  "Run one `/blood` line and return the text to show the operator.

  opts:

    :repl-session     an atom holding a Blood REPL session, or a session map
    :bankai           run opts forwarded to bb-agent.blood-bankai
    :unison           run opts forwarded to bb-agent.blood-unison
    :repl             run opts forwarded to bb-agent.blood-repl
    :doctor           run opts forwarded to bb-agent.blood-doctor
    :beads            the Beads beads to sync (default: none)
    :sync             run opts forwarded to bb-agent.blood-bankai-sync; the
                      operator's --apply decides :dry-run?, never the ambient opts
    :baseline         the latency baseline /blood watch compares against
                      (default: ~/.theseus/blood_bench_baseline.edn)
    :watch            run opts forwarded to bb-agent.blood-health-watch
    :scan-path        the directory or .edn file /blood scan reads
                      (default: <theseus home>/state/sessions)
    :brain-dir        the corpus directory /blood brain searches
                      (default: <theseus home>/brain)
    :brain-limit      how many hits /blood brain returns (default: 10)
    :coords-brain-dir override brain dir for /blood coords
    :repo-root        override repo root for /blood coords (default: user.dir)
    :coords           run opts forwarded to bb-agent.blood-coords
    :search-limit     max matches for /blood search (default: 20)
    :search           run opts forwarded to bb-agent.blood-file-search
    :usage-path       usage.edn path for /blood stats
                      (default: <theseus home>/state/usage.edn)
    :stats            run opts forwarded to bb-agent.blood-usage-stats
    :lex              run opts forwarded to bb-agent.blood-shell-lexer

  Returns a string, always. A missing binary, an unknown subcommand and a
  delegate that throws all come back as prose, never as a stack trace. An
  empty string means the line was not a /blood command at all."
  [text opts]
  (let [opts (or opts {})
        parsed (parse-command text)]
    (case (:command parsed)
      :not-blood ""
      :help (usage-text)
      :doctor (doctor-text opts)
      :bankai (bankai-text parsed opts)
      :unison (unison-text parsed opts)
      :unison-repl (unison-repl-text parsed opts)
      :repl (repl-text parsed opts)
      :sync (sync-text parsed opts)
      :watch (if (:save? parsed)
               (watch-save-text opts)
               (watch-check-text opts))
      :scan (scan-text parsed opts)
      :brain (brain-text parsed opts)
      :coords (coords-text parsed opts)
      :search (search-text parsed opts)
      :stats (stats-text parsed opts)
      :lex (lex-text parsed opts)
      (unknown-text parsed))))
