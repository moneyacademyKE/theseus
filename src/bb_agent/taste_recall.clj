(ns bb-agent.taste-recall
  "Pure term matching and bounded preference recall."
  (:require [bb-agent.blood-taste-scope :as blood-scope]
            [clojure.string :as str])
  (:import (java.util.regex Pattern)))

(def stopword-terms
  #{"it" "this" "that" "these" "those" "here" "there" "them" "they"
    "something" "anything" "nothing" "everything" "stuff" "things"
    "one" "ones" "way" "now" "then" "just" "really" "very"
    "any" "all" "some" "no" "none" "more" "less" "most" "other" "another"
    "such" "your" "my" "our" "their" "its" "each" "every" "both" "either"
    "neither" "much" "many" "few" "several" "first" "last" "next" "new"
    "old" "own" "same" "too" "also" "only" "still" "already" "till" "until"
    "using" "doing" "being" "having" "not" "dont" "don't"})

(defn norm-term [s]
  (let [t (-> (str (or s ""))
              str/trim
              (str/replace #"^[`'\"(\[]+|[`'\".,;:!?)\]]+$" "")
              str/lower-case
              str/trim)]
    (when (and (not (str/blank? t))
               (>= (count t) 2)
               (<= (count t) 48)
               (not (contains? stopword-terms t)))
      t)))

(defn strip-group-history
  "Strip injected Telegram group-history wrapper before extracting user taste."
  [text]
  (str/trim (str/replace (str (or text "")) #"(?s)\A\[Recent group history.*?--- end history ---\]\s*" "")))

;; ── Instruction Scope ────────────────────────────────────────────────────────
;; A one-off request and a standing preference are different objects. Scope is a
;; property of the instruction, so it is decided before any signal exists.

(def ^:private one-off-markers
  [#"(?i)\bfor this (?:reply|message|answer|response|turn|task) only\b"
   #"(?i)\b(?:in|for) this (?:file|document|paragraph|sentence|section|draft|summary) only\b"
   #"(?i)\bjust this once\b"
   #"(?i)\bthis (?:one )?time(?: only)?\b"
   #"(?i)\bonly this once\b"
   #"(?i)\bone[- ]off\b"
   #"(?i)\bfor now\b"
   #"(?i)\btemporarily\b"
   #"(?i)\bfor the rest of this (?:chat|conversation|session)\b"])

(defn one-off-clause?-clj
  "Pure Clojure reference for `one-off-clause?`."
  [s]
  (boolean (some #(re-find % (str (or s ""))) one-off-markers)))

(defn one-off-clause?
  "True when a clause is scoped to a single occurrence rather than a standing
   preference. Such a clause deserves no taste signal at all, not a weaker one.

   Prefers the native Blood scope engine; falls back to the Clojure reference
   when the shared library is unavailable."
  [s]
  (let [native (blood-scope/one-off-native? s)]
    (if (= :bb-agent.blood-taste-scope/unavailable native)
      (one-off-clause?-clj s)
      native)))

(def ^:private no-persist-markers
  [#"(?i)\b(?:do not|don'?t|never) (?:save|remember|store|record|persist|log|keep) (?:anything|any of (?:this|that)|this|that|these|those)\b(?! ?(?:in|to|into|for)\b)"])

(defn no-persist-clause?-clj
  "Pure Clojure reference for `no-persist-clause?`."
  [s]
  (boolean (some #(re-find % (str (or s ""))) no-persist-markers)))

(defn no-persist-clause?
  "True when a clause explicitly asks that nothing be remembered.

   Prefers the native Blood scope engine; falls back to the Clojure reference
   when the shared library is unavailable."
  [s]
  (let [native (blood-scope/no-persist-native? s)]
    (if (= :bb-agent.blood-taste-scope/unavailable native)
      (no-persist-clause?-clj s)
      native)))

(def ^:private durable-framings
  [#"(?i)^(?:please )?(?:from now on|going forward|henceforth|in the future|in future|from here on(?: out)?)[,\s]+"])

(defn strip-durable-framing
  "Drop a `from now on`-style prefix so the durable rule it frames still parses
   instead of being dropped for not starting at the anchor."
  [s]
  (reduce (fn [acc re] (str/replace acc re "")) (str (or s "")) durable-framings))

(defn first-target-term
  "Extract the first normalized non-stopword target term from a clause."
  [clause]
  (let [trimmed (-> (str (or clause ""))
                    str/trim
                    (str/replace #"^(?:the|a|an|my|your|our)\s+" ""))
        parts (str/split trimmed #"\s+")]
    (when (seq parts)
      (norm-term (first parts)))))

(defn extract-natural-line-signal
  "Pure extractor for natural-language operator corrections beyond rigid
   `always/never use` templates (ADR 0203):
   - `i hate <X>` / `hate <X>`
   - `stop <X>` (e.g. `stop truncating`; ignores bare `stop` or `dont stop`)
   - `don't <verb> <X>` / `never <verb> <X>`
   - `always <verb> <X>`"
  [sentence domain-fn]
  (cond
    (re-find #"(?i)^(?:i\s+)?hate\s+(.+)$" sentence)
    (let [[_ raw-a] (re-find #"(?i)^(?:i\s+)?hate\s+(.+)$" sentence)
          at (first-target-term raw-a)]
      (when at
        {:polarity :avoid :domain (domain-fn sentence) :rule sentence
         :prefer-terms [] :avoid-terms [at] :source :distilled}))

    (re-find #"(?i)^(?:please\s+)?stop\s+([a-z][a-z0-9_-]{3,}(?:\s+.+)?)$" sentence)
    (let [[_ raw-a] (re-find #"(?i)^(?:please\s+)?stop\s+([a-z][a-z0-9_-]{3,}(?:\s+.+)?)$" sentence)
          at (first-target-term raw-a)]
      (when at
        {:polarity :avoid :domain (domain-fn sentence) :rule sentence
         :prefer-terms [] :avoid-terms [at] :source :distilled}))

    (re-find #"(?i)^(?:please\s+)?(?:don'?t|do\s+not|never)\s+([a-z][a-z0-9_-]{3,})(?:\s+(.+))?$" sentence)
    (let [[_ verb rest-s] (re-find #"(?i)^(?:please\s+)?(?:don'?t|do\s+not|never)\s+([a-z][a-z0-9_-]{3,})(?:\s+(.+))?$" sentence)
          v-low (str/lower-case (str verb))
          at (when-not (contains? #{"stop" "forget" "worry" "mind" "hesitate" "use"} v-low)
               (or (when rest-s (first-target-term rest-s)) (norm-term v-low)))]
      (when at
        {:polarity :avoid :domain (domain-fn sentence) :rule sentence
         :prefer-terms [] :avoid-terms [at] :source :distilled}))

    (re-find #"(?i)^(?:please\s+)?always\s+([a-z][a-z0-9_-]{3,})(?:\s+(.+))?$" sentence)
    (let [[_ verb rest-s] (re-find #"(?i)^(?:please\s+)?always\s+([a-z][a-z0-9_-]{3,})(?:\s+(.+))?$" sentence)
          v-low (str/lower-case (str verb))
          pt (when-not (= "use" v-low)
               (or (when rest-s (first-target-term rest-s)) (norm-term v-low)))]
      (when pt
        {:polarity :prefer :domain (domain-fn sentence) :rule sentence
         :prefer-terms [pt] :avoid-terms [] :source :distilled}))

    :else nil))

(defn normalize-terms [xs]
  (->> (cond
         (nil? xs) []
         (string? xs) (str/split xs #"[,;]+")
         (sequential? xs) xs
         :else [xs])
       (keep norm-term)
       distinct
       vec))

(defn term-present? [text term]
  (let [q (Pattern/quote (str term))
        re (re-pattern (str "(?i)(?<![A-Za-z0-9_])" q "(?![A-Za-z0-9_])"))]
    (boolean (re-find re (str (or text ""))))))

(def ^:private recall-filler
  (into stopword-terms ["always" "never" "prefer" "avoid" "instead" "use" "with" "over"
                        "please" "must" "should" "all" "for" "the" "and" "are" "not"
                        "in" "of" "on" "to" "or"]))

(defn- topical-phrases [text]
  (->> (re-seq #"[a-z0-9]+(?:[_.-][a-z0-9]+)*" (str/lower-case text))
       (partition 2 1)
       (remove #(some (fn [word] (or (< (count word) 2) (recall-filler word))) %))
       (map vec)))

(defn- scope-problem [rule query]
  (if-let [term (first (filter #(term-present? query %) (:exclude-terms rule)))]
    {:decision :excluded :term term}
    (when-let [term (first (remove #(term-present? query %) (:require-terms rule)))]
      {:decision :missing-required :term term})))

(defn- recall-evidence [rule query query-phrases]
  (let [terms (distinct (concat (:prefer-terms rule) (:avoid-terms rule)))]
    (cond
      (:pinned? rule) {:reason :pinned}
      (seq (:recall-terms rule)) (when-let [matches (seq (filter #(term-present? query %) (:recall-terms rule)))]
                                 {:reason :cue :matches (vec matches)})
      (seq terms) (when-let [matches (seq (filter #(term-present? query %) terms))]
                    {:reason :term :matches (vec matches)})
      :else (when-let [matches (seq (distinct (filter query-phrases (topical-phrases (:rule rule)))))]
              {:reason :phrase :matches (mapv #(str/join " " %) matches)}))))

(defn- exemplar-lines [rule]
  (let [examples (:examples rule)]
    (str (when-let [good (first (:good examples))]
           (str "\n  - Preferred example: " (pr-str good)))
         (when-let [bad (first (:bad examples))]
           (str "\n  - Avoid example: " (pr-str bad))))))

(def ^:private taste-heading "## Learned Taste Profile")

(defn- pack-exemplars
  "Add a complete contrast (or the single stored side) without displacing rules."
  [lines budget]
  (let [remaining (- budget (transduce (map (comp count :line)) + (count taste-heading) lines))]
    (first
     (reduce (fn [[packed room] {:keys [rule line]}]
               (let [examples (exemplar-lines rule)
                     cost (count examples)]
                 (if (<= cost room)
                   [(str packed line examples) (- room cost)]
                   [(str packed line) room])))
             [taste-heading remaining]
             lines))))

(defn- assess [active query]
  (let [query (str query)
        query-phrases (set (topical-phrases query))]
    (map (fn [r]
           (let [evidence (or (scope-problem r query)
                              (when-let [match (recall-evidence r query query-phrases)]
                                (cond-> match
                                  (seq (:require-terms r))
                                  (assoc :required-matches (:require-terms r))))
                              {:decision :no-match})]
             [r (assoc evidence :rule-id (:id r))]))
         active)))

(def ^:private ms-per-day 86400000.0)

(defn half-life-days
  "Tiered half-life in days for a taste rule (ADR 0207):
   - `:pinned?` -> nil (immortal, never decays)
   - `:explicit` -> 180 days (extended +30d per extra reinforcement, cap 365d)
   - `:distilled` -> 60 days (extended +30d per extra reinforcement, cap 365d)"
  [rule]
  (when-not (:pinned? rule)
    (let [base (if (= :explicit (:source rule)) 180.0 60.0)
          extra (* 30.0 (double (max 0 (dec (long (or (:reinforcements rule) 1))))))]
      (min 365.0 (+ base extra)))))

(defn effective-confidence
  "Pure time-decayed confidence of `rule` at `now-ms`. Pinned rules and rules
   without `:updated/at-ms` return raw `:confidence` verbatim."
  ([rule] (effective-confidence rule (System/currentTimeMillis)))
  ([rule now-ms]
   (let [c (double (or (:confidence rule) 0.0))
         hl (half-life-days rule)
         updated (:updated/at-ms rule)]
     (if (or (nil? hl) (nil? updated))
       c
       (let [elapsed-days (max 0.0 (/ (double (- (long now-ms) (long updated))) ms-per-day))]
         (* c (Math/pow 0.5 (/ elapsed-days hl))))))))

(defn- ranked-matches [assessed]
  (->> assessed
       (filter (comp :reason second))
       (sort-by (fn [[r {:keys [reason matches]}]]
                  [({:pinned 0 :cue 1 :term 2 :phrase 3} reason)
                   (- (count matches)) (- (effective-confidence r)) (:id r)]))))

(defn rank-eligible
  "Return [rule evidence] pairs in recall order, before context budgeting."
  [active query]
  (ranked-matches (assess active query)))

(defn score-output
  "Score the given rules, or only task-eligible rules when a query is provided."
  [text active query]
  (let [eligible (when (some? query) (rank-eligible active query))
        rules (if (some? query) (mapv first eligible) active)
        scored? (or (nil? query) (seq rules))
        body (str (or text ""))
        violations (vec (for [r rules
                              t (:avoid-terms r)
                              :when (term-present? body t)]
                          {:rule-id (:id r) :rule (:rule r)
                           :term t :confidence (:confidence r)}))
        matched-prefers (vec (for [r rules
                                   t (:prefer-terms r)
                                   :when (term-present? body t)]
                               {:rule-id (:id r) :term t}))
        penalty (transduce (map (fn [{:keys [confidence]}]
                                  (Math/round (* 25.0 (double (or confidence 0.7))))))
                           + 0 violations)
        score (max 0 (- 100 penalty))]
    (cond-> {:score (when scored? score)
             :passed? (when scored? (empty? violations))
             :violations violations
             :matched-prefers matched-prefers
             :checked-rules (count rules)}
      (some? query) (assoc :scope :task :eligible (mapv second eligible)))))

(defn- pack-ranked [ranked budget-chars]
  (let [{:keys [lines]} (reduce (fn [{:keys [size] :as acc} [r evidence]]
                                  (let [line (str "\n- [" (name (:domain r)) "/" (name (:polarity r)) "] " (:rule r))
                                        next-size (+ size (count line))]
                                    (if (<= next-size budget-chars)
                                      (-> acc (assoc :size next-size)
                                          (update :lines conj {:rule r :line line :evidence evidence}))
                                      acc)))
                                {:size (count taste-heading) :lines []}
                                ranked)]
    {:context (when (seq lines) (pack-exemplars lines budget-chars))
     :selected (mapv :evidence lines)
     :eligible-count (count ranked)}))

(defn preview
  "Rank active rules against the query and pack them within the character budget."
  [active query budget-chars]
  (pack-ranked (rank-eligible active query) budget-chars))

(defn comparison-queries? [queries]
  (and (vector? queries) (<= 1 (count queries) 8)
       (every? #(and (string? %) (<= (count %) 2000) (not (str/blank? %))) queries)))

(defn compare-packing
  "Measure a draft against the same task queries and budget, without echoing task or rule text."
  [before after queries budget rule-id]
  (mapv (fn [i query]
          (let [summary (fn [rules]
                          (let [{:keys [context selected eligible-count]} (preview rules query budget)
                                ids (into #{} (map :rule-id) selected)]
                            [{:context-chars (count context) :eligible-count eligible-count
                              :packed-count (count ids) :target-packed? (contains? ids rule-id)} ids]))
                [old old-ids] (summary before)
                [draft draft-ids] (summary after)]
            {:query-index (inc i) :before old :draft draft
             :entered-count (count (remove old-ids draft-ids))
             :exited-count (count (remove draft-ids old-ids))}))
        (range) queries))

(defn explain
  "Diagnose the same recall and packing decision without returning rule text or examples."
  [active query budget-chars rule-id]
  (let [assessed (vec (assess active query))
        ranked (ranked-matches assessed)
        {:keys [context selected]} (pack-ranked ranked budget-chars)
        packed-ids (into #{} (map :rule-id) selected)
        decisions (concat (map (fn [[_ e]]
                                 (assoc e :decision (if (packed-ids (:rule-id e)) :packed :over-budget)))
                               ranked)
                          (->> assessed (map second) (filter :decision) (sort-by :rule-id)))
        visible (if rule-id (filter #(= rule-id (:rule-id %)) decisions) decisions)
        rows (vec (take 20 visible))]
    {:context-chars (count context)
     :budget-chars budget-chars
     :considered-count (count assessed)
     :decision-counts (frequencies (map :decision decisions))
     :decisions rows
     :omitted-count (- (count visible) (count rows))}))

(defn- scopes-disjoint?
  "True when rules `a` and `b` cannot both match the same query because one
   requires a term that the other explicitly excludes."
  [a b]
  (let [ra (set (:require-terms a)) ea (set (:exclude-terms a))
        rb (set (:require-terms b)) eb (set (:exclude-terms b))]
    (boolean (or (some eb ra) (some ea rb)))))

(defn- pair-contradictions [a b]
  (when-not (scopes-disjoint? a b)
    (let [pa (set (:prefer-terms a)) aa (set (:avoid-terms a))
          pb (set (:prefer-terms b)) ab (set (:avoid-terms b))
          terms (sort (distinct (concat (filter ab pa) (filter pb aa))))]
      (when (seq terms)
        {:kind :term-conflict :rule-ids [(:id a) (:id b)] :terms (vec terms)}))))

(defn rules-conflict?
  "True when active rule `existing` and `candidate` have overlapping scopes and
   crossed prefer/avoid terms (one prefers what the other avoids, ADR 0234)."
  [existing candidate]
  (and (nil? (:superseded-by existing))
       (boolean (pair-contradictions existing candidate))))

(defn- self-contradiction [r]
  (let [terms (sort (filter (set (:avoid-terms r)) (:prefer-terms r)))]
    (when (seq terms)
      {:kind :self-contradiction :rule-ids [(:id r)] :terms (vec terms)})))

(defn- unreachable-reason [r]
  (let [req-ex (sort (filter (set (:exclude-terms r)) (:require-terms r)))]
    (cond
      (seq req-ex)
      {:rule-id (:id r) :reason :require-exclude-conflict :terms (vec req-ex)}

      (and (not (:pinned? r))
           (empty? (:recall-terms r))
           (empty? (:prefer-terms r))
           (empty? (:avoid-terms r))
           (empty? (topical-phrases (str (:rule r)))))
      {:rule-id (:id r) :reason :no-recall-trigger})))

(defn lint-rules
  "Flag duplicate normalized rules and 30d+ zero-hit stale rules so the static taste prompt stays lean."
  [rules]
  (let [norm (fn [s] (-> (str s) str/trim str/lower-case (str/replace #"\s+" " ")))
        dups (->> rules
                  (group-by #(norm (:rule %)))
                  (keep (fn [[k rs]] (when (> (count rs) 1) {:rule k :ids (mapv :id rs)})))
                  vec)
        now-ms (System/currentTimeMillis)
        stale-cutoff (- now-ms (* 30 24 60 60 1000))
        parse-ms (fn [s]
                   (try (.toEpochMilli (java.time.Instant/parse (str s)))
                        (catch java.time.format.DateTimeParseException _ Long/MAX_VALUE)))
        stale (->> rules
                   (filter (fn [r]
                             (and (zero? (long (or (:hits r) (:applied-count r) 0)))
                                  (:created-at r)
                                  (< (parse-ms (:created-at r)) stale-cutoff))))
                   (mapv #(select-keys % [:id :rule :created-at])))]
    {:total (count rules)
     :duplicates dups
     :stale stale
     :ok? (and (empty? dups) (empty? stale))}))

(defn audit-rules
  "Deterministic hygiene audit over active taste rules (ADR 0192): surfaces
   contradicting term pairs, same-domain redundant term sets, and unreachable
   rules without echoing raw rule text."
  [active]
  (let [rules (vec (sort-by :id active))
        n (count rules)
        pairs (for [i (range n) j (range (inc i) n)] [(nth rules i) (nth rules j)])
        contradictions (vec (concat (keep self-contradiction rules)
                                    (keep (fn [[a b]] (pair-contradictions a b)) pairs)))
        redundant (vec (keep (fn [[a b]]
                               (let [sa [(set (:prefer-terms a)) (set (:avoid-terms a))]
                                     sb [(set (:prefer-terms b)) (set (:avoid-terms b))]]
                                 (when (and (= (:domain a) (:domain b))
                                            (or (seq (first sa)) (seq (second sa)))
                                            (= sa sb))
                                   {:rule-ids [(:id a) (:id b)]
                                    :domain (:domain a)
                                    :prefer-terms (vec (sort (first sa)))
                                    :avoid-terms (vec (sort (second sa)))})))
                             pairs))
        unreachable (vec (keep unreachable-reason rules))
        issue-count (+ (count contradictions) (count redundant) (count unreachable))]
    {:ok? (zero? issue-count)
     :checked-rules n
     :issue-count issue-count
     :contradictions (vec (take 20 contradictions))
     :redundant (vec (take 20 redundant))
     :unreachable (vec (take 20 unreachable))}))

(defn rank-candidates? [candidates]
  (and (vector? candidates) (<= 2 (count candidates) 8)
       (every? #(and (string? %) (<= (count %) 8000) (not (str/blank? %))) candidates)))

(defn- bad-exemplar-matches [text rules]
  (let [low (str/lower-case (str (or text "")))]
    (vec (for [r rules
               ex (get-in r [:examples :bad])
               :let [needle (str/trim (str (or ex "")))]
               :when (and (>= (count needle) 6)
                          (str/includes? low (str/lower-case needle)))]
           {:rule-id (:id r) :example needle}))))

(defn rank-outputs
  "Deterministically rank 2–8 candidate drafts against active (or task-scoped)
   taste rules (ADR 0196). Penalizes verbatim stored `:bad` exemplars (>= 6
   chars) and breaks clean-score ties by positive `:prefer-terms` matches."
  [candidates active query]
  (let [eligible (when (some? query) (rank-eligible active query))
        rules (if (some? query) (mapv first eligible) active)
        scored? (or (nil? query) (seq rules))]
    (if-not scored?
      {:winner-index nil :tie? false :checked-rules 0 :ranking []}
      (let [rows (mapv (fn [idx text]
                         (let [res (score-output text rules nil)
                               bads (bad-exemplar-matches text rules)
                               eff (max 0 (- (long (:score res)) (* 15 (count bads))))]
                           {:candidate-index (inc idx)
                            :score (:score res)
                            :effective-score eff
                            :passed? (and (:passed? res) (empty? bads))
                            :violations-count (count (:violations res))
                            :bad-exemplar-count (count bads)
                            :matched-prefers-count (count (:matched-prefers res))}))
                       (range) candidates)
            sort-key (fn [r] [(- (:effective-score r))
                              (- (:matched-prefers-count r))
                              (:violations-count r)
                              (:candidate-index r)])
            ranked (vec (sort-by sort-key rows))
            top (first ranked)
            nxt (second ranked)
            tie? (boolean (and top nxt
                               (= (subvec (sort-key top) 0 3)
                                  (subvec (sort-key nxt) 0 3))))]
        {:winner-index (:candidate-index top)
         :tie? tie?
         :checked-rules (count rules)
         :ranking ranked}))))
