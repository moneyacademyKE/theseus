(ns bb-agent.logs
  "Secret-redacted live daemon & runtime log tailing (Tidewave steal, v2.34.0, ADR 0235).

   Gives operators and agents 1-call structured visibility into runtime logs
   (`telegram-poll.log`, `schedule-tick.log`, `outbox/dead`) without shelling
   out to `tail` or guessing paths."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [clojure.string :as str]))

(def ^:private log-sources
  {:telegram ["state" "telegram-poll.log"]
   :schedule ["state" "schedule-tick.log"]
   :daemon   ["state" "daemon.log"]})

(def ^:private error-line-re
  #"(?i)\b(?:error|exception|failed|fatal|crash|timeout|degraded|dead-letter|429|5\d\d)\b")

(defn- read-tail-lines [path n only-errors?]
  (if-not (fs/regular-file? path)
    {:exists? false :lines [] :total-lines 0}
    (let [raw (str/split-lines (slurp (str path)))
          filt (if only-errors? (filterv #(re-find error-line-re %) raw) raw)
          tail (->> filt (take-last n) (mapv #(session/redact-secrets %)))]
      {:exists? true
       :path (str path)
       :total-lines (count raw)
       :matched-lines (count filt)
       :lines tail})))

(defn tail-logs
  "Read the last `lines` (default 30, max 200) secret-redacted lines from runtime
   logs (`:source` one of `:telegram`, `:schedule`, `:daemon`, or `:all`)."
  ([] (tail-logs {}))
  ([{:keys [source lines only-errors?] :or {source :all lines 30 only-errors? false}}]
   (let [n (max 1 (min 200 (long (or lines 30))))
         home (config/home)
         src-k (keyword (str/lower-case (name (or source :all))))
         chosen (if (= :all src-k)
                  (keys log-sources)
                  (if (contains? log-sources src-k) [src-k] []))]
     (if (empty? chosen)
       {:ok? false :error (str "Unknown log source: " (name src-k) " (use: all, telegram, schedule, daemon)")}
       (let [dead-dir (fs/path home "state" "outbox" "dead")
             dead-n (if (fs/directory? dead-dir) (count (fs/glob dead-dir "*.edn")) 0)
             entries (into {}
                           (for [k chosen]
                             (let [p (apply fs/path home (get log-sources k))]
                               [k (read-tail-lines p n (boolean only-errors?))])))]
         {:ok? true
          :source src-k
          :lines-requested n
          :only-errors? (boolean only-errors?)
          :dead-letters dead-n
          :logs entries})))))

(defn format-logs
  "Format `tail-logs` output into a concise, readable terminal report."
  [{:keys [ok? error dead-letters logs]}]
  (if-not ok?
    (str "Error: " error)
    (let [sb (StringBuilder.)]
      (.append sb (str "Logs (dead-letters=" dead-letters ")\n"))
      (doseq [[k {:keys [exists? total-lines lines]}] (sort-by key logs)]
        (.append sb (str "\n=== " (name k)
                         (if exists? (str " (" (count lines) "/" total-lines " lines)") " (missing)")
                         " ===\n"))
        (doseq [l lines] (.append sb (str l "\n"))))
      (str sb))))

(defn -main [& args]
  (let [parsed (loop [xs args opts {:source :all :lines 30 :only-errors? false}]
                 (if (empty? xs) opts
                     (let [a (first xs)]
                       (cond
                         (= a "--errors") (recur (next xs) (assoc opts :only-errors? true))
                         (= a "--lines") (recur (nnext xs) (assoc opts :lines (Long/parseLong (second xs))))
                         (contains? #{"all" "telegram" "schedule" "daemon"} a) (recur (next xs) (assoc opts :source (keyword a)))
                         :else (recur (next xs) opts)))))
        res (tail-logs parsed)]
    (println (format-logs res))
    (when-not (:ok? res) (System/exit 1))))
