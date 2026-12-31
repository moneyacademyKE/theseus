(ns bb-agent.blood-unison-routing
  "Warm persistent BloodUnison policy runner for routing (fallback + retry) and
  taste recall, with content-addressed hash receipts and graceful Babashka
  fallback.

  Loads `resources/bloodunison/routing_policy.bu` and
  `resources/bloodunison/taste_recall.bu` once per sticky session via
  `bb-agent.blood-unison-session` (`bloodunison repl --json`). Subsequent policy
  evaluations execute in a single NDJSON round-trip over the warm process, and
  fall back seamlessly to `bb-agent.fallback`, `bb-agent.retry`,
  `bb-agent.error-classifier`, and `bb-agent.taste-recall` when the native
  binary is unavailable."
  (:require [bb-agent.blood-unison-session :as ses]
            [bb-agent.error-classifier :as ec]
            [bb-agent.fallback :as fb]
            [bb-agent.retry :as retry]
            [bb-agent.taste-recall :as tr]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.io File]))

(def routing-policy-module-rel "resources/bloodunison/routing_policy.bu")
(def taste-recall-module-rel "resources/bloodunison/taste_recall.bu")

(def ^:private loaded-sessions
  "Map of session-key -> {:hashes {...} :modules {...} :bin ...} for sessions
  that have already required both Wave 2 `.bu` modules."
  (atom {}))

(def ^:private load-lock (Object.))

(defn- bu-str
  "Encode `s` as a BloodUnison double-quoted string literal."
  [s]
  (json/generate-string (if (nil? s) "" (str s))))

(defn- kw->str [x]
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
        rp-path (resolve-module-path routing-policy-module-rel sopts)
        tr-path (resolve-module-path taste-recall-module-rel sopts)
        lines [(str "(require " (bu-str rp-path) ")")
               (str "(require " (bu-str tr-path) ")")
               ":hash rp-classify-error"
               ":hash rp-retry-decision"
               ":hash rp-backoff-ms"
               ":hash rp-guard-model-leak"
               ":hash rp-reorder-avoiding-cooldowns"
               ":hash rp-reorder-with-sticky"
               ":hash tr-term-present?"
               ":hash tr-half-life-days"
               ":hash tr-score-output"
               ":hash tr-rank-outputs"
               ":hash tr-rank-eligible"]
        res (ses/eval! lines sopts)]
    (if (and (:ok? res) (:all-ok? res) (= (count lines) (count (:results res))))
      (let [rs (:results res)
            h #(str (:hash (nth rs %)))
            entry {:ok? true :engine :bloodunison :bin (:bin res)
                   :modules {:routing-policy
                             {:path rp-path
                              :defs {:rp-classify-error (h 2) :rp-retry-decision (h 3)
                                     :rp-backoff-ms (h 4) :rp-guard-model-leak (h 5)
                                     :rp-reorder-avoiding-cooldowns (h 6) :rp-reorder-with-sticky (h 7)}}
                             :taste-recall
                             {:path tr-path
                              :defs {:tr-term-present? (h 8) :tr-half-life-days (h 9)
                                     :tr-score-output (h 10) :tr-rank-outputs (h 11)
                                     :tr-rank-eligible (h 12)}}}
                   :hashes {:routing-policy (h 3) :taste-recall (h 11)}}]
        (swap! loaded-sessions assoc k entry)
        entry)
      (do (swap! loaded-sessions dissoc k)
          {:ok? false :engine :babashka-fallback
           :error (or (:error res) :load-failed)
           :err (or (:err res)
                    (->> (:results res) (remove :ok) (map :error) (remove str/blank?) (str/join "; ")))
           :hashes {}}))))

(defn- ensure-loaded!
  "Ensure the sticky session for `opts` has both `.bu` modules loaded.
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
  "Return content-addressed `:hash` receipts for both loaded BloodUnison
  modules (`routing_policy.bu` and `taste_recall.bu`)."
  ([] (policy-hashes {}))
  ([opts]
   (ensure-loaded! opts)))

(defn close!
  "Close the warm BloodUnison routing/taste session for `(:dir opts)` and clear
  its loaded-module cache. Idempotent."
  ([] (close! {}))
  ([opts]
   (let [sopts (session-opts opts)
         k (ses/session-key sopts)]
     (locking load-lock
       (swap! loaded-sessions dissoc k)
       (ses/stop! sopts)))))

(defn close-all!
  "Close all warm BloodUnison sessions and clear the module cache."
  []
  (locking load-lock
    (reset! loaded-sessions {})
    (ses/stop-all!)))

;; ---------------------------------------------------------------------------
;; Routing & Retry policies (routing_policy.bu + Babashka fallback)
;; ---------------------------------------------------------------------------

(defn classify-error
  "Classify raw error string into `{:kind k :reason raw}` via `routing_policy.bu`,
  falling back to `bb-agent.error-classifier/classify`."
  ([raw] (classify-error raw {}))
  ([raw opts]
   (let [res (eval-policy-line! (str "(rp-classify-error " (bu-str raw) ")") opts)]
     (if (:ok? res)
       {:kind (keyword (str (:output res))) :reason raw}
       (ec/classify raw)))))

(defn context-overflow?
  "True when `raw` indicates prompt exceeded context window."
  ([raw] (context-overflow? raw {}))
  ([raw opts]
   (let [res (eval-policy-line! (str "(rp-context-overflow? " (bu-str raw) ")") opts)]
     (if (:ok? res)
       (= "1" (str/trim (str (:output res))))
       (ec/context-overflow? raw)))))

(defn retryable?
  "True when classified failure map `{:kind k}` is retryable (`:rate-limit` or `:infra`)."
  ([classification] (retryable? classification {}))
  ([classification opts]
   (let [k (kw->str (:kind classification))
         res (eval-policy-line! (str "(rp-retryable-kind? " (bu-str k) ")") opts)]
     (if (:ok? res)
       (= "1" (str/trim (str (:output res))))
       (ec/retryable? classification)))))

(defn- fallback-retry-decision [raw attempt max-attempts]
  (let [cl (ec/classify raw)
        ret? (ec/retryable? cl)
        safe-max (max 1 (long (or max-attempts 1)))
        att (long (or attempt 1))
        action (cond
                 (not ret?) :non-retryable
                 (>= att safe-max) :exhausted
                 :else :retry)]
    {:engine :babashka-fallback
     :kind (:kind cl)
     :retryable? ret?
     :action action
     :next-attempt (if (= :retry action) (inc att) att)}))

(defn retry-decision
  "Pure retry policy decision for `raw` error on 1-based `attempt` against
  `max-attempts`. Returns `{:engine :kind :retryable? :action :next-attempt}`."
  ([raw attempt max-attempts] (retry-decision raw attempt max-attempts {}))
  ([raw attempt max-attempts opts]
   (let [att (long (or attempt 1))
         m-att (long (or max-attempts 1))
         expr (str "(rp-retry-decision " (bu-str raw) " " att " " m-att ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (let [p (json/parse-string (str (:output res)) true)]
         {:engine :bloodunison
          :kind (keyword (:kind p))
          :retryable? (= 1 (long (:retryable p)))
          :action (keyword (:action p))
          :next-attempt (long (:next_attempt p))})
       (fallback-retry-decision raw att m-att)))))

(defn backoff-ms
  "Compute exponential backoff delay (ms) with bounded jitter via
  `routing_policy.bu`, falling back to `bb-agent.retry/backoff-ms`."
  ([retry-opts attempt] (backoff-ms retry-opts attempt {}))
  ([retry-opts attempt opts]
   (let [{:keys [base-ms max-ms jitter rand]} (merge (retry/defaults) retry-opts)
         safe-base (max 0 (long (or base-ms 100)))
         safe-max (max 0 (long (or max-ms 5000)))
         j-scaled (long (Math/round (* 100000.0 (max 0.0 (double (or jitter 0.0))))))
         r-val (double ((or rand clojure.core/rand)))
         r-scaled (long (Math/round (* 100000.0 r-val)))
         att (long (or attempt 1))
         expr (str "(rp-backoff-ms " safe-base " " safe-max " "
                   j-scaled " " r-scaled " " att ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (Long/parseLong (str/trim (str (:output res))))
       (retry/backoff-ms (assoc retry-opts :rand (constantly r-val)) att)))))

(defn rate-limit-cooldown-ms
  "Bounded rate-limit cooldown duration in `[1000, 300000]` ms (default 15000)."
  ([retry-after-ms] (rate-limit-cooldown-ms retry-after-ms {}))
  ([retry-after-ms opts]
   (let [ra (long (or retry-after-ms 0))
         res (eval-policy-line! (str "(rp-rate-limit-cooldown-ms " ra ")") opts)]
     (if (:ok? res)
       (Long/parseLong (str/trim (str (:output res))))
       (max 1000 (min 300000 (long (if (pos? ra) ra 15000))))))))

(defn should-record-rate-limit?
  "True when a fallback step failure should record a rate-limit cooldown."
  ([status kind retry-after-ms] (should-record-rate-limit? status kind retry-after-ms {}))
  ([status kind retry-after-ms opts]
   (let [st (long (or status 0))
         ra (long (or retry-after-ms 0))
         expr (str "(rp-should-record-rate-limit? " st " " (bu-str (kw->str kind)) " " ra ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (= "1" (str/trim (str (:output res))))
       (or (= 429 st) (= :rate-limit kind) (pos? ra))))))

(defn guard-model-leak
  "Prevent a primary provider's model ID from leaking into an incompatible
  fallback provider (exact parity with `bb-agent.fallback/guard-model-leak`)."
  ([step primary-provider providers-cfg]
   (guard-model-leak step primary-provider providers-cfg {}))
  ([step primary-provider providers-cfg opts]
   (let [p (:provider step)
         m (:model step)
         default-m (get-in providers-cfg [p :default-model])
         expr (str "(rp-guard-model-leak "
                   (bu-str (kw->str p)) " "
                   (bu-str (if (nil? m) "" (str m))) " "
                   (bu-str (kw->str primary-provider)) " "
                   (bu-str (if (nil? default-m) "" (str default-m))) ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (let [parsed (json/parse-string (str (:output res)) true)]
         (case (:action parsed)
           "replace" (assoc step :model default-m)
           "dissoc" (dissoc step :model)
           step))
       (fb/guard-model-leak step primary-provider providers-cfg)))))

(defn- fallback-reorder-cooldowns [steps active-cooldowns]
  (if (or (< (count steps) 2) (empty? active-cooldowns))
    steps
    (let [rem-of (fn [s] (get active-cooldowns [(:provider s) (:model s)]))
          ready (filterv #(nil? (rem-of %)) steps)
          cooling (->> steps (filter #(some? (rem-of %))) (sort-by rem-of) vec)]
      (into ready cooling))))

(defn reorder-avoiding-cooldowns
  "Demote any `[provider model]` step present in `active-cooldowns` map
  `{[provider model] remaining-ms}` to the tail of `chain` sorted ascending by
  remaining-ms. Exact parity with `bb-agent.fallback/reorder-avoiding-cooldowns`."
  ([chain active-cooldowns] (reorder-avoiding-cooldowns chain active-cooldowns {}))
  ([chain active-cooldowns opts]
   (let [steps (vec (filter map? chain))]
     (if (or (< (count steps) 2) (empty? active-cooldowns))
       steps
       (let [payload (json/generate-string
                      (mapv (fn [idx s]
                              {:idx idx
                               :rem_ms (long (max 0 (long (or (get active-cooldowns
                                                                   [(:provider s) (:model s)])
                                                              0))))})
                            (range) steps))
             expr (str "(rp-reorder-avoiding-cooldowns " (bu-str payload) ")")
             res (eval-policy-line! expr opts)]
         (if (:ok? res)
           (let [idxs (json/parse-string (str (:output res)) true)]
             (mapv #(nth steps (long %)) idxs))
           (fallback-reorder-cooldowns steps active-cooldowns)))))))

(defn- fallback-reorder-sticky [chain [wp wm]]
  (let [match? (fn [step] (and (= wp (:provider step)) (= wm (:model step))))
        promoted (filterv match? chain)
        others (filterv (complement match?) chain)]
    (if (seq promoted) (into promoted others) chain)))

(defn reorder-with-sticky
  "Promote any step matching `winner` `[provider model]` to the front of `chain`
  preserving relative order of all other steps."
  ([chain winner] (reorder-with-sticky chain winner {}))
  ([chain winner opts]
   (if (or (nil? winner) (< (count chain) 2))
     chain
     (let [steps (vec chain)
           [wp wm] winner
           payload (json/generate-string
                    (mapv (fn [idx s]
                            {:idx idx
                             :provider (kw->str (:provider s))
                             :model (if (nil? (:model s)) "" (str (:model s)))})
                          (range) steps))
           expr (str "(rp-reorder-with-sticky "
                     (bu-str payload) " "
                     (bu-str (kw->str wp)) " "
                     (bu-str (if (nil? wm) "" (str wm))) ")")
           res (eval-policy-line! expr opts)]
       (if (:ok? res)
         (let [idxs (json/parse-string (str (:output res)) true)]
           (mapv #(nth steps (long %)) idxs))
         (fallback-reorder-sticky steps winner))))))

;; ---------------------------------------------------------------------------
;; Taste Recall policies (taste_recall.bu + Babashka fallback)
;; ---------------------------------------------------------------------------

(def ^:private recall-filler
  (into tr/stopword-terms ["always" "never" "prefer" "avoid" "instead" "use" "with" "over"
                           "please" "must" "should" "all" "for" "the" "and" "are" "not"
                           "in" "of" "on" "to" "or"]))

(defn- topical-phrases [text]
  (->> (re-seq #"[a-z0-9]+(?:[_.-][a-z0-9]+)*" (str/lower-case (str (or text ""))))
       (partition 2 1)
       (remove #(some (fn [word] (or (< (count word) 2) (recall-filler word))) %))
       (map vec)))

(defn term-present?
  "Word-boundary case-insensitive term match via `taste_recall.bu`, falling
  back to `bb-agent.taste-recall/term-present?`."
  ([text term] (term-present? text term {}))
  ([text term opts]
   (let [expr (str "(tr-term-present? " (bu-str text) " " (bu-str term) ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (= "1" (str/trim (str (:output res))))
       (tr/term-present? text term)))))

(defn half-life-days
  "Tiered half-life in days (or nil when `:pinned?`) via `taste_recall.bu`,
  falling back to `bb-agent.taste-recall/half-life-days`."
  ([rule] (half-life-days rule {}))
  ([rule opts]
   (let [pinned (if (:pinned? rule) 1 0)
         src (kw->str (:source rule))
         reinf (long (or (:reinforcements rule) 1))
         expr (str "(tr-half-life-days " pinned " " (bu-str src) " " reinf ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (let [v (Long/parseLong (str/trim (str (:output res))))]
         (when-not (neg? v) (double v)))
       (tr/half-life-days rule)))))

(defn- encode-rules-for-scoring [rules]
  (json/generate-string
   (mapv (fn [r]
           {:id (str (:id r))
            :confidence_bp (long (Math/round (* 10000.0 (double (or (:confidence r) 0.7)))))
            :avoid_terms (vec (map str (:avoid-terms r)))
            :prefer_terms (vec (map str (:prefer-terms r)))
            :bad_exemplars (vec (map str (get-in r [:examples :bad])))})
         rules)))

(defn rank-eligible
  "Return `[rule evidence]` pairs in canonical recall order via `taste_recall.bu`,
  falling back to `bb-agent.taste-recall/rank-eligible`."
  ([active query] (rank-eligible active query {}))
  ([active query opts]
   (let [q (str query)
         now-ms (long (or (:now-ms opts) (System/currentTimeMillis)))
         sorted-ids (vec (sort (distinct (map (comp str :id) active))))
         id-rank (zipmap sorted-ids (range))
         by-id (into {} (map (fn [r] [(str (:id r)) r]) active))
         q-phrases (set (topical-phrases q))
         payload (json/generate-string
                  (mapv (fn [r]
                          (let [terms (vec (distinct (concat (:prefer-terms r) (:avoid-terms r))))
                                need-phrase? (and (not (:pinned? r))
                                                  (empty? (:recall-terms r))
                                                  (empty? terms))
                                pmatches (if need-phrase?
                                           (mapv #(str/join " " %)
                                                 (distinct (filter q-phrases (topical-phrases (:rule r)))))
                                           [])]
                            {:id (str (:id r))
                             :id_rank (long (get id-rank (str (:id r)) 0))
                             :pinned (if (:pinned? r) 1 0)
                             :eff_conf_bp (long (Math/round (* 10000.0 (tr/effective-confidence r now-ms))))
                             :recall_terms (vec (map str (:recall-terms r)))
                             :terms (vec (map str terms))
                             :exclude_terms (vec (map str (:exclude-terms r)))
                             :require_terms (vec (map str (:require-terms r)))
                             :phrase_matches pmatches}))
                        active))
         expr (str "(tr-rank-eligible " (bu-str q) " " (bu-str payload) ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (let [rows (json/parse-string (str (:output res)) true)]
         (mapv (fn [row]
                 (let [r (get by-id (:rule_id row))
                       reason (keyword (:reason row))
                       ev (cond-> {:reason reason :rule-id (:id r)}
                            (not= :pinned reason) (assoc :matches (vec (:matches row)))
                            (seq (:require-terms r)) (assoc :required-matches (:require-terms r)))]
                   [r ev]))
               rows))
       (vec (tr/rank-eligible active q))))))

(defn score-output
  "Score `text` against `active` (or task-eligible rules when `query` is non-nil)
  via `taste_recall.bu`, falling back to `bb-agent.taste-recall/score-output`."
  ([text active query] (score-output text active query {}))
  ([text active query opts]
   (let [eligible (when (some? query) (rank-eligible active query opts))
         rules (if (some? query) (mapv first eligible) (vec active))
         scored? (or (nil? query) (boolean (seq rules)))
         by-id (into {} (map (fn [r] [(str (:id r)) r]) rules))
         body (str (or text ""))
         expr (str "(tr-score-output " (bu-str body) " " (bu-str (encode-rules-for-scoring rules)) ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (let [p (json/parse-string (str (:output res)) true)
             violations (mapv (fn [v]
                                (let [r (get by-id (:rule_id v))]
                                  {:rule-id (:id r) :rule (:rule r)
                                   :term (:term v) :confidence (:confidence r)}))
                              (:violations p))
             matched-prefers (mapv (fn [m]
                                     (let [r (get by-id (:rule_id m))]
                                       {:rule-id (:id r) :term (:term m)}))
                                   (:matched_prefers p))]
         (cond-> {:engine :bloodunison
                  :score (when scored? (long (:score p)))
                  :passed? (when scored? (= 1 (long (:passed p))))
                  :violations violations :matched-prefers matched-prefers
                  :checked-rules (long (:checked_rules p))}
           (some? query) (assoc :scope :task :eligible (mapv second eligible))))
       (assoc (tr/score-output text active query) :engine :babashka-fallback)))))

(defn rank-outputs
  "Deterministically rank 2–8 candidate drafts against `active` (or task-scoped)
  taste rules via `taste_recall.bu`, falling back to `bb-agent.taste-recall/rank-outputs`."
  ([candidates active query] (rank-outputs candidates active query {}))
  ([candidates active query opts]
   (let [eligible (when (some? query) (rank-eligible active query opts))
         rules (if (some? query) (mapv first eligible) (vec active))
         scored? (or (nil? query) (boolean (seq rules)))]
     (if-not scored?
       (let [loaded (ensure-loaded! opts)]
         {:engine (if (:ok? loaded) :bloodunison :babashka-fallback)
          :winner-index nil :tie? false :checked-rules 0 :ranking []})
       (let [cand-json (json/generate-string (mapv #(str (or % "")) candidates))
             expr (str "(tr-rank-outputs " (bu-str cand-json) " " (bu-str (encode-rules-for-scoring rules)) ")")
             res (eval-policy-line! expr opts)]
         (if (:ok? res)
           (let [p (json/parse-string (str (:output res)) true)
                 ranking (mapv (fn [row]
                                 {:candidate-index (long (:candidate_index row))
                                  :score (long (:score row))
                                  :effective-score (long (:effective_score row))
                                  :passed? (= 1 (long (:passed row)))
                                  :violations-count (long (:violations_count row))
                                  :bad-exemplar-count (long (:bad_exemplar_count row))
                                  :matched-prefers-count (long (:matched_prefers_count row))})
                               (:ranking p))]
             {:engine :bloodunison
              :winner-index (when (pos? (long (:winner_index p))) (long (:winner_index p)))
              :tie? (= 1 (long (:tie p)))
              :checked-rules (long (:checked_rules p))
              :ranking ranking})
           (assoc (tr/rank-outputs candidates active query) :engine :babashka-fallback)))))))
