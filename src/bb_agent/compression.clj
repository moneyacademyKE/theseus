(ns bb-agent.compression
  "Hierarchical context compaction for long conversations.

   Pure compaction mechanics plus an atomic EDN checkpoint sidecar
   (`state/session-compaction/<id>.edn`):
   - Unified 4 chars/token estimation matching `bb-agent.brain`.
   - Model-aware history budget minus actual system-prompt overhead.
   - Deterministic 1-line tool-result breadcrumbs instead of blind erasure.
   - Structured memory ledger (:facts, :decisions, :files, :pending) merged
     additively keeping the newest bounded tail, with plain-prose fallback.
   - Turn-range provenance tags ([Turns A-B]) aligned with `session/load-turn-range`.
   - Persistent rolling checkpoints (max 3 tiers) so unchanged history is
     never re-summarized on every turn.
   - Pure set-diff `retention-report` for verifying multi-tier fact retention."
  (:require [babashka.fs :as fs]
            [bb-agent.aci :as aci]
            [bb-agent.compression-budget :as budget]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def default-max-structured-items 12)
(def max-tiers 3)
(def max-ancient-chars 2400)

(def chars-per-token budget/chars-per-token)
(def default-model-tokens budget/default-model-tokens)
(def min-history-chars budget/min-history-chars)
(def max-default-history-chars budget/max-default-history-chars)
(def model-context-tokens budget/model-context-tokens)
(def bounded-output-tokens budget/bounded-output-tokens)
(def calibrate-token-report budget/calibrate-token-report)
(def history-budget-chars budget/history-budget-chars)
(def count-chars budget/count-chars)
(def estimate-tokens budget/estimate-tokens)
(def prune-old-tool-results budget/prune-old-tool-results)
(def prune-selected-tool-outputs budget/prune-selected-tool-outputs)
(def emergency-trim-history budget/emergency-trim-history)

(defn find-boundaries
  "Returns [head-end tail-start]. The first `protect-first` messages
  are always kept; walking backwards from the end, messages stay kept
  until `tail-char-budget` is exhausted."
  [messages protect-first tail-char-budget]
  (let [head-end (min protect-first (count messages))
        tail-indices (loop [msgs (reverse (subvec messages head-end))
                            acc-chars 0
                            indices []
                            idx-from-end 0]
                       (if (empty? msgs)
                         indices
                         (let [chars (budget/message-chars (first msgs))]
                           (if (> (+ acc-chars chars) tail-char-budget)
                             indices
                             (recur (rest msgs)
                                    (+ acc-chars chars)
                                    (conj indices (- (count messages) 1 idx-from-end))
                                    (inc idx-from-end))))))
        tail-start (if (empty? tail-indices)
                     (count messages)
                     (apply min tail-indices))]
    [head-end tail-start]))

(def ^:private structured-fields [:facts :decisions :files :failed :pending])

(def empty-structured-memory
  {:facts [] :decisions [] :files [] :failed [] :pending []})

(defn- normalize-items [coll]
  (if (sequential? coll)
    (->> coll
         (map #(str/trim (str %)))
         (remove str/blank?)
         vec)
    []))

(defn parse-summary-response
  "Parse an LLM compaction reply. Accepts either an EDN map with :summary and
   optional :facts/:decisions/:files/:pending vectors, or plain prose (which
   falls back cleanly with empty structured vectors)."
  [raw]
  (let [text (str/trim (str (or raw "")))
        parsed (try
                 (let [v (edn/read-string text)]
                   (when (and (map? v) (string? (:summary v))) v))
                 (catch Exception _ {:parse-fallback? true}))]
    (if (and parsed (not (:parse-fallback? parsed)))
      {:summary (str/trim (:summary parsed))
       :facts (normalize-items (:facts parsed))
       :decisions (normalize-items (:decisions parsed))
       :files (normalize-items (:files parsed))
       :failed (normalize-items (:failed parsed))
       :pending (normalize-items (:pending parsed))}
      {:summary text
       :facts []
       :decisions []
       :files []
       :failed []
       :pending []})))

(defn- merge-tail-dedupe [prev next-items max-items]
  (let [combined (concat (normalize-items prev) (normalize-items next-items))
        ;; Keep the newest occurrence order so updated items stay in the tail.
        deduped (->> (reverse combined)
                     distinct
                     reverse
                     vec)]
    (if (> (count deduped) max-items)
      (vec (take-last max-items deduped))
      deduped)))

(defn merge-structured-memory
  "Merge two structured memory maps additively, deduplicating and keeping
   the newest bounded tail per field (never freezing oldest items)."
  ([prev next-mem]
   (merge-structured-memory prev next-mem default-max-structured-items))
  ([prev next-mem max-items]
   (reduce (fn [acc k]
             (assoc acc k (merge-tail-dedupe (get prev k) (get next-mem k) max-items)))
           empty-structured-memory
           structured-fields)))

(defn retention-report
  "Pure set-diff check of structured-memory retention across compaction foldovers.
   Returns {:tracked n :retained m :dropped #{...} :retention-rate double}."
  [before-mem after-mem]
  (let [all-items (fn [m]
                    (->> structured-fields
                         (mapcat #(normalize-items (get m %)))
                         set))
        before-set (all-items before-mem)
        after-set (all-items after-mem)
        dropped (into #{} (remove after-set before-set))
        tracked (count before-set)
        retained (- tracked (count dropped))]
    {:tracked tracked
     :retained retained
     :dropped dropped
     :retention-rate (if (zero? tracked) 1.0 (/ (double retained) tracked))}))

(defn- format-structured-memory [mem]
  (let [sections (keep (fn [[label k]]
                         (let [items (normalize-items (get mem k))]
                           (when (seq items)
                             (str label ": " (str/join " | " items)))))
                       [["Facts" :facts]
                        ["Decisions" :decisions]
                        ["Files" :files]
                        ["Failed/Rejected" :failed]
                        ["Pending" :pending]])]
    (when (seq sections)
      (str "[Structured Memory]\n" (str/join "\n" sections)))))

(defn- format-compaction-message [tiers structured-memory]
  (let [tier-blocks (mapv (fn [{:keys [from to text]}]
                            (str "[Turns " from "-" to "]\n" text))
                          tiers)
        mem-block (format-structured-memory structured-memory)]
    {:role :user
     :content (str "[SYSTEM: CONTEXT COMPACTION]\n"
                   "History summarized to save context. Original goal and latest turns preserved.\n"
                   "Use read_session_turns(from, to) for verbatim turns, or read_session_turns(query) to find earlier dialogue by literal text. Repeat the query with the returned next-from as from to continue. If the tool is not listed, look up read_session_turns via tool discovery.\n\n"
                   "SUMMARY OF PREVIOUS WORK:\n"
                   (str/join "\n\n" tier-blocks)
                   (when mem-block (str "\n\n" mem-block)))}))

(defn summarize-middle
  "Ask `call-llm-fn` (prompt-string -> summary-string) to compress the
  middle turns, updating `previous-summary` when present."
  [middle previous-summary call-llm-fn]
  (let [turn (fn [msg]
               (str "[" (some-> (:role msg) name) "] "
                    (subs (str (:content msg))
                          0 (min 500 (count (str (:content msg)))))))
        prompt (str "Summarize these conversation turns for an AI agent to continue its work.\n"
                    "Return an EDN map {:summary \"...\" :facts [...] :decisions [...] :files [...] :failed [...] :pending [...]}\n"
                    "(or plain text with sections: Goal, Progress, Key Decisions, Files Modified, Failed/Rejected, Next Steps).\n\n"
                    (when (not (str/blank? previous-summary))
                      (str "Previous summary to update:\n" previous-summary "\n\n"))
                    "Turns to summarize:\n"
                    (str/join "\n" (map turn (filter map? middle))))]
    (str (or (call-llm-fn prompt) ""))))

(defn should-compress?
  "True when the estimated token count exceeds `threshold-tokens`."
  [messages threshold-tokens]
  (> (estimate-tokens messages) threshold-tokens))

(defn compress
  "Compact `messages` (vector of theseus chat maps). Options:
    :protect-first    messages always kept at the head
    :tail-char-budget chars of recent turns always kept at the tail
    :call-llm-fn      injected summarizer, prompt-string -> summary-string"
  [messages {:keys [protect-first tail-char-budget call-llm-fn]}]
  (let [pruned (prune-old-tool-results messages 2)
        [head-end tail-start] (find-boundaries pruned protect-first tail-char-budget)]
    (if (>= head-end tail-start)
      pruned
      (let [middle (subvec pruned head-end tail-start)
            raw-summary (summarize-middle middle nil call-llm-fn)
            parsed (parse-summary-response raw-summary)
            tier {:from head-end :to (dec tail-start) :text (:summary parsed)}
            mem (merge-structured-memory empty-structured-memory parsed)]
        (vec (concat (subvec pruned 0 head-end)
                     [(format-compaction-message [tier] mem)]
                     (subvec pruned tail-start)))))))

;; --- Persistent session compaction checkpoints ---

(defn checkpoint-file [session-id]
  (fs/path (config/home) "state" "session-compaction"
           (str (session/safe-session-id session-id) ".edn")))

(defn load-checkpoint [session-id]
  (let [v (aio/read-edn-safe (checkpoint-file session-id) nil)]
    (when (and (map? v) (integer? (:last-summarized-turn v)))
      v)))

(defn save-checkpoint! [session-id checkpoint]
  (aio/write-private-file! (checkpoint-file session-id) (pr-str checkpoint))
  checkpoint)

(defn- turn->pair [{:keys [user/input assistant/final]}]
  [{:role :user :content input}
   {:role :assistant :content final}])

(defn- tail-start-turn-index
  "Find the earliest indexed turn whose pair fits in tail-char-budget walking backwards."
  [indexed-turns tail-char-budget]
  (let [n (count indexed-turns)]
    (loop [idx (dec n) acc 0 kept-start n]
      (if (neg? idx)
        kept-start
        (let [pair (turn->pair (nth indexed-turns idx))
              c (count-chars pair)]
          (if (and (< kept-start n) (> (+ acc c) tail-char-budget))
            kept-start
            (recur (dec idx) (+ acc c) idx)))))))

(defn- condense-ancient-tiers [t0 t1 call-llm-fn]
  (let [combined (str (:text t0) "\n" (:text t1))]
    (if (or (<= (count combined) max-ancient-chars) (nil? call-llm-fn))
      combined
      (let [prompt (str "Condense these older summary tiers [Turns "
                        (:from t0) "-" (:to t1) "] into one concise summary "
                        "(under 1600 chars) preserving key facts, decisions, and file paths:\n\n"
                        "[Turns " (:from t0) "-" (:to t0) "]\n" (:text t0) "\n\n"
                        "[Turns " (:from t1) "-" (:to t1) "]\n" (:text t1))
            condensed (try
                        (let [raw (call-llm-fn prompt)
                              parsed (parse-summary-response raw)]
                          (when-not (str/blank? (:summary parsed))
                            (:summary parsed)))
                        (catch Exception _ ::condense-failed))]
        (if (and (string? condensed) (not= ::condense-failed condensed))
          condensed
          (:text (aci/bounded-with-offload!
                  combined
                  max-ancient-chars
                  {:tag "ancient_tiers"
                   :label "[truncated]"})))))))

(defn- fold-tiers [tiers call-llm-fn]
  (if (<= (count tiers) max-tiers)
    (vec tiers)
    (let [[t0 t1 & more] tiers
          merged {:from (:from t0)
                  :to (:to t1)
                  :text (condense-ancient-tiers t0 t1 call-llm-fn)}]
      (recur (into [merged] more) call-llm-fn))))

(def ^:private mutating-file-tools #{"write_file" "edit_file" "clj_edit"})

(defn extract-turn-artifacts
  "Deterministically extract modified file paths (from mutating `:tool/requests`
   and repo-relative prose paths) and failed/denied tool outcomes (from `:tool/results`)
   so long-horizon compaction never loses edited files or rejected paths (ADR 0132)."
  [turns]
  (let [req-files (for [t turns
                        req (:tool/requests t)
                        :let [tname (str (or (:tool/name req) (:name req) ""))
                              args (:tool/args req)
                              fp (or (:path args) (:file args))]
                        :when (and (contains? mutating-file-tools tname)
                                   (string? fp)
                                   (not (str/blank? fp)))]
                    (str/trim fp))
        prose-files (for [t turns
                          txt [(str (or (:user/input t) "")) (str (or (:assistant/final t) ""))]
                          fp (re-seq #"\b(?:src|test|docs|scripts|web)/[A-Za-z0-9_./-]+\.[A-Za-z0-9]+\b" txt)]
                      fp)
        failed-ops (for [t turns
                         r (:tool/results t)
                         :let [st (:status r)]
                         :when (or (contains? #{:error :denied} st) (false? (:ok? r)))
                         :let [tname (str (or (:tool/name r) (:name r) "tool"))
                               st-label (name (or st :error))
                               raw-err (or (:error/message r) (:stderr r) (:output r) "failed")
                               preview (budget/one-line-preview raw-err 90)]]
                     (str tname " (" st-label "): " preview))]
    {:files (->> (concat req-files prose-files) distinct (take default-max-structured-items) vec)
     :failed (->> failed-ops distinct (take 8) vec)}))

(defn validate-and-heal-compaction
  "Self-Healing Compaction Probe (ADR 0201 / Cutting-Room Gem #7):
   verifies that critical pre-compaction anchors (mutated files + failed ops)
   appear in the rendered compaction message; appends a compact `[Anchor Self-Heal]`
   footer for any dropped anchors so compaction never induces silent amnesia."
  [compaction-msg memory]
  (let [content (str (or (:content compaction-msg) ""))
        anchors (->> (concat (:files memory) (:failed memory))
                     (filter string?)
                     (remove str/blank?)
                     distinct)
        missing (->> anchors
                     (remove #(str/includes? content %))
                     (take 6)
                     vec)]
    (if (empty? missing)
      {:message compaction-msg :healed-anchors []}
      {:message (assoc compaction-msg
                       :content (str content "\n\n[Anchor Self-Heal — preserved from pre-compaction turns]\n"
                                     (str/join "\n" (map #(str "- " %) missing))))
       :healed-anchors missing})))

(defonce ^:private in-flight-compactions (atom #{}))

(defn- run-checkpoint-update! [session-id cp delta-turns call-llm-fn]
  (let [delta-msgs (vec (mapcat turn->pair delta-turns))
        prev-text (when (seq (:tiers cp))
                    (str/join "\n\n" (map :text (:tiers cp))))
        raw-summary (summarize-middle delta-msgs prev-text call-llm-fn)
        parsed (parse-summary-response raw-summary)
        new-tier {:from (:turn/index (first delta-turns))
                  :to (:turn/index (peek delta-turns))
                  :text (:summary parsed)}
        tiers' (fold-tiers (conj (vec (:tiers cp)) new-tier) call-llm-fn)
        prev-mem (or (:memory cp) empty-structured-memory)
        mem0 (merge-structured-memory prev-mem parsed)
        delta-art (extract-turn-artifacts delta-turns)
        mem' (merge-structured-memory mem0 delta-art)
        next-cp {:last-summarized-turn (:turn/index (peek delta-turns))
                 :tiers tiers'
                 :memory mem'
                 :retention (retention-report prev-mem mem')}]
    (save-checkpoint! session-id next-cp)
    next-cp))

(defn compress-session-turns!
  "Incrementally compact persisted session turns using a durable EDN checkpoint.
   When `:async?` is true and unsummarized turns fit inside `:max-unsummarized-chars`,
   returns immediately with `[checkpoint] + delta + tail` (zero user stall, zero
   dropped turns) and schedules background compaction once `(count delta-turns) >= min-delta-turns`."
  [session-id indexed-turns {:keys [tail-char-budget call-llm-fn min-delta-turns async? max-unsummarized-chars]
                             :or {min-delta-turns 1}}]
  (let [tail-pos (tail-start-turn-index indexed-turns tail-char-budget)
        tail-turns (subvec indexed-turns tail-pos)
        tail-messages (vec (mapcat turn->pair tail-turns))]
    (if (zero? tail-pos)
      tail-messages
      (let [target-end-turn (:turn/index (nth indexed-turns (dec tail-pos)))
            raw-cp (load-checkpoint session-id)
            max-turn-idx (:turn/index (peek indexed-turns))
            cp (when (and raw-cp (<= (:last-summarized-turn raw-cp) max-turn-idx)) raw-cp)
            watermark (if cp (inc (:last-summarized-turn cp)) 0)
            delta-turns (filterv #(<= watermark (:turn/index %) target-end-turn)
                                 (subvec indexed-turns 0 tail-pos))
            delta-msgs (vec (mapcat turn->pair delta-turns))
            unsummarized-chars (+ (count-chars delta-msgs) (count-chars tail-messages))
            defer? (and (seq delta-turns)
                        (or (< (count delta-turns) (long min-delta-turns))
                            (and async?
                                 (or (nil? max-unsummarized-chars)
                                     (<= unsummarized-chars (long max-unsummarized-chars))))))
            _ (when (and defer? async? (>= (count delta-turns) (long min-delta-turns))
                         (not (contains? @in-flight-compactions session-id)))
                (swap! in-flight-compactions conj session-id)
                (future
                  (try (run-checkpoint-update! session-id cp delta-turns call-llm-fn)
                       (catch Throwable _ nil)
                       (finally (swap! in-flight-compactions disj session-id)))))
            cp' (cond
                  (empty? delta-turns) cp
                  defer? cp
                  :else (run-checkpoint-update! session-id cp delta-turns call-llm-fn))
            out-tail (if defer? (into delta-msgs tail-messages) tail-messages)]
        (if (seq (:tiers cp'))
          (let [raw-msg (format-compaction-message (:tiers cp') (:memory cp'))
                {:keys [message]} (validate-and-heal-compaction raw-msg (:memory cp'))]
            (into [message] out-tail))
          out-tail)))))

;; --- Deterministic token-budget handoff compressor (Rahuletto/agent-collector) ---

(def ^:private handoff-priority-rank
  {:must 0 :normal 1 :low 2})

(defn compress-handoff
  "Pure deterministic stage-to-stage handoff compressor.
   Squeezes `items` (`[{:priority :must|:normal|:low :text \"...\"}]`) into
   `:max-chars` (default 2000), retaining `:must` items first and evicting
   `:low` then `:normal` while preserving original relative order in the
   rendered `:text`."
  ([items] (compress-handoff items {}))
  ([items {:keys [max-chars separator]
           :or {max-chars 2000 separator "\n\n"}}]
   (let [budget (max 0 (long max-chars))
         sep-len (count separator)
         indexed (->> items
                      (keep-indexed
                       (fn [idx item]
                         (let [t (str/trim (str (or (:text item) "")))]
                           (when-not (str/blank? t)
                             {:idx idx
                              :priority (get handoff-priority-rank (:priority item) 1)
                              :priority-kw (or (:priority item) :normal)
                              :text t}))))
                      vec)
         ranked (sort-by (juxt :priority :idx) indexed)
         {:keys [kept dropped]}
         (reduce
          (fn [{:keys [kept dropped used]} entry]
            (let [extra (if (seq kept) sep-len 0)
                  t (:text entry)
                  needed (+ extra (count t))]
              (cond
                (<= (+ used needed) budget)
                {:kept (conj kept entry)
                 :dropped dropped
                 :used (+ used needed)}

                (and (= :must (:priority-kw entry))
                     (> (- budget used extra) 1))
                (let [avail (- budget used extra)
                      sliced (str (subs t 0 (dec avail)) "…")]
                  {:kept (conj kept (assoc entry :text sliced :sliced? true))
                   :dropped (conj dropped entry)
                   :used budget})

                :else
                {:kept kept
                 :dropped (conj dropped entry)
                 :used used})))
          {:kept [] :dropped [] :used 0}
          ranked)
         ordered-kept (vec (sort-by :idx kept))
         ordered-dropped (vec (sort-by :idx dropped))
         text (str/join separator (map :text ordered-kept))]
     {:text text
      :kept (mapv #(select-keys % [:priority-kw :text]) ordered-kept)
      :dropped (mapv #(select-keys % [:priority-kw :text]) ordered-dropped)
      :chars (count text)
      :budget budget
      :truncated? (boolean (seq ordered-dropped))})))

(defn build-handoff-packet
  "Build a priority-bounded subagent/cross-session handoff packet from a
   compaction checkpoint + objective via `compress-handoff` (ADR 0132).
   Priority tiers:
     :must   — objective, modified :files, and :failed/rejected paths
     :normal — :decisions and :pending next steps
     :low    — :facts and prose summary tiers"
  [{:keys [objective checkpoint extra-items max-chars]
    :or {max-chars 2000}}]
  (let [mem (or (:memory checkpoint) {})
        tiers (or (:tiers checkpoint) [])
        fmt-list (fn [label xs]
                   (let [items (normalize-items xs)]
                     (when (seq items)
                       (str label ": " (str/join " | " items)))))
        tier-text (when (seq tiers)
                    (str "Summary: " (str/join " / " (map :text tiers))))
        items (cond-> []
                (not (str/blank? (str (or objective ""))))
                (conj {:priority :must :text (str "Objective: " (str/trim (str objective)))})

                (fmt-list "Files" (:files mem))
                (conj {:priority :must :text (fmt-list "Files" (:files mem))})

                (fmt-list "Failed/Rejected" (:failed mem))
                (conj {:priority :must :text (fmt-list "Failed/Rejected" (:failed mem))})

                (fmt-list "Decisions" (:decisions mem))
                (conj {:priority :normal :text (fmt-list "Decisions" (:decisions mem))})

                (fmt-list "Pending" (:pending mem))
                (conj {:priority :normal :text (fmt-list "Pending" (:pending mem))})

                (fmt-list "Facts" (:facts mem))
                (conj {:priority :low :text (fmt-list "Facts" (:facts mem))})

                tier-text
                (conj {:priority :low :text tier-text})

                (seq extra-items)
                (into extra-items))]
    (compress-handoff items {:max-chars max-chars})))
