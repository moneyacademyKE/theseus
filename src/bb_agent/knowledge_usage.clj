(ns bb-agent.knowledge-usage
  "Per-page knowledge usage telemetry: :search-hit and :read by caller surface
   (ported from LoopForge domain/knowledge_usage.go).
   Append-only EDN-lines ledger under <home>/state/knowledge-usage.ednl so
   `bb knowledge prune` and RSI can measure which knowledge pages actually earn
   their keep. Best-effort: telemetry failure never breaks a tool call."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [clojure.edn :as edn]
            [clojure.string :as str]))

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
      (catch Exception _ nil))))

(defn load-events
  "Read all recorded knowledge usage events from disk."
  []
  (let [p (ledger-path)]
    (if-not (fs/regular-file? p)
      []
      (->> (str/split-lines (slurp (str p)))
           (remove str/blank?)
           (keep #(try (edn/read-string %) (catch Exception _ nil)))
           vec))))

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
  ([] (aggregate (load-events)))
  ([events]
   (reduce
    (fn [acc {:keys [page action surface]}]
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
    {}
    events)))

(defn hits
  "Page → runtime hit count, the join key for prune. Pages with no telemetry
   are absent, not zero: the ledger started after the corpus did, and an
   absent row means 'not measured' (see the negative-scope rule in prune)."
  ([] (hits (aggregate)))
  ([agg]
   (reduce-kv (fn [m page {:keys [hits]}] (assoc m page (long (or hits 0))))
              {} agg)))
