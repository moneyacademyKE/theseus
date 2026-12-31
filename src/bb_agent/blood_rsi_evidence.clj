(ns bb-agent.blood-rsi-evidence
  "Babashka adapter over the native Blood `blood-rsi-evidence` windowed receipt
   scanner kernel.

   Provides uniform binary resolution (`:bin` opt > `$BLOOD_RSI_EVIDENCE_BIN`
   > `~/.local/bin/blood-rsi-evidence`), availability checks, and single-pass
   multi-file JSONL receipt window aggregation with structured `:binary-missing`
   receipts."
  (:require [bb-agent.blood-bin :as blood-bin]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_RSI_EVIDENCE_BIN")
(def default-timeout-ms 15000)

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-rsi-evidence"))

(defn resolve-bin
  "Precedence: (:bin opts) > $BLOOD_RSI_EVIDENCE_BIN > default."
  ([] (resolve-bin {} (System/getenv)))
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([] (resolve-info {} (System/getenv)))
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn available?
  "True when the resolved `blood-rsi-evidence` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn- build-args [bin receipts-dir windows {:keys [exclude-prefixes]}]
  (-> [bin "--json"]
      (into (mapcat (fn [[start-ms end-ms]]
                      ["--window" (str (long start-ms) ":" (long end-ms))])
                    (or windows [])))
      (into (mapcat (fn [pfx]
                      (when (and (string? pfx) (not (str/blank? pfx)))
                        ["--exclude-prefix" pfx]))
                    (or exclude-prefixes [])))
      (conj (str receipts-dir))))

(defn- normalize-cluster [c]
  (cond-> {:failure/key (:failure_key c)
           :tool (str (or (:tool c) "unknown"))
           :count (long (or (:count c) 0))
           :first-at (long (:first_at c))
           :last-at (long (:last_at c))}
    (some? (:failure_label c)) (assoc :failure/label (:failure_label c))))

(defn- normalize-window [w]
  (let [tools (into {}
                    (map (fn [t]
                           [(:tool t) {:calls (long (or (:calls t) 0))
                                       :incomplete-receipts (long (or (:incomplete_receipts t) 0))}]))
                    (or (:tools w) []))
        counts (into {}
                     (map (fn [c]
                            (let [nc (normalize-cluster c)]
                              [(:failure/key nc) nc])))
                     (or (:clusters w) []))
        owners (into (sorted-map)
                     (map (fn [o]
                            [(:failure_key o) (into (sorted-set) (or (:tools o) []))]))
                     (or (:signature_owners w) []))
        ledger (reduce (fn [acc {:keys [tool session ok count]}]
                         (assoc-in acc [tool [session ok]] (long (or count 0))))
                       {}
                       (or (:outcomes w) []))]
    {:start-ms (long (:start_ms w))
     :end-ms (long (:end_ms w))
     :total-receipts (long (or (:total_receipts w) 0))
     :signature-sample {:tools tools
                        :counts counts
                        :signature-owners owners}
     :ledger-outcomes ledger}))

(defn- normalize-report [raw]
  {:files-scanned (long (or (:files_scanned raw) 0))
   :total-lines (long (or (:total_lines raw) 0))
   :valid-rows (long (or (:valid_rows raw) 0))
   :excluded-rows (long (or (:excluded_rows raw) 0))
   :corrupt-lines (long (or (:corrupt_lines raw) 0))
   :undated-rows (long (or (:undated_rows raw) 0))
   :complete? (boolean (:complete raw))
   :windows (mapv normalize-window (or (:windows raw) []))})

(defn scan-windows!
  "Run native `blood-rsi-evidence` over `receipts-dir` for `windows`
   (a sequence of `[start-ms end-ms]` epoch-millisecond pairs).
   Returns `{:ok? true :engine :blood :bin ... :data {...}}`
   or `{:ok? false :engine :blood :error :binary-missing|:timeout|:parse-error|:exit-error ...}`."
  ([receipts-dir windows] (scan-windows! receipts-dir windows {}))
  ([receipts-dir windows opts]
   (let [opts (or opts {})
         info (resolve-info opts)
         bin (:bin info)
         timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
     (if-not (available? opts)
       (blood-bin/stamp
        {:ok? false :engine :blood :error :binary-missing
         :err (str "binary not found: " bin)}
        info)
       (let [cmd (build-args bin receipts-dir windows opts)
             proc (apply p/process {:out :string :err :string} cmd)
             res (deref proc timeout-ms ::timeout)]
         (if (= ::timeout res)
           (do (p/destroy-tree proc)
               (blood-bin/stamp
                {:ok? false :engine :blood :error :timeout :err "timed out"}
                info))
           (let [{:keys [exit out err]} res]
             (if (zero? (long (or exit 1)))
               (try
                 (let [parsed (json/parse-string (str/trim (str out)) true)]
                   (blood-bin/stamp
                    {:ok? true :engine :blood :data (normalize-report parsed)}
                    info))
                 (catch Exception e
                   (blood-bin/stamp
                    {:ok? false :engine :blood :error :parse-error
                     :err (ex-message e) :out out}
                    info)))
               (blood-bin/stamp
                {:ok? false :engine :blood :error :exit-error :exit exit
                 :err (str/trim (str (or (not-empty err) out)))}
                info)))))))))
