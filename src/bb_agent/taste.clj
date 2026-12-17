(ns bb-agent.taste
  "Structured, inspectable Taste Profile for Theseus (v1.119.0, ADR 0130).

   Stores typed operator preferences in atomic `<home>/state/taste.edn` with
   polarity (`:prefer` | `:avoid`), domain (`:code` | `:prose` | `:ui` | `:ops` | `:general`),
   mechanical terms (`:prefer-terms`, `:avoid-terms`), bounded exemplars (`:good`/`:bad`),
   asymptotic confidence reinforcement, and opposite-polarity supersession.

   Pure functions (`extract-taste-signals`, `score-output`, `pack-context`)
   are separated from atomic I/O (`record!`, `distill-turn!`, `forget!`)."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.tool.common :as common]
            [clojure.set :as cset]
            [clojure.string :as str])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.util.regex Pattern)))

(def ^:private valid-domains #{:code :prose :ui :ops :general})
(def ^:private valid-polarities #{:prefer :avoid})
(def ^:private max-examples-per-side 3)
(def ^:private max-example-chars 160)
(def ^:private max-signal-clause-chars 140)
(def ^:private default-min-confidence 0.6)
(def ^:private default-pack-budget 900)

(def ^:private stopword-terms
  #{"it" "this" "that" "these" "those" "here" "there" "them" "they"
    "something" "anything" "nothing" "everything" "stuff" "things"
    "one" "ones" "way" "now" "then" "just" "really" "very"})

(defn- store-path [] (str (fs/path (config/home) "state" "taste.edn")))
(defn- lock-path [] (str (fs/path (config/home) "state" "taste.edn.lock")))

(defn load-store
  "Read `<home>/state/taste.edn` safely, returning `{:rules {} :by-key {}}` when absent/corrupt."
  []
  (let [d (aio/read-edn-safe (store-path) {:rules {} :by-key {}})]
    (if (and (map? d) (map? (:rules d)))
      (merge {:by-key {}} d)
      {:rules {} :by-key {}})))

(defn- mutate! [f]
  (fs/create-dirs (fs/path (config/home) "state"))
  (aio/with-file-lock (lock-path)
    (fn []
      (let [cur (load-store)
            nxt (f cur)]
        (aio/write-private-file! (store-path) (pr-str nxt))
        nxt))))

(defn- sha8 [s]
  (let [md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes (str (or s "")) StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and 0xff (long %))) (take 4 bs)))))

(defn- norm-term [s]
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

(defn- normalize-terms [xs]
  (->> (cond
         (nil? xs) []
         (string? xs) (str/split xs #"[,;]+")
         (sequential? xs) xs
         :else [xs])
       (keep norm-term)
       distinct
       vec))

(defn- canonical-key [polarity rule]
  (let [slug (-> (str (or rule ""))
                 str/lower-case
                 (str/replace #"[^a-z0-9]+" "-")
                 (str/replace #"^-+|-+$" ""))]
    (str (name polarity) ":" (if (> (count slug) 72) (subs slug 0 72) slug))))

(defn- clip-str [s max-len]
  (let [t (str/trim (str (or s "")))]
    (if (> (count t) max-len)
      (str (subs t 0 (dec max-len)) "…")
      t)))

(defn- merge-examples [old-ex new-ex]
  (let [merge-side (fn [k]
                     (->> (concat (get old-ex k) (get new-ex k))
                          (keep #(let [c (clip-str % max-example-chars)]
                                   (when-not (str/blank? c) c)))
                          distinct
                          (take max-examples-per-side)
                          vec))]
    {:good (merge-side :good)
     :bad (merge-side :bad)}))

(defn- infer-domain [text]
  (let [lt (str/lower-case (str (or text "")))]
    (cond
      (re-find #"\b(?:css|html|innerhtml|dom|ui|layout|font|color|button|modal|web)\b" lt) :ui
      (re-find #"\b(?:reply|replies|chat|prose|tone|concise|brief|sycophancy|emoji|markdown|write)\b" lt) :prose
      (re-find #"\b(?:deploy|launchd|cron|docker|git|push|release|daemon|ssh|shell)\b" lt) :ops
      (re-find #"\b(?:clj|clojure|babashka|python|npm|yarn|rg|grep|test|tdd|repl|function|code|script|atomic)\b" lt) :code
      :else :general)))

;; ── Pure Passive Correction Extraction ───────────────────────────────────────

(defn- strip-fenced-code [text]
  (str/replace (str (or text "")) #"(?s)```.*?```" ""))

(defn- first-target-token [clause]
  (let [trimmed (-> (str (or clause ""))
                    str/trim
                    (str/replace #"^(?:the|a|an)\s+" ""))
        parts (str/split trimmed #"\s+")]
    (when (seq parts)
      (norm-term (first parts)))))

(defn- extract-line-signal [line]
  (let [clean (str/trim (str/replace (str (or line "")) #"^[-*•>\s]+" ""))]
    (when (and (not (str/blank? clean))
               (<= (count clean) max-signal-clause-chars)
               (not (str/ends-with? clean "?")))
      (let [sentence (str/trim (str/replace clean #"[.!;]+$" ""))]
        (cond
          ;; "Prefer X over Y ..." / "Use X instead of Y ..."
          (re-find #"(?i)^(?:please\s+)?(?:prefer|use)\s+([^,.;!?]+?)\s+(?:over|instead of)\s+([^,.;!?]+)$" sentence)
          (let [[_ raw-p raw-a] (re-find #"(?i)^(?:please\s+)?(?:prefer|use)\s+([^,.;!?]+?)\s+(?:over|instead of)\s+([^,.;!?]+)$" sentence)
                pt (first-target-token raw-p)
                at (first-target-token raw-a)]
            (when (and pt at (not= pt at))
              {:polarity :prefer
               :domain (infer-domain sentence)
               :rule sentence
               :prefer-terms [pt]
               :avoid-terms [at]
               :source :distilled}))

          ;; "Never use X ..." / "Don't use X ..." / "Avoid X ..." / "Stop using X ..."
          (re-find #"(?i)^(?:please\s+)?(?:never\s+use|don'?t\s+use|do\s+not\s+use|avoid\s+using|avoid|stop\s+using)\s+(.+)$" sentence)
          (let [[_ raw-a] (re-find #"(?i)^(?:please\s+)?(?:never\s+use|don'?t\s+use|do\s+not\s+use|avoid\s+using|avoid|stop\s+using)\s+(.+)$" sentence)
                at (first-target-token raw-a)]
            (when at
              {:polarity :avoid
               :domain (infer-domain sentence)
               :rule sentence
               :prefer-terms []
               :avoid-terms [at]
               :source :distilled}))

          ;; "Always use X ..."
          (re-find #"(?i)^(?:please\s+)?always\s+use\s+(.+)$" sentence)
          (let [[_ raw-p] (re-find #"(?i)^(?:please\s+)?always\s+use\s+(.+)$" sentence)
                pt (first-target-token raw-p)]
            (when pt
              {:polarity :prefer
               :domain (infer-domain sentence)
               :rule sentence
               :prefer-terms [pt]
               :avoid-terms []
               :source :distilled}))

          :else nil)))))

(defn extract-taste-signals
  "Pure deterministic extractor for explicit user preference/correction statements.
   Strips fenced code blocks and rejects questions, stopwords, and long rambles."
  [text]
  (let [stripped (strip-fenced-code text)]
    (->> (str/split stripped #"[\r\n]+|(?<=[.!])\s+")
         (keep extract-line-signal)
         distinct
         vec)))

;; ── Durable Store Operations ─────────────────────────────────────────────────

(defn get-rule [id]
  (get-in (load-store) [:rules (str id)]))

(defn- opposite-primary-conflict? [existing new-polarity new-prefers new-avoids]
  (and (nil? (:superseded-by existing))
       (not= (:polarity existing) new-polarity)
       (let [ex-terms (set (concat (:prefer-terms existing) (:avoid-terms existing)))
             new-terms (set (concat new-prefers new-avoids))]
         (boolean (seq (cset/intersection ex-terms new-terms))))))

(defn- free-rule-id [rules k]
  ;; A revision preserves its ID, so a formerly used key may hash to an occupied ID.
  (first (remove #(contains? rules %)
                 (map #(str "tst-" (sha8 (if (zero? %) k (str k ":" %)))) (range)))))

(defn record!
  "Record or reinforce a taste rule in `<home>/state/taste.edn`.
   Repeated keys reinforce `:confidence` asymptotically up to 0.99.
   Opposite-polarity rules overlapping primary terms supersede the older rule."
  [{:keys [rule polarity domain prefer-terms avoid-terms examples source pinned? confidence now-ms]
    :or {polarity :prefer source :explicit pinned? false now-ms (System/currentTimeMillis)}}]
  (let [r-text (clip-str rule 200)
        pol (let [k (keyword (or polarity :prefer))] (if (contains? valid-polarities k) k :prefer))
        dom (let [k (keyword (or domain (infer-domain r-text)))] (if (contains? valid-domains k) k :general))
        p-terms (normalize-terms prefer-terms)
        a-terms (normalize-terms avoid-terms)
        k (canonical-key pol r-text)
        init-conf (double (or confidence (if (= :distilled source) 0.65 0.85)))
        out (volatile! nil)]
    (when (str/blank? r-text)
      (throw (ex-info "Taste rule text cannot be blank" {:rule rule})))
    (mutate!
     (fn [st]
       (if-let [existing-id (get-in st [:by-key k])]
         (if-let [ex (get-in st [:rules existing-id])]
           (let [c (double (or (:confidence ex) init-conf))
                 next-c (min 0.99 (+ c (* 0.35 (- 1.0 c))))
                 merged (-> ex
                            (assoc :confidence next-c
                                   :updated/at-ms (long now-ms)
                                   :pinned? (or (:pinned? ex) (boolean pinned?))
                                   :superseded-by nil
                                   :prefer-terms (vec (distinct (concat (:prefer-terms ex) p-terms)))
                                   :avoid-terms (vec (distinct (concat (:avoid-terms ex) a-terms)))
                                   :examples (merge-examples (:examples ex) examples))
                            (update :reinforcements (fnil inc 1)))]
             (vreset! out merged)
             (assoc-in st [:rules existing-id] merged))
           st)
         (let [id (free-rule-id (:rules st) k)
               rec {:id id
                    :key k
                    :polarity pol
                    :domain dom
                    :rule r-text
                    :prefer-terms p-terms
                    :avoid-terms a-terms
                    :examples (merge-examples {:good [] :bad []} examples)
                    :confidence (min 0.99 (max 0.1 init-conf))
                    :reinforcements 1
                    :source (keyword (or source :explicit))
                    :pinned? (boolean pinned?)
                    :superseded-by nil
                    :created/at-ms (long now-ms)
                    :updated/at-ms (long now-ms)}
               st* (reduce-kv
                    (fn [acc rid existing]
                      (if (and (not= rid id)
                               (opposite-primary-conflict? existing pol p-terms a-terms))
                        (assoc-in acc [:rules rid :superseded-by] id)
                        acc))
                    st
                    (:rules st))]
           (vreset! out rec)
           (-> st*
               (assoc-in [:rules id] rec)
               (assoc-in [:by-key k] id))))))
    @out))

(defn- revision-error [message]
  (throw (ex-info message {::revision-error true})))

(defn- revise-rule [st id patch]
  (let [r (get-in st [:rules id])]
    (when-not (and r (nil? (:superseded-by r)))
      (revision-error "Revision requires an active taste rule ID"))
    (let [updated (-> r
                      (merge (dissoc patch :examples))
                      (update :examples merge (:examples patch)))
          k (canonical-key (:polarity r) (:rule updated))
          owner (get-in st [:by-key k])]
      (when (str/blank? (:rule updated))
        (revision-error "Taste rule text cannot be blank"))
      (when (and owner (not= owner id))
        (revision-error "Another taste rule already has that statement and polarity"))
      ;; Unlike record, revision must not supersede another rule.
      (when (and (some #(contains? patch %) [:prefer-terms :avoid-terms])
                 (some #(opposite-primary-conflict? % (:polarity r)
                                                   (:prefer-terms updated)
                                                   (:avoid-terms updated))
                       (vals (:rules st))))
        (revision-error "Revised terms conflict with an opposite-polarity active rule"))
      (-> st
          (update :by-key dissoc (:key r))
          (assoc-in [:by-key k] id)
          (assoc-in [:rules id]
                    (assoc updated :key k :updated/at-ms (System/currentTimeMillis)))))))

(defn- tool-revision [args]
  (let [fields {:rule [:rule #(clip-str % 200)]
                :prefer_terms [:prefer-terms normalize-terms]
                :avoid_terms [:avoid-terms normalize-terms]}
        patch (reduce-kv (fn [acc field [k normalize]]
                           (if (contains? args field)
                             (assoc acc k (normalize (get args field)))
                             acc))
                         {} fields)]
    (reduce (fn [acc [field side]]
              (if (contains? args field)
                (assoc-in acc [:examples side]
                          (get (merge-examples {} {side [(get args field)]}) side))
                acc))
            patch [[:good_example :good] [:bad_example :bad]])))

(defn distill-turn!
  "Extract and record taste signals from `:user/input` ONLY (never `:assistant/final`).
   Returns vector of recorded/reinforced taste rules."
  [{:keys [user/input]}]
  (if (str/blank? (str (or input "")))
    []
    (mapv record! (extract-taste-signals input))))

(defn list-rules
  "List taste rules sorted by pinned-first, then confidence descending."
  ([] (list-rules {}))
  ([{:keys [domain min-confidence include-superseded?]
     :or {min-confidence 0.0 include-superseded? false}}]
   (let [dom (when domain (keyword domain))]
     (->> (vals (:rules (load-store)))
          (filter (fn [r]
                    (and (or include-superseded? (nil? (:superseded-by r)))
                         (or (nil? dom) (= dom (:domain r)) (= :general (:domain r)))
                         (>= (double (or (:confidence r) 0.0)) (double min-confidence)))))
          (sort-by (juxt (comp not boolean :pinned?)
                         (comp - #(double (or (:confidence %) 0.0)))
                         :id))
          vec))))

(defn forget!
  "Delete a taste rule by ID. Pinned rules require `{:force? true}`."
  ([id] (forget! id {}))
  ([id {:keys [force?]}]
   (let [deleted? (volatile! false)]
     (mutate!
      (fn [st]
        (if-let [r (get-in st [:rules (str id)])]
          (if (and (:pinned? r) (not force?))
            st
            (do (vreset! deleted? true)
                (-> st
                    (update :rules dissoc (str id))
                    (update :by-key dissoc (:key r)))))
          st)))
     {:deleted? @deleted? :id (str id)})))

;; ── Mechanical Rubric Scoring & Bounded Context Packing ──────────────────────

(defn- term-present? [text term]
  (let [q (Pattern/quote (str term))
        re (re-pattern (str "(?i)(?<![A-Za-z0-9_])" q "(?![A-Za-z0-9_])"))]
    (boolean (re-find re (str (or text ""))))))

(defn score-output
  "Score candidate text/code against active learned taste rules.
   Returns `{:score 0..100 :passed? bool :violations [...] :matched-prefers [...] :checked-rules N}`."
  ([text] (score-output text {}))
  ([text {:keys [domain min-confidence] :or {min-confidence default-min-confidence}}]
   (let [rules (list-rules {:domain domain :min-confidence min-confidence})
         body (str (or text ""))
         violations (vec (for [r rules
                               t (:avoid-terms r)
                               :when (term-present? body t)]
                           {:rule-id (:id r)
                            :rule (:rule r)
                            :term t
                            :confidence (:confidence r)}))
         matched-prefers (vec (for [r rules
                                    t (:prefer-terms r)
                                    :when (term-present? body t)]
                                {:rule-id (:id r)
                                 :term t}))
         penalty (reduce + 0 (map (fn [{:keys [confidence]}]
                                    (long (Math/round (* 25.0 (double (or confidence 0.7))))))
                                  violations))
         score (max 0 (- 100 penalty))]
     {:score score
      :passed? (empty? violations)
      :violations violations
      :matched-prefers matched-prefers
      :checked-rules (count rules)})))

(def ^:private recall-filler
  (into stopword-terms ["always" "never" "prefer" "avoid" "instead" "use" "with" "over"
                        "please" "must" "should" "all" "for" "the" "and" "are" "not"
                        "in" "of" "on" "to" "or"]))

(defn- topical-phrases [text]
  (->> (re-seq #"[a-z0-9]+(?:[_.-][a-z0-9]+)*" (str/lower-case text))
       (partition 2 1)
       (remove #(some (fn [word] (or (< (count word) 2) (recall-filler word))) %))
       (map vec)))

(defn- recall-evidence [rule query query-phrases]
  (let [terms (distinct (concat (:prefer-terms rule) (:avoid-terms rule)))]
    (cond
      (:pinned? rule) {:reason :pinned}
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

(defn- recall-preview
  [query {:keys [budget-chars min-confidence domain]
          :or {budget-chars default-pack-budget min-confidence default-min-confidence}}]
  (let [active (list-rules {:domain domain :min-confidence min-confidence})
        query (str query)
        query-phrases (set (topical-phrases query))
        ranked (->> active
                    (keep (fn [r] (when-let [evidence (recall-evidence r query query-phrases)]
                                    [r (assoc evidence :rule-id (:id r))])))
                    (sort-by (fn [[r {:keys [reason matches]}]]
                               [({:pinned 0 :term 1 :phrase 2} reason)
                                (- (count matches)) (- (:confidence r)) (:id r)])))
        {:keys [lines]} (reduce (fn [{:keys [size] :as acc} [r evidence]]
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

(defn pack-context
  "Recall pinned rules and task-relevant active rules within the character budget.
   Returns nil when no eligible rule fits."
  ([query] (pack-context query {}))
  ([query opts] (:context (recall-preview query opts))))

(defn stats []
  (let [all (vals (:rules (load-store)))
        active (remove :superseded-by all)]
    {:total (count all)
     :active (count active)
     :superseded (count (filter :superseded-by all))
     :pinned (count (filter :pinned? active))
     :by-domain (frequencies (map :domain active))
     :by-polarity (frequencies (map :polarity active))}))

(defn format-report []
  (let [s (stats)
        rules (list-rules {})]
    (str "Taste Profile — active=" (:active s) " pinned=" (:pinned s) " superseded=" (:superseded s) "\n"
         (if (empty? rules)
           "(no active taste rules)"
           (str/join "\n"
                     (map (fn [r]
                            (format "• %s [%s/%s conf=%.2f x%d%s] %s"
                                    (:id r) (name (:domain r)) (name (:polarity r))
                                    (double (:confidence r)) (long (:reinforcements r))
                                    (if (:pinned? r) " PIN" "")
                                    (:rule r)))
                          rules))))))

;; ── Native Agent Tool Handler & CLI ──────────────────────────────────────────

(defn handle-tool
  "Native `taste_profile` tool handler wired into `autonomy-wiring/tool-handlers`."
  [args]
  (let [act (str (or (:action args) "list"))]
    (case act
      "record"
      (let [r (record! {:rule (:rule args)
                        :polarity (keyword (or (:polarity args) "prefer"))
                        :domain (when (:domain args) (keyword (:domain args)))
                        :prefer-terms (:prefer_terms args)
                        :avoid-terms (:avoid_terms args)
                        :examples {:good (when (:good_example args) [(:good_example args)])
                                   :bad (when (:bad_example args) [(:bad_example args)])}
                        :pinned? (boolean (:pinned args))
                        :source :explicit})]
        (common/ok-result "taste_profile" {:rule r :output (str "Recorded taste rule " (:id r))}))

      "revise"
      (try
        (let [id (:id args)
              patch (tool-revision args)]
          (when (empty? patch)
            (revision-error "Supply at least one field to revise"))
          (let [r (get-in (mutate! #(revise-rule % id patch)) [:rules id])]
            (common/ok-result "taste_profile" {:rule r :output (str "Revised taste rule " id)})))
        (catch clojure.lang.ExceptionInfo ex
          (if (::revision-error (ex-data ex))
            (common/error-result "taste_profile" (ex-message ex) {})
            (throw ex))))

      "list"
      (let [rs (list-rules {:domain (:domain args)})]
        (common/ok-result "taste_profile" {:rules rs :output (format-report)}))

      "score"
      (let [res (score-output (str (or (:text args) "")) {:domain (:domain args)})]
        (common/ok-result "taste_profile" {:result res
                                           :output (str "Taste score: " (:score res) "/100 (violations=" (count (:violations res)) ")")}))

      "pack"
      (let [preview (recall-preview (:query args) {:domain (:domain args)})
            context (or (:context preview) "")]
        (common/ok-result "taste_profile"
                          (assoc preview :context context :output (if (seq context) context "(empty)"))))

      "forget"
      (let [res (forget! (str (:id args)) {:force? (boolean (:force args))})]
        (common/ok-result "taste_profile" {:result res :output (str "Deleted=" (:deleted? res))}))

      (common/error-result "taste_profile" (str "Unknown taste_profile action: " act) {}))))

(defn -main [& args]
  (let [[cmd & more] args
        arg (str/join " " more)]
    (case cmd
      "list" (println (format-report))
      "stats" (println (pr-str (stats)))
      "record" (println (pr-str (record! {:rule arg :source :explicit})))
      "score" (println (pr-str (score-output arg {})))
      "pack" (println (or (pack-context arg {}) "(empty)"))
      "forget" (println (pr-str (forget! arg {:force? true})))
      (println (format-report)))))
