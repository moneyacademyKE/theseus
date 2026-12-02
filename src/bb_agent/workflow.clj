(ns bb-agent.workflow
  "Native Babashka Code Mode + dynamic multi-agent workflow engine (`run_workflow`).

  Evaluates a short Clojure script inside an isolated, zero-interop SCI sandbox
  with six orchestration primitives:

    - (call-tool name args)   : invoke any Theseus tool via tool/handle-tool-request
    - (agent prompt opts)     : run an isolated child turn via core/run-turn!
    - (parallel items f opts) : bounded concurrent fan-out in item order (fail-fast)
    - (pipeline items f)      : sequential staged execution in item order
    - (phase name)            : mark a named phase & emit :workflow/phase
    - (log & xs)              : append to workflow logs & emit :workflow/log

  Security by construction: SCI runs with `:classes {:allow []}` and denies raw
  file/process/exit fns (`slurp`, `spit`, `load-file`, `eval`), so every side
  effect must cross `call-tool` (enforcing secrets, taint, and approval gates)."
  (:require [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.set :as cset]
            [clojure.string :as str]
            [sci.core :as sci])
  (:import (java.util.concurrent Semaphore)))

(def ^:private default-timeout-ms 120000)
(def ^:private max-timeout-ms 600000)
(def ^:private default-max-tool-calls 64)
(def ^:private default-max-agents 12)
(def ^:private default-max-concurrency 4)
(def ^:private max-concurrency-cap 8)
(def ^:private max-output-chars 16384)

(defn- safe-emit [cfg ev]
  (when-let [emit (:status/emit cfg)]
    (try (emit ev) (catch Exception _ nil))))

(defn- bound-timeout [v]
  (min max-timeout-ms (max 50 (long (or v default-timeout-ms)))))

(defn- parse-agent-output [raw fmt]
  (let [s (str/trim (str (or raw "")))
        ;; Strip optional markdown code fences before parsing JSON/EDN
        clean (if-let [[_ inner] (re-matches #"(?s)^```[A-Za-z0-9_-]*\s*\n(.*?)\n```$" s)]
                (str/trim inner)
                s)]
    (case fmt
      (:json "json") (json/parse-string clean true)
      (:edn "edn") (edn/read-string clean)
      raw)))

(defn- default-run-agent [cfg prompt {:keys [role model max-rounds]}]
  (let [run-turn! (requiring-resolve 'bb-agent.core/run-turn!)
        sid (str (or (:session/id cfg) "workflow") "-wf-" (subs (str (java.util.UUID/randomUUID)) 0 8))
        child-cfg (cond-> (assoc cfg
                                 :session/id sid
                                 :session/shared? true
                                 :stream/enabled? false
                                 :workflow/depth (inc (long (or (:workflow/depth cfg) 0)))
                                 :max-tool-rounds (min 16 (max 1 (long (or max-rounds 8)))))
                    model (assoc :model model))
        full-prompt (if (and (string? role) (not (str/blank? role)))
                      (str "[Role: " role "]\n" prompt)
                      (str prompt))
        turn (run-turn! child-cfg full-prompt)]
    (or (:assistant/final turn) "")))

(defn- make-parallel-fn [futs-atom]
  (fn parallel
    ([items f] (parallel items f {}))
    ([items f {:keys [max-concurrency]}]
     (let [xs (vec items)]
       (if (empty? xs)
         []
         (let [workers (min max-concurrency-cap
                            (max 1 (long (or max-concurrency default-max-concurrency)))
                            (count xs))
               sem (Semaphore. (int workers))
               futs (mapv (fn [item]
                            (future
                              (.acquire sem)
                              (try (f item)
                                   (finally (.release sem)))))
                          xs)]
           (swap! futs-atom into futs)
           (try
             (mapv deref futs)
             (catch Throwable t
               (doseq [fut futs] (future-cancel fut))
               (throw (or (.getCause t) t))))))))))

(defn- bound-result-str [x]
  (let [s (pr-str x)]
    (if (> (count s) max-output-chars)
      (str (subs s 0 max-output-chars) "… [truncated " (- (count s) max-output-chars) " chars]")
      s)))

(defn run-workflow!
  "Execute a sandboxed Babashka/SCI workflow script with Code Mode + multi-agent
   primitives. Returns {:tool/name \"run_workflow\" :status :ok/:error ...}."
  [{:keys [script args description timeout-ms timeout_ms]} cfg]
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
            agent-count (atom 0)
            logs (atom [])
            cur-phase (atom nil)
            pools (atom [])
            call-tool-impl (or (:workflow/call-tool cfg)
                               (fn [tname targs]
                                 (let [handle! (requiring-resolve 'bb-agent.tool/handle-tool-request)]
                                   (handle! {:tool/name (str tname)
                                             :tool/args (or targs {})}
                                            (assoc cfg :workflow/depth (inc (long (or (:workflow/depth cfg) 0))))))))
            run-agent-impl (or (:workflow/run-agent cfg)
                               #(default-run-agent cfg %1 %2))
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
                            (let [nm (str tname)]
                              (when (= "run_workflow" nm)
                                (throw (ex-info "Nested recursive run_workflow calls are not allowed." {:tool nm})))
                              (when (> (swap! tool-count inc) max-tools)
                                (throw (ex-info (str "Workflow exceeded max-tool-calls (" max-tools ")") {:limit max-tools})))
                              (call-tool-impl nm (if (map? targs) targs {})))))
            agent-fn (fn agent-fn
                       ([prompt] (agent-fn prompt {}))
                       ([prompt opts]
                        (when (> (swap! agent-count inc) max-agents)
                          (throw (ex-info (str "Workflow exceeded max-agents (" max-agents ")") {:limit max-agents})))
                        (let [raw (run-agent-impl (str prompt) (or opts {}))]
                          (parse-agent-output raw (:format opts)))))
            parallel-fn (make-parallel-fn pools)
            pipeline-fn (fn [items f] (mapv f items))
            ctx (sci/init
                 {:namespaces {'clojure.string {'trim str/trim
                                                'lower-case str/lower-case
                                                'upper-case str/upper-case
                                                'split str/split
                                                'split-lines str/split-lines
                                                'join str/join
                                                'replace str/replace
                                                'includes? str/includes?
                                                'starts-with? str/starts-with?
                                                'ends-with? str/ends-with?
                                                'blank? str/blank?}
                               'clojure.set {'union cset/union
                                             'intersection cset/intersection
                                             'difference cset/difference}
                               'clojure.edn {'read-string edn/read-string}
                               'cheshire.core {'parse-string json/parse-string
                                               'generate-string json/generate-string}}
                  :classes {:allow []}
                  :deny ['slurp 'spit 'load-file 'eval 'requiring-resolve 'resolve]
                  :bindings {'args (or args {})
                             'log log-fn
                             'phase phase-fn
                             'call-tool call-tool-fn
                             'agent agent-fn
                             'parallel parallel-fn
                             'pipeline pipeline-fn}})
            fut (future
                  (try
                    {:ok true :val (sci/eval-string* ctx (str script))}
                    (catch Throwable t
                      {:ok false :err (or (.getMessage t) (str (class t)))})))
            outcome (deref fut t-ms ::timeout)]
        (when (= ::timeout outcome)
          (future-cancel fut)
          (doseq [child-fut @pools]
            (try (future-cancel child-fut) (catch Exception _ nil))))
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
            {:tool/name "run_workflow"
             :status :ok
             :executed? true
             :description (or description "workflow")
             :ms ms
             :tool-calls @tool-count
             :agent-calls @agent-count
             :logs @logs
             :result (:val outcome)
             :output (bound-result-str (:val outcome))}

            :else
            {:tool/name "run_workflow"
             :status :error
             :executed? true
             :ms ms
             :tool-calls @tool-count
             :agent-calls @agent-count
             :logs @logs
             :error/message (:err outcome)}))))))
