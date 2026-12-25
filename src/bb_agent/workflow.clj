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
            [bb-agent.code-graph :as code-graph]
            [bb-agent.graph-advice :as advice]
            [bb-agent.graph-changes :as graph-changes]
            [bb-agent.archetypes :as archetypes]
            [bb-agent.security :as security]
            [bb-agent.session :as session]
            [bb-agent.tools :as tools]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.set :as cset]
            [clojure.string :as str]
            [clojure.test :as clj-test]
            [sci.core :as sci])
  (:import (java.util.concurrent Semaphore)))

(def ^:private default-timeout-ms 120000)
(def ^:private max-timeout-ms 600000)
(def ^:private default-max-tool-calls 192)
(def ^:private default-max-agents 12)
(def ^:private default-max-concurrency 8)

(def ^:private static-str-ns
  {'trim str/trim
   'lower-case str/lower-case
   'upper-case str/upper-case
   'split str/split
   'split-lines str/split-lines
   'join str/join
   'replace str/replace
   'includes? str/includes?
   'starts-with? str/starts-with?
   'ends-with? str/ends-with?
   'blank? str/blank?})

(def ^:private static-set-ns
  {'union cset/union
   'intersection cset/intersection
   'difference cset/difference})

(def ^:private static-edn-ns
  {'read-string edn/read-string})

(def ^:private static-json-ns
  {'parse-string json/parse-string
   'generate-string json/generate-string})

(defn compact-map-output
  "Per-key smart truncation for oversized workflow map outputs so every key
   remains visible instead of tail-chopping the last keys off."
  [val max-chars]
  (if (and (map? val) (pos? (count val)) (> (count (pr-str val)) max-chars))
    (let [per-key (max 400 (quot max-chars (max 1 (count val))))]
      (into (empty val)
            (map (fn [[k v]]
                   (let [s (pr-str v)]
                     (if (> (count s) per-key)
                       [k {:truncated? true
                           :chars (count s)
                           :preview (subs s 0 (min 300 (count s)))}]
                       [k v]))))
            val))
    val))
(def ^:private max-concurrency-cap 8)
(def ^:private max-output-chars 16384)

(defn- safe-emit [cfg ev]
  (when-let [emit (:status/emit cfg)]
    (try (emit ev) (catch Exception e (recovered/report! :bb-agent.workflow/safe-emit e)))))

(defn- bound-timeout [v]
  (min max-timeout-ms (max 50 (long (or v default-timeout-ms)))))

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
   then :result), or throw structured ex-info on :error / :denied."
  [res]
  (if (= :ok (:status res))
    (cond
      (contains? res :output) (:output res)
      (contains? res :data) (:data res)
      (contains? res :result) (:result res)
      :else res)
    (throw (ex-info (str (or (:error/message res)
                             (:reason res)
                             (str "Tool failed: " (:tool/name res) " (" (:status res) ")")))
                    (select-keys (or res {}) [:tool/name :status :error/message :denied? :reason])))))

(defn- tool-fn-sym [tool-name]
  (symbol (str/replace (str tool-name) "_" "-")))

(defn- build-tools-ns
  "Auto-generate the `t` SCI namespace directly from `tools/definitions` so
   Code Mode scripts call `(t/read-file {:path ...})`, `(t/list)`, `(t/search ...)`,
   `(t/help \"read_file\")`, and `(t/ok! ...)` with zero SDK drift (ADR 0140)."
  [call-tool-fn]
  (let [entries (->> tools/definitions
                     (keep (fn [d]
                             (let [f (:function d)
                                   nm (:name f)]
                               (when (and nm (not= "run_workflow" nm))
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
  (let [t0 (System/currentTimeMillis)]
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
       :error/message "run_workflow requires a non-empty :script"}

      :else
      (let [t-ms (bound-timeout (or timeout-ms timeout_ms))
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
                               #(default-run-agent default-run-turn! cfg cancelled?-fn %1 %2))
            invoke-agent! (fn [prompt opts]
                            (check-cancel!)
                            (when (> (swap! agent-count inc) max-agents)
                              (throw (ex-info (str "Workflow exceeded max-agents (" max-agents ")") {:limit max-agents})))
                            (let [req-sid (:session-id opts)
                                  sid (if (and (string? req-sid) (contains? @child-sids req-sid))
                                        req-sid
                                        (new-child-sid cfg))
                                  _ (swap! child-sids conj sid)
                                  raw (run-agent-impl (str prompt) (assoc (or opts {}) :session-id sid))]
                              (parse-agent-output raw (:format opts))))
            log-fn (fn [& xs]
                     (let [line (str (when-let [p @cur-phase] (str "[" p "] "))
                                     (str/join " " (map str xs)))]
                       (swap! logs conj line)
                       (safe-emit cfg {:status :workflow/log :phase @cur-phase :line line})
                       nil))
            phase-fn (fn [p]
                       (let [pname (str p)]
                         (reset! cur-phase pname)
                         (safe-emit cfg {:status :workflow/phase :phase pname :reason pname})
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
                                    res (call-tool-impl nm args-m)]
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
            read-many-fn (fn [paths]
                           (into {}
                                 (map vector paths
                                      (parallel-fn paths #(call-tool-fn "read_file" {:path (str %)})))))
            sh-many-fn (fn sh-many-fn
                         ([cmds] (sh-many-fn cmds nil))
                         ([cmds cwd]
                          (parallel-fn cmds (fn [c]
                                              (call-tool-fn "shell"
                                                            (cond-> {:cmd (str c)}
                                                              cwd (assoc :cwd (str cwd))))))))
            grep-many-fn (fn grep-many-fn
                           ([patterns] (grep-many-fn patterns nil))
                           ([patterns dir]
                            (into {}
                                  (map vector patterns
                                       (parallel-fn patterns
                                                    (fn [pat]
                                                      (call-tool-fn "search"
                                                                    (cond-> {:pattern (str pat)}
                                                                      dir (assoc :path (str dir))))))))))
            edit-many-fn (fn [edits]
                           (mapv (fn [e]
                                   (check-cancel!)
                                   (call-tool-fn "edit_file" (if (map? e) e {})))
                                 edits))
            inspect-repo-fn (fn inspect-repo-fn
                              ([] (inspect-repo-fn (:cwd cfg)))
                              ([dir]
                               (let [d (str (or dir (:cwd cfg) "."))
                                     [st lg ls] (parallel-fn
                                                 [(fn [] (call-tool-fn "git_status" {:cwd d}))
                                                  (fn [] (call-tool-fn "git_log" {:cwd d :limit 5 :oneline true}))
                                                  (fn [] (call-tool-fn "list_files" {:path d :max_depth 2 :max_results 60}))])]
                                 {:git-status st :git-log lg :files ls})))
            graph-impact-fn (fn graph-impact-fn
                              ([sym] (graph-impact-fn sym (:cwd cfg)))
                              ([sym dir]
                               (let [d (str (or dir (:cwd cfg) "."))]
                                 (code-graph/query d {:graph_op "impact" :query (str sym)}))))
            affected-tests-fn (fn affected-tests-fn
                                ([] (affected-tests-fn (:cwd cfg)))
                                ([dir]
                                 (let [d (str (or dir (:cwd cfg) "."))
                                       report (graph-changes/analyze {:root d :mode :combined})]
                                   {:files (vec (:files report))
                                    :tests (vec (:tests report))
                                    :architecture (:architecture report)
                                    :coverage (:coverage report)})))
            read-with-callers-fn (fn read-with-callers-fn
                                   ([path sym] (read-with-callers-fn path sym (:cwd cfg)))
                                   ([path sym dir]
                                    (let [d (str (or dir (:cwd cfg) "."))
                                          [form callers]
                                          (parallel-fn
                                           [(fn [] (call-tool-fn "clj_edit" {:path (str path) :op "read_form" :symbol (str sym)}))
                                            (fn [] (code-graph/query d {:graph_op "callers" :query (str sym)}))])]
                                      {:path (str path) :symbol (str sym) :form form :callers callers})))
            run-ns-tests-fn (fn [ns-names]
                              (let [syms (mapv #(symbol (str %)) ns-names)
                                    out (java.io.StringWriter.)
                                    summary (binding [*out* out]
                                              (doseq [s syms] (require s :reload))
                                              (apply clj-test/run-tests syms))
                                    ok? (and (zero? (:fail summary 0)) (zero? (:error summary 0)))]
                                (swap! inner-calls conj {:tool/name "repl_eval"
                                                         :tool/args {:action "test" :namespaces (mapv str syms)}
                                                         :status (if ok? :ok :error)})
                                (assoc summary :status (if ok? :ok :error) :output (str out))))
            path->ns (fn [p]
                       (-> (str p)
                           (str/replace #"^test/" "")
                           (str/replace #"\.clj$" "")
                           (str/replace "/" ".")
                           (str/replace "_" "-")))
            lint-changed-fn (fn lint-changed-fn
                              ([] (lint-changed-fn (:cwd cfg)))
                              ([dir]
                               (let [d (str (or dir (:cwd cfg) "."))
                                     changed (->> (:files (graph-changes/analyze {:root d :mode :combined}))
                                                  (filter #(str/ends-with? (str %) ".clj"))
                                                  vec)]
                                 (if (empty? changed)
                                   {:status :ok :skipped? true :files []}
                                   (call-tool-fn "shell"
                                                 {:cwd d
                                                  :cmd (str "clj-kondo --lint " (str/join " " (map #(pr-str (str %)) changed)))
                                                  :timeout-ms 15000})))))
            verify-changed-fn (fn verify-changed-fn
                                ([] (verify-changed-fn (:cwd cfg)))
                                ([dir]
                                 (let [d (str (or dir (:cwd cfg) "."))
                                       analysis (affected-tests-fn d)
                                       changed (filterv #(str/ends-with? (str %) ".clj") (:files analysis))
                                       test-files (vec (:tests analysis))
                                       test-nss (mapv path->ns test-files)
                                       [lint-res test-res]
                                       (parallel-fn
                                        [(fn []
                                           (if (empty? changed)
                                             {:status :ok :skipped? true :files []}
                                             (call-tool-fn "shell"
                                                           {:cwd d
                                                            :cmd (str "clj-kondo --lint " (str/join " " (map #(pr-str (str %)) changed)))
                                                            :timeout-ms 15000})))
                                         (fn []
                                           (if (empty? test-nss)
                                             {:status :ok :skipped? true :tests []}
                                             (let [reqs (str/join " " (map #(str "(quote [" % "])") test-nss))
                                                   syms (str/join " " (map #(str "(quote " % ")") test-nss))]
                                               (call-tool-fn "shell"
                                                             {:cwd d
                                                              :cmd (str "bb -e '(require (quote [clojure.test :as t]) " reqs
                                                                        ") (let [r (t/run-tests " syms
                                                                        ")] (System/exit (+ (:fail r) (:error r))))'")
                                                              :timeout-ms 45000}))))])]
                                   {:changed changed
                                    :affected-tests test-files
                                    :architecture (:architecture analysis)
                                    :lint lint-res
                                    :tests test-res
                                    :ok? (and (= :ok (:status lint-res))
                                              (= :ok (:status test-res)))})))
            edit-and-verify-fn (fn edit-and-verify-fn
                                 ([edits] (edit-and-verify-fn edits (:cwd cfg)))
                                 ([edits dir]
                                  (let [d (str (or dir (:cwd cfg) "."))
                                        paths (->> edits (keep :path) distinct vec)
                                        snapshots (into {}
                                                        (keep (fn [p]
                                                                (let [f (java.io.File. (str p))]
                                                                  (when (.isFile f)
                                                                    [p (slurp f)]))))
                                                        paths)
                                        edit-results (edit-many-fn edits)
                                        verify (verify-changed-fn d)
                                        lint-failed? (= :error (get-in verify [:lint :status]))]
                                    (if lint-failed?
                                      (do
                                        (doseq [[p orig] snapshots]
                                          (spit (str p) orig))
                                        {:ok? false
                                         :rolled-back? true
                                         :restored-files (vec (keys snapshots))
                                         :edits edit-results
                                         :verify verify})
                                      {:ok? (boolean (:ok? verify))
                                       :rolled-back? false
                                       :edits edit-results
                                       :verify verify}))))
            ctx (sci/init
                 {:namespaces {'clojure.string static-str-ns
                               'str static-str-ns
                               'clojure.set static-set-ns
                               'set static-set-ns
                               'clojure.edn static-edn-ns
                               'edn static-edn-ns
                               'cheshire.core static-json-ns
                               'json static-json-ns
                               't (build-tools-ns call-tool-fn)}
                  :classes {:allow []}
                  :deny ['slurp 'spit 'load-file 'eval 'requiring-resolve 'resolve]
                  :bindings {'args (or args {})
                             'log log-fn
                             'phase phase-fn
                             'call-tool call-tool-fn
                             'call-tool! (fn
                                           ([tname] (tool-ok! (call-tool-fn tname {})))
                                           ([tname targs] (tool-ok! (call-tool-fn tname targs))))
                             'agent agent-fn
                             'make-agent make-agent-fn
                             'trajectory trajectory-fn
                             'parallel parallel-fn
                             'pipeline pipeline-fn
                             'read-many read-many-fn
                             'sh-many sh-many-fn
                             'grep-many grep-many-fn
                             'edit-many edit-many-fn
                             'inspect-repo inspect-repo-fn
                             'graph-impact graph-impact-fn
                             'affected-tests affected-tests-fn
                             'read-with-callers read-with-callers-fn
                             'run-ns-tests run-ns-tests-fn
                             'lint-changed lint-changed-fn
                             'verify-changed! verify-changed-fn
                             'edit-and-verify! edit-and-verify-fn}})
            healed-script (heal-invalid-string-escapes (str script))
            fut (future
                  (try
                    {:ok true :val (binding [*ns* (or (find-ns 'user) (create-ns 'user))]
                                     (sci/eval-string* ctx healed-script))}
                    (catch Throwable t
                      {:ok false :err (or (.getMessage t) (str (class t)))})))
            outcome (deref fut t-ms ::timeout)]
        (when (= ::timeout outcome)
          (reset! wf-cancelled? true)
          (future-cancel fut)
          (doseq [child-fut @futs]
            (try (future-cancel child-fut) (catch Exception e (recovered/report! :bb-agent.workflow/run-workflow! e)))))
        (when-not keep-sessions?
          (cleanup-child-sessions! @child-sids))
        (let [ms (- (System/currentTimeMillis) t0)]
          (cond
            (= ::timeout outcome)
            {:tool/name "run_workflow"
             :status :error
             :executed? true
             :ms ms
             :logs @logs
             :error/message (str "Workflow timed out after " t-ms "ms")}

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
              (cond-> {:tool/name "run_workflow"
                       :status :ok
                       :executed? true
                       :description (or description "workflow")
                       :ms ms
                       :tool-calls @tool-count
                       :agent-calls @agent-count
                       :workflow/inner-calls @inner-calls
                       :logs @logs
                       :output text}
                (not oversized?) (assoc :result compacted)
                offload-path (assoc :offload/path offload-path)))

            :else
            (let [raw-err (str (or (:err outcome) ""))
                  hint (when (re-find #"(?i)\b(?:slurp|spit|babashka\.fs|clojure\.java\.io)\b" raw-err)
                         " (Hint: run_workflow is sandboxed — use (t/read-file {:path ...}), (t/list-files ...), (t/write-file ...), or (t/list) to see available SDK fns.)")]
              {:tool/name "run_workflow"
               :status :error
               :executed? true
               :ms ms
               :tool-calls @tool-count
               :agent-calls @agent-count
               :logs @logs
               :error/message (str raw-err hint)})))))))
