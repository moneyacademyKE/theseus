(ns bb-agent.blood-unison-guards
  "Warm persistent BloodUnison guardrail policy runner with content-addressed
  hash receipts and graceful Babashka fallback.

  Loads `resources/bloodunison/doom_loop.bu` and
  `resources/bloodunison/tool_repeat.bu` once per sticky session via
  `bb-agent.blood-unison-session` (`bloodunison repl --json`). Subsequent
  guardrail decisions execute in a single NDJSON round-trip over the warm
  process, and fall back seamlessly to `bb-agent.doom-loop` /
  `bb-agent.tool-repeat` when the native binary is unavailable."
  (:require [bb-agent.action-receipts :as receipts]
            [bb-agent.blood-unison-session :as ses]
            [bb-agent.doom-loop :as dl]
            [bb-agent.tool-repeat :as tr]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.io File]))

(def doom-loop-module-rel "resources/bloodunison/doom_loop.bu")
(def tool-repeat-module-rel "resources/bloodunison/tool_repeat.bu")

(def ^:private loaded-sessions
  "Map of session-key -> {:hashes {...} :modules {...} :bin ...} for sessions
  that have already required both guardrail `.bu` modules."
  (atom {}))

(def ^:private load-lock (Object.))

(defn- bu-str
  "Encode `s` as a BloodUnison double-quoted string literal."
  [s]
  (json/generate-string (if (nil? s) "" (str s))))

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
  "Require both guardrail `.bu` files into the sticky session and collect their
  content-addressed `:hash` receipts."
  [opts]
  (let [sopts (session-opts opts)
        k (ses/session-key sopts)
        dl-path (resolve-module-path doom-loop-module-rel sopts)
        tr-path (resolve-module-path tool-repeat-module-rel sopts)
        lines [(str "(require " (bu-str dl-path) ")")
               (str "(require " (bu-str tr-path) ")")
               ":hash dl-read-only?"
               ":hash dl-inert-rejection?"
               ":hash dl-classify-inert"
               ":hash dl-decide"
               ":hash tr-repetitive-error?"
               ":hash tr-cycle-2-detected?"
               ":hash tr-prune-step"
               ":hash tr-decide"]
        res (ses/eval! lines sopts)]
    (if (and (:ok? res) (:all-ok? res) (= (count lines) (count (:results res))))
      (let [rs (:results res)
            h (fn [idx] (str (:hash (nth rs idx))))
            entry {:ok? true
                   :engine :bloodunison
                   :bin (:bin res)
                   :modules {:doom-loop
                             {:path dl-path
                              :defs {:dl-read-only? (h 2)
                                     :dl-inert-rejection? (h 3)
                                     :dl-classify-inert (h 4)
                                     :dl-decide (h 5)}}
                             :tool-repeat
                             {:path tr-path
                              :defs {:tr-repetitive-error? (h 6)
                                     :tr-cycle-2-detected? (h 7)
                                     :tr-prune-step (h 8)
                                     :tr-decide (h 9)}}}
                   :hashes {:doom-loop (h 5)
                            :tool-repeat (h 9)}}]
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
  "Ensure the sticky session for `opts` has both guardrail `.bu` modules loaded.
  Fast path: single atom lookup, no REPL round-trip."
  [opts]
  (let [sopts (session-opts opts)
        k (ses/session-key sopts)]
    (if-let [cached (get @loaded-sessions k)]
      cached
      (locking load-lock
        (or (get @loaded-sessions k)
            (load-modules! sopts))))))

(defn- eval-guard-lines!
  "Evaluate `exprs` in one warm NDJSON batch. Automatically reloads `.bu`
  modules once if the sticky session restarted."
  [exprs opts]
  (let [sopts (session-opts opts)
        loaded (ensure-loaded! sopts)]
    (if-not (:ok? loaded)
      {:ok? false :error (:error loaded) :err (:err loaded)}
      (let [res (ses/eval! exprs sopts)
            rs (:results res)]
        (cond
          (and (:ok? res) (:all-ok? res) (= (count exprs) (count rs)))
          {:ok? true :results rs}

          (or (:restarted? res)
              (some #(str/includes? (str (:error %)) "no definition found") rs))
          (let [reloaded (locking load-lock (load-modules! sopts))]
            (if-not (:ok? reloaded)
              {:ok? false :error (:error reloaded) :err (:err reloaded)}
              (let [res2 (ses/eval! exprs sopts)
                    rs2 (:results res2)]
                (if (and (:ok? res2) (:all-ok? res2) (= (count exprs) (count rs2)))
                  {:ok? true :results rs2}
                  {:ok? false :error :eval-failed
                   :err (or (:err res2) (:error (first (remove :ok rs2))))}))))

          :else
          {:ok? false
           :error (or (:error res) :eval-failed)
           :err (or (:err res) (:error (first (remove :ok rs))))})))))

(defn- eval-guard-line! [expr opts]
  (let [res (eval-guard-lines! [expr] opts)]
    (if (:ok? res)
      (let [rec (first (:results res))]
        {:ok? true :output (:output rec) :type (:type rec) :hash (:hash rec)})
      res)))

;; ---------------------------------------------------------------------------
;; Public lifecycle & content-addressed hash receipts
;; ---------------------------------------------------------------------------

(defn policy-hashes
  "Return content-addressed `:hash` receipts for both loaded BloodUnison
  guardrail modules (`doom_loop.bu` and `tool_repeat.bu`)."
  ([] (policy-hashes {}))
  ([opts]
   (ensure-loaded! opts)))

(defn close!
  "Close the warm BloodUnison guardrail session for `(:dir opts)` and clear its
  loaded-module cache. Idempotent."
  ([] (close! {}))
  ([opts]
   (let [sopts (session-opts opts)
         k (ses/session-key sopts)]
     (locking load-lock
       (swap! loaded-sessions dissoc k)
       (ses/stop! sopts)))))

(defn close-all!
  "Close all warm BloodUnison guardrail sessions and clear the module cache."
  []
  (locking load-lock
    (reset! loaded-sessions {})
    (ses/stop-all!)))

;; ---------------------------------------------------------------------------
;; Doom-loop guardrails (with graceful Babashka fallback)
;; ---------------------------------------------------------------------------

(defn- failed-result? [r]
  (or (= :error (:status r))
      (and (integer? (:exit/code r)) (not (zero? (:exit/code r))))))

(defn- result-error-text [r]
  (str/trim (str (or (:error/message r) "") " " (or (:stderr r) "") " " (or (:stdout r) ""))))

(defn- result-failure-key [r]
  (let [tname (or (:tool/name r) "tool")
        txt (result-error-text r)]
    (receipts/failure-key (keyword tname) txt)))

(defn- fallback-classify-failure [r]
  (let [tname (str (or (:tool/name r) ""))
        inert? (boolean (dl/inert-rejection? r))
        read-only? (contains? dl/read-only-tools tname)
        obs (when inert?
              (dl/observe-results (dl/new-tracker) [(assoc r :status :error)]))
        cls (when inert?
              (let [fkey (str (:failure-key obs))
                    idx (str/last-index-of fkey ":inert:")]
                (if idx
                  (keyword (subs fkey (+ idx 7)))
                  :inert)))]
    {:engine :babashka-fallback
     :inert? inert?
     :class cls
     :read-only? read-only?
     :repair (when inert? (get dl/inert-repair cls (:eval dl/inert-repair)))}))

(defn classify-failure
  "Classify a tool result map for pre-execution inertness, failure class, and
  read-only status via warm BloodUnison `doom_loop.bu`, falling back to
  `bb-agent.doom-loop` when `bloodunison` is unavailable."
  ([result] (classify-failure result {}))
  ([result opts]
   (let [r (or result {})
         tname (str (or (:tool/name r) ""))
         has-exit (if (integer? (:exit/code r)) 1 0)
         exec-false (if (false? (:executed? r)) 1 0)
         has-tc (if (integer? (:tool-calls r)) 1 0)
         tc (if (integer? (:tool-calls r)) (long (:tool-calls r)) 0)
         err-msg (str (or (:error/message r) ""))
         stderr (str (or (:stderr r) ""))
         exprs [(str "(dl-inert-rejection? " has-exit " " exec-false " " has-tc " " tc ")")
                (str "(dl-classify-inert " (bu-str err-msg) " " (bu-str stderr) ")")
                (str "(dl-read-only? " (bu-str tname) ")")]
         res (eval-guard-lines! exprs opts)]
     (if (:ok? res)
       (let [[r-inert r-cls r-ro] (:results res)
             inert? (= "1" (str/trim (str (:output r-inert))))
             cls-str (str (:output r-cls))
             cls (when inert? (keyword cls-str))
             read-only? (= "1" (str/trim (str (:output r-ro))))
             repair (when inert?
                      (let [rep (eval-guard-line!
                                 (str "(dl-inert-repair " (bu-str cls-str) ")")
                                 opts)]
                        (if (:ok? rep)
                          (str (:output rep))
                          (get dl/inert-repair cls (:eval dl/inert-repair)))))]
         {:engine :bloodunison
          :inert? inert?
          :class cls
          :read-only? read-only?
          :repair repair})
       (fallback-classify-failure r)))))

(defn- all-read-only-bu
  "Check via warm BloodUnison whether every result's tool is read-only.
  Returns `{:ok? true :all-read-only? bool}` or `{:ok? false}`."
  [results opts]
  (if (empty? results)
    {:ok? true :all-read-only? false}
    (let [tlist (vec (distinct (map #(str (:tool/name %)) results)))
          exprs (mapv #(str "(dl-read-only? " (bu-str %) ")") tlist)
          res (eval-guard-lines! exprs opts)]
      (if (:ok? res)
        {:ok? true
         :all-read-only? (every? #(= "1" (str/trim (str (:output %)))) (:results res))}
        {:ok? false}))))

(defn doom-loop-decision
  "Evaluate one round's `tool-results` against `tracker` via warm BloodUnison
  `doom_loop.bu`, returning the exact `bb-agent.doom-loop/observe-results`
  contract plus `:engine` (`:bloodunison` or `:babashka-fallback`)."
  ([tracker tool-results] (doom-loop-decision tracker tool-results {}))
  ([tracker tool-results opts]
   (let [t (or tracker (dl/new-tracker))
         results (or tool-results [])
         failed (filter failed-result? results)
         has-last-key (if (some? (:last-key t)) 1 0)
         last-key (str (or (:last-key t) ""))
         prev-streak (long (or (:streak t) 0))
         nudge-at (long (or (:nudge-at t) dl/default-nudge-at))
         trip-at (long (or (:trip-at t) dl/default-trip-at))
         inert-nudge-at (long (or (:inert-nudge-at t) dl/default-inert-nudge-at))
         inert-trip-at (long (or (:inert-trip-at t) dl/default-inert-trip-at))]
     (if (empty? failed)
       (let [ro (all-read-only-bu results opts)]
         (if-not (:ok? ro)
           (assoc (dl/observe-results t results) :engine :babashka-fallback)
           (let [all-ro (if (:all-read-only? ro) 1 0)
                 expr (str "(dl-decide "
                           has-last-key " " (bu-str last-key) " " prev-streak " "
                           nudge-at " " trip-at " " inert-nudge-at " " inert-trip-at " "
                           0 " " all-ro " \"\" 0 0 0 0 \"\" \"\" \"\")")
                 res (eval-guard-line! expr opts)]
             (if (:ok? res)
               (let [p (json/parse-string (str (:output res)) true)
                     next-key (when (= 1 (long (:next_has_key p))) (:next_key p))
                     t* (assoc t
                               :last-key next-key
                               :streak (long (:next_streak p)))]
                 {:engine :bloodunison
                  :verdict (keyword (:verdict p))
                  :tracker t*})
               (assoc (dl/observe-results t results) :engine :babashka-fallback)))))
       (let [r (last failed)
             tname (str (or (:tool/name r) "tool"))
             has-exit (if (integer? (:exit/code r)) 1 0)
             exec-false (if (false? (:executed? r)) 1 0)
             has-tc (if (integer? (:tool-calls r)) 1 0)
             tc (if (integer? (:tool-calls r)) (long (:tool-calls r)) 0)
             err-msg (str (or (:error/message r) ""))
             stderr (str (or (:stderr r) ""))
             fkey (result-failure-key r)
             expr (str "(dl-decide "
                       has-last-key " " (bu-str last-key) " " prev-streak " "
                       nudge-at " " trip-at " " inert-nudge-at " " inert-trip-at " "
                       1 " 0 " (bu-str tname) " "
                       has-exit " " exec-false " " has-tc " " tc " "
                       (bu-str err-msg) " " (bu-str stderr) " " (bu-str fkey) ")")
             res (eval-guard-line! expr opts)]
         (if (:ok? res)
           (let [p (json/parse-string (str (:output res)) true)
                 verdict (keyword (:verdict p))
                 inert? (= 1 (long (:inert p)))
                 streak (long (:streak p))
                 eff-key (str (:failure_key p))
                 t* (assoc t :last-key eff-key :streak streak)
                 base {:engine :bloodunison
                       :verdict verdict
                       :tracker t*
                       :failure-key eff-key
                       :streak streak
                       :inert? inert?}]
             (case verdict
               :trip (assoc base :message (str (:message p)))
               :nudge (assoc base :nudge (str (:nudge p)))
               base))
           (assoc (dl/observe-results t results) :engine :babashka-fallback)))))))

;; ---------------------------------------------------------------------------
;; Tool-repeat & cycle guardrails (with graceful Babashka fallback)
;; ---------------------------------------------------------------------------

(defn default-repeat-state
  "Pure map equivalent of `bb-agent.tool-repeat/create-tracker`."
  ([] (default-repeat-state tr/repeat-nudge-at))
  ([threshold]
   {:last nil
    :consecutive 0
    :nudged? false
    :threshold (long threshold)
    :history []
    :cycle-nudged? false
    :cycle-repeats tr/cycle-nudge-at}))

(defn- fallback-repeat-decision [state-or-atom tool-name args]
  (if (instance? clojure.lang.IAtom state-or-atom)
    (assoc (tr/observe! state-or-atom tool-name args)
           :engine :babashka-fallback
           :state @state-or-atom)
    (let [a (atom (merge (default-repeat-state) state-or-atom))
          out (tr/observe! a tool-name args)]
      (assoc out
             :engine :babashka-fallback
             :state @a))))

(defn repeat-decision
  "Evaluate a tool call `(tool-name, args)` against a repeat tracker state map
  or `tool-repeat/create-tracker` atom via warm BloodUnison `tool_repeat.bu`,
  matching `bb-agent.tool-repeat/observe!` plus `:engine` and `:state`.

  When `state-or-atom` is an atom, it is updated in place to the next state."
  ([state-or-atom tool-name args] (repeat-decision state-or-atom tool-name args {}))
  ([state-or-atom tool-name args opts]
   (let [atom? (instance? clojure.lang.IAtom state-or-atom)
         state (merge (default-repeat-state)
                      (if atom? @state-or-atom state-or-atom))
         sig (tr/signature tool-name args)
         has-last (if (some? (:last state)) 1 0)
         last-sig (str (or (:last state) ""))
         consecutive (long (or (:consecutive state) 0))
         nudged (if (:nudged? state) 1 0)
         threshold (long (or (:threshold state) tr/repeat-nudge-at))
         cycle-nudged (if (:cycle-nudged? state) 1 0)
         cycle-repeats (long (or (:cycle-repeats state) tr/cycle-nudge-at))
         hist-json (json/generate-string (vec (or (:history state) [])))
         expr (str "(tr-decide "
                   has-last " " (bu-str last-sig) " "
                   consecutive " " nudged " " threshold " "
                   cycle-nudged " " cycle-repeats " "
                   (bu-str hist-json) " "
                   (bu-str tool-name) " " (bu-str sig) ")")
         res (eval-guard-line! expr opts)]
     (if (:ok? res)
       (let [p (json/parse-string (str (:output res)) true)
             verdict (keyword (:verdict p))
             pattern-str (str (:pattern p))
             nudge-str (str (:nudge p))
             next-state (assoc state
                               :last (:next_last p)
                               :consecutive (long (:next_consecutive p))
                               :nudged? (= 1 (long (:next_nudged p)))
                               :cycle-nudged? (= 1 (long (:next_cycle_nudged p)))
                               :history (vec (:next_history p)))]
         (when atom?
           (clojure.core/reset! state-or-atom next-state))
         (cond-> {:engine :bloodunison
                  :verdict verdict
                  :count (long (:count p))
                  :state next-state}
           (not (str/blank? pattern-str)) (assoc :pattern (keyword pattern-str))
           (not (str/blank? nudge-str)) (assoc :nudge nudge-str)))
       (fallback-repeat-decision state-or-atom tool-name args)))))

(defn repetitive-tool-error?
  "True when provider error message `msg` indicates a server-side repetitive
  tool-call guardrail, evaluated via warm BloodUnison `tool_repeat.bu` with
  fallback to `bb-agent.tool-repeat/repetitive-tool-error?`."
  ([msg] (repetitive-tool-error? msg {}))
  ([msg opts]
   (if-not (string? msg)
     false
     (let [expr (str "(tr-repetitive-error? " (bu-str msg) ")")
           res (eval-guard-line! expr opts)]
       (if (:ok? res)
         (= "1" (str/trim (str (:output res))))
         (tr/repetitive-tool-error? msg))))))

(defn- pure-tool-use-signature [msg]
  (when (and (= :assistant (:role msg))
             (seq (:tool/requests msg))
             (str/blank? (str (or (:content msg) ""))))
    (str/join "\n" (map #(tr/signature (:tool/name %) (:tool/args %))
                        (:tool/requests msg)))))

(defn- tool-result-message? [msg]
  (or (= :tool (:role msg))
      (boolean (seq (:tool/results msg)))))

(defn prune-repetitive-tool-calls
  "Collapse consecutive identical pure-tool rounds via warm BloodUnison
  `tr-prune-step`, falling back to `bb-agent.tool-repeat/prune-repetitive-tool-calls`."
  ([messages] (prune-repetitive-tool-calls messages {}))
  ([messages opts]
   (if-not (:ok? (ensure-loaded! opts))
     (assoc (tr/prune-repetitive-tool-calls messages) :engine :babashka-fallback)
     (let [msgs (vec messages)
           n (count msgs)]
       (loop [i 0
              last-sig nil
              out []
              removed 0]
         (if (>= i n)
           {:engine :bloodunison :messages out :removed removed}
           (let [m (nth msgs i)
                 sig (pure-tool-use-signature m)
                 has-sig (if (some? sig) 1 0)
                 has-last (if (some? last-sig) 1 0)
                 is-res (if (tool-result-message? m) 1 0)
                 next-is-res (if (and (< (inc i) n)
                                      (tool-result-message? (nth msgs (inc i))))
                               1 0)
                 expr (str "(tr-prune-step "
                           has-sig " " (bu-str sig) " "
                           has-last " " (bu-str last-sig) " "
                           is-res " " next-is-res ")")
                 res (eval-guard-line! expr opts)]
             (if (:ok? res)
               (let [p (json/parse-string (str (:output res)) true)
                     keep? (= "keep" (:action p))
                     adv (long (:advance p))
                     rem-inc (long (:removed p))
                     next-last (when (= 1 (long (:next_has_last_sig p)))
                                 (:next_last_sig p))]
                 (recur (+ i adv)
                        next-last
                        (if keep? (conj out m) out)
                        (+ removed rem-inc)))
               (assoc (tr/prune-repetitive-tool-calls messages)
                      :engine :babashka-fallback)))))))))
