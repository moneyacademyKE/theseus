(ns bb-agent.fallback
  "Provider fallback chain as data: an ordered list of second
  opinions, walked until one answers. Advancing is the chain's whole
  policy — an auth failure or a bad model id on one provider says
  nothing about the next — but every failure is classified
  (error-classifier) and recorded, so the annotation says WHY each
  step was left. `call` arrives as an argument, so the chain itself
  is a pure function and retries/breakers stay the caller's
  composition.

  A rescue is a rescue only if something failed. Answering on the
  first step stamps nothing: the chain's head IS the primary, so
  stamping it made every healthy turn look like the fallback saved
  it — a phantom that downstream analytics (bb-agent.rsi) read as
  31% fallback pressure when the real rate was one turn in 195.
  When a rescue is real, both :fallback/served-by and
  :fallback/model are recorded: chains are often model-level (same
  provider, cheaper model on the tail), and the provider alone
  cannot say what answered."
  (:require [bb-agent.recovered-failure :as recovered]
            [bb-agent.error-classifier :as ec]
            [clojure.string :as str]))

(def ^:private sticky-threshold 4)
(def ^:private sticky-window-ms (* 15 60 1000))
(def ^:private default-429-cooldown-ms 15000)
(def ^:private max-cooldown-ms 300000)

(defonce rate-limit-cooldowns (atom {}))

(defn clear-cooldowns!
  "Clear active rate-limit cooldown windows (primarily for tests)."
  []
  (reset! rate-limit-cooldowns {})
  nil)

(defn record-rate-limit!
  "Record a rate-limit reset window for `[provider model]` (bounded 1s..300s)."
  ([provider model retry-after-ms]
   (record-rate-limit! provider model retry-after-ms (System/currentTimeMillis)))
  ([provider model retry-after-ms now-ms]
   (when provider
     (let [dur (max 1000 (min max-cooldown-ms (long (or retry-after-ms default-429-cooldown-ms))))
           reset-at (+ (long now-ms) dur)]
       (swap! rate-limit-cooldowns assoc [provider model] reset-at)
       reset-at))))

(defn cooldown-status
  "Return active (non-expired) rate-limit cooldowns as {[provider model] remaining-ms}."
  ([] (cooldown-status (System/currentTimeMillis)))
  ([now-ms]
   (let [now (long now-ms)]
     (into {}
           (keep (fn [[k reset-at]]
                   (let [rem (- (long reset-at) now)]
                     (when (pos? rem) [k rem]))))
           @rate-limit-cooldowns))))

(defn reorder-avoiding-cooldowns
  "Demote any `[provider model]` step currently inside its active rate-limit
   cooldown window to the tail of `chain` (ordered by soonest reset-at).
   Never drops steps."
  ([chain] (reorder-avoiding-cooldowns chain (System/currentTimeMillis)))
  ([chain now-ms]
   (let [steps (vec (filter map? chain))
         active (cooldown-status now-ms)]
     (if (or (< (count steps) 2) (empty? active))
       steps
       (let [rem-of (fn [s] (get active [(:provider s) (:model s)]))
             ready (filterv #(nil? (rem-of %)) steps)
             cooling (->> steps
                          (filter #(some? (rem-of %)))
                          (sort-by rem-of)
                          vec)]
         (into ready cooling))))))

(defn- model-incompatible-with-provider? [provider model]
  (let [m (str/lower-case (str (or model "")))]
    (cond
      (str/blank? m) false
      (and (= :openai-compatible provider) (str/starts-with? m "claude-")) true
      (and (= :anthropic-compatible provider)
           (or (str/starts-with? m "gpt-")
               (str/starts-with? m "o3")
               (str/starts-with? m "o4"))) true
      :else false)))

(defn guard-model-leak
  "Prevent a primary provider's pinned model ID (e.g. claude-*) from leaking
   into an incompatible fallback provider; falls back to the target provider's
   configured :default-model when available."
  [step primary-provider providers-cfg]
  (let [p (:provider step)
        m (:model step)]
    (if (and (not= p primary-provider)
             (model-incompatible-with-provider? p m))
      (if-let [default-m (get-in providers-cfg [p :default-model])]
        (assoc step :model default-m)
        (dissoc step :model))
      step)))

(defn record-rescue!
  "Record a verified fallback rescue for `session-id` in `sticky-atom`."
  ([sticky-atom session-id step]
   (record-rescue! sticky-atom session-id step (System/currentTimeMillis)))
  ([sticky-atom session-id {:keys [provider model]} now-ms]
   (when (and sticky-atom session-id provider)
     (let [cutoff (- (long now-ms) sticky-window-ms)
           k [provider model]]
       (swap! sticky-atom
              (fn [m]
                (let [prev (filterv #(>= % cutoff) (get-in m [session-id k] []))]
                  (assoc-in m [session-id k] (conj prev (long now-ms))))))))))

(defn reorder-with-sticky
  "If a fallback step rescued `session-id` >= sticky-threshold times within
   sticky-window-ms, move it to the front of `chain` for this session."
  ([sticky-atom session-id chain]
   (reorder-with-sticky sticky-atom session-id chain (System/currentTimeMillis)))
  ([sticky-atom session-id chain now-ms]
   (if (or (nil? sticky-atom) (nil? session-id) (< (count chain) 2))
     chain
     (let [cutoff (- (long now-ms) sticky-window-ms)
           sess-map (get @sticky-atom session-id {})
           winner (->> sess-map
                       (map (fn [[k ts]] [k (count (filter #(>= % cutoff) ts))]))
                       (filter #(>= (second %) sticky-threshold))
                       (sort-by (comp - second))
                       ffirst)]
       (if-not winner
         chain
         (let [[wp wm] winner
               match? (fn [step] (and (= wp (:provider step)) (= wm (:model step))))
               promoted (filterv match? chain)
               others (filterv (complement match?) chain)]
           (if (seq promoted)
             (into promoted others)
             chain)))))))

(defn try-chain
  "Walk `steps` (each a map with at least :provider), calling
  `(call step)` until one succeeds. Returns the success value; when
  at least one step failed first, a map value is tagged with the
  :fallback/tried ledger of {:fallback/provider :fallback/kind
  :fallback/reason} entries plus :fallback/served-by and
  :fallback/model naming what answered. A first-step success is
  returned untouched. Exhausting the chain throws an ex-info whose
  ex-data carries the full tried ledger. Optional `opts` supports
  `:on-switch` invoked when failing over to a subsequent step."
  ([steps call] (try-chain steps call [] nil))
  ([steps call tried] (try-chain steps call tried nil))
  ([steps call tried {:keys [on-switch now-ms respect-cooldowns?]
                      :or {respect-cooldowns? true}}]
   (let [now (long (or now-ms (System/currentTimeMillis)))
         ordered (if respect-cooldowns?
                   (reorder-avoiding-cooldowns steps now)
                   (filter map? steps))]
     (loop [steps ordered tried tried]
       (if-not (seq steps)
         (throw (ex-info "All providers in fallback chain failed"
                         {:fallback/tried tried}))
         (let [step (first steps)
               result (try {:ok? true :value (call step)}
                           (catch Exception e
                             {:ok? false :error e
                              :kind (:kind (ec/classify (ex-message e)))}))]
           (if (:ok? result)
             (let [value (:value result)]
               (if (and (map? value) (seq tried))
                 (assoc value
                        :fallback/tried tried
                        :fallback/served-by (:provider step)
                        :fallback/model (:model step))
                 value))
             (let [err (:error result)
                   edata (ex-data err)
                   _ (when (or (= 429 (:status edata))
                               (= :rate-limit (:kind result))
                               (pos? (long (or (:retry-after-ms edata) 0))))
                       (record-rate-limit! (:provider step) (:model step)
                                           (:retry-after-ms edata) now))
                   body (some-> edata :body str str/trim)
                   body-snip (when (seq body)
                               (if (> (count body) 180)
                                 (str (subs body 0 180) "…")
                                 body))
                   base-msg (or (ex-message err) (.getName (class err)))
                   reason (if body-snip (str base-msg " — " body-snip) base-msg)
                   nxt (second steps)]
               (when (and on-switch nxt)
                 (try
                   (on-switch {:from [(:provider step) (:model step)]
                               :to [(:provider nxt) (:model nxt)]
                               :kind (:kind result)
                               :reason reason})
                   (catch Exception e (recovered/report! :bb-agent.fallback/try-chain e))))
               (recur (next steps)
                      (conj tried {:fallback/provider (:provider step)
                                   :fallback/kind (:kind result)
                                   :fallback/reason reason}))))))))))
