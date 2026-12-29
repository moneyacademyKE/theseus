(ns bb-agent.context-budget
  "7-slot Context Budget, Prompt-Cache Prefix Stability & Rot Guard (v1.23.0).

   Models the canonical 7 context slots (:system :rules :tools :repo-map :memory
   :history :scratchpad), verifies prompt-cache prefix invariance against
   volatile leaks, projects lazy tool metadata catalogs, scores context rot
   (0-100), and computes eviction plans & warm-vs-cold cache turn economics."
  (:require [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.nio.charset StandardCharsets]
           [java.security MessageDigest]))

(def canonical-slots
  [:system :rules :tools :repo-map :memory :history :scratchpad])

(def static-prefix-slots
  [:system :rules :tools :repo-map])

(defn- approx-chars
  "Zero-allocation approximate character count for Clojure data without pr-str."
  ^long [x]
  (cond
    (nil? x) 0
    (string? x) (long (.length ^String x))
    (keyword? x) (+ 1 (long (count (name x)))
                    (if-let [ns-s (namespace x)] (inc (long (count ns-s))) 0))
    (symbol? x) (+ (long (count (name x)))
                   (if-let [ns-s (namespace x)] (inc (long (count ns-s))) 0))
    (number? x) (long (.length (str x)))
    (boolean? x) (if x 4 5)
    (map? x) (reduce-kv (fn [^long acc k v]
                          (+ acc 3 (approx-chars k) (approx-chars v)))
                        2
                        x)
    (coll? x) (reduce (fn [^long acc item]
                        (+ acc 2 (approx-chars item)))
                      2
                      x)
    :else (long (.length (str x)))))

(defn estimate-tokens
  "Fast deterministic character-based token estimate (~4 chars/token) without pr-str."
  [x]
  (cond
    (nil? x) 0
    (string? x) (if (str/blank? x)
                  0
                  (long (Math/ceil (/ (double (.length ^String x)) 4.0))))
    :else (let [n (approx-chars x)]
            (if (<= n 2)
              0
              (long (Math/ceil (/ (double n) 4.0)))))))

(defn- sha256-hex [s]
  (let [md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes (str (or s "")) StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and 0xff (long %))) bs))))

(defn account-slots
  "Compute token count, percentage share, and utilization across all 7 canonical slots."
  ([slot-map] (account-slots slot-map {}))
  ([slot-map {:keys [window-tokens] :or {window-tokens 200000}}]
   (let [cap (long (max 1 window-tokens))
         per-slot (into {}
                        (for [k canonical-slots
                              :let [t (estimate-tokens (get slot-map k))]]
                          [k {:tokens t}]))
         total (reduce + 0 (map (comp :tokens val) per-slot))
         enriched (into {}
                        (for [[k {:keys [tokens]}] per-slot]
                          [k {:tokens tokens
                              :share (if (pos? total) (/ (double tokens) total) 0.0)}]))
         prefix-tokens (reduce + 0 (map #(get-in enriched [% :tokens] 0) static-prefix-slots))]
     {:slots enriched
      :total-tokens total
      :prefix-tokens prefix-tokens
      :window-tokens cap
      :utilization (/ (double total) cap)})))

(defn prefix-fingerprint
  "Compute stable SHA-256 fingerprint over only the cacheable prefix slots."
  [slot-map]
  (let [canon (str/join "\n---\n"
                        (for [k static-prefix-slots]
                          (str (name k) "=" (let [v (get slot-map k)]
                                              (if (string? v) v (pr-str v))))))]
    {:slots static-prefix-slots
     :fingerprint (sha256-hex canon)
     :prefix-tokens (estimate-tokens canon)}))

(def ^:private cache-buster-patterns
  [{:kind :iso-timestamp
    :re #"\b\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2})?(?:\.\d+)?Z?\b"
    :hint "Move timestamps into user turn tail instead of static prefix"}
   {:kind :uuid
    :re #"\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b"
    :hint "Strip per-request UUIDs out of system/rules/tools prefix"}
   {:kind :turn-counter
    :re #"(?i)\b(?:turn|step|attempt)\s+#?\d+(?:\s+of\s+\d+)?\b"
    :hint "Keep turn/step counters out of cached static prefix"}])

(defn detect-cache-busters
  "Detect volatile values inside static prefix slots that would invalidate prompt caching."
  [slot-map]
  (let [findings (vec
                  (for [slot static-prefix-slots
                        :let [val-str (let [v (get slot-map slot)]
                                        (if (string? v) v (pr-str v)))]
                        :when (not (str/blank? val-str))
                        {:keys [kind re hint]} cache-buster-patterns
                        :when (re-find re val-str)]
                    {:slot slot :kind kind :hint hint}))]
    {:cache-safe? (empty? findings)
     :findings findings}))

(defn project-tool-catalog
  "Keep full schemas only for `active-names`; compress deferred tools into name+summary stubs."
  [tools active-names]
  (let [active-set (set (map str active-names))
        full-json (json/generate-string tools)
        projected (mapv (fn [{:keys [name description] :as t}]
                          (if (contains? active-set (str name))
                            t
                            {:name name :summary description :deferred? true}))
                        tools)
        proj-json (json/generate-string projected)
        orig-tok (max 1 (estimate-tokens full-json))
        proj-tok (estimate-tokens proj-json)
        savings (max 0.0 (* 100.0 (/ (double (- orig-tok proj-tok)) orig-tok)))]
    {:catalog projected
     :active-count (count active-set)
     :deferred-count (count (remove #(contains? active-set (str (:name %))) tools))
     :original-tokens orig-tok
     :projected-tokens proj-tok
     :savings-pct savings}))

(defn rot-health-score
  "Score context health 0-100 (100 = crisp) from window utilization and turn depth.

  ADR 0111 defines the score as turn depth + utilization, and those are exactly
  the two inputs the live wiring supplies (core.clj passes the real turn count).
  A duplicate-read penalty (3.5 each) and an error-turn penalty (4.0 each) used
  to sit here as well, but nothing in production could feed either: no
  producer for either number existed, so both terms charged nothing while the
  score claimed to measure them. A dimension with no producer is not a
  dimension, it is a lie wearing the shape of a feature."
  [{:keys [total-tokens window-tokens turns]
    :or {total-tokens 0 window-tokens 200000 turns 0}}]
  (let [util (/ (double (max 0 total-tokens)) (max 1 window-tokens))
        pen-util (* 40.0 (max 0.0 (- util 0.35)))
        pen-turns (* 1.2 (max 0 (- (long turns) 10)))
        score (long (max 0 (min 100 (Math/round (- 100.0 pen-util pen-turns)))))
        band (cond
               (>= score 75) :healthy
               (>= score 45) :warning
               :else :critical)]
    {:score score
     :band band
     :utilization util
     :penalties {:utilization pen-util :turns pen-turns}}))

(defn plan-evictions
  "Select unpinned older/heavy history items to evict or compact to free `target-free-tokens`."
  [history {:keys [target-free-tokens] :or {target-free-tokens 2000}}]
  (let [candidates (->> (map-indexed (fn [idx item]
                                       (assoc item
                                              :idx idx
                                              :est-tokens (long (or (:tokens item)
                                                                    (estimate-tokens (:content item))))))
                                     history)
                        (remove :pinned?)
                        (sort-by (fn [{:keys [idx est-tokens role error?]}]
                                   [(- (cond (= :tool role) 3 error? 2 :else 1))
                                    (- est-tokens)
                                    idx])))]
    (loop [rem candidates freed 0 evict []]
      (if (or (empty? rem) (>= freed (long target-free-tokens)))
        {:evict-ids (vec (keep :id evict))
         :freed-tokens freed
         :target-met? (>= freed (long target-free-tokens))}
        (let [item (first rem)]
          (recur (rest rem) (+ freed (:est-tokens item)) (conj evict item)))))))

(defn estimate-turn-cost
  "Compare single-turn input USD cost under warm prompt cache vs cold full-input pricing."
  [{:keys [total-tokens prefix-tokens]}
   {:keys [input-per-mtok cache-read-per-mtok warm?]
    :or {input-per-mtok 3.0 cache-read-per-mtok 0.3 warm? true}}]
  (let [tail-tokens (max 0 (- (long total-tokens) (long (or prefix-tokens 0))))
        cold-usd (/ (* (double total-tokens) input-per-mtok) 1000000.0)
        warm-usd (/ (+ (* (double (or prefix-tokens 0)) cache-read-per-mtok)
                       (* (double tail-tokens) input-per-mtok))
                    1000000.0)
        active-usd (if warm? warm-usd cold-usd)
        savings-pct (if (and warm? (pos? cold-usd))
                      (* 100.0 (/ (- cold-usd warm-usd) cold-usd))
                      0.0)]
    {:warm? (boolean warm?)
     :cost-usd active-usd
     :cold-usd cold-usd
     :savings-pct savings-pct}))

(defn format-budget-report
  ([slot-map] (format-budget-report slot-map {}))
  ([slot-map opts]
   (let [acct (account-slots slot-map opts)
         busters (detect-cache-busters slot-map)
         rot (rot-health-score {:total-tokens (:total-tokens acct)
                                :window-tokens (:window-tokens acct)})
         econ (estimate-turn-cost acct {:warm? true})]
     (str "🧮 **7-Slot Context Budget & Rot Guard**\n"
          "• Total: `" (:total-tokens acct) "` / `" (:window-tokens acct) "` tok ("
          (format "%.1f%%" (* 100.0 (:utilization acct))) ")\n"
          "• Prompt Cache Prefix: " (if (:cache-safe? busters) "STABLE ✅" (str "BUSTED ⚠️ (" (count (:findings busters)) ")")) "\n"
          "• Rot Health: `" (:score rot) "/100` [" (name (:band rot)) "]\n"
          "• Warm Turn Cost Est: `$" (format "%.5f" (:cost-usd econ)) "` ("
          (format "%.1f%%" (:savings-pct econ)) " saved)\n"
          (str/join "\n"
                    (for [k canonical-slots
                          :let [{:keys [tokens share]} (get-in acct [:slots k])]]
                      (str "  - `" (name k) "`: " tokens " tok (" (format "%.1f%%" (* 100.0 share)) ")")))))))

(defn -main [& _]
  (println (format-budget-report {:system "Theseus runtime"
                                  :rules "Zero new deps; <500 LOC."
                                  :tools "core + repo_map + aci + beads"
                                  :repo-map "src/bb_agent/*"
                                  :memory "Episodic core"
                                  :history []
                                  :scratchpad ""})))
