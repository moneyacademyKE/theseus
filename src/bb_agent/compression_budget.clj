(ns bb-agent.compression-budget
  "Token budgets and deterministic history pruning."
  (:require [bb-agent.aci :as aci]
            [clojure.string :as str]))

(def chars-per-token 4)
(def default-model-tokens 32000)
(def min-history-chars 8000)
(def max-default-history-chars 96000)

(def ^:private model-token-prefixes
  [["gemini-4" 256000] ["gemini-3" 256000] ["gemini-2" 256000] ["gemini-1.5" 256000]
   ["gpt-6" 256000] ["grok-4" 256000] ["claude-" 200000]
   ["combo" 200000] ["opencrabs" 200000]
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

(defn message-chars [msg]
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

(defn one-line-preview [s max-len]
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
;; marker plus a byte count, so on long-horizon tasks the model could no longer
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

(defn prune-selected-tool-outputs
  "Cache-safe selective mid-turn context pruning (Brood Agent steal, v2.34.0, ADR 0235).
   Collapses bulky resolved `:tool` messages (`>= min-chars`, optional `:indices` or
   `:tool-names` filter) into 1-line `tool-breadcrumb` tombstones while strictly
   protecting `:system`/`:user` messages, the newest `protect-recent` messages, and
   any index `< cache-prefix-end` (unless `:allow-cache-bust? true`)."
  [messages {:keys [indices tool-names min-chars protect-recent cache-prefix-end allow-cache-bust?]
             :or {min-chars 600 protect-recent 4 cache-prefix-end 0 allow-cache-bust? false}}]
  (let [msgs (vec (or messages []))
        n (count msgs)
        cutoff (max 0 (- n (max 0 (long protect-recent))))
        min-idx (if allow-cache-bust? 0 (max 0 (long cache-prefix-end)))
        idx-set (when (seq indices) (set (map long indices)))
        name-set (when (seq tool-names) (set (map str tool-names)))
        pruned-idxs (volatile! [])
        saved (volatile! 0)
        out (vec
             (map-indexed
              (fn [i m]
                (let [tool-msg? (= :tool (:role m))
                      in-window? (and (>= i min-idx) (< i cutoff))
                      chars-before (message-chars m)
                      t-names (set (keep #(or (:tool/name %) (:name %)) (:tool/results m)))
                      match-idx? (or (nil? idx-set) (contains? idx-set i))
                      match-name? (or (nil? name-set) (boolean (some name-set t-names)))]
                  (if (and tool-msg? in-window? match-idx? match-name?
                           (not (already-pruned? m))
                           (>= chars-before (long min-chars)))
                    (let [bc (tool-breadcrumb m)
                          m* (-> m (dissoc :tool/results) (assoc :content bc))
                          delta (max 0 (- chars-before (message-chars m*)))]
                      (vswap! pruned-idxs conj i)
                      (vswap! saved + delta)
                      m*)
                    m)))
              msgs))]
    {:messages out
     :pruned-indices @pruned-idxs
     :pruned-count (count @pruned-idxs)
     :saved-chars @saved
     :cache-prefix-untouched? (or (zero? (long cache-prefix-end))
                                  (every? #(>= % (long cache-prefix-end)) @pruned-idxs))}))
