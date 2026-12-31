(ns bb-agent.blood-knowledge
  "Babashka adapter over the native Blood `blood-knowledge` guards kernel for
  Theseus brain/knowledge corpora, with graceful fallback handled by
  `bb-agent.knowledge` when the native binary is absent or fails."
  (:require [bb-agent.blood-bin :as blood-bin]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.time LocalDate]))

(def bin-env-var "BLOOD_KNOWLEDGE_BIN")
(def default-timeout-ms 15000)

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-knowledge"))

(defn resolve-bin
  "Precedence: (:bin opts) > $BLOOD_KNOWLEDGE_BIN > ~/.local/bin/blood-knowledge."
  ([] (resolve-bin {} (System/getenv)))
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([] (resolve-info {} (System/getenv)))
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn available?
  "True when the resolved `blood-knowledge` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn- normalize-row [r]
  {:slug (:slug r)
   :file (:file r)
   :status (keyword (or (:status r) "unmarked"))
   :fires (long (or (:fires r) 0))
   :verified (boolean (:verified r))
   :last-fired (:last_fired r)
   :machines (vec (or (:machines r) []))
   :ghosts (vec (or (:ghosts r) []))
   :guessed (vec (or (:guessed r) []))})

(defn- normalize-summary [raw]
  (let [n (long (or (:pages raw) 0))
        backed (long (or (:machine_backed raw) 0))
        idx (:index raw)]
    {:pages n
     :index {:dirs (vec (or (:dirs idx) []))
             :code-files (long (or (:code_files idx) 0))}
     :machine-backed backed
     :g (if (zero? n) 0.0 (double (/ backed n)))
     :wording-only (mapv normalize-row (:wording_only raw))
     :ghosted (mapv normalize-row (:ghosted raw))
     :guessed (mapv normalize-row (:guessed raw))}))

(defn guards!
  "Run the native `blood-knowledge guards --json` kernel over `dir`, `index-dirs`,
  and optional `ledger-paths`. Returns `{:ok? true :engine :blood :bin ... :data summary}`
  matching `bb-agent.knowledge/guard-coverage-summary`, or `{:ok? false :error ...}`."
  ([dir index-dirs] (guards! dir index-dirs [] {}))
  ([dir index-dirs ledger-paths] (guards! dir index-dirs ledger-paths {}))
  ([dir index-dirs ledger-paths opts]
   (let [opts (or opts {})
         bin (resolve-bin opts)
         timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))
         today (str (or (:today opts) (LocalDate/now)))
         max-age-days (long (or (:max-age-days opts) 30))]
     (if-not (available? opts)
       {:ok? false :engine :blood :error :binary-missing :bin bin
        :err (str "binary not found: " bin)}
       (let [argv (into [bin "guards" "--json" (str dir)
                         "--today" today
                         "--max-age-days" (str max-age-days)]
                        (concat
                         (mapcat (fn [d] ["--index" (str d)]) (or index-dirs []))
                         (mapcat (fn [l] ["--ledger" (str l)]) (or ledger-paths []))))
             proc (apply p/process {:out :string :err :string} argv)
             res (deref proc timeout-ms ::timeout)]
         (if (= ::timeout res)
           (do (p/destroy-tree proc)
               {:ok? false :engine :blood :error :timeout :bin bin :err "timed out"})
           (let [{:keys [exit out err]} res]
             (if (zero? (long (or exit 1)))
               (try
                 (let [parsed (json/parse-string (str/trim (str out)) true)]
                   {:ok? true :engine :blood :bin bin
                    :data (normalize-summary parsed)})
                 (catch Exception e
                   {:ok? false :engine :blood :bin bin :error :parse-error
                    :err (ex-message e) :out out}))
               {:ok? false :engine :blood :bin bin :exit exit
                :err (str/trim (str (or (not-empty err) out)))}))))))))
