(ns bb-agent.blood-session-scan
  "Babashka adapter over the native Blood `blood-session-scan` forensic kernel,
  with a graceful pure-Babashka fallback when the native binary is absent.

  One concern: scan Theseus session `.edn` files (or a directory of them) for
  forensic counts — turns, halted turns, tool results, errors, denials, and
  specific defect-class markers — without loading megabytes of EDN into SCI."
  (:require [bb-agent.blood-bin :as blood-bin]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_SESSION_SCAN_BIN")
(def default-timeout-ms 15000)

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-session-scan"))

(defn resolve-bin
  "Precedence: (:bin opts) > this adapter's env var > default, unchanged."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn available?
  "True when the resolved `blood-session-scan` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn- count-occurrences [^String haystack ^String needle]
  (let [nlen (.length needle)]
    (if (zero? nlen)
      0
      (loop [pos 0 c 0]
        (let [idx (.indexOf haystack needle pos)]
          (if (neg? idx)
            c
            (recur (+ idx nlen) (inc c))))))))

(defn scan-text-fallback
  "Pure-Babashka fallback matching the native Blood scanner's marker set."
  [text]
  (let [s (str (or text ""))]
    {:bytes (long (count (.getBytes s "UTF-8")))
     :turns (count-occurrences s ":turn/started-at-ms")
     :halted_turns (count-occurrences s ":turn/ok false")
     :tool_results (count-occurrences s ":tool/name ")
     :errors (count-occurrences s ":status :error")
     :denied (count-occurrences s ":status :denied")
     :cce (count-occurrences s "cannot be cast to java.lang.CharSequence")
     :old_text_not_found (count-occurrences s "old_text not found")
     :syntax_refused (count-occurrences s "Refused: invalid ")
     :telegram_no_chat (count-occurrences s "this turn has no chat binding")
     :progress_halted (count-occurrences s ":turn/progress-halted? true")}))

(defn- fallback-scan! [path]
  (let [p (str path)
        files (cond
                (and (fs/regular-file? p) (str/ends-with? p ".edn")) [p]
                (fs/directory? p) (->> (fs/glob p "**.edn")
                                       (map str)
                                       (remove #(str/includes? % "/."))
                                       (filter fs/regular-file?)
                                       sort)
                :else nil)]
    (if (nil? files)
      {:ok? false :engine :babashka :error :not-found :err (str "cannot read " p)}
      (let [acc (reduce (fn [m f]
                          (let [row (try (scan-text-fallback (slurp f))
                                         (catch Exception _ nil))]
                            (if row
                              (-> (merge-with + m row) (update :files inc))
                              m)))
                        {:files 0 :bytes 0 :turns 0 :halted_turns 0 :tool_results 0
                         :errors 0 :denied 0 :cce 0 :old_text_not_found 0
                         :syntax_refused 0 :telegram_no_chat 0 :progress_halted 0}
                        files)]
        {:ok? true :engine :babashka :data acc}))))

(defn scan!
  "Scan `path` (an `.edn` file or directory of `.edn` session logs).
  Uses the native Blood `blood-session-scan` binary when available; falls back
  transparently to pure Babashka when absent (unless `:no-fallback? true`)."
  ([path] (scan! path {}))
  ([path opts]
   (let [opts (or opts {})
         bin (resolve-bin opts)
         timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
     (if-not (available? opts)
       (if (:no-fallback? opts)
         {:ok? false :engine :blood :error :binary-missing :bin bin
          :err (str "binary not found: " bin)}
         (fallback-scan! path))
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
  "Render a scan! receipt as one operator-friendly line."
  [receipt]
  (if-not (:ok? receipt)
    (str "blood-session-scan (" (name (or (:engine receipt) :unknown)) ") failed: "
         (or (:err receipt) (:error receipt) "unknown error"))
    (let [{:keys [files bytes turns halted_turns progress_halted tool_results
                  errors denied cce old_text_not_found syntax_refused
                  telegram_no_chat]} (:data receipt)]
      (str "blood-session-scan [" (name (:engine receipt)) "]: "
           files " files (" bytes " B) | turns=" turns
           " halted=" halted_turns " progress_halted=" progress_halted
           " | tools=" tool_results " errors=" errors " denied=" denied
           " | cce=" cce " old_text=" old_text_not_found
           " syntax_refused=" syntax_refused " tg_no_chat=" telegram_no_chat))))
