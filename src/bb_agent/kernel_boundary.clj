(ns bb-agent.kernel-boundary
  "Architectural fitness check (2026-12-04 RSI spec, Mark80360/markbot2):
   parses `:require` edges from every `src/bb_agent/**/*.clj` `ns` form and
   reports any `kernel -> extension` dependency against explicit namespace
   boundary data. Pure data in / data out; report-only, exit 0."
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.io PushbackReader StringReader]))

(def default-boundary
  "Explicit kernel vs extension namespace classification data.
   Kernel = core runtime substrate (config, provider, session, policy,
   security, tools, compression, memory, core).
   Extension = transport/UI/automation/corpus lanes that sit on top."
  {:kernel-exact #{'bb-agent.atomic-io
                   'bb-agent.compression
                   'bb-agent.config
                   'bb-agent.core
                   'bb-agent.memory
                   'bb-agent.platform
                   'bb-agent.policy
                   'bb-agent.provider
                   'bb-agent.security
                   'bb-agent.session
                   'bb-agent.session-io
                   'bb-agent.tool.common
                   'bb-agent.tool.path
                   'bb-agent.tools
                   'bb-agent.usage
                   'bb-agent.version}
   :extension-prefixes ["bb-agent.telegram"
                        "bb-agent.web"
                        "bb-agent.rsi"
                        "bb-agent.goal"
                        "bb-agent.orchestrator"
                        "bb-agent.schedule"
                        "bb-agent.beads"
                        "bb-agent.mcp"
                        "bb-agent.knowledge"
                        "bb-agent.browser"
                        "bb-agent.archetypes"
                        "bb-agent.doctor"
                        "bb-agent.ui"]})

(defn classify-ns
  "Classify namespace symbol `ns-sym` as `:kernel`, `:extension`, or `:other`."
  ([ns-sym] (classify-ns ns-sym default-boundary))
  ([ns-sym {:keys [kernel-exact extension-prefixes]}]
   (let [s (str ns-sym)]
     (cond
       (contains? kernel-exact ns-sym) :kernel
       (some #(or (= s %) (str/starts-with? s (str % ".")) (str/starts-with? s (str % "-")))
             extension-prefixes) :extension
       :else :other))))

(defn- expand-libspec
  "Expand a Clojure `:require` libspec (symbol, vector, or prefix list) into a
   vector of required namespace symbols."
  [spec]
  (cond
    (symbol? spec) [spec]
    (and (sequential? spec) (symbol? (first spec)))
    (let [head (first spec)
          tail (rest spec)]
      (if (and (seq tail)
               (not (keyword? (first tail)))
               (every? #(or (symbol? %) (sequential? %)) tail))
        (mapv (fn [child]
                (let [leaf (if (sequential? child) (first child) child)]
                  (symbol (str head "." leaf))))
              tail)
        [head]))
    :else []))

(defn parse-ns-requires
  "Read the top-level `(ns ...)` form of a Clojure file without evaluating it.
   Returns `{:ns sym :requires [sym ...] :file path}` or nil if no `ns` form."
  [file-path]
  (let [p (str file-path)]
    (try
      (with-open [r (PushbackReader. (StringReader. (slurp p)))]
        (let [eof (Object.)]
          (loop []
            (let [form (read {:eof eof :read-cond :allow} r)]
              (cond
                (identical? form eof) nil
                (and (seq? form) (= 'ns (first form)) (symbol? (second form)))
                (let [ns-sym (second form)
                      req-clauses (->> (drop 2 form)
                                       (filter #(and (seq? %) (= :require (first %))))
                                       (mapcat rest))
                      reqs (->> req-clauses
                                (mapcat expand-libspec)
                                distinct
                                vec)]
                  {:ns ns-sym :requires reqs :file p})
                :else (recur))))))
      (catch Exception e (recovered/report! :bb-agent.kernel-boundary/parse-ns-requires e)))))

(defn audit
  "Walk `src/bb_agent/**/*.clj` under `root`, parse `:require` edges, and
   return `{:root :scanned :edges :violations}` flagging any `:kernel -> :extension`
   dependency."
  ([root] (audit root default-boundary))
  ([root boundary]
   (let [src-dir (fs/path (str root) "src" "bb_agent")
         files (if (fs/directory? src-dir)
                 (sort-by str (fs/glob src-dir "**.clj"))
                 [])
         parsed (vec (keep parse-ns-requires files))
         edges (for [{:keys [ns requires file]} parsed
                     req requires]
                 {:from ns :to req :file file})
         violations (->> edges
                         (filter (fn [{:keys [from to]}]
                                   (and (= :kernel (classify-ns from boundary))
                                        (= :extension (classify-ns to boundary)))))
                         (sort-by (juxt (comp str :from) (comp str :to)))
                         vec)]
     {:root (str root)
      :scanned (count parsed)
      :edges (count edges)
      :violations violations})))

(defn format-report
  "Render a `kernel-boundary/audit` map as a human-readable report."
  [{:keys [root scanned edges violations]}]
  (str/join
   "\n"
   (concat
    [(format "kernel-boundary: %s — scanned %d ns (%d require edge(s)), %d violation(s)"
             root scanned edges (count violations))]
    (map (fn [{:keys [from to file]}]
           (format "  VIOLATION %s -> %s (%s)" from to file))
         violations)
    ["  negative scope: inspects static (:require ...) forms in src/bb_agent/**/*.clj only (dynamic requiring-resolve calls are not traced). Report only — nothing was edited."])))

(defn -main
  "CLI entry point for `bb kernel-boundary [root]`. Report-only, exit 0."
  [args]
  (let [root (or (first args) ".")
        res (audit root)]
    (println (format-report res))
    0))
