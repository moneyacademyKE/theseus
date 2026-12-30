(ns bb-agent.blood-usage-stats
  "Babashka adapter over the native Blood `blood-usage-stats` aggregation kernel,
  with a graceful pure-Babashka fallback when the native binary is absent.

  One concern: aggregate Theseus `usage.edn` records (both vector `[ {...} ... ]`
  and line-delimited `{...}` EDN files) into token, cost, elapsed-ms, and
  per-provider / per-model summaries without loading multi-megabyte EDN into SCI."
  (:require [bb-agent.blood-bin :as blood-bin]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.io PushbackReader StringReader]))

(def bin-env-var "BLOOD_USAGE_STATS_BIN")
(def default-timeout-ms 15000)

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-usage-stats"))

(defn resolve-bin
  "Precedence: (:bin opts) > this adapter's env var > default, unchanged."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn available?
  "True when the resolved `blood-usage-stats` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn- read-edn-records [text]
  (let [rdr (PushbackReader. (StringReader. (str (or text ""))))
        eof ::eof]
    (loop [acc (transient [])]
      (let [form (try (edn/read {:eof eof} rdr)
                      (catch Exception _ eof))]
        (cond
          (= form eof) (persistent! acc)
          (map? form) (recur (conj! acc form))
          (sequential? form) (recur (reduce (fn [a x] (if (map? x) (conj! a x) a)) acc form))
          :else (recur acc))))))

(defn- non-empty-name [v]
  (cond
    (keyword? v) (let [s (name v)] (if (seq s) s "unknown"))
    (string? v) (if (seq v) v "unknown")
    :else "unknown"))

(defn- num-long [v]
  (if (number? v) (max 0 (long v)) 0))

(defn- num-double [v]
  (if (number? v) (double v) 0.0))

(defn- add-group [groups k rec]
  (let [kw (keyword k)
        cur (get groups kw {:records 0
                            :input_tokens 0
                            :output_tokens 0
                            :cache_read_tokens 0
                            :cache_write_tokens 0
                            :total_tokens 0
                            :cost_usd 0.0})]
    (assoc groups kw
           {:records (inc (:records cur))
            :input_tokens (+ (:input_tokens cur) (:input_tokens rec))
            :output_tokens (+ (:output_tokens cur) (:output_tokens rec))
            :cache_read_tokens (+ (:cache_read_tokens cur) (:cache_read_tokens rec))
            :cache_write_tokens (+ (:cache_write_tokens cur) (:cache_write_tokens rec))
            :total_tokens (+ (:total_tokens cur) (:total_tokens rec))
            :cost_usd (+ (:cost_usd cur) (:cost_usd rec))})))

(defn aggregate-text-fallback
  "Pure-Babashka fallback matching the native Blood `blood-usage-stats` schema."
  [text]
  (let [s (str (or text ""))
        bytes-scanned (long (count (.getBytes s "UTF-8")))
        recs (read-edn-records s)
        init {:records 0
              :turn_records 0
              :tool_records 0
              :bytes_scanned bytes-scanned
              :total_input_tokens 0
              :total_output_tokens 0
              :total_cache_read_tokens 0
              :total_cache_write_tokens 0
              :total_tokens 0
              :total_cost_usd 0.0
              :total_elapsed_ms 0
              :total_tool_calls 0
              :by_provider {}
              :by_model {}}]
    (reduce
     (fn [acc m]
       (let [is-tool? (= :tool (:usage/event m))
             in-tok (num-long (or (:tokens/input m) (:input-tokens m)))
             out-tok (num-long (or (:tokens/output m) (:output-tokens m)))
             cr-tok (num-long (or (:tokens/cache-read m) (:cache-read-tokens m)))
             cw-tok (num-long (or (:tokens/cache-write m) (:cache-write-tokens m)))
             raw-total (or (:tokens/total m) (:total-tokens m))
             tot-tok (if (number? raw-total)
                       (max 0 (long raw-total))
                       (+ in-tok out-tok cr-tok cw-tok))
             cost (num-double (or (:cost/estimate-usd m) (:cost-usd m)))
             elapsed (num-long (or (:tool/ms m) (:elapsed-ms m)))
             tcalls (num-long (or (:tool/calls m) (:tool-calls m)))
             rec {:input_tokens in-tok
                  :output_tokens out-tok
                  :cache_read_tokens cr-tok
                  :cache_write_tokens cw-tok
                  :total_tokens tot-tok
                  :cost_usd cost}
             acc* (-> acc
                      (update :records inc)
                      (update :total_input_tokens + in-tok)
                      (update :total_output_tokens + out-tok)
                      (update :total_cache_read_tokens + cr-tok)
                      (update :total_cache_write_tokens + cw-tok)
                      (update :total_tokens + tot-tok)
                      (update :total_cost_usd + cost)
                      (update :total_elapsed_ms + elapsed)
                      (update :total_tool_calls + tcalls))]
         (if is-tool?
           (update acc* :tool_records inc)
           (-> acc*
               (update :turn_records inc)
               (update :by_provider add-group (non-empty-name (:provider m)) rec)
               (update :by_model add-group (non-empty-name (:model m)) rec)))))
     init
     recs)))

(defn- fallback-aggregate! [path]
  (let [p (str path)]
    (if-not (fs/regular-file? p)
      {:ok? false :engine :babashka :error :not-found :err (str "cannot read " p)}
      (try
        {:ok? true :engine :babashka :data (aggregate-text-fallback (slurp p))}
        (catch Exception e
          {:ok? false :engine :babashka :error :read-error :err (ex-message e)})))))

(defn aggregate!
  "Aggregate usage records from `path` (a `usage.edn` file).
  Uses the native Blood `blood-usage-stats` binary when available; falls back
  transparently to pure Babashka when absent (unless `:no-fallback? true`)."
  ([path] (aggregate! path {}))
  ([path opts]
   (let [opts (or opts {})
         bin (resolve-bin opts)
         timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
     (if-not (available? opts)
       (if (:no-fallback? opts)
         {:ok? false :engine :blood :error :binary-missing :bin bin
          :err (str "binary not found: " bin)}
         (fallback-aggregate! path))
       (let [proc (p/process {:out :string :err :string} bin "--json" (str path))
             res (deref proc timeout-ms ::timeout)]
         (if (= ::timeout res)
           (do (p/destroy-tree proc)
               {:ok? false :engine :blood :error :timeout :bin bin :err "timed out"})
           (let [{:keys [exit out err]} res]
             (if (zero? (long (or exit 1)))
               (try
                 {:ok? true :engine :blood :bin bin
                  :data (json/parse-string (str/trim (str out)) true)}
                 (catch Exception e
                   {:ok? false :engine :blood :bin bin :error :parse-error
                    :err (ex-message e) :out out}))
               {:ok? false :engine :blood :bin bin :exit exit
                :err (str/trim (str (or (not-empty err) out)))}))))))))

(defn format-summary
  "Render an `aggregate!` receipt as one operator-friendly line."
  [receipt]
  (if-not (:ok? receipt)
    (str "blood-usage-stats (" (name (or (:engine receipt) :unknown)) ") failed: "
         (or (:err receipt) (:error receipt) "unknown error"))
    (let [{:keys [records turn_records tool_records bytes_scanned
                  total_input_tokens total_output_tokens
                  total_cache_read_tokens total_cache_write_tokens
                  total_tokens total_cost_usd total_elapsed_ms
                  by_provider by_model]} (:data receipt)]
      (format "blood-usage-stats [%s]: %d records (turns=%d, tools=%d, %d B) | tokens: in=%d out=%d cache_read=%d cache_write=%d total=%d | cost=%s | elapsed_ms=%d | providers=%d models=%d"
              (name (:engine receipt))
              (long (or records 0))
              (long (or turn_records 0))
              (long (or tool_records 0))
              (long (or bytes_scanned 0))
              (long (or total_input_tokens 0))
              (long (or total_output_tokens 0))
              (long (or total_cache_read_tokens 0))
              (long (or total_cache_write_tokens 0))
              (long (or total_tokens 0))
              (let [c (double (or total_cost_usd 0.0))]
                (if (zero? c)
                  "unpriced (no priced cost estimate in the ledger - not $0)"
                  (format "$%.4f" c)))
              (long (or total_elapsed_ms 0))
              (count by_provider)
              (count by_model)))))
