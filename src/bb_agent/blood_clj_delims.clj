(ns bb-agent.blood-clj-delims
  "Babashka adapter over the native Blood `blood-clj-delims` kernel for
   O(N) lexical Clojure delimiter diagnostics."
  (:require [babashka.process :as p]
            [bb-agent.blood-bin :as blood-bin]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_CLJ_DELIMS_BIN")
(def default-timeout-ms 15000)

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-clj-delims"))

(defn resolve-bin
  "Precedence: (:bin opts) > this adapter's env var > default."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn available?
  "True when the resolved `blood-clj-delims` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn- str->char [s]
  (when (and (string? s) (pos? (count s)))
    (.charAt ^String s 0)))

(defn- json->diag
  "Convert parsed JSON output from `blood-clj-delims --json` into the exact
   Clojure map shape returned by `bb-agent.clj-delims/diagnose-delimiters`."
  [m]
  (when (map? m)
    (if (true? (:ok m))
      {:ok? true}
      (let [kind (when (string? (:kind m)) (keyword (:kind m)))
            delim (str->char (:delim m))
            expected (str->char (:expected m))
            oa (:opened_at m)
            opened-at (when (map? oa)
                        {:delim (str->char (:delim oa))
                         :line (long (:line oa))
                         :col (long (:col oa))})]
        (when (and kind (number? (:line m)) (number? (:col m)))
          (cond-> {:ok? false
                   :kind kind
                   :line (long (:line m))
                   :col (long (:col m))
                   :detail (str (:detail m))}
            delim (assoc :delim delim)
            expected (assoc :expected expected)
            opened-at (assoc :opened-at opened-at)))))))

(defn diagnose-delimiters
  "Run the native Blood `blood-clj-delims` scanner over Clojure `source`.
   Returns the exact Clojure map shape of `bb-agent.clj-delims/diagnose-delimiters`,
   or `nil` if the binary is unavailable, times out, fails, or emits invalid JSON."
  ([source] (diagnose-delimiters source {}))
  ([source opts]
   (let [opts (or opts {})
         bin (resolve-bin opts)
         timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
     (when (available? opts)
       (try
         (let [proc (p/process {:in (str (or source ""))
                                :out :string
                                :err :string}
                               bin "--json" "-")
               res (deref proc timeout-ms ::timeout)]
           (if (= ::timeout res)
             (do (p/destroy-tree proc) nil)
             (let [{:keys [exit out]} res]
               (when (zero? (long (or exit 1)))
                 (json->diag (json/parse-string (str/trim (str out)) true))))))
         (catch Exception _ nil))))))
