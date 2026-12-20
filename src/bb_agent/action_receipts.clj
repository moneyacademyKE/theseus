(ns bb-agent.action-receipts
  "Outbound action-claim vs. tool-receipt auditor, 0600 monthly JSONL receipt
   log, and PII-free failure-signature normalizer for RSI error clustering."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.time LocalDate)
           (java.time.format DateTimeFormatter)))

(def ^:private tool->evidence
  {"write_file" #{:file}
   "edit_file" #{:file}
   "shell" #{:shell :file :send}
   "telegram_send_file" #{:send :file}
   "web_send_file" #{:send :file}
   "browser_read" #{:browser}
   "a2a_task" #{:send :a2a}
   "launch_goal" #{:goal :file}})

(def ^:private claim-patterns
  [[:send #"(?i)\b(?:i(?:'ve| have)?|and)\s+(?:sent|emailed|messaged|posted|notified|uploaded)\b"]
   [:file #"(?i)\b(?:i(?:'ve| have)?|and)\s+(?:wrote|written|saved|edited|downloaded|created|updated|deleted)\b"]])

(def ^:private negation-prefix-re
  #"(?i)\b(?:did not|didn't|have not|haven't|could not|couldn't|cannot|can't|unable to|will not|won't)\b")

(defn- strip-fenced-blocks [s]
  (str/replace (str (or s "")) #"(?s)```.*?```" " "))

(defn tool-evidence
  "Set of verified action kinds backed by successful executed tool results."
  [tool-results]
  (reduce (fn [acc r]
            (if (and (= :ok (:status r)) (not (false? (:executed? r))))
              (into acc (get tool->evidence (:tool/name r) #{}))
              acc))
          #{}
          (or tool-results [])))

(defn claimed-actions
  "Extract declarative past-tense action kinds claimed in prose (ignoring
   fenced code blocks and negated sentences)."
  [reply]
  (let [cleaned (strip-fenced-blocks reply)
        sentences (str/split cleaned #"(?<=[.!?\n])\s+")]
    (->> sentences
         (remove #(re-find negation-prefix-re %))
         (mapcat (fn [sent]
                   (keep (fn [[kind re]] (when (re-find re sent) kind))
                         claim-patterns)))
         distinct
         vec)))

(defn unbacked-claims
  "Return vector of claimed action kinds in `reply` not backed by `tool-results`."
  [reply tool-results]
  (let [ev (tool-evidence tool-results)]
    (vec (remove ev (claimed-actions reply)))))

(declare failure-key failure-label)

(defn- receipts-dir []
  (fs/path (config/home) "state" "receipts"))

(defn- receipts-file []
  (let [ym (.format (LocalDate/now) (DateTimeFormatter/ofPattern "yyyy-MM"))]
    (fs/path (receipts-dir) (str ym ".jsonl"))))

(defn append-receipt!
  "Append one minimal tool-only receipt line (no payloads) to 0600 monthly JSONL.
   When `:ok?` is false and `:failure/key` or `:error` is present, persists only
   the PII-free `:failure/key` hash and secret-redacted normalized `:failure/label`
   (never raw error text)."
  [entry]
  (let [p (receipts-file)
        fkey (or (:failure/key entry)
                 (when (and (false? (:ok? entry))
                            (not (str/blank? (str (or (:error entry) "")))))
                   (failure-key (keyword (str (or (:tool entry) "unknown")))
                                (:error entry))))
        flabel (or (when (string? (:failure/label entry))
                     (failure-label (:failure/label entry)))
                   (when (and (false? (:ok? entry))
                              (not (str/blank? (str (or (:error entry) "")))))
                     (failure-label (:error entry))))
        base (assoc (select-keys entry [:session/id :tool :kind :ok? :ms])
                    :at (System/currentTimeMillis))
        payload (cond-> base
                  fkey (assoc :failure/key fkey)
                  flabel (assoc :failure/label flabel))
        line (str (json/generate-string payload) "\n")]
    (fs/create-dirs (fs/parent p))
    (aio/ensure-private-file! p)
    (spit (str p) line :append true)
    p))

(defn- parse-receipt [p line]
  (try
    (let [parsed (json/parse-string line true)]
      (when (map? parsed) parsed))
    (catch Exception e
      (binding [*out* *err*]
        (println (str "[action-receipts] corrupt JSONL line in " p ": " (.getMessage e))))
      nil)))

(defn read-receipt-sample
  "Read the receipt ledger once. A corrupt or undated row may belong to any
   window, so it makes absence of a signature unprovable."
  []
  (let [dir (receipts-dir)
        rows (if (fs/directory? dir)
               (into [] (for [p (sort-by str (fs/glob dir "*.jsonl"))
                              line (str/split-lines (slurp (str p)))
                              :when (not (str/blank? line))]
                          (parse-receipt p line)))
               [])]
    {:rows (filterv some? rows)
     :complete? (every? #(and (integer? (:at %)) (pos? (:at %))) rows)}))

(defn load-receipts
  "Read parsed JSONL receipt maps from `<home>/state/receipts/*.jsonl`.
   Skips corrupt lines with a warning to `*err*`."
  ([] (load-receipts {}))
  ([{:keys [since-ms]}]
   (let [rows (:rows (read-receipt-sample))]
     (if since-ms
       (filterv #(and (integer? (:at %)) (<= since-ms (:at %))) rows)
       rows))))

(defn cluster-failures
  "All PII-free failure signatures in a receipt sample, sorted by count."
  [rows]
  (->> rows
        (filter (fn [r] (and (false? (:ok? r)) (string? (:failure/key r)))))
        (group-by :failure/key)
        (map (fn [[fkey xs]]
               (let [ts (keep #(when (integer? (:at %)) (:at %)) xs)
                     lbl (last (keep #(when (and (string? (:failure/label %))
                                                 (not (str/blank? (:failure/label %))))
                                        (:failure/label %))
                                     xs))]
                 (cond-> {:failure/key fkey
                          :tool (str (or (:tool (last xs)) "unknown"))
                          :count (count xs)
                          :first-at (when (seq ts) (apply min ts))
                          :last-at (when (seq ts) (apply max ts))}
                   lbl (assoc :failure/label lbl)))))
       (sort-by (juxt (comp - :count) :failure/key))
       vec))

(defn failure-clusters
  "Top persisted failure signatures. For comparisons use cluster-failures
   with the entire receipt sample, not this display projection."
  ([] (failure-clusters {}))
  ([{:keys [limit since-ms] :or {limit 10}}]
   (into [] (take (max 1 (long limit)))
         (cluster-failures (load-receipts {:since-ms since-ms})))))

;; ---------- PII-free failure-signature normalizer ----------

(defn normalize-signature-text
  "Strip quoted strings, URLs, emails, paths, UUIDs, hex IDs, and numbers so
   identical failure classes hash to the same key without leaking PII."
  [text]
  (-> (str (or text ""))
      str/lower-case
      (str/replace #"https?://[^\s\"'<>]+" "<url>")
      (str/replace #"[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}" "<email>")
      (str/replace #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" "<uuid>")
      (str/replace #"\"[^\"]*\"|'[^']*'" "<q>")
      (str/replace #"(?:/[^\s:,;\"']+)+" "<path>")
      (str/replace #"\b0x[0-9a-f]{6,}\b|\b[0-9a-f]{12,}\b" "<hex>")
      (str/replace #"\b\d+\b" "<n>")
      (str/replace #"\s+" " ")
      str/trim))

(def ^:private max-label-chars 96)

(defn failure-label
  "Bounded (<=96 chars), secret-redacted, PII-free normalized error shape for
   human- and agent-readable RSI digests and proposals."
  [text]
  (let [s (-> (str (or text ""))
              session/redact-secrets
              normalize-signature-text
              (str/replace #"\|" "/")
              str/trim)]
    (when-not (str/blank? s)
      (if (> (count s) max-label-chars)
        (str (subs s 0 (dec max-label-chars)) "…")
        s))))

(defn failure-key
  "Deterministic `kind:<16-hex>` key for PII-free RSI failure clustering."
  [kind text]
  (let [norm (normalize-signature-text text)
        md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes (str (name kind) ":" norm) StandardCharsets/UTF_8))
        hex (apply str (map #(format "%02x" (bit-and 0xff (long %))) (take 8 bs)))]
    (str (name kind) ":" hex)))
