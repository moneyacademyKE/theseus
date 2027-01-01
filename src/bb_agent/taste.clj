(ns bb-agent.taste
  "Structured, inspectable Taste Profile for Theseus (v1.119.0, ADR 0130).

   Stores typed operator preferences in atomic `<home>/state/taste.edn` with
   polarity (`:prefer` | `:avoid`), domain (`:code` | `:prose` | `:ui` | `:ops` | `:general`),
   mechanical terms (`:prefer-terms`, `:avoid-terms`), bounded exemplars (`:good`/`:bad`),
   asymptotic confidence reinforcement, and opposite-polarity supersession.

   Recall evaluation is separate from atomic store mutations."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.blood-taste-scope :as scope]
            [bb-agent.config :as config]
            [bb-agent.security :as sec]
            [bb-agent.taste-recall :as recall]
            [bb-agent.tool.common :as common]
            [cheshire.core :as json]
            [clojure.set :as cset]
            [clojure.string :as str])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)))

(def ^:private valid-domains #{:code :prose :ui :ops :general})
(def ^:private valid-polarities #{:prefer :avoid})
(def ^:private max-examples-per-side 3)
(def ^:private max-example-chars 160)
(def ^:private max-signal-clause-chars 140)
(def ^:private default-min-confidence 0.6)
(def ^:private default-pack-budget 900)

(defn- store-path [] (str (fs/path (config/home) "state" "taste.edn")))
(defn- lock-path [] (str (fs/path (config/home) "state" "taste.edn.lock")))

(defn load-store
  "Read `<home>/state/taste.edn` safely, returning `{:rules {} :by-key {}}` when absent/corrupt."
  []
  (let [d (aio/read-edn-cached (store-path) {:rules {} :by-key {}})]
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

(defn- normalize-recall-terms [xs]
  (into [] (take 8) (recall/normalize-terms xs)))

(defn- edit-error [message]
  (throw (ex-info message {::edit-error true})))

(defn- normalize-conditions [field terms]
  (let [hint (str (name field) " must be a list of up to 8 usable words or phrases")]
    (when-not (and (sequential? terms) (<= (count terms) 8)
                   (every? #(and (string? %) (recall/norm-term %)) terms))
      (edit-error hint))
    (recall/normalize-terms terms)))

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

(defn- extract-line-signal [line]
  (let [clean (str/trim (str/replace (str (or line "")) #"^[-*•>\s]+" ""))]
    (when (and (not (str/blank? clean))
               (<= (count clean) max-signal-clause-chars)
               (not (str/starts-with? clean "/"))
               (not (str/ends-with? clean "?"))
               (not (recall/one-off-clause? clean))
               (not (recall/no-persist-clause? clean)))
      (let [sentence (recall/strip-durable-framing (str/trim (str/replace clean #"[.!;]+$" "")))]
        (cond
          (re-find #"(?i)^(?:please\s+)?(?:prefer|use)\s+([^,.;!?]+?)\s+(?:over|instead of)\s+([^,.;!?]+)$" sentence)
          (let [[_ raw-p raw-a] (re-find #"(?i)^(?:please\s+)?(?:prefer|use)\s+([^,.;!?]+?)\s+(?:over|instead of)\s+([^,.;!?]+)$" sentence)
                pt (recall/first-target-term raw-p)
                at (recall/first-target-term raw-a)]
            (when (and pt at (not= pt at))
              {:polarity :prefer :domain (infer-domain sentence) :rule sentence
               :prefer-terms [pt] :avoid-terms [at] :source :distilled}))

          (re-find #"(?i)^(?:please\s+)?(?:never\s+use|don'?t\s+use|do\s+not\s+use|avoid\s+using|avoid|stop\s+using)\s+(.+)$" sentence)
          (let [[_ raw-a] (re-find #"(?i)^(?:please\s+)?(?:never\s+use|don'?t\s+use|do\s+not\s+use|avoid\s+using|avoid|stop\s+using)\s+(.+)$" sentence)
                at (recall/first-target-term raw-a)]
            (when at
              {:polarity :avoid :domain (infer-domain sentence) :rule sentence
               :prefer-terms [] :avoid-terms [at] :source :distilled}))

          (re-find #"(?i)^(?:please\s+)?always\s+use\s+(.+)$" sentence)
          (let [[_ raw-p] (re-find #"(?i)^(?:please\s+)?always\s+use\s+(.+)$" sentence)
                pt (recall/first-target-term raw-p)]
            (when pt
              {:polarity :prefer :domain (infer-domain sentence) :rule sentence
               :prefer-terms [pt] :avoid-terms [] :source :distilled}))

          :else (recall/extract-natural-line-signal sentence infer-domain))))))

(defn extract-taste-signals-clj
  "Pure Clojure reference extractor for explicit user preference/correction
   statements. Strips group-history wrappers and fenced code blocks; rejects
   slash commands, oversized pasted prompts (> 1200 chars), questions,
   stopwords, and long rambles."
  [text]
  (let [cleaned (recall/strip-group-history (strip-fenced-code text))]
    (if (or (str/blank? cleaned) (> (count cleaned) 1200))
      []
      (->> (str/split cleaned #"[\r\n]+|(?<=[.!])\s+")
           (keep extract-line-signal)
           distinct
           vec))))

(defn- native-signal->clj
  "Keywordize the enum-valued fields of one native JSON signal map. Keys are
   already keywords courtesy of `json/parse-string`."
  [m]
  (when (map? m)
    (reduce (fn [acc k]
              (let [v (get m k)]
                (if (string? v) (assoc acc k (keyword v)) acc)))
            m [:polarity :domain :source])))

(def ^:private group-history-open "[Recent group history")
(def ^:private group-history-close "--- end history ---]")

(defn- group-history-wrapped?
  "Cheap structural test matching the anchored wrapper regex in
   `recall/strip-group-history`: only a string that opens with the wrapper can
   be rewritten by it."
  [s]
  (and (str/starts-with? s group-history-open)
       (str/includes? s group-history-close)))

(defn- native-input
  "Text handed to the native engine.

   The native engine strips fenced code blocks itself, but its group-history
   wrapper handling keeps the wrapper and drops the operator's message - the
   inverse of the Clojure reference. Normalizing the wrapper here gives both
   engines the same input, so native output and the reference agree."
  [text]
  (let [s (str (or text ""))]
    (if (group-history-wrapped? s)
      (recall/strip-group-history s)
      s)))

(defn extract-taste-signals
  "Native-first extractor for explicit user preference/correction statements.

   Prefers the Blood engine (`bb-agent.blood-taste-scope/extract-native`) and
   falls back to the pure Clojure reference when the engine abstains on
   non-ASCII input or the native library is unavailable."
  [text]
  (let [input (native-input text)
        native (scope/extract-native input)]
    (cond
      (= :bb-agent.blood-taste-scope/abstain native) (extract-taste-signals-clj input)
      (= :bb-agent.blood-taste-scope/unavailable native) (extract-taste-signals-clj input)
      (= "[]" native) []
      (string? native)
      (let [parsed (try (json/parse-string native true) (catch Throwable _ nil))]
        (if (vector? parsed)
          (mapv native-signal->clj parsed)
          (extract-taste-signals-clj input)))
      :else (extract-taste-signals-clj input))))

;; ── Durable Store Operations ─────────────────────────────────────────────────

(defn get-rule [id]
  (get-in (load-store) [:rules (str id)]))

(defn- free-rule-id [rules k]
  ;; A revision preserves its ID, so a formerly used key may hash to an occupied ID.
  (first (remove #(contains? rules %)
                 (map #(str "tst-" (sha8 (if (zero? %) k (str k ":" %)))) (range)))))

(defn record!
  "Record or reinforce a taste rule in `<home>/state/taste.edn`.
   Repeated keys reinforce `:confidence` asymptotically up to 0.99.
   Rules with overlapping scopes and crossed prefer/avoid terms supersede older rules (ADR 0234)."
  [{:keys [rule polarity domain prefer-terms avoid-terms recall-terms examples source provenance exposure user-messages pinned? confidence now-ms]
    :or {polarity :prefer source :explicit pinned? false now-ms (System/currentTimeMillis)}
    :as args}]
  (let [r-text (clip-str rule 200)
        prov (keyword (or provenance source :explicit))
        untrusted? (or (#{:web :group :external :untrusted} prov) (:external? exposure) (:suspicious? exposure))
        verdict (when-not (str/blank? r-text) (sec/memory-trust-verdict r-text exposure user-messages))
        eff-pinned? (and (not untrusted?) (boolean pinned?))
        pol (let [k (keyword (or polarity :prefer))] (if (contains? valid-polarities k) k :prefer))
        dom (let [k (keyword (or domain (infer-domain r-text)))] (if (contains? valid-domains k) k :general))
        p-terms (recall/normalize-terms prefer-terms)
        a-terms (recall/normalize-terms avoid-terms)
        scope (reduce (fn [acc field] (if (contains? args field) (assoc acc field (normalize-conditions field (get args field))) acc))
                      {} [:require-terms :exclude-terms])
        cues (when (some? recall-terms) (normalize-recall-terms recall-terms))
        k (canonical-key pol r-text)
        init-conf (double (or confidence (if (= :distilled source) 0.65 0.85)))
        out (volatile! nil)]
    (when (str/blank? r-text)
      (throw (ex-info "Taste rule text cannot be blank" {:rule rule})))
    (if (and verdict (not (:allowed? verdict)))
      {:blocked? true :reason (:reason verdict) :verdict verdict}
      (do (mutate!
           (fn [st]
             (if-let [existing-id (get-in st [:by-key k])]
               (if-let [ex (get-in st [:rules existing-id])]
                 (let [c (double (or (:confidence ex) init-conf))
                       next-c (min 0.99 (+ c (* 0.35 (- 1.0 c))))
                       merged (-> ex
                                  (assoc :confidence next-c :updated/at-ms (long now-ms)
                                         :pinned? (or (:pinned? ex) eff-pinned?) :superseded-by nil
                                         :prefer-terms (vec (distinct (concat (:prefer-terms ex) p-terms)))
                                         :avoid-terms (vec (distinct (concat (:avoid-terms ex) a-terms)))
                                         :examples (merge-examples (:examples ex) examples))
                                  (merge scope) (dissoc :held? :held/at-ms :held/prior-confidence :held/reason)
                                  (cond-> cues (assoc :recall-terms cues)) (update :reinforcements (fnil inc 1)))]
                   (vreset! out merged) (assoc-in st [:rules existing-id] merged))
                 st)
               (let [id (free-rule-id (:rules st) k)
                     rec (cond-> {:id id :key k :polarity pol :domain dom :rule r-text :provenance prov
                                  :prefer-terms p-terms :avoid-terms a-terms
                                  :examples (merge-examples {:good [] :bad []} examples)
                                  :confidence (min 0.99 (max 0.1 init-conf)) :reinforcements 1
                                  :source (keyword (or source :explicit)) :pinned? eff-pinned?
                                  :superseded-by nil :created/at-ms (long now-ms) :updated/at-ms (long now-ms)}
                           cues (assoc :recall-terms cues)
                     (seq scope) (merge scope))
               st* (reduce-kv
                    (fn [acc rid existing]
                      (if (and (not= rid id) (recall/rules-conflict? existing rec))
                        (assoc-in acc [:rules rid :superseded-by] id)
                        acc))
                    st
                    (:rules st))]
           (vreset! out rec)
           (-> st*
               (assoc-in [:rules id] rec)
               (assoc-in [:by-key k] id))))))
        @out))))

(defn- revise-rule [st id patch]
  (let [r (get-in st [:rules id])]
    (when-not (and r (nil? (:superseded-by r)))
      (edit-error "Revision requires an active taste rule ID"))
    (let [updated (-> r
                      (merge (dissoc patch :examples))
                      (update :examples merge (:examples patch)))
          k (canonical-key (:polarity r) (:rule updated))
          owner (get-in st [:by-key k])]
      (when (str/blank? (:rule updated))
        (edit-error "Taste rule text cannot be blank"))
      (when (and owner (not= owner id))
        (edit-error "Another taste rule already has that statement and polarity"))
      (when (seq (cset/intersection (set (:prefer-terms updated)) (set (:avoid-terms updated))))
        (edit-error "Revised rule cannot both prefer and avoid the same term"))
      ;; Unlike record, revision must not supersede another rule.
      (when (and (some #(contains? patch %) [:prefer-terms :avoid-terms :require-terms :exclude-terms])
                 (some #(and (not= (:id %) id) (recall/rules-conflict? % updated))
                       (vals (:rules st))))
        (edit-error "Revised terms conflict with an active rule"))
      (-> st
          (update :by-key dissoc (:key r))
          (assoc-in [:by-key k] id)
          (assoc-in [:rules id]
                    (assoc updated :key k :updated/at-ms (System/currentTimeMillis)))))))

(defn- tool-revision [args]
  (let [fields {:rule [:rule #(clip-str % 200)]
                :prefer_terms [:prefer-terms recall/normalize-terms]
                :avoid_terms [:avoid-terms recall/normalize-terms]
                :recall_terms [:recall-terms normalize-recall-terms]
                :require_terms [:require-terms #(normalize-conditions :require-terms %)]
                :exclude_terms [:exclude-terms #(normalize-conditions :exclude-terms %)]}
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

(defn- select-rules [st {:keys [domain min-confidence include-superseded? now-ms]
                         :or {min-confidence 0.0 include-superseded? false}}]
  (let [dom (when domain (keyword domain))
        now (long (or now-ms (System/currentTimeMillis)))]
    (->> (vals (:rules st))
         (filter (fn [r]
                   (and (or include-superseded? (nil? (:superseded-by r)))
                        (or (nil? dom) (= dom (:domain r)) (= :general (:domain r)))
                        (>= (recall/effective-confidence r now) (double min-confidence)))))
         (sort-by (juxt (comp not boolean :pinned?) #(- (recall/effective-confidence % now)) :id))
         vec)))

(defn list-rules
  "List taste rules sorted by pinned-first, then confidence descending."
  ([] (list-rules {}))
  ([opts] (select-rules (load-store) opts)))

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

(defn score-output
  "Score candidate text/code against active learned taste rules. With a task
   query, score recall-eligible rules before packing; no match means no score."
  ([text] (score-output text {}))
  ([text {:keys [domain min-confidence query] :or {min-confidence default-min-confidence}}]
   (when (and (some? query) (str/blank? query))
     (edit-error "Supply a nonblank task query for scoped scoring"))
   (recall/score-output text
                        (list-rules {:domain domain :min-confidence min-confidence})
                        query)))

(defn- recall-preview
  [query {:keys [budget-chars min-confidence domain]
          :or {budget-chars default-pack-budget min-confidence default-min-confidence}}]
  (recall/preview (list-rules {:domain domain :min-confidence min-confidence})
                  query budget-chars))

(defn- explain-recall [query {:keys [domain id]}]
  (when (str/blank? query)
    (edit-error "Provide the task as a nonblank query"))
  (recall/explain (list-rules {:domain domain :min-confidence default-min-confidence})
                  query default-pack-budget id))

(defn pack-context
  "Recall pinned rules and task-relevant active rules within the character budget.
   Returns nil when no eligible rule fits."
  ([query] (pack-context query {}))
  ([query opts] (:context (recall-preview query opts))))

(defn stats []
  (let [all (vals (:rules (load-store))) active (remove :superseded-by all)]
    {:total (count all) :active (count active)
     :superseded (count (filter :superseded-by all))
     :pinned (count (filter :pinned? active))
     :by-domain (frequencies (map :domain active))
     :by-polarity (frequencies (map :polarity active))}))

(defn format-report []
  (let [s (stats) rules (list-rules {})]
    (str "Taste Profile — active=" (:active s) " pinned=" (:pinned s) " superseded=" (:superseded s) "\n"
         (if (empty? rules)
           "(no active taste rules)"
           (str/join "\n"
                     (map (fn [r]
                            (format "• %s [%s/%s conf=%.2f x%d%s] %s"
                                    (:id r) (name (:domain r)) (name (:polarity r))
                                    (double (:confidence r)) (long (:reinforcements r))
                                    (if (:pinned? r) " PIN" "")
                                    (str (:rule r)
                                         (when (seq (:require-terms r)) (str " | recall requires " (pr-str (:require-terms r))))
                                         (when (seq (:exclude-terms r)) (str " | recall excludes " (pr-str (:exclude-terms r)))))))
                          rules))))))

;; ── Native Agent Tool Handler & CLI ──────────────────────────────────────────

(defn- with-edit-result [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo ex
         (if (::edit-error (ex-data ex)) (common/error-result "taste_profile" (ex-message ex) {}) (throw ex)))))

(defn handle-tool
  "Native `taste_profile` tool handler wired into `autonomy-wiring/tool-handlers`."
  [args]
  (let [act (str (or (:action args) "list"))]
    (case act
      "record"
      (with-edit-result
        #(let [r (record! (cond-> {:rule (:rule args)
                                   :polarity (keyword (or (:polarity args) "prefer"))
                                   :domain (when (:domain args) (keyword (:domain args)))
                                   :prefer-terms (:prefer_terms args)
                                   :avoid-terms (:avoid_terms args)
                                   :examples {:good (when (:good_example args) [(:good_example args)])
                                              :bad (when (:bad_example args) [(:bad_example args)])}
                                   :recall-terms (:recall_terms args)
                                   :pinned? (boolean (:pinned args))
                                   :source :explicit}
                            (contains? args :require_terms) (assoc :require-terms (:require_terms args))
                            (contains? args :exclude_terms) (assoc :exclude-terms (:exclude_terms args))))]
           (common/ok-result "taste_profile" {:rule r :output (str "Recorded taste rule " (:id r))})))

      ("revise" "compare")
      (with-edit-result
        (fn []
          (let [id (:id args)
                patch (tool-revision args)]
            (when (empty? patch)
              (edit-error "Supply at least one field to revise"))
            (if (= act "compare")
              (let [queries (:queries args)
                    _ (when-not (recall/comparison-queries? queries)
                        (edit-error "Supply 1–8 nonblank task queries of at most 2000 characters each"))
                    st (load-store)
                    opts {:domain (:domain args) :min-confidence default-min-confidence}
                    rows (recall/compare-packing (select-rules st opts)
                                                 (select-rules (revise-rule st id patch) opts)
                                                 queries default-pack-budget id)]
                (common/ok-result "taste_profile" {:rows rows :output (pr-str rows)}))
              (let [r (get-in (mutate! #(revise-rule % id patch)) [:rules id])]
                (common/ok-result "taste_profile" {:rule r :output (str "Revised taste rule " id)}))))))

      "list"
      (let [rs (list-rules {:domain (:domain args)})]
        (common/ok-result "taste_profile" {:rules rs :output (format-report)}))
      "score"
      (with-edit-result
        #(let [res (score-output (:text args) (select-keys args [:domain :query]))]
           (common/ok-result "taste_profile"
                             {:result res
                              :output (if (nil? (:score res))
                                        "Taste score unavailable: no rules matched the task."
                                        (str "Taste score: " (:score res) "/100 (rules=" (:checked-rules res)
                                             ", violations=" (count (:violations res)) ")"))})))
      "pack"
      (let [preview (recall-preview (:query args) {:domain (:domain args)})
            context (or (:context preview) "")]
        (common/ok-result "taste_profile"
                          (assoc preview :context context :output (if (seq context) context "(empty)"))))
      "explain"
      (with-edit-result
        #(let [report (explain-recall (:query args) args)]
           (common/ok-result "taste_profile" (assoc report :output (pr-str report)))))
      "audit"
      (let [report (recall/audit-rules (select-rules (load-store) {:domain (:domain args) :min-confidence 0.0}))]
        (common/ok-result "taste_profile" (assoc report :output (pr-str report))))
      "rank"
      (with-edit-result
        #(let [cands (:candidates args)
               q (:query args)
               _ (when-not (recall/rank-candidates? cands) (edit-error "Supply 2–8 nonblank candidate strings of at most 8000 characters each"))
               _ (when (and (contains? args :query) (or (not (string? q)) (str/blank? q))) (edit-error "Query cannot be blank"))
               res (recall/rank-outputs cands (select-rules (load-store) {:domain (:domain args) :min-confidence default-min-confidence}) q)]
           (common/ok-result "taste_profile" (assoc res :output (pr-str res)))))
      "compliance"
      (let [rep ((requiring-resolve 'bb-agent.taste-loop/compliance-report))]
        (common/ok-result "taste_profile" (assoc rep :output ((requiring-resolve 'bb-agent.taste-loop/format-compliance)))))
      "prune"
      (let [res ((requiring-resolve 'bb-agent.taste-loop/prune-stale!)
                 {:dry-run? (boolean (:dry_run args)) :min-effective (:min_effective args)})]
        (common/ok-result "taste_profile" (assoc res :output (pr-str res))))
      "sync"
      (let [res ((requiring-resolve 'bb-agent.taste-loop/sync-knowledge!))]
        (common/ok-result "taste_profile" (assoc res :output (str "Synced " (:count res) " taste rule(s) -> " (:path res)))))
      "forget"
      (let [res (forget! (str (:id args)) {:force? (boolean (:force args))})]
        (common/ok-result "taste_profile" {:result res :output (str "Deleted=" (:deleted? res))}))
      (common/error-result "taste_profile" (str "Unknown taste_profile action: " act) {}))))

(defn lint-rules
  ([] (recall/lint-rules (select-rules (load-store) {:min-confidence 0.0})))
  ([rules] (recall/lint-rules rules)))

(defn -main [& args]
  (let [[cmd & more] args arg (str/join " " more)]
    (case cmd
      "list" (println (format-report))
      "stats" (println (pr-str (stats)))
      "lint" (println (pr-str (lint-rules)))
      "record" (println (pr-str (record! {:rule arg :source :explicit})))
      "score" (println (pr-str (score-output arg {})))
      "score-for" (println (pr-str (score-output (str/join " " (rest more)) {:query (or (first more) "")})))
      "pack" (println (or (pack-context arg {}) "(empty)"))
      "explain" (println (pr-str (explain-recall arg {})))
      "audit" (println (pr-str (recall/audit-rules (select-rules (load-store) {:min-confidence 0.0}))))
      "compliance" (println ((requiring-resolve 'bb-agent.taste-loop/format-compliance)))
      "backfill" (println (pr-str ((requiring-resolve 'bb-agent.taste-loop/backfill-from-sessions!)
                                   {:dry-run? (boolean (some #{"--dry-run"} more))})))
      "prune" (println (pr-str ((requiring-resolve 'bb-agent.taste-loop/prune-stale!)
                                {:dry-run? (boolean (some #{"--dry-run"} more))})))
      "hold" (println (pr-str ((requiring-resolve 'bb-agent.taste-loop/hold-misleading!)
                                {:dry-run? (boolean (some #{"--dry-run"} more))})))
      "sync" (let [{:keys [path count]} ((requiring-resolve 'bb-agent.taste-loop/sync-knowledge!))]
               (println (str "Synced " count " taste rule(s) -> " path)))
      "forget" (println (pr-str (forget! arg {:force? true})))
      (println (format-report)))))
