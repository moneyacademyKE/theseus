(ns bb-agent.action-receipts
  "Outbound action-claim vs. tool-receipt auditor, 0600 monthly JSONL receipt
   log, and PII-free failure-signature normalizer for RSI error clustering."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.blood-sig-norm :as blood-sig-norm]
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

(defn claimed-actions-clj
  "Pure-Clojure extraction of declarative past-tense action kinds claimed in
   prose (ignoring fenced code blocks and negated sentences). This is the
   reference implementation and the native fallback.

   Kinds come back in `claim-patterns` order ([:send :file]), NOT first-seen
   sentence order: the native Blood mask is a packed u64 bitmask and
   structurally cannot record which sentence a claim came from, so a canonical
   order is the one contract both paths can honour. `unbacked-claims` only
   tests set membership, so the order change is invisible to its callers."
  [reply]
  (let [cleaned (strip-fenced-blocks reply)
        sentences (str/split cleaned #"(?<=[.!?\n])\s+")
        kinds (into #{}
                    (comp (remove #(re-find negation-prefix-re %))
                          (mapcat (fn [sent]
                                    (keep (fn [[kind re]] (when (re-find re sent) kind))
                                          claim-patterns))))
                    sentences)]
    (->> claim-patterns (map first) (filter kinds) vec)))

(defn claimed-actions
  "Extract declarative past-tense action kinds claimed in prose (ignoring
   fenced code blocks and negated sentences). Runs the zero-heap native Blood
   mask when `libblood_sig_norm` is installed, and falls back to
   `claimed-actions-clj` (identical verdicts) when it is not."
  [reply]
  (let [native (try (blood-sig-norm/claimed-actions-native reply)
                    (catch Throwable _ blood-sig-norm/unavailable))]
    (if (vector? native)
      native
      (claimed-actions-clj reply))))

(defn unbacked-claims
  "Return vector of claimed action kinds in `reply` not backed by `tool-results`."
  [reply tool-results]
  (let [ev (tool-evidence tool-results)]
    (vec (remove ev (claimed-actions reply)))))

(declare failure-key failure-label parse-receipt load-receipts)

(defn- sha256-hex [s]
  (let [md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes (str s) StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and 0xff (long %))) bs))))

(defn receipt-hash
  "Compute deterministic SHA-256 hash over canonical sorted receipt fields + `prev-hash` (ADR 0235)."
  [payload prev-hash]
  (let [body (into (sorted-map) (dissoc payload :receipt/hash :receipt/prev-hash))]
    (sha256-hex (str (or prev-hash "genesis") "|" (pr-str body)))))

(defn- receipts-dir []
  (fs/path (config/home) "state" "receipts"))

(defn- receipts-file []
  (let [ym (.format (LocalDate/now) (DateTimeFormatter/ofPattern "yyyy-MM"))]
    (fs/path (receipts-dir) (str ym ".jsonl"))))

(defn- last-receipt-hash [p]
  (if-not (fs/regular-file? p)
    "genesis"
    (let [lines (->> (str/split-lines (slurp (str p))) (remove str/blank?))]
      (or (some-> (last lines) (as-> l (parse-receipt p l)) :receipt/hash)
          "genesis"))))

(defn append-receipt!
  "Append one minimal hash-chained tool-only receipt line (no payloads) to 0600 monthly JSONL.
   Stamps `:receipt/prev-hash` and `:receipt/hash` (SHA-256, ADR 0235) under a file lock.
   When `:ok?` is false and `:failure/key` or `:error` is present, persists only
   the PII-free `:failure/key` hash and secret-redacted normalized `:failure/label`
   (never raw error text)."
  [entry]
  (let [p (receipts-file)
        lp (str p ".lock")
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
                  flabel (assoc :failure/label flabel))]
    (fs/create-dirs (fs/parent p))
    (aio/with-file-lock lp
      (fn []
        (let [prev (last-receipt-hash p)
              chained (assoc payload
                             :receipt/prev-hash prev
                             :receipt/hash (receipt-hash payload prev))
              line (str (json/generate-string chained) "\n")]
          (aio/ensure-private-file! p)
          (spit (str p) line :append true))))
    p))

(defn verify-chain
  "Verify the SHA-256 hash chain across monthly JSONL files in `<home>/state/receipts/`
   (or a specific `file-path`). Legacy pre-v2.34.0 unhashed lines are counted as `:legacy`
   without breaking verification; any modified, reordered, or deleted hashed row fails closed."
  ([] (verify-chain nil))
  ([file-path]
   (let [files (if file-path
                 (if (fs/regular-file? file-path) [(fs/path file-path)] [])
                 (let [d (receipts-dir)]
                   (if (fs/directory? d) (vec (sort-by str (fs/glob d "*.jsonl"))) [])))]
     (reduce
      (fn [acc p]
        (let [lines (vec (remove str/blank? (str/split-lines (slurp (str p)))))]
          (loop [idx 0 expected-prev "genesis" a acc]
            (if (>= idx (count lines))
              a
              (let [row (parse-receipt p (nth lines idx))
                    h (:receipt/hash row)
                    ph (:receipt/prev-hash row)]
                (cond
                  (nil? row)
                  (recur (inc idx) expected-prev
                         (-> a (assoc :ok? false) (update :breaks conj {:file (str p) :line (inc idx) :reason :corrupt-json})))

                  (nil? h)
                  (recur (inc idx) "genesis" (update a :legacy inc))

                  :else
                  (let [recomputed (receipt-hash row ph)
                        prev-ok? (= ph expected-prev)
                        hash-ok? (= h recomputed)]
                    (recur (inc idx) h
                           (cond-> (update a :checked inc)
                             (not prev-ok?) (-> (assoc :ok? false) (update :breaks conj {:file (str p) :line (inc idx) :reason :prev-hash-mismatch :expected expected-prev :actual ph}))
                             (not hash-ok?) (-> (assoc :ok? false) (update :breaks conj {:file (str p) :line (inc idx) :reason :hash-mismatch})))))))))))
      {:ok? true :files (count files) :checked 0 :legacy 0 :breaks []}
      files))))

(defn -main [& args]
  (let [cmd (or (first args) "verify")]
    (case cmd
      "verify" (let [r (verify-chain (second args))]
                 (println (str "Receipts Chain: " (if (:ok? r) "VERIFIED" "BROKEN")
                               " (files=" (:files r) ", checked=" (:checked r)
                               ", legacy=" (:legacy r) ", breaks=" (count (:breaks r)) ")"))
                 (when-not (:ok? r) (println (pr-str (:breaks r))) (System/exit 1)))
      "tail" (let [n (max 1 (min 100 (long (or (some-> (second args) Long/parseLong) 20))))
                   rows (vec (take-last n (load-receipts)))]
               (doseq [r rows] (println (pr-str r))))
      (do (println "Usage: bb receipts [verify [file.jsonl] | tail [N]]") (System/exit 1)))))

(defn- parse-receipt [p line]
  (try
    (let [parsed (json/parse-string line true)]
      (when (map? parsed) parsed))
    (catch Exception e
      (binding [*out* *err*]
        (println (str "[action-receipts] corrupt JSONL line in " p ": " (.getMessage e))))
      nil)))

(defn read-receipt-sample
  "Read the receipt ledger once and verify its SHA-256 hash chain (ADR 0237).
   A corrupt, undated, or chain-tampered row makes absence of a signature unprovable."
  []
  (let [dir (receipts-dir)
        chain (verify-chain)
        rows (if (fs/directory? dir)
               (into [] (for [p (sort-by str (fs/glob dir "*.jsonl"))
                              line (str/split-lines (slurp (str p)))
                              :when (not (str/blank? line))]
                          (parse-receipt p line)))
               [])]
    {:rows (filterv some? rows)
     :chain-ok? (boolean (:ok? chain))
     :chain-breaks (:breaks chain)
     :complete? (and (boolean (:ok? chain))
                     (every? #(and (integer? (:at %)) (pos? (:at %))) rows))}))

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

(defn normalize-signature-text-clj
  "Pure-Clojure ten-pass reference normalizer, and the native fallback. Strips
   quoted strings, URLs, emails, paths, UUIDs, hex IDs, and numbers so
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

(defn normalize-signature-text
  "Strip quoted strings, URLs, emails, paths, UUIDs, hex IDs, and numbers so
   identical failure classes hash to the same key without leaking PII.

   Runs the native Blood kernel when `libblood_sig_norm` exports
   `blood_sig_normalize` and `text` is pure ASCII, and falls back to
   `normalize-signature-text-clj` (byte-identical output) when it is not."
  [text]
  (let [native (try (blood-sig-norm/normalize-native text)
                    (catch Throwable _ blood-sig-norm/unavailable))]
    (if (string? native)
      native
      (normalize-signature-text-clj text))))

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
