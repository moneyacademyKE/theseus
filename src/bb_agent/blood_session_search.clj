(ns bb-agent.blood-session-search
  "Babashka adapter over the native Blood `blood-session-search` kernel.

   Provides uniform binary resolution (`:bin` opt > `$BLOOD_SESSION_SEARCH_BIN`
   > `~/.local/bin/blood-session-search`), availability checks, and structured
   JSON search execution with graceful `:binary-missing` receipts."
  (:require [bb-agent.blood-bin :as blood-bin]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_SESSION_SEARCH_BIN")
(def default-timeout-ms 15000)

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-session-search"))

(defn resolve-bin
  "Precedence: (:bin opts) > $BLOOD_SESSION_SEARCH_BIN > default."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn available?
  "True when the resolved `blood-session-search` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn- build-args [bin sessions-dir query {:keys [limit session prefix max-bytes sort]}]
  (cond-> [bin "--json"]
    (some? limit) (conj "--limit" (str (long limit)))
    (and (string? session) (not (str/blank? session))) (conj "--session" session)
    (and (string? prefix) (not (str/blank? prefix))) (conj "--prefix" prefix)
    (some? max-bytes) (conj "--max-bytes" (str (long max-bytes)))
    (some? sort) (conj "--sort" (name sort))
    true (conj (str sessions-dir) (str query))))

(defn search!
  "Run native `blood-session-search` against `sessions-dir` for `query`.
   Returns `{:ok? true :engine :blood :bin ... :hits [{:session :file :score :snippet} ...]}`
   or `{:ok? false :engine :blood :error :binary-missing|:timeout|:parse-error|:exit-error ...}`."
  ([sessions-dir query] (search! sessions-dir query {}))
  ([sessions-dir query opts]
   (let [opts (or opts {})
         info (resolve-info opts)
         bin (:bin info)
         timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
     (if-not (available? opts)
       (blood-bin/stamp
        {:ok? false :engine :blood :error :binary-missing
         :err (str "binary not found: " bin)}
        info)
       (let [cmd (build-args bin sessions-dir query opts)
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
                    {:ok? true :engine :blood :hits (if (vector? parsed) parsed (vec parsed))}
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
