(ns bb-agent.episodic
  "Letta/MemGPT-inspired tiered episodic memory & Ebbinghaus decay recall (v1.16.0).

   Three explicit tiers in atomic `state/episodic.edn`:
     :core     — pinned invariants (infinite half-life, packed first)
     :working  — active session/project facts (7-day half-life)
     :archival — long-term distilled lessons (30-day half-life)

   Supports content-hash deduplication, supersede/conflict linking,
   decay + frequency + lexical recall ranking, turn distillation, and archival."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [clojure.set :as cset]
            [clojure.string :as str])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)))

(def half-life-days {:core nil :working 7.0 :archival 30.0})

(defn- store-path [] (str (fs/path (config/home) "state" "episodic.edn")))
(defn- lock-path [] (str (fs/path (config/home) "state" ".episodic.lock")))

(defn load-store []
  (let [d (aio/read-edn-safe (store-path) {:memories {} :by-hash {}})]
    (if (and (map? d) (map? (:memories d)))
      (merge {:by-hash {}} d)
      {:memories {} :by-hash {}})))

(defn- mutate! [f]
  (fs/create-dirs (fs/path (config/home) "state"))
  (aio/with-file-lock (lock-path)
    (fn []
      (let [cur (load-store)
            nxt (f cur)]
        (aio/write-private-file! (store-path) (pr-str nxt))
        nxt))))

(defn- content-hash [text]
  (let [norm (str/lower-case (str/trim (str/replace (str (or text "")) #"\s+" " ")))
        md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes norm StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and 0xff (long %))) (take 8 bs)))))

(defn extract-tags [text]
  (->> (re-seq #"#([A-Za-z0-9_-]+)" (str (or text "")))
       (map (comp keyword str/lower-case second))
       distinct
       vec))

(defn get-memory [id]
  (get-in (load-store) [:memories (str id)]))

(defn remember!
  "Persist an episodic memory with content-hash deduplication and tier metadata."
  ([text] (remember! text {}))
  ([text {:keys [tier pinned? tags source session-id importance now-ms]
          :or {tier :working
               pinned? false
               importance 0.7
               now-ms (System/currentTimeMillis)}}]
   (let [t (str/trim (str (or text "")))
         h (content-hash t)
         auto-tags (extract-tags t)
         all-tags (vec (distinct (concat (map keyword (or tags [])) auto-tags)))
         out (volatile! nil)]
     (mutate!
      (fn [st]
        (if-let [existing-id (get-in st [:by-hash h])]
          (if-let [ex (get-in st [:memories existing-id])]
            (let [merged (-> ex
                             (update :access-count (fnil inc 1))
                             (assoc :last-accessed-ms (long now-ms)
                                    :pinned? (or (:pinned? ex) (boolean pinned?))
                                    :tags (vec (distinct (concat (:tags ex) all-tags)))))]
              (vreset! out merged)
              (assoc-in st [:memories existing-id] merged))
            st)
          (let [id (str "ep-" (subs h 0 8))
                rec {:id id
                     :hash h
                     :text t
                     :tier (keyword (or tier :working))
                     :pinned? (boolean pinned?)
                     :tags all-tags
                     :source (or source :manual)
                     :session/id session-id
                     :importance (double (min 1.0 (max 0.0 (or importance 0.7))))
                     :access-count 1
                     :created/at-ms (long now-ms)
                     :last-accessed-ms (long now-ms)
                     :superseded-by nil}]
            (vreset! out rec)
            (-> st
                (assoc-in [:memories id] rec)
                (assoc-in [:by-hash h] id))))))
     @out)))

(defn supersede!
  "Record a replacement fact and link the old memory via :superseded-by."
  ([old-id new-text] (supersede! old-id new-text {}))
  ([old-id new-text opts]
   (let [new-mem (remember! new-text opts)]
     (when (and old-id new-mem)
       (mutate!
        (fn [st]
          (if (contains? (:memories st) (str old-id))
            (assoc-in st [:memories (str old-id) :superseded-by] (:id new-mem))
            st))))
     new-mem)))

(defn forget!
  "Delete a memory by ID; pinned :core memories refuse unless `:force? true`."
  ([id] (forget! id {}))
  ([id {:keys [force?]}]
   (let [deleted? (volatile! false)]
     (mutate!
      (fn [st]
        (if-let [m (get-in st [:memories (str id)])]
          (if (and (:pinned? m) (not force?))
            st
            (do (vreset! deleted? true)
                (-> st
                    (update :memories dissoc (str id))
                    (update :by-hash dissoc (:hash m)))))
          st)))
     {:deleted? @deleted? :id (str id)})))

;; ── Ebbinghaus Decay & Multi-Signal Recall ───────────────────────────────────

(defn decay-score
  "Exponential retention factor in [0.05..1.0] based on tier half-life."
  [{:keys [tier pinned? last-accessed-ms] created-at-ms :created/at-ms} now-ms]
  (let [hl (get half-life-days tier)]
    (if (or pinned? (nil? hl))
      1.0
      (let [ref-ms (long (or last-accessed-ms created-at-ms now-ms))
            age-days (max 0.0 (/ (- (long now-ms) ref-ms) 86400000.0))]
        (max 0.05 (Math/pow 0.5 (/ age-days (double hl))))))))

(defn- tokenize [s]
  (->> (str/split (str/lower-case (str (or s ""))) #"[^a-z0-9_.-]+")
       (remove #(or (str/blank? %) (< (count %) 2)))
       set))

(defn recall
  "Rank non-superseded memories by lexical overlap + tags + importance + Ebbinghaus decay."
  ([query] (recall query {}))
  ([query {:keys [limit tier include-superseded? now-ms touch?]
           :or {limit 8 include-superseded? false
                now-ms (System/currentTimeMillis) touch? true}}]
   (let [q-tokens (tokenize query)
         items (vals (:memories (load-store)))
         scored
         (->> items
              (filter (fn [m]
                        (and (or include-superseded? (nil? (:superseded-by m)))
                             (or (nil? tier) (= tier (:tier m))))))
              (keep (fn [m]
                      (let [m-tokens (into (tokenize (:text m))
                                           (map #(-> % name str/lower-case) (:tags m)))
                            overlap (if (empty? q-tokens)
                                      1.0
                                      (/ (double (count (cset/intersection q-tokens m-tokens)))
                                         (double (max 1 (count q-tokens)))))
                            dec-sc (decay-score m now-ms)
                            freq (+ 1.0 (* 0.15 (Math/log (double (inc (long (or (:access-count m) 1)))))))
                            pin-b (if (:pinned? m) 1.25 1.0)
                            score (* (+ 0.15 overlap)
                                     (double (:importance m 0.7))
                                     dec-sc freq pin-b)]
                        (when (or (empty? q-tokens) (pos? overlap))
                          (assoc m :score score)))))
              (sort-by (comp - :score))
              (take limit)
              vec)]
     (when (and touch? (seq scored))
       (mutate!
        (fn [st]
          (reduce (fn [acc {:keys [id]}]
                    (if (contains? (:memories acc) id)
                      (-> acc
                          (update-in [:memories id :access-count] (fnil inc 0))
                          (assoc-in [:memories id :last-accessed-ms] (long now-ms)))
                      acc))
                  st
                  scored))))
     scored)))

(defn pack-context
  "Pack :core invariants first, then top recalled memories within `:budget-chars`."
  ([query] (pack-context query {}))
  ([query {:keys [budget-chars now-ms]
           :or {budget-chars 1800 now-ms (System/currentTimeMillis)}}]
   (let [cores (filter #(= :core (:tier %)) (vals (:memories (load-store))))
         others (remove #(= :core (:tier %)) (recall query {:limit 12 :now-ms now-ms :touch? false}))
         ordered (concat cores others)]
     (loop [acc "[Episodic Memory]\n" rem ordered]
       (if (empty? rem)
         (str/trimr acc)
         (let [m (first rem)
               line (str "- [" (name (:tier m)) "] " (:text m) "\n")]
           (if (> (+ (count acc) (count line)) (long budget-chars))
             (str/trimr acc)
             (recur (str acc line) (rest rem)))))))))

(defn archive-stale!
  "Demote unpinned :working memories older than `max-age-days` to :archival."
  ([] (archive-stale! {}))
  ([{:keys [max-age-days now-ms]
     :or {max-age-days 14 now-ms (System/currentTimeMillis)}}]
   (let [cutoff (- (long now-ms) (* (long max-age-days) 86400000))
         moved (volatile! 0)]
     (mutate!
      (fn [st]
        (reduce-kv
         (fn [acc id m]
           (if (and (= :working (:tier m))
                    (not (:pinned? m))
                    (< (long (or (:last-accessed-ms m) (:created/at-ms m) now-ms)) cutoff))
             (do (vswap! moved inc)
                 (assoc-in acc [:memories id :tier] :archival))
             acc))
         st
         (:memories st))))
     {:archived @moved})))

(defn promote! [id new-tier]
  (mutate!
   (fn [st]
     (if (contains? (:memories st) (str id))
       (assoc-in st [:memories (str id) :tier] (keyword new-tier))
       st))))

(defn distill-turn
  "Extract high-signal remembered/decided lines from a turn map."
  [{:keys [user/input assistant/final]}]
  (->> (str/split-lines (str (or input "") "\n" (or final "")))
       (keep (fn [line]
               (when-let [[_ fact] (re-find #"(?i)^\s*(?:remember|decided|decision|invariant|lesson)\s*:\s*(.+)$" line)]
                 (str/trim fact))))
       distinct
       vec))

(defn stats []
  (let [ms (vals (:memories (load-store)))]
    {:total (count ms)
     :core (count (filter #(= :core (:tier %)) ms))
     :working (count (filter #(= :working (:tier %)) ms))
     :archival (count (filter #(= :archival (:tier %)) ms))
     :superseded (count (filter :superseded-by ms))}))

(defn -main [& args]
  (let [[cmd & more] args
        arg (str/join " " more)]
    (case cmd
      "remember" (println (pr-str (remember! arg {})))
      "recall" (doseq [m (recall arg {})] (println (:id m) (:text m)))
      "stats" (println (pr-str (stats)))
      (println (pr-str (stats))))))
