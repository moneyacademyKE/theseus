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
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def chars-per-token 4)
(def default-model-tokens 32000)
(def min-history-chars 8000)
(def max-default-history-chars 96000)
(def default-max-structured-items 12)
(def max-tiers 3)
(def max-ancient-chars 2400)

(def ^:private model-token-prefixes
  [["gemini-4" 256000] ["gemini-3" 256000] ["gemini-2" 256000] ["gemini-1.5" 256000]
   ["gpt-6" 256000] ["grok-4" 256000] ["claude-" 200000]
   ["infered/" 128000] ["gpt-5" 128000] ["gpt-4.1" 128000] ["gpt-4o" 128000] ["o3" 128000] ["o4" 128000]
   ["glm-5" 128000] ["kimi-k" 128000] ["minimax-m" 128000] ["muse-spark" 128000]
   ["deepseek" 64000] ["qwen" 64000] ["llama" 64000]])

(defn model-context-tokens
  "Approximate context window in tokens for a model identifier."
  [model]
  (let [m (str/lower-case (str (or model "")))]
    (or (some (fn [[prefix tokens]]
                (when (str/includes? m prefix) tokens))
              model-token-prefixes)
        default-model-tokens)))

(def ^:private output-window-percent 0.2)
(def ^:private min-output-tokens 256)

(defn bounded-output-tokens
  "Cap requested max_tokens at 20% of the model's context window (floored at 256)
   so an oversized max_tokens never starves input context."
  [model requested-max-tokens]
  (let [window (model-context-tokens model)
        cap (max min-output-tokens (long (* window output-window-percent)))
        req (long (or requested-max-tokens 4096))]
    (max min-output-tokens (min req cap))))

(defn calibrate-token-report
  "Sanity-check a provider's reported input token count against a local estimate.
   Rejects buggy flat provider offsets (e.g. +20k over-reports) and below-floor
   drops; returns the credible value."
  [reported estimated]
  (let [est (max 0 (long (or estimated 0)))
        rep (when (number? reported) (long reported))]
    (cond
      (nil? rep) est
      (< rep 10) est
      (and (>= est 500) (< rep (long (* 0.2 est)))) est
      (> rep (max 10000 (* 4 (max 1 est)))) est
      :else rep)))

(defn history-budget-chars
  "Character budget for replayed session history. Explicit :history-budget-chars
   in cfg always wins; otherwise scales from the model's context window (25%
   allocation, capped at max-default-history-chars) minus injected
   system/brain/memory overhead, floored at min-history-chars."
  [cfg overhead-chars]
  (if-let [explicit (:history-budget-chars cfg)]
    (long explicit)
    (let [model-chars (* (long (model-context-tokens (:model cfg)))
                         chars-per-token)
          base (min max-default-history-chars (quot model-chars 4))]
      (max min-history-chars (- base (long (or overhead-chars 0)))))))

(defn- message-chars [msg]
  (let [sized #(if (some? %) (count (pr-str %)) 0)]
    (+ (count (str (:content msg)))
       (sized (:tool/results msg))
       (sized (:tool/requests msg)))))

(defn count-chars
  "Total characters across message content and tool payloads."
  [messages]
  (reduce (fn [acc msg] (+ acc (message-chars msg))) 0 messages))

(defn estimate-tokens
  "Unified token estimate: chars / 4, rounded up (matches bb-agent.brain)."
  [messages]
  (long (Math/ceil (/ (double (count-chars messages)) chars-per-token))))

(defn- one-line-preview [s max-len]
  (let [clean (-> (str (or s ""))
                  (str/replace #"[\r\n\t]+" " ")
                  (str/replace #"\s+" " ")
                  str/trim)]
    (if (<= (count clean) max-len)
      clean
      (str (subs clean 0 (max 0 (- max-len 1))) "…"))))

(defn- summarize-tool-entry [entry]
  (let [tname (or (:tool/name entry) (:name entry) "tool")
        status (some-> (or (:status entry) :ok) name)
        target (or (when-let [p (:path entry)] (str "path=" (one-line-preview p 80)))
                   (when-let [c (:cmd entry)] (str "cmd=" (one-line-preview c 80)))
                   (when-let [q (:query entry)] (str "query=" (one-line-preview q 80)))
                   (when-let [u (:url entry)] (str "url=" (one-line-preview u 80))))
        body (or (:output entry) (:content entry) (:stdout entry)
                 (:error/message entry) (pr-str entry))
        body-str (str body)
        preview (one-line-preview body-str 80)
        offload (:aci/offload-path entry)
        hint (:aci/exit-hint entry)]
    (str tname " " status
         (when target (str " [" target "]"))
         " (" (count body-str) " chars)"
         (when (seq preview) (str ": " preview))
         (when (and (string? offload) (not (str/blank? offload)))
           (str " [saved: " offload "]"))
         (when (and (string? hint) (not (str/blank? hint)))
           (str " [hint: " (one-line-preview hint 80) "]")))))

(defn- tool-breadcrumb [msg]
  (if (seq (:tool/results msg))
    (str "[tool pruned: "
         (str/join "; " (map summarize-tool-entry (:tool/results msg)))
         "]")
    (let [raw (str (or (:content msg) ""))
          preview (one-line-preview raw 80)]
      (str "[tool pruned (" (count raw) " chars)"
           (when (seq preview) (str ": " preview))
           "]"))))

(defn- already-pruned? [msg]
  (and (nil? (:tool/results msg))
       (str/starts-with? (str (or (:content msg) "")) "[tool pruned")))

(def ^:private pruned-arg-cap 2000)
;; Raised from 400: a 400-char cap gutted old write_file bodies to an 80-char
;; stub plus a byte count, so on long-horizon tasks the model could no longer
;; see what it had actually written. 2000 keeps a normal document edit readable
;; while still bounding a pathological 15KB argument.
(def ^:private pruned-arg-preview 200)

(defn- prune-tool-request-args
  "Compact oversized string values inside :tool/requests arguments (such as old
   15KB write_file contents) for pruned rounds while preserving small keys like
   :path so long-horizon write-heavy tasks do not blow the context window."
  [msg]
  (if (seq (:tool/requests msg))
    (update msg :tool/requests
            (fn [reqs]
              (mapv (fn [req]
                      (if (map? (:tool/args req))
                        (update req :tool/args
                                (fn [args]
                                  (into {}
                                        (map (fn [[k v]]
                                                (if (and (string? v) (> (count v) pruned-arg-cap))
                                                  (let [p (try (aci/offload-output! nil (str "pruned_arg_" (name k)) v)
                                                               (catch Exception e
                                                                 (binding [*out* *err*]
                                                                   (println (str "[compression] pruned-arg offload failed: " (.getMessage e))))
                                                                 nil))]
                                                    [k (str (subs v 0 pruned-arg-preview)
                                                            "… [arg pruned: " (count v) " chars"
                                                            (when p (str "; full saved: " p " (inspect with read_file)"))
                                                            "]")])
                                                  [k v])))
                                        args)))
                        req))
                    reqs)))
    msg))

(defn prune-old-tool-results
  "Condense all but the `keep-recent` most recent tool messages into
   deterministic 1-line breadcrumbs, drop heavy :tool/results payloads, and
   compact oversized string arguments in their paired assistant :tool/requests.
   Idempotent: already-pruned breadcrumbs are left untouched."
  [messages keep-recent]
  (let [tool-indices (keep-indexed (fn [idx msg] (when (= (:role msg) :tool) idx))
                                   messages)
        prune-set (set (if (> (count tool-indices) keep-recent)
                         (drop-last keep-recent tool-indices)
                         []))
        req-prune-set (set (keep (fn [idx]
                                   (when (and (pos? idx)
                                              (seq (:tool/requests (nth messages (dec idx) nil))))
                                     (dec idx)))
                                 prune-set))]
    (mapv (fn [idx msg]
            (cond
              (and (contains? prune-set idx)
                   (not (already-pruned? msg)))
              (-> msg
                  (dissoc :tool/results)
                  (assoc :content (tool-breadcrumb msg)))

              (contains? req-prune-set idx)
              (prune-tool-request-args msg)

              :else msg))
          (range (count messages))
          messages)))

(defn emergency-trim-history
  "Last-resort context-overflow recovery: keep every :system message and drop
   the oldest half of non-system messages (preserving at least the newest 2
   non-system messages and never leaving a leading orphaned :tool message).
   When <= 2 non-system messages remain, truncate any oversized (> 8000 char)
   string :content in half so even a single giant message can fit."
  [messages]
  (let [sys-msgs (filterv #(= :system (:role %)) messages)
        non-sys (filterv #(not= :system (:role %)) messages)
        n (count non-sys)]
    (if (> n 2)
      (let [drop-n (max 1 (quot n 2))
            kept (loop [rem (subvec non-sys drop-n)]
                   (if (and (> (count rem) 1) (= :tool (:role (first rem))))
                     (recur (subvec rem 1))
                     rem))]
        (into sys-msgs kept))
      (let [trimmed-non-sys
            (mapv (fn [m]
                    (let [c (:content m)]
                      (if (and (string? c) (> (count c) 8000))
                        (let [keep-n (max 2000 (quot (count c) 2))
                              head-n (quot keep-n 2)
                              tail-n (- keep-n head-n)
                              p (try (aci/offload-output! nil "overflow_msg" c)
                                     (catch Exception e
                                       (binding [*out* *err*]
                                         (println (str "[compression] overflow offload failed: " (.getMessage e))))
                                       nil))]
                          (assoc m :content
                                 (str (subs c 0 head-n)
                                      "\n… [truncated " (- (count c) keep-n) " chars for context overflow"
                                      (when p (str "; full saved: " p " (inspect with read_file)"))
                                      "] …\n"
                                      (subs c (- (count c) tail-n)))))
                        m)))
                  non-sys)]
        (into sys-msgs trimmed-non-sys)))))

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
                         (let [chars (message-chars (first msgs))]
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
                               preview (one-line-preview raw-err 90)]]
                     (str tname " (" st-label "): " preview))]
    {:files (->> (concat req-files prose-files) distinct (take default-max-structured-items) vec)
     :failed (->> failed-ops distinct (take 8) vec)}))

(defn compress-session-turns!
  "Incrementally compact persisted session turns using a durable EDN checkpoint.
   Only turns strictly after :last-summarized-turn and before the verbatim tail
   trigger a summarizer call. When the watermark has not advanced, reuses the
   persisted checkpoint with zero LLM calls."
  [session-id indexed-turns {:keys [tail-char-budget call-llm-fn]}]
  (let [tail-pos (tail-start-turn-index indexed-turns tail-char-budget)
        tail-turns (subvec indexed-turns tail-pos)
        tail-messages (vec (mapcat turn->pair tail-turns))]
    (if (zero? tail-pos)
      tail-messages
      (let [target-end-turn (:turn/index (nth indexed-turns (dec tail-pos)))
            raw-cp (load-checkpoint session-id)
            max-turn-idx (:turn/index (peek indexed-turns))
            ;; Discard checkpoint if session was reset/truncated beneath it.
            cp (when (and raw-cp (<= (:last-summarized-turn raw-cp) max-turn-idx))
                 raw-cp)
            watermark (if cp (inc (:last-summarized-turn cp)) 0)
            delta-turns (filterv #(<= watermark (:turn/index %) target-end-turn)
                                 (subvec indexed-turns 0 tail-pos))
            cp' (if (empty? delta-turns)
                  cp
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
                        ;; Live deterministic anti-amnesia extraction (ADR 0132):
                        ;; always additively merge mutated files + failed tool outcomes
                        ;; from delta-turns so summarizer omissions never drop artifacts.
                        delta-art (extract-turn-artifacts delta-turns)
                        mem' (merge-structured-memory mem0 delta-art)
                        ret (retention-report prev-mem mem')
                        next-cp {:last-summarized-turn (:turn/index (peek delta-turns))
                                 :tiers tiers'
                                 :memory mem'
                                 :retention ret}]
                    (save-checkpoint! session-id next-cp)
                    next-cp))]
        (if (seq (:tiers cp'))
          (into [(format-compaction-message (:tiers cp') (:memory cp'))]
                tail-messages)
          tail-messages)))))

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
