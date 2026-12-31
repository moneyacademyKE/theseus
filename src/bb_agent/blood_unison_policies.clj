(ns bb-agent.blood-unison-policies
  "Warm persistent BloodUnison policy runner with content-addressed hash receipts
  and graceful Babashka fallback.

  Loads `resources/bloodunison/flow_orb.bu` and
  `resources/bloodunison/context_budget.bu` once per sticky session via
  `bb-agent.blood-unison-session` (`bloodunison repl --json`). Subsequent policy
  evaluations execute in a single NDJSON round-trip over the warm process, and
  fall back seamlessly to `bb-agent.flow-orb` / `bb-agent.context-budget` when
  the native binary is unavailable."
  (:require [bb-agent.blood-unison-session :as ses]
            [bb-agent.context-budget :as cb]
            [bb-agent.flow-orb :as orb]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.io File]))

(def flow-orb-module-rel "resources/bloodunison/flow_orb.bu")
(def context-budget-module-rel "resources/bloodunison/context_budget.bu")

(def ^:private loaded-sessions
  "Map of session-key -> {:hashes {...} :modules {...} :bin ...} for sessions
  that have already required both policy `.bu` modules."
  (atom {}))

(def ^:private load-lock (Object.))

(defn- bu-str
  "Encode `s` as a BloodUnison double-quoted string literal."
  [s]
  (json/generate-string (if (nil? s) "" (str s))))

(defn- kw->str
  "Normalize keyword/string/nil to a plain string."
  [x]
  (cond
    (nil? x) ""
    (keyword? x) (name x)
    :else (str x)))

(defn- resolve-module-path
  "Resolve a `.bu` resource path against `(:dir opts)` or the JVM working dir."
  [rel-path opts]
  (let [base (or (:dir opts) (System/getProperty "user.dir") ".")
        candidate (File. (str base) (str rel-path))
        fallback (File. (str (System/getProperty "user.dir") ".") (str rel-path))]
    (cond
      (.exists candidate) (.getCanonicalPath candidate)
      (.exists fallback) (.getCanonicalPath fallback)
      :else (.getPath candidate))))

(defn- session-opts [opts]
  (select-keys (or opts {}) [:dir :bin :timeout-ms :idle-ms]))

(defn- load-modules!
  "Require both `.bu` policy files into the sticky session and collect their
  content-addressed `:hash` receipts."
  [opts]
  (let [sopts (session-opts opts)
        k (ses/session-key sopts)
        flow-path (resolve-module-path flow-orb-module-rel sopts)
        cb-path (resolve-module-path context-budget-module-rel sopts)
        lines [(str "(require " (bu-str flow-path) ")")
               (str "(require " (bu-str cb-path) ")")
               ":hash flow-orb-tool-map"
               ":hash flow-orb-tool-phase"
               ":hash flow-orb-phase"
               ":hash flow-orb-row-glyph"
               ":hash flow-orb-reaction-glyph"
               ":hash cb-rot-score"
               ":hash cb-rot-band"
               ":hash cb-evaluate-budget"
               ":hash cb-rot-health"]
        res (ses/eval! lines sopts)]
    (if (and (:ok? res) (:all-ok? res) (= (count lines) (count (:results res))))
      (let [rs (:results res)
            h (fn [idx] (str (:hash (nth rs idx))))
            entry {:ok? true
                   :engine :bloodunison
                   :bin (:bin res)
                   :modules {:flow-orb
                             {:path flow-path
                              :defs {:flow-orb-tool-map (h 2)
                                     :flow-orb-tool-phase (h 3)
                                     :flow-orb-phase (h 4)
                                     :flow-orb-row-glyph (h 5)
                                     :flow-orb-reaction-glyph (h 6)}}
                             :context-budget
                             {:path cb-path
                              :defs {:cb-rot-score (h 7)
                                     :cb-rot-band (h 8)
                                     :cb-evaluate-budget (h 9)
                                     :cb-rot-health (h 10)}}}
                   :hashes {:flow-orb (h 4)
                            :context-budget (h 9)}}]
        (swap! loaded-sessions assoc k entry)
        entry)
      (do
        (swap! loaded-sessions dissoc k)
        {:ok? false
         :engine :babashka-fallback
         :error (or (:error res) :load-failed)
         :err (or (:err res)
                  (->> (:results res)
                       (remove :ok)
                       (map :error)
                       (remove str/blank?)
                       (str/join "; ")))
         :hashes {}}))))

(defn- ensure-loaded!
  "Ensure the sticky session for `opts` has both policy `.bu` modules loaded.
  Fast path: single atom lookup, no REPL round-trip."
  [opts]
  (let [sopts (session-opts opts)
        k (ses/session-key sopts)]
    (if-let [cached (get @loaded-sessions k)]
      cached
      (locking load-lock
        (or (get @loaded-sessions k)
            (load-modules! sopts))))))

(defn- eval-policy-line!
  "Evaluate one expression line in the warm policy session. Automatically
  reloads `.bu` modules once if the sticky session restarted."
  [expr opts]
  (let [sopts (session-opts opts)
        loaded (ensure-loaded! sopts)]
    (if-not (:ok? loaded)
      {:ok? false :error (:error loaded) :err (:err loaded)}
      (let [res (ses/eval! [expr] sopts)
            rec (first (:results res))]
        (cond
          (and (:ok? res) (:ok rec))
          {:ok? true :output (:output rec) :type (:type rec) :hash (:hash rec)}

          (or (:restarted? res)
              (and rec (str/includes? (str (:error rec)) "no definition found")))
          (let [reloaded (locking load-lock (load-modules! sopts))]
            (if-not (:ok? reloaded)
              {:ok? false :error (:error reloaded) :err (:err reloaded)}
              (let [res2 (ses/eval! [expr] sopts)
                    rec2 (first (:results res2))]
                (if (and (:ok? res2) (:ok rec2))
                  {:ok? true :output (:output rec2) :type (:type rec2) :hash (:hash rec2)}
                  {:ok? false :error :eval-failed :err (or (:error rec2) (:err res2))}))))

          :else
          {:ok? false :error (or (:error res) :eval-failed) :err (or (:error rec) (:err res))})))))

;; ---------------------------------------------------------------------------
;; Public lifecycle & content-addressed hash receipts
;; ---------------------------------------------------------------------------

(defn policy-hashes
  "Return content-addressed `:hash` receipts for both loaded BloodUnison policy
  modules (`flow_orb.bu` and `context_budget.bu`)."
  ([] (policy-hashes {}))
  ([opts]
   (ensure-loaded! opts)))

(defn close!
  "Close the warm BloodUnison policy session for `(:dir opts)` and clear its
  loaded-module cache. Idempotent."
  ([] (close! {}))
  ([opts]
   (let [sopts (session-opts opts)
         k (ses/session-key sopts)]
     (locking load-lock
       (swap! loaded-sessions dissoc k)
       (ses/stop! sopts)))))

(defn close-all!
  "Close all warm BloodUnison policy sessions and clear the module cache."
  []
  (locking load-lock
    (reset! loaded-sessions {})
    (ses/stop-all!)))

;; ---------------------------------------------------------------------------
;; Flow Orb policies (with graceful Babashka fallback)
;; ---------------------------------------------------------------------------

(defn- fallback-orb-phase
  [tool-name status tripped?]
  (let [s (kw->str status)
        t (if (nil? tool-name) "" (str tool-name))]
    (cond
      (or (true? tripped?)
          (= s "tripped")
          (= s "failed")
          (= s "settled-fail")) :tripped
      (= s "idle") :idle
      (= s "listening") :listening
      (str/blank? t) :idle
      :else (or (orb/phase-of t) :working))))

(defn tool-phase
  "Map `tool-name` to its canonical orb phase keyword (or nil if unmapped) via
  warm BloodUnison `flow_orb.bu`, falling back to `bb-agent.flow-orb/phase-of`."
  ([tool-name] (tool-phase tool-name {}))
  ([tool-name opts]
   (let [expr (str "(flow-orb-tool-phase " (bu-str tool-name) ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (let [out (str (:output res))]
         (when-not (str/blank? out)
           (keyword out)))
       (orb/phase-of tool-name)))))

(defn orb-phase
  "Derive effective orb phase keyword from `tool-name`, `status`, and optional
  `(:tripped? opts)` via warm BloodUnison `flow_orb.bu`, falling back to
  `bb-agent.flow-orb` when `bloodunison` is unavailable."
  ([tool-name] (orb-phase tool-name :running {}))
  ([tool-name status] (orb-phase tool-name status {}))
  ([tool-name status opts]
   (let [tripped? (boolean (:tripped? opts))
         expr (str "(flow-orb-phase "
                   (bu-str tool-name) " "
                   (bu-str (kw->str status)) " "
                   (if tripped? 1 0) ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (keyword (str (:output res)))
       (fallback-orb-phase tool-name status tripped?)))))

(defn row-glyph
  "Return the card row glyph for `tool-name` and `status` via warm BloodUnison
  `flow_orb.bu`, falling back to `bb-agent.flow-orb/row-glyph`."
  ([tool-name status] (row-glyph tool-name status {}))
  ([tool-name status opts]
   (let [expr (str "(flow-orb-row-glyph "
                   (bu-str tool-name) " "
                   (bu-str (kw->str status)) ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (str (:output res))
       (orb/row-glyph tool-name status)))))

(defn reaction-glyph
  "Return the coarse reaction glyph (or nil) for `tool-name` and `status` via
  warm BloodUnison `flow_orb.bu`, falling back to `bb-agent.flow-orb/reaction-glyph`."
  ([tool-name status] (reaction-glyph tool-name status {}))
  ([tool-name status opts]
   (let [expr (str "(flow-orb-reaction-glyph "
                   (bu-str tool-name) " "
                   (bu-str (kw->str status)) ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (let [out (str (:output res))]
         (when-not (str/blank? out) out))
       (orb/reaction-glyph tool-name status)))))

;; ---------------------------------------------------------------------------
;; Context Budget policies (with graceful Babashka fallback)
;; ---------------------------------------------------------------------------

(defn- band->status [band]
  (case band
    :healthy :ok
    :warning :warn
    :critical))

(defn- slot-tokens
  "Extract integer token count for one slot: uses integer directly when
  `:precounted?` is true and value is a number, otherwise `cb/estimate-tokens`."
  [slot-map k precounted?]
  (let [v (get slot-map k)]
    (if (and precounted? (number? v))
      (long (max 0 (long v)))
      (long (cb/estimate-tokens v)))))

(defn- fallback-evaluate-budget
  [slot-map {:keys [window-tokens turns precounted?]
             :or {window-tokens 200000 turns 0 precounted? false}}]
  (let [cap (long (max 1 (long window-tokens)))
        counts (into {} (for [k cb/canonical-slots]
                          [k (slot-tokens slot-map k precounted?)]))
        prefix-tok (reduce + 0 (map counts cb/static-prefix-slots))
        total-tok (reduce + 0 (vals counts))
        dynamic-tok (- total-tok prefix-tok)
        remaining-tok (max 0 (- cap total-tok))
        util (/ (double total-tok) cap)
        rot (cb/rot-health-score {:total-tokens total-tok
                                  :window-tokens cap
                                  :turns (long turns)})]
    {:engine :babashka-fallback
     :total-tokens total-tok
     :prefix-tokens prefix-tok
     :dynamic-tokens dynamic-tok
     :window-tokens cap
     :remaining-tokens remaining-tok
     :utilization util
     :utilization-ppm (long (quot (* total-tok 1000000) cap))
     :score (:score rot)
     :band (:band rot)
     :status (band->status (:band rot))}))

(defn evaluate-budget
  "Evaluate the 7-slot context budget, remaining capacity, utilization, and rot
  health via warm BloodUnison `context_budget.bu`, falling back to
  `bb-agent.context-budget` when `bloodunison` is unavailable."
  ([slot-map] (evaluate-budget slot-map {}))
  ([slot-map opts]
   (let [opts (or opts {})
         window-tokens (long (max 1 (long (or (:window-tokens opts) 200000))))
         turns (long (or (:turns opts) 0))
         precounted? (boolean (:precounted? opts))
         sys-t (slot-tokens slot-map :system precounted?)
         rules-t (slot-tokens slot-map :rules precounted?)
         tools-t (slot-tokens slot-map :tools precounted?)
         repo-t (slot-tokens slot-map :repo-map precounted?)
         mem-t (slot-tokens slot-map :memory precounted?)
         hist-t (slot-tokens slot-map :history precounted?)
         scratch-t (slot-tokens slot-map :scratchpad precounted?)
         expr (str "(cb-evaluate-budget "
                   sys-t " " rules-t " " tools-t " " repo-t " "
                   mem-t " " hist-t " " scratch-t " "
                   window-tokens " " turns ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (let [parsed (json/parse-string (str (:output res)) true)
             total-tok (long (:total_tokens parsed))
             cap (long (:window_tokens parsed))]
         {:engine :bloodunison
          :total-tokens total-tok
          :prefix-tokens (long (:prefix_tokens parsed))
          :dynamic-tokens (long (:dynamic_tokens parsed))
          :window-tokens cap
          :remaining-tokens (long (:remaining_tokens parsed))
          :utilization (/ (double total-tok) cap)
          :utilization-ppm (long (:utilization_ppm parsed))
          :score (long (:score parsed))
          :band (keyword (:band parsed))
          :status (keyword (:status parsed))})
       (fallback-evaluate-budget slot-map opts)))))

(defn- fallback-budget-status
  [{:keys [total-tokens window-tokens turns]
    :or {total-tokens 0 window-tokens 200000 turns 0}}]
  (let [tt (long (max 0 (long total-tokens)))
        cap (long (max 1 (long window-tokens)))
        rot (cb/rot-health-score {:total-tokens tt
                                  :window-tokens cap
                                  :turns (long turns)})]
    {:engine :babashka-fallback
     :score (:score rot)
     :band (:band rot)
     :status (band->status (:band rot))
     :utilization (:utilization rot)
     :utilization-ppm (long (quot (* tt 1000000) cap))
     :remaining-tokens (max 0 (- cap tt))}))

(defn budget-status
  "Evaluate rot health score, band (`:healthy`/`:warning`/`:critical`), status
  (`:ok`/`:warn`/`:critical`), utilization, and remaining tokens via warm
  BloodUnison `context_budget.bu`, falling back to `bb-agent.context-budget`."
  ([metrics] (budget-status metrics {}))
  ([metrics opts]
   (let [tt (long (max 0 (long (or (:total-tokens metrics) 0))))
         cap (long (max 1 (long (or (:window-tokens metrics) 200000))))
         turns (long (or (:turns metrics) 0))
         expr (str "(cb-rot-health " tt " " cap " " turns ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (let [parsed (json/parse-string (str (:output res)) true)]
         {:engine :bloodunison
          :score (long (:score parsed))
          :band (keyword (:band parsed))
          :status (keyword (:status parsed))
          :utilization (/ (double tt) cap)
          :utilization-ppm (long (:utilization_ppm parsed))
          :remaining-tokens (long (:remaining_tokens parsed))})
       (fallback-budget-status metrics)))))
