(ns bb-agent.workflow
  "Native Babashka Code Mode + dynamic multi-agent workflow engine (`run_workflow`).

  Evaluates a short Clojure script inside an isolated, zero-interop SCI sandbox
  with eight orchestration primitives:

    - (call-tool name args)        : invoke any Theseus tool via tool/handle-tool-request
    - (agent prompt opts)          : one-shot isolated child turn via core/run-turn!
    - (make-agent sys-prompt opts) : stateful multi-turn child agent keeping its context
    - (parallel items f opts)      : bounded concurrent fan-out in item order (fail-fast)
    - (pipeline items f)           : sequential staged execution in item order
    - (trajectory opts)            : read/filter prior tool steps from parent session
    - (phase name)                 : mark a named phase & emit :workflow/phase
    - (log & xs)                   : append to workflow logs & emit :workflow/log

  Security by construction: SCI runs with `:classes {:allow []}` and denies raw
  file/process/exit fns (`slurp`, `spit`, `load-file`, `eval`), so every side
  effect must cross `call-tool` (enforcing secrets, taint, and approval gates).
  Temporary child workflow sessions are cleaned up automatically on exit."
  (:require [bb-agent.recovered-failure :as recovered]
            [bb-agent.aci :as aci]
            [bb-agent.graph-advice :as advice]
            [bb-agent.archetypes :as archetypes]
            [bb-agent.canonical-roots :as croots]
            [bb-agent.clj-delims :as clj-delims]
            [bb-agent.clj-load :as clj-load]
            [bb-agent.security :as security]
            [bb-agent.session :as session]
            [bb-agent.tools :as tools]
            [bb-agent.workflow-helpers :as wf-helpers]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [sci.core :as sci])
  (:import (java.io StringWriter)
           (java.util.concurrent Semaphore)))

(def default-timeout-ms 120000)
(def max-timeout-ms 300000)
(def min-timeout-ms 50)
(def ^:private default-max-tool-calls 192)
(def ^:private default-max-agents 12)
(def ^:private default-max-concurrency 8)

(def compact-map-output wf-helpers/compact-map-output)
(def ^:private max-concurrency-cap 8)
(def ^:private max-output-chars 16384)
(def ^:private max-stdout-chars 8000)

(defn- bound-stdout
  "Return captured workflow stdout bounded to `max-stdout-chars`, or nil if blank."
  [s]
  (let [raw (str (or s ""))]
    (when-not (str/blank? raw)
      (if (> (count raw) max-stdout-chars)
        (str (subs raw 0 max-stdout-chars)
             "\n… [stdout truncated " (- (count raw) max-stdout-chars) " chars]")
        raw))))

(defn- safe-emit [cfg ev]
  (when-let [emit (:status/emit cfg)]
    (try (emit ev) (catch Exception e (recovered/report! :bb-agent.workflow/safe-emit e)))))

(def ^:private inert-helper-deps
  "Deps enough to build the Code Mode helper map outside a sandbox so a rejection can name
  what the running build actually binds. Every value is inert; none performs an effect."
  {:cfg {}
   :call-tool-fn (constantly nil)
   :parallel-fn (fn [xs f] (mapv f xs))
   :check-cancel! (constantly nil)
   :inner-calls (atom [])})

(defn- bound-helpers
  "Helper symbols this build binds, or nil when the probe fails. An error path must never
  throw over the failure it exists to explain."
  []
  (try (keys (wf-helpers/build-bindings inert-helper-deps))
       (catch Exception _ nil)))

(defn- roster-text [roster]
  (apply str (interpose ", " (sort (take 40 (map name roster))))))

(def ^:private bound-ns-aliases
  "Namespaces this build binds in the workflow sandbox, alias -> member map.
   A member spelled wrongly inside one of these namespaces is a typo in the
   script, not a missing binding, so the rejection can name the real member."
  {'str wf-helpers/static-str-ns
   'clojure.string wf-helpers/static-str-ns
   'set wf-helpers/static-set-ns
   'clojure.set wf-helpers/static-set-ns
   'edn wf-helpers/static-edn-ns
   'clojure.edn wf-helpers/static-edn-ns
   'json wf-helpers/static-json-ns
   'cheshire.core wf-helpers/static-json-ns})

(defn- sym-ns-part
  "The namespace part of a `ns/member` symbol, or nil when unqualified."
  [sym]
  (when-let [i (str/index-of (str sym) "/")]
    (symbol (subs (str sym) 0 i))))

(defn- bound-ns-member
  "When `sym` is `ns/member` and `ns` is a namespace this build binds, return the
   real member symbol as bound, or nil when there is no such member. A snake_case
   spelling of a kebab-case member matches, and so does a member written without
   its trailing `?`: `str/includes` is `str/includes?`."
  [sym]
  (when-let [i (str/index-of (str sym) "/")]
    (let [members (get bound-ns-aliases (symbol (subs (str sym) 0 i)))
          member (subs (str sym) (inc i))]
      (when (and members (seq member))
        (some (fn [k]
                (when (or (= (name k) member)
                          (= (str/replace (name k) "-" "_") member)
                          (str/starts-with? (name k) member)
                          (str/starts-with? (str/replace (name k) "-" "_") member))
                  k))
              (keys members))))))

(defn- canonical-args
  "The :args map a script reads, with its keys canonicalised to keywords.

  A caller hands :args over as parsed JSON, so a key is whatever the caller
  wrote: a keyword off the wire, a string from a hand-built map. Two
  spellings of one key meant a script reading (:k args) saw nil when the
  caller passed a string key, and the hint that recommended the string form
  pointed at the spelling that does not survive the wire. Keyword keys are
  canonical, so a string key is converted on the way in."
  [args]
  (if (map? args)
    (reduce-kv (fn [m k v]
                 (assoc m (if (string? k) (keyword k) k) v))
               {} args)
    (or args {})))

(defn- explain-unbound-symbol
  "Classify an unresolved-symbol rejection. Several realities print that one line and only
  some of them are fixed by rewriting the script: the name IS bound in this build yet never
  reached the sandbox (a runtime defect worth reporting, not retrying), or the name is
  absent from the running binary (a build fact, since helper sets move between releases and
  a name recalled from an earlier turn is not evidence it exists now). Naming the live
  roster makes the next call correct on the first try instead of costing a probe round per
  guess. Returns nil when the text is not this class."
  [txt roster]
  (when-let [[_ sym] (or (re-find #"Unable to resolve symbol: (\S+)" txt)
                         (re-find #"Unresolved symbol: (\S+)" txt))]
    (let [known? (boolean (seq roster))
          qualified? (str/includes? sym "/")
          bound? (and known? (not qualified?) (boolean (some #(= % (symbol sym)) roster)))]
      {:error/kind :eval/unbound-symbol
       :helper/symbol sym
       :helper/bound? (when known? bound?)
       :hint (str " `" sym "` "
                  (cond
                    (= "Thread/sleep" sym)
                    (str "is denied in the workflow sandbox. Use (sleep-ms ms) (clamped 0..5000ms) or "
                         "(t/job-output {:job_id id}) to poll background jobs.")

                    (and qualified? (= 'args (sym-ns-part sym)))
                    (str "is not a namespace: `args` is the :args map you passed to the script. Reach a key as "
                         "(:key args) instead of calling it like a namespace.")

                    (and qualified? (bound-ns-member sym))
                    (str "IS bound in this build, but under the name `"
                         (str (sym-ns-part sym) "/" (name (bound-ns-member sym)))
                         "`: the member was misspelled, not the namespace. Use that name.")

                    (and qualified? (contains? bound-ns-aliases (sym-ns-part sym)))
                    (str "names a member this build does not bind in the `"
                         (sym-ns-part sym) "` namespace, which IS bound. Bound members: "
                         (roster-text (keys (get bound-ns-aliases (sym-ns-part sym)))) ".")

                    qualified?
                    (str "is namespace-qualified, so the failure happened INSIDE a require or a helper call on "
                         "project code, not at the script's top level. The sandbox roster lists helper NAMES "
                         "only, so this symbol was never a Code Mode helper: check the namespace it belongs to.")

                    (not known?)
                    (str "could not be matched against the helper map from here; it is unresolved either way, so read "
                         "bb-agent.workflow-helpers/build-bindings before retrying instead of guessing a variant.")

                    bound?
                    (str "IS bound in this build, so the sandbox not seeing it is a context-injection defect in the "
                         "runtime, not a script error. Report it; rewriting the call cannot help.")

                    :else
                    (str "is not a Code Mode helper in this build. Do not retry the remembered name or invent a "
                         "variant: bound now: " (roster-text roster) ".")))})))

(defn- explain-out-of-bounds
  "Classify a substring window that ran past the end of its string. The raw
   message names the range and the length but never the fix, so a script that
   slices empty tool output burns a whole round rediscovering the same fact.
   Returns nil when the text is not this class."
  [txt]
  (when (re-find #"Range \[\d+, \d+\) out of bounds for length \d+" txt)
    {:error/kind :eval/out-of-bounds
     :hint (str "A substring window ran past the end of the string. Use `(clip s n)` or "
                "`(clip s start end)`, which clamps the window to the string length instead of "
                "throwing: empty tool output has length 0, not an error.")}))

(defn- helper-display-name
  "The helper name a caller would actually write, from a symbol like
   `bb-agent.workflow-helpers/grep-many-fn` or `grep-many-fn`: drop the namespace and the
   internal `-fn` suffix so a hint names a callable name instead of an internal."
  [sym]
  (let [n (name (symbol (str sym)))
        n (if (str/ends-with? n "-fn") (subs n 0 (- (count n) 3)) n)]
    n))

(defn- arity-hint [passed nm]
  (str " `" nm "` received " passed " args: the call shape is wrong, not the sandbox. "
       "Accepted shapes live in bb-agent.workflow-helpers: `(grep-many [\"pat\"] dir)`, "
       "`(read-many [\"a.clj\"])`, `(sh-many [\"cmd\"] cwd)`, "
       "`(sh-argv [\"bb\" \"lint\"] {:cwd cwd})`, `(parallel items f opts)`. "
       "A trailing opts map is accepted. Read the helper docstring, then resubmit once "
       "instead of probing variants one round at a time."))

(defn- explain-arity
  "Classify an arity rejection in either dialect SCI or the JVM uses. SCI says
  \"Cannot call X with N arguments\" and the JVM says \"Wrong number of args (N) passed to: X\";
  both name how many args arrived and neither names the accepted arities, which leaves the
  caller guessing one probe round at a time. Returns nil when the text is not this class."
  [txt]
  (if-let [[_ passed target] (re-find #"Wrong number of args \((\d+)\) passed to: (\S+)" txt)]
    {:error/kind :eval/wrong-arity
     :args/passed passed
     :helper/symbol (helper-display-name target)
     :hint (arity-hint passed (helper-display-name target))}
    (when-let [[_ target passed] (re-find #"Cannot call (\S+) with (\d+) arguments" txt)]
      {:error/kind :eval/wrong-arity
       :args/passed passed
       :helper/symbol (helper-display-name target)
       :hint (arity-hint passed (helper-display-name target))})))

(defn explain-script-parse-error
  "A script that fails to PARSE fails before a single form runs, and the raw SCI
   message names neither a line nor the offending source: the caller cannot see
   where the imbalance is and guesses. Route the message through the shared
   delimiter enricher so the rejection names the line, the column, and shows the
   source. A message that is not a parse fault passes through unadorned."
  [script t]
  (let [msg (or (ex-message t) (str (class t)))]
    (if (re-find #"(?i)EOF while reading|unmatched delimiter|mismatched delimiter|unclosed" msg)
      (:error (clj-delims/enrich-parse-error script t))
      msg)))

(defn- explain-script-shape
  "Classify a script that PARSED but blew up on shape rather than on a name.
   SCI reports these as bare class names ('class java.lang.NullPointerException',
   'java.lang.String cannot be cast to clojure.lang.IPersistentMap') and never
   names the offending expression, so a script that dies this way costs a probe
   round per guess. The remedy is the same for every member: bisect the script
   and make the expected type explicit. Returns nil when the text is not this
   class, so an unknown failure stays unadorned."
  [txt]
  (cond
    (re-find #"class java[.]lang[.]NullPointerException" txt)
    {:error/kind :eval/null-value
     :hint (str "The script called something on a nil value. SCI names no expression, so the "
                "offending form is not knowable from the message: split the script so the "
                "suspect call stands alone, and pass optional values through `(or x \"\")` or "
                "`(some-> x)` before handing them to a helper.")}

    (re-find #"cannot be cast to ([A-Za-z0-9_.$]+)" txt)
    {:error/kind :eval/wrong-type
     :hint (str "A value of the wrong type reached a helper. The message names the expected "
                "type but not the expression that produced it: inspect the value you built "
                "in the previous form (a string where a map is expected, a map where a vector "
                "is expected) and pass the shape the helper documents.")}

    (re-find #"(?i)EOF while reading|Unmatched delimiter|Mismatched delimiter|expected .* to match" txt)
    {:error/kind :eval/unbalanced-form
     :hint (str "Unbalanced delimiters. When the message names a location, that is where the "
                "form opens or closes wrongly. When it names none, the imbalance is inside ONE "
                "form (often a `:form`, or a string with an unbalanced quote): pull that form "
                "out, balance it alone, and resubmit. A script that cannot be read costs the "
                "whole round, so keep it short and multi-line.")}

    :else nil))


(defn explain-eval-error
  "Turn a raw SCI evaluation failure into a rejection that names its own remedy, so a
  rejected script costs one rewrite instead of a probe round per guess. Returns nil for
  unrecognised classes: an unknown message passes through unadorned rather than being padded
  with a guess. `roster` is injectable because the bound set differs between the running
  binary and the checkout, and a test must not depend on that skew."
  ([raw-err] (explain-eval-error raw-err (bound-helpers)))
  ([raw-err roster]
   (when-let [txt (some-> (str raw-err) not-empty)]
     (or (explain-unbound-symbol txt roster)
         (explain-arity txt)
         (explain-out-of-bounds txt)
         (explain-script-shape txt)))))

(defn effective-timeout-ms
  "Compute the bounded wall-clock timeout (ms) for `run-workflow!`.
   Defaults to `default-timeout-ms` (2 min), clamps explicit values into
   `[min-timeout-ms, max-timeout-ms]` (max 5 min), and never exceeds
   `remaining-turn-ms` when provided."
  ([v] (effective-timeout-ms v nil))
  ([v remaining-turn-ms]
   (let [parsed (cond
                  (number? v) (long v)
                  (string? v) (parse-long (str/trim v))
                  :else nil)
         clamped (min max-timeout-ms (max min-timeout-ms (long (or parsed default-timeout-ms))))]
     (if (number? remaining-turn-ms)
       (min clamped (max min-timeout-ms (long remaining-turn-ms)))
       clamped))))

(defn- bound-timeout
  ([v] (effective-timeout-ms v))
  ([v remaining-turn-ms] (effective-timeout-ms v remaining-turn-ms)))

(defn- parse-agent-output [raw fmt]
  (let [s (str/trim (str (or raw "")))
        clean (if-let [[_ inner] (re-matches #"(?s)^```[A-Za-z0-9_-]*\s*\n(.*?)\n```$" s)]
                (str/trim inner)
                s)]
    (case fmt
      (:json "json") (json/parse-string clean true)
      (:edn "edn") (edn/read-string clean)
      raw)))

(defn- new-child-sid [cfg]
  (str (or (:session/id cfg) "workflow") "-wf-" (subs (str (java.util.UUID/randomUUID)) 0 8)))

(defn- default-run-agent [run-turn! cfg cancelled?-fn prompt {:keys [role model max-rounds session-id]}]
  (let [sid (or session-id (new-child-sid cfg))
        arch-spec (when (and (some? role) (not (str/blank? (str role))))
                    (archetypes/resolve-archetype role))
        child-cfg (cond-> (assoc cfg
                                 :session/id sid
                                 :session/shared? true
                                 :stream/enabled? false
                                 :turn/cancelled? cancelled?-fn
                                 :workflow/depth (inc (long (or (:workflow/depth cfg) 0)))
                                 :max-tool-rounds (min 48 (max 1 (long (or max-rounds 24)))))
                    model (assoc :model model)
                    arch-spec (assoc :archetype/mode (:id arch-spec)))
        full-prompt (cond
                      arch-spec (str prompt)
                      (and (string? role) (not (str/blank? role))) (str "[Role: " role "]\n" prompt)
                      :else (str prompt))
        turn (run-turn! child-cfg full-prompt)]
    (or (:assistant/final turn) "")))

(defn- make-parallel-fn [futs-atom check-cancel!]
  (fn parallel
    ([thunks] (parallel thunks (fn [f] (if (fn? f) (f) f)) {}))
    ([items f] (parallel items f {}))
    ([items f {:keys [max-concurrency]}]
     (check-cancel!)
     (let [xs (vec items)
           delivery (or advice/*delivery* (advice/delivery))]
       (if (empty? xs)
         []
         (let [workers (min max-concurrency-cap
                            (max 1 (long (or max-concurrency default-max-concurrency)))
                            (count xs))
               sem (Semaphore. (int workers))
               futs (mapv (fn [item]
                            (future
                              (.acquire sem)
                              (try
                                (check-cancel!)
                                (binding [advice/*delivery* delivery] (f item))
                                (finally (.release sem)))))
                          xs)]
           (swap! futs-atom into futs)
           (try
             (mapv deref futs)
             (catch Throwable t
               (doseq [fut futs] (future-cancel fut))
               (throw (or (.getCause t) t))))))))))

(defn- read-trajectory [parent-sid {:keys [tool last] :or {last 20}}]
  (if (str/blank? (str (or parent-sid "")))
    []
    (let [turns (try (session/load-turns parent-sid) (catch Exception _ []))
          steps (vec (for [[idx t] (map-indexed vector turns)
                           r (:tool/results t)
                           :when (or (nil? tool) (= (str tool) (str (:tool/name r))))]
                       {:turn-index idx
                        :tool (str (:tool/name r))
                        :status (:status r)
                        :output (or (:output r) (:error/message r) "")}))]
      (vec (take-last (max 1 (min 100 (long (or last 20)))) steps)))))

(defn- cleanup-child-sessions! [sids]
  (doseq [sid sids]
    (try (session/reset! sid) (catch Exception e (recovered/report! :bb-agent.workflow/cleanup-child-sessions! e)))))

(defn- tool-ok!
  "Unwrap a tool result map on `:status :ok` (preferring :output, then :data,
   then :result), or throw structured ex-info on :error / :denied.

   A failing tool often carries the real reason in `:stderr` / `:exit/code`
   while `:error/message` is a generic wrapper like \"Shell command failed\".
   Include the stderr tail and exit code in both the thrown message and
   ex-data so a Code Mode script can see why the command failed instead of
   guessing (tool-ok! at workflow.clj:160)."
  [res]
  (if (= :ok (:status res))
    (cond
      (contains? res :output) (:output res)
      (contains? res :data) (:data res)
      (contains? res :result) (:result res)
      :else res)
    (let [base (or (:error/message res)
                   (:reason res)
                   (str "Tool failed: " (:tool/name res) " (" (:status res) ")"))
          stderr (some-> (:stderr res) str/trim not-empty)
          stderr-tail (when stderr
                        (str/join "\n" (take-last 20 (str/split-lines stderr))))
          exit (or (:exit/code res) (:exit res))
          detail (not-empty (str/join "; "
                                      (remove nil? [(when stderr-tail (str "stderr: " stderr-tail))
                                                    (when (some? exit) (str "exit: " exit))])))
          msg (if detail (str base " | " detail) base)
          data (merge (select-keys (or res {}) [:tool/name :status :error/message :denied? :reason])
                      (when stderr-tail {:stderr stderr-tail})
                      (if (some? exit) {:exit/code exit} {}))]
      (throw (ex-info msg data)))))

(defn- tool-fn-sym [tool-name]
  (symbol (str/replace (str tool-name) "_" "-")))

(defn- build-tools-ns
  "Auto-generate the `t` SCI namespace directly from `tools/definitions` so
   Code Mode scripts call `(t/read-file {:path ...})`, `(t/list)`, `(t/search ...)`,
   `(t/help \"read_file\")`, and `(t/ok! ...)` with zero SDK drift (ADR 0140).
   Excludes chat-bound tools (e.g. `telegram_send_file`) when `cfg` has no chat binding."
  [call-tool-fn cfg]
  (let [entries (->> tools/definitions
                     (keep (fn [d]
                             (let [f (:function d)
                                   nm (:name f)]
                               (when (and nm
                                          (not= "run_workflow" nm)
                                          (not (tools/chat-unbound? cfg nm)))
                                 {:name nm
                                  :fn (str "t/" (tool-fn-sym nm))
                                  :sym (tool-fn-sym nm)
                                  :description (or (:description f) "")
                                  :parameters (:parameters f)}))))
                     vec)
        by-name (into {} (map (juxt :name identity) entries))
        by-kebab (into {} (map (fn [e] [(name (:sym e)) e]) entries))
        list-fn (fn []
                  (mapv (fn [{:keys [name fn description]}]
                          {:name name
                           :fn fn
                           :summary (first (str/split-lines description))})
                        entries))
        search-fn (fn [q]
                    (let [needle (str/lower-case (str/trim (str (or q ""))))]
                      (if (str/blank? needle)
                        (list-fn)
                        (filterv (fn [{:keys [name fn summary]}]
                                   (let [hay (str/lower-case (str name " " fn " " summary))]
                                     (str/includes? hay needle)))
                                 (list-fn)))))
        help-fn (fn [nm]
                  (let [k (str/trim (str (or nm "")))
                        e (or (get by-name k)
                              (get by-kebab k)
                              (get by-name (str/replace k "-" "_")))]
                    (when e
                      (select-keys e [:name :fn :description :parameters]))))
        tool-fns (into {}
                       (map (fn [{:keys [name sym]}]
                              [sym (fn
                                     ([] (call-tool-fn name {}))
                                     ([args] (call-tool-fn name args)))])
                            entries))]
    (merge tool-fns
           {'list list-fn
            'search search-fn
            'help help-fn
            'ok! tool-ok!})))

(def ^:private valid-clj-string-escapes
  #{\\ \" \n \r \t \b \f \u \0 \1 \2 \3 \4 \5 \6 \7})

(defn heal-invalid-string-escapes
  "Pure single-pass healer for invalid Clojure string escapes (e.g. `\\.` `\\(`
   `\\{` `\\/` `\\$` inside `\"...\"`) that LLMs frequently emit when embedding
   shell/regex snippets in `run_workflow` scripts (ADR 0155). Leaves valid
   Clojure escapes, `#\"...\"` regex literals, comments, and char literals
   untouched."
  [script]
  (let [s (str (or script ""))
        n (.length s)
        sb (StringBuilder. n)]
    (loop [i 0 mode :code]
      (if (>= i n)
        (.toString sb)
        (let [ch (.charAt s i)]
          (case mode
            :comment
            (do (.append sb ch)
                (recur (inc i) (if (= ch \newline) :code :comment)))

            :regex
            (cond
              (and (= ch \\) (< (inc i) n))
              (do (.append sb ch)
                  (.append sb (.charAt s (inc i)))
                  (recur (+ i 2) :regex))

              (= ch \")
              (do (.append sb ch)
                  (recur (inc i) :code))

              :else
              (do (.append sb ch)
                  (recur (inc i) :regex)))

            :string
            (cond
              (and (= ch \\) (< (inc i) n))
              (let [nxt (.charAt s (inc i))]
                (if (contains? valid-clj-string-escapes nxt)
                  (do (.append sb ch) (.append sb nxt))
                  (do (.append sb \\) (.append sb \\) (.append sb nxt)))
                (recur (+ i 2) :string))

              (= ch \")
              (do (.append sb ch)
                  (recur (inc i) :code))

              :else
              (do (.append sb ch)
                  (recur (inc i) :string)))

            ;; :code
            (cond
              (= ch \;)
              (do (.append sb ch)
                  (recur (inc i) :comment))

              (and (= ch \#) (< (inc i) n) (= (.charAt s (inc i)) \"))
              (do (.append sb ch)
                  (.append sb \")
                  (recur (+ i 2) :regex))

              (= ch \")
              (do (.append sb ch)
                  (recur (inc i) :string))

              (and (= ch \\) (< (inc i) n))
              (do (.append sb ch)
                  (.append sb (.charAt s (inc i)))
                  (recur (+ i 2) :code))

              :else
              (do (.append sb ch)
                  (recur (inc i) :code)))))))))

(defn run-workflow!
  "Execute a sandboxed Babashka/SCI workflow script with Code Mode + multi-agent
   primitives. Returns {:tool/name \"run_workflow\" :status :ok/:error ...}."
  [{:keys [script args description timeout-ms timeout_ms keep-sessions?]} cfg]
  (let [t0 (System/currentTimeMillis)
        healed-script (heal-invalid-string-escapes (str script))
        shape-err (wf-helpers/long-single-line-script-error (str script))
        preflight-err (wf-helpers/preflight-script healed-script)]
    (cond
      (pos? (long (or (:workflow/depth cfg) 0)))
      {:tool/name "run_workflow"
       :status :error
       :executed? false
       :error/message "Nested recursive run_workflow calls are not allowed."}

      (str/blank? (str (or script "")))
      {:tool/name "run_workflow"
       :status :error
       :executed? false
       :error/message "run_workflow requires a non-empty :script"
       :hint "The :script was blank after trimming. Put at least one form in it: for a file read use (t/read-file {:path p}), and pass large payloads through the :args map instead of inlining them."}

      shape-err
      {:tool/name "run_workflow"
       :status :error
       :executed? false
       :error/message shape-err}

      preflight-err
      {:tool/name "run_workflow"
       :status :error
       :executed? false
       :tool-calls 0
       :error/kind (:kind preflight-err)
       :error/message (:message preflight-err)
       :hint (:hint preflight-err)}

      :else
      (let [parent-out *out*
            parent-deadline-ms (when (number? (:turn/deadline-ms cfg))
                                 (long (:turn/deadline-ms cfg)))
            remaining-turn-ms (when parent-deadline-ms
                                (max min-timeout-ms (- parent-deadline-ms t0)))
            t-ms (bound-timeout (or timeout-ms timeout_ms (:workflow/timeout-ms cfg))
                                remaining-turn-ms)
            wf-deadline-ms (+ t0 t-ms)
            max-tools (max 1 (long (or (:workflow/max-tool-calls cfg) default-max-tool-calls)))
            max-agents (max 1 (long (or (:workflow/max-agents cfg) default-max-agents)))
            tool-count (atom 0)
            inner-calls (atom [])
            agent-count (atom 0)
            logs (atom [])
            cur-phase (atom nil)
            futs (atom [])
            child-sids (atom #{})
            wf-cancelled? (atom false)
            parent-cancelled? (:turn/cancelled? cfg)
            cancelled?-fn (fn []
                            (or @wf-cancelled?
                                (boolean (when (fn? parent-cancelled?)
                                           (try (parent-cancelled?) (catch Exception _ false))))))
            check-cancel! (fn []
                            (when (cancelled?-fn)
                              (throw (ex-info "Workflow cancelled by parent turn." {:cancelled? true}))))
            exposure (atom (or (:security/exposure cfg) {}))
            default-handle! (when-not (:workflow/call-tool cfg)
                              (requiring-resolve 'bb-agent.tool/handle-tool-request))
            call-tool-impl (or (:workflow/call-tool cfg)
                               (fn [tname targs]
                                 (default-handle! {:tool/name (str tname)
                                                   :tool/args (or targs {})}
                                                  (-> cfg
                                                      (assoc :workflow/depth (inc (long (or (:workflow/depth cfg) 0)))
                                                             :security/exposure @exposure)
                                                      ;; Non-blocking approval inside workflows: pre-approved/auto-safe
                                                      ;; tools run; anything needing interactive human prompt denies cleanly.
                                                      (dissoc :approval/ask)))))
            default-run-turn! (when-not (:workflow/run-agent cfg)
                                (requiring-resolve 'bb-agent.core/run-turn!))
            run-agent-impl (or (:workflow/run-agent cfg)
                               #(default-run-agent default-run-turn!
                                                   (assoc cfg :turn/deadline-ms wf-deadline-ms)
                                                   cancelled?-fn %1 %2))
            invoke-agent! (fn [prompt opts]
                            (check-cancel!)
                            (when (> (swap! agent-count inc) max-agents)
                              (throw (ex-info (str "Workflow exceeded max-agents (" max-agents ")") {:limit max-agents})))
                            (let [req-sid (:session-id opts)
                                  sid (if (and (string? req-sid) (contains? @child-sids req-sid))
                                        req-sid
                                        (new-child-sid cfg))
                                  _ (swap! child-sids conj sid)
                                  raw (binding [*out* parent-out]
                                        (run-agent-impl (str prompt) (assoc (or opts {}) :session-id sid)))]
                              (parse-agent-output raw (:format opts))))
            log-fn (fn [& xs]
                     (let [line (str (when-let [p @cur-phase] (str "[" p "] "))
                                     (str/join " " (map str xs)))]
                       (swap! logs conj line)
                       (binding [*out* parent-out]
                         (safe-emit cfg {:status :workflow/log :phase @cur-phase :line line}))
                       nil))
            phase-fn (fn [p]
                       (let [pname (str p)]
                         (reset! cur-phase pname)
                         (binding [*out* parent-out]
                           (safe-emit cfg {:status :workflow/phase :phase pname :reason pname}))
                         pname))
            call-tool-fn (fn call-tool-fn
                           ([tname] (call-tool-fn tname {}))
                           ([tname targs]
                            (check-cancel!)
                            (let [nm (str tname)]
                              (when (= "run_workflow" nm)
                                (throw (ex-info "Nested recursive run_workflow calls are not allowed." {:tool nm})))
                              (when (> (swap! tool-count inc) max-tools)
                                (throw (ex-info (str "Workflow exceeded max-tool-calls (" max-tools ")") {:limit max-tools})))
                              (let [args-m (if (map? targs) targs {})
                                    res (binding [*out* parent-out]
                                          (call-tool-impl nm args-m))]
                                (swap! inner-calls conj {:tool/name nm :tool/args args-m :status (:status res)})
                                (swap! exposure (fn [e] (first (security/note-exposure e nm res))))
                                (cond-> res
                                  (= :denied (:status res)) (assoc :denied? true))))))
            agent-fn (fn agent-fn
                       ([prompt] (agent-fn prompt {}))
                       ([prompt opts] (invoke-agent! prompt opts)))
            make-agent-fn (fn make-agent-fn
                            ([sys-prompt] (make-agent-fn sys-prompt {}))
                            ([sys-prompt base-opts]
                             (let [sid (new-child-sid cfg)
                                   first-turn? (atom true)]
                               (swap! child-sids conj sid)
                               (fn
                                 ([prompt]
                                  (let [p (if (compare-and-set! first-turn? true false)
                                            (str sys-prompt "\n\n" prompt)
                                            (str prompt))]
                                    (invoke-agent! p (assoc (or base-opts {}) :session-id sid))))
                                 ([prompt call-opts]
                                  (let [p (if (compare-and-set! first-turn? true false)
                                            (str sys-prompt "\n\n" prompt)
                                            (str prompt))]
                                    (invoke-agent! p (merge (or base-opts {}) (or call-opts {}) {:session-id sid}))))))))
            trajectory-fn (fn trajectory-fn
                            ([] (trajectory-fn {}))
                            ([opts] (read-trajectory (:session/id cfg) (or opts {}))))
            parallel-fn (make-parallel-fn futs check-cancel!)
            pipeline-fn (fn [items f]
                          (mapv (fn [item] (check-cancel!) (f item)) items))
            helper-bindings (wf-helpers/build-bindings
                             {:cfg cfg
                              :call-tool-fn call-tool-fn
                              :parallel-fn parallel-fn
                              :check-cancel! check-cancel!
                              :inner-calls inner-calls})
            ctx (sci/init
                 {:namespaces {'clojure.string wf-helpers/static-str-ns
                               'str wf-helpers/static-str-ns
                               'clojure.set wf-helpers/static-set-ns
                               'set wf-helpers/static-set-ns
                               'clojure.edn wf-helpers/static-edn-ns
                               'edn wf-helpers/static-edn-ns
                               'cheshire.core wf-helpers/static-json-ns
                               'json wf-helpers/static-json-ns
                               't (build-tools-ns call-tool-fn cfg)}
                  :classes {:allow []}
                  :deny ['slurp 'spit 'load-file 'eval 'requiring-resolve 'resolve]
                  :bindings (merge {'args (canonical-args args)
                                    'cwd (str (or (:cwd cfg) (System/getProperty "user.dir")))
                                    'repo (str (or (:repo-root (croots/roots (:cwd cfg)))
                                                    (:cwd cfg)
                                                    (System/getProperty "user.dir")))
                                    'log log-fn
                                    'phase phase-fn
                                    'call-tool call-tool-fn
                                    'call-tool! (fn
                                                  ([tname] (tool-ok! (call-tool-fn tname {})))
                                                  ([tname targs] (tool-ok! (call-tool-fn tname targs))))
                                    'agent agent-fn
                                    'make-agent make-agent-fn
                                    'trajectory trajectory-fn
                                    'parallel (fn parallel [& args] (apply parallel-fn (take 3 args)))
                                    'pipeline pipeline-fn}
                                   helper-bindings)})
            delim-err (wf-helpers/check-delimiters healed-script)
            load-err (when (nil? delim-err) (clj-load/reason healed-script))
            stdout-buf (StringWriter.)
            fut (future
                  (cond
                    (some? delim-err) {:ok false :err delim-err}
                    ;; Refuse before sci ever evaluates a form: a script whose
                    ;; defn has no parameter vector cannot compile, and letting
                    ;; the sandbox discover that wastes the whole round (bd-6473).
                    (some? load-err) {:ok false :err (str "workflow will not load: " load-err)}
                    :else (try
                      {:ok true :val (binding [*ns* (or (find-ns 'user) (create-ns 'user))
                                               *out* stdout-buf]
                                       (sci/eval-string* ctx healed-script))}
                      (catch Throwable t
                        {:ok false :err (explain-script-parse-error healed-script t)}))))
            outcome (deref fut t-ms ::timeout)]
        (when (= ::timeout outcome)
          (reset! wf-cancelled? true)
          (future-cancel fut)
          (doseq [child-fut @futs]
            (try (future-cancel child-fut) (catch Exception e (recovered/report! :bb-agent.workflow/run-workflow! e)))))
        (when-not keep-sessions?
          (cleanup-child-sessions! @child-sids))
        (let [ms (- (System/currentTimeMillis) t0)
              stdout (bound-stdout (str stdout-buf))]
          (cond
            (= ::timeout outcome)
            (let [hint "Split the workflow into smaller steps or pass a tighter :timeout_ms."]
              (cond-> {:tool/name "run_workflow"
                       :status :error
                       :error/kind :timeout
                       :timed-out? true
                       :executed? true
                       :ms ms
                       :elapsed-ms ms
                       :timeout-ms t-ms
                       :hint hint
                       :logs @logs
                       :error/message (str "Workflow timed out after " t-ms "ms (elapsed " ms "ms). " hint)}
                stdout (assoc :stdout stdout)))

            (:ok outcome)
            (let [val (:val outcome)
                  compacted (compact-map-output val max-output-chars)
                  raw-str (pr-str compacted)
                  oversized? (> (count raw-str) max-output-chars)
                  {:keys [text offload-path]}
                  (aci/bounded-with-offload!
                   raw-str
                   max-output-chars
                   {:tag "workflow"
                    :label (str "… [truncated " (max 0 (- (count raw-str) max-output-chars)) " chars]")})]
              (when (pos? @tool-count)
                (safe-emit cfg {:status :workflow/phase
                                :phase (or description "workflow")
                                :reason (str @tool-count " inner tool(s) in " ms "ms")}))
              (cond-> {:tool/name "run_workflow"
                       :status :ok
                       :executed? true
                       :description (or description "workflow")
                       :ms ms
                       :tool-calls @tool-count
                       :agent-calls @agent-count
                       :workflow/inner-calls @inner-calls
                       :logs @logs
                       :output (if (and (nil? val) stdout) stdout text)}
                (not oversized?) (assoc :result compacted)
                stdout (assoc :stdout stdout)
                offload-path (assoc :offload/path offload-path)))

            :else
            (let [raw-err (str (or (:err outcome) ""))
                  expl (explain-eval-error raw-err)
                  hint (cond
                         (and (re-find #"(?i)Thread/sleep" raw-err)
                              (not= "Thread/sleep" (:helper/symbol expl)))
                         " (Hint: run_workflow denies Thread/sleep — use (sleep-ms ms) (clamped 0..5000ms) or (t/job-output {:job_id id}) to poll background jobs.)"
                         (re-find #"(?i)\b(?:slurp|spit|babashka\.fs|clojure\.java\.io)\b" raw-err)
                         " (Hint: run_workflow is sandboxed — use (t/read-file {:path ...}), (t/list-files ...), (t/write-file ...), or (t/list) to see available SDK fns.)")]
              (cond-> {:tool/name "run_workflow"
                       :status :error
                       :executed? true
                       :ms ms
                       :tool-calls @tool-count
                       :agent-calls @agent-count
                       :logs @logs
                       :error/message (str raw-err hint (:hint expl))}
                (:error/kind expl) (assoc :error/kind (:error/kind expl))
                (:helper/symbol expl) (assoc :helper/symbol (:helper/symbol expl))
                (contains? expl :helper/bound?) (assoc :helper/bound? (:helper/bound? expl))
                (:args/passed expl) (assoc :args/passed (:args/passed expl))
                stdout (assoc :stdout stdout)))))))))
