(ns bb-agent.knowledge-usage
  "Per-page knowledge usage telemetry: :search-hit and :read by caller surface
   (ported from LoopForge domain/knowledge_usage.go).
   Append-only EDN-lines ledger under <home>/state/knowledge-usage.ednl so
   `bb knowledge prune` and RSI can measure which knowledge pages actually earn
   their keep. Best-effort: telemetry failure never breaks a tool call.

   Hot-path performance (ADR 0125): 0-arity `aggregate` and `hits` maintain a
   per-path `(size, mtime)` + byte-offset cache via RandomAccessFile so warm
   lookups are O(1) and appends fold only the new delta bytes."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.io RandomAccessFile]
           [java.nio.charset StandardCharsets]))

(defonce ^:private agg-cache (atom {}))

(defn clear-cache!
  "Clear the in-memory incremental aggregation cache (primarily for tests)."
  []
  (reset! agg-cache {}))

(defn ledger-path []
  (fs/path (config/home) "state" "knowledge-usage.ednl"))

(defn record!
  "Append one knowledge-usage event {:page \"foo.md\" :action :search-hit|:read :surface ...}."
  [{:keys [page action surface session-id]}]
  (when (and (string? page) (not (str/blank? page)) action)
    (try
      (let [p (ledger-path)
            entry (cond-> {:page (str (fs/file-name page))
                           :action action
                           :surface (or surface :chat)
                           :ts (str (java.time.Instant/now))}
                    session-id (assoc :session/id session-id))]
        (fs/create-dirs (fs/parent p))
        (spit (str p) (str (pr-str entry) "\n") :append true)
        entry)
      (catch Exception e
        (binding [*out* *err*]
          (println "[knowledge-usage] record! failed:" (.getMessage e)))
        nil))))

(defn- parse-ednl-chunk [chunk]
  (->> (str/split-lines (str (or chunk "")))
       (remove str/blank?)
       (keep (fn [line]
               (try
                 (let [v (edn/read-string line)]
                   (when (map? v) v))
                 (catch Exception _ ::corrupt))))
       (remove #(= ::corrupt %))))

(defn load-events
  "Read all recorded knowledge usage events from disk."
  []
  (let [p (ledger-path)]
    (if-not (fs/regular-file? p)
      []
      (vec (parse-ednl-chunk (slurp (str p)))))))

(defn- fold-event [acc {:keys [page action surface]}]
  (if-not page
    acc
    (let [cur (get acc page {:search-hit 0 :read 0 :total 0 :hits 0 :surfaces #{}})
          k (case action
              :search-hit :search-hit
              :read :read
              nil)]
      (assoc acc page
             (cond-> (-> cur
                         (update :total inc)
                         (update :hits inc)
                         (update :surfaces conj (or surface :chat)))
               k (update k inc))))))

(defn- read-bytes-from [^String path ^long offset ^long size]
  (let [n (int (- size offset))]
    (if (<= n 0)
      ""
      (with-open [raf (RandomAccessFile. path "r")]
        (.seek raf offset)
        (let [buf (byte-array n)]
          (.readFully raf buf)
          (String. buf StandardCharsets/UTF_8))))))

(defn- aggregate-cached []
  (let [p (ledger-path)
        k (str p)]
    (if-not (fs/regular-file? p)
      (do (swap! agg-cache dissoc k) {})
      (let [size (long (fs/size p))
            mtime (.toMillis (fs/last-modified-time p))
            cached (get @agg-cache k)]
        (cond
          (and cached (= size (:size cached)) (= mtime (:mtime cached)))
          (:agg cached)

          (and cached (> size (:size cached)))
          (let [delta (read-bytes-from k (long (:size cached)) size)
                agg' (reduce fold-event (:agg cached) (parse-ednl-chunk delta))]
            (swap! agg-cache assoc k {:size size :mtime mtime :agg agg'})
            agg')

          :else
          (let [agg' (reduce fold-event {} (parse-ednl-chunk (slurp k)))]
            (swap! agg-cache assoc k {:size size :mtime mtime :agg agg'})
            agg'))))))

(defn aggregate
  "Aggregate counts per page:
   {page {:search-hit N :read N :total N :hits N :surfaces #{...}}}.

   `:hits` is the one number prune ranks by — search-hit plus read, so a
   caller never has to remember which actions count as use.

   There is no `:cited` action. It was declared alongside these two and never
   had a writer, so it read 0 for every page for the life of the ledger: a
   column that looks like a measurement and can only ever say 'never'. A page
   whose snippet was injected into a prompt is a :search-hit (that is what
   brain-hints records at the injection site) and one opened deliberately is a
   :read; a third action with no distinct meaning is a fake measurement, and
   deleting it is cheaper than maintaining a writer nobody reads."
  ([] (aggregate-cached))
  ([events]
   (reduce fold-event {} events)))

(defn hits
  "Page → runtime hit count, the join key for prune. Pages with no telemetry
   are absent, not zero: the ledger started after the corpus did, and an
   absent row means 'not measured' (see the negative-scope rule in prune)."
  ([] (hits (aggregate)))
  ([agg]
   (reduce-kv (fn [m page {:keys [hits]}] (assoc m page (long (or hits 0))))
              {} agg)))
