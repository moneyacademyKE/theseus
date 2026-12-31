(ns bb-agent.dream
  "Watermarked background 'dreaming' consolidation pass (v2.21.0, ADR 0222).

   Incrementally distills newly modified human sessions since `:last-run-ms`
   into learned taste rules + crystallized recovery playbooks, prunes stale
   rules and low-efficacy hints, and syncs inspectable Markdown profiles under
   `brain/knowledge/` — at zero LLM cost."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.blood-db :as bdb]
            [bb-agent.config :as config]
            [bb-agent.crystallizer :as cryst]
            [bb-agent.dream-branch :as dream-branch]
            [bb-agent.session-search :as ssearch]
            [bb-agent.taste :as taste]
            [bb-agent.taste-loop :as taste-loop]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private default-lookback-ms (* 24 3600 1000))
(def ^:private default-max-file-bytes (* 12 1024 1024))

(defn state-path []
  (str (fs/path (config/home) "state" "dream-state.edn")))

(defn load-state []
  (let [p (state-path)]
    (if (fs/regular-file? p)
      (let [v (aio/read-edn-safe p {})]
        (if (map? v) v {}))
      {})))

(defn- human-session-file? [p]
  (let [nm (str/lower-case (str (fs/file-name p)))]
    (and (not (str/starts-with? nm "."))
         (not (taste-loop/automated-session? nm))
         (or (str/starts-with? nm "telegram-")
             (str/starts-with? nm "cli-")
             (str/starts-with? nm "repl-")))))

(defn- recent-human-session-files [sessions-dir since-ms max-bytes]
  (if-not (fs/directory? sessions-dir)
    []
    (->> (fs/glob sessions-dir "*.edn")
         (filter human-session-file?)
         (filter (fn [p]
                   (let [sz (try (long (fs/size p)) (catch Exception _e Long/MAX_VALUE))
                         mt (try (.toMillis (fs/last-modified-time p)) (catch Exception _e 0))]
                     (and (<= sz max-bytes) (> mt since-ms)))))
         (sort-by str)
         vec)))

(defn- extract-session-turns [f]
  (let [raw (try (edn/read-string (slurp (str f))) (catch Exception _e ::corrupt))]
    (cond
      (= ::corrupt raw) []
      (vector? raw) (filterv map? raw)
      (map? raw) (filterv map? (or (:turns raw) (:history raw) []))
      :else [])))

(defn dream!
  "Run one watermarked consolidation pass over recently modified human sessions.
   Supports `:dry-run?`, `:force?`, `:since-ms`, `:now-ms`, `:sessions-dir`."
  ([] (dream! {}))
  ([{:keys [dry-run? force? since-ms now-ms sessions-dir max-file-bytes]}]
   (let [now (long (or now-ms (System/currentTimeMillis)))
         prev (load-state)
         cutoff (long (cond
                        (some? since-ms) since-ms
                        force? 0
                        (integer? (:last-run-ms prev)) (:last-run-ms prev)
                        :else (- now default-lookback-ms)))
         sdir (fs/path (or sessions-dir (fs/path (config/home) "state" "sessions")))
         max-b (long (or max-file-bytes default-max-file-bytes))
         files (recent-human-session-files sdir cutoff max-b)
         turns (vec (mapcat extract-session-turns files))
         t-sigs (vec (mapcat #(taste/extract-taste-signals (:user/input %)) turns))
         t-rec (if dry-run?
                 []
                 (mapv #(taste/record! (assoc % :provenance :dream)) t-sigs))
         t-pruned (taste-loop/prune-stale! {:dry-run? (boolean dry-run?) :now-ms now})
         c-pruned (cryst/prune-low-efficacy! {:dry-run? (boolean dry-run?)})
         s-compact (ssearch/compact-sessions! {:sessions-dir sdir :dry-run? (boolean dry-run?) :now-ms now})
         t-sync (when-not dry-run? (taste-loop/sync-knowledge! {:now-ms now}))
         c-sync (when-not dry-run? (cryst/sync-knowledge!))
         summary {:dream/at-ms now
                  :dream/cutoff-ms cutoff
                  :dream/dry-run? (boolean dry-run?)
                  :dream/sessions-scanned (count files)
                  :dream/turns-scanned (count turns)
                  :dream/taste-signals (count t-sigs)
                  :dream/taste-recorded (count t-rec)
                  :dream/taste-pruned (:stale-count t-pruned)
                  :dream/cryst-pruned (:low-efficacy-count c-pruned)
                  :dream/sessions-compacted (:compacted s-compact)
                  :dream/taste-synced? (boolean t-sync)
                  :dream/cryst-synced? (boolean c-sync)}]
     (when-not dry-run?
       (let [p (state-path)
             nxt {:last-run-ms now
                  :runs (inc (long (or (:runs prev) 0)))
                  :last-summary summary}]
         (fs/create-dirs (fs/parent p))
         (aio/write-private-file! p (pr-str nxt))))
     (if (and (bdb/available?) (bdb/db-exists?))
       (assoc summary :blooddb-branch
              (dream-branch/record-summary! (bdb/default-db-path)
                                            summary
                                            {:dry-run? (boolean dry-run?)}))
       summary))))

(defn format-receipt [s]
  (str "🌙 Dream Consolidation" (when (:dream/dry-run? s) " (dry-run)")
       " — sessions=" (:dream/sessions-scanned s)
       ", turns=" (:dream/turns-scanned s)
       ", taste-signals=" (:dream/taste-signals s)
       ", taste-pruned=" (:dream/taste-pruned s)
       ", cryst-pruned=" (:dream/cryst-pruned s)
       ", synced=" (boolean (and (:dream/taste-synced? s) (:dream/cryst-synced? s)))))

(defn -main [& args]
  (let [flags (set args)
        res (dream! {:dry-run? (contains? flags "--dry-run")
                     :force? (contains? flags "--force")})]
    (println (format-receipt res))))
