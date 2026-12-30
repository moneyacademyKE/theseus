(ns bb-agent.blood-codegraph
  "Babashka adapter over the native Blood `blood-codegraph` static Clojure
  CodeGraph kernel (`263 KB` arm64), with a graceful pure-Babashka fallback
  when the native binary is absent."
  (:require [bb-agent.blood-bin :as blood-bin]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_CODEGRAPH_BIN")
(def default-timeout-ms 15000)

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-codegraph"))

(defn resolve-bin
  "Precedence: (:bin opts) > this adapter's env var > default, unchanged."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn available?
  "True when the resolved `blood-codegraph` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

;; The fallback counts files, lines, defs and tests and NEVER resolves require
;; edges, so :edges is nil, not 0: a 0 here reads as a measured zero while the
;; native kernel reports 1619 on the same tree (measured 2026-12-31).
(defn- fallback-scan! [dirs callers-sym]
  (let [files (->> dirs
                   (mapcat (fn [d]
                             (when (fs/directory? (str d))
                               (concat (fs/glob (str d) "**.clj")
                                       (fs/glob (str d) "**.cljc")
                                       (fs/glob (str d) "**.bb")))))
                   (map str)
                   (remove #(str/includes? % "/."))
                   distinct
                   sort
                   vec)]
    (if (empty? files)
      {:ok? true :engine :babashka
       :data (cond-> {:files 0 :lines 0 :defs 0 :tests 0 :edges nil}
               callers-sym (assoc :caller_hits 0 :callers []))}
      (let [res (reduce
                 (fn [acc f]
                   (let [txt (try (slurp f) (catch Exception _ ""))
                         ls (str/split-lines txt)
                         trimmed (map str/trim ls)
                         defs (count (filter #(or (str/starts-with? % "(defn ")
                                                  (str/starts-with? % "(defn- ")
                                                  (str/starts-with? % "(def ")
                                                  (str/starts-with? % "(defmacro ")
                                                  (str/starts-with? % "(defmulti ")) trimmed))
                         tests (count (filter #(or (str/starts-with? % "(deftest ")
                                                   (str/starts-with? % "(t/deftest ")) trimmed))
                         hit? (and callers-sym (str/includes? txt callers-sym))]
                     (cond-> (-> acc
                                 (update :files inc)
                                 (update :lines + (count ls))
                                 (update :defs + defs)
                                 (update :tests + tests))
                       hit? (update :callers conj f))))
                 {:files 0 :lines 0 :defs 0 :tests 0 :edges nil :callers []}
                 files)]
        {:ok? true :engine :babashka
         :data (if callers-sym
                 (assoc res :caller_hits (count (:callers res)))
                 (dissoc res :callers))}))))

(defn scan!
  "Scan one or more Clojure source directories via native Blood `blood-codegraph`
  (falling back to pure Babashka when absent unless `:no-fallback? true`).
  Optional `:callers` string returns all files referencing that symbol."
  ([dirs] (scan! dirs {}))
  ([dirs opts]
   (let [opts (or opts {})
         dir-vec (vec (if (string? dirs) [dirs] dirs))
         callers-sym (let [c (:callers opts)] (when (and (string? c) (not (str/blank? c))) c))
         bin (resolve-bin opts)
         timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
     (if-not (available? opts)
       (if (:no-fallback? opts)
         {:ok? false :engine :blood :error :binary-missing :bin bin
          :err (str "binary not found: " bin)}
         (fallback-scan! dir-vec callers-sym))
       (let [argv (cond-> [bin "--json"]
                    callers-sym (into ["--callers" callers-sym])
                    true (into (map str dir-vec)))
             proc (apply p/process {:out :string :err :string} argv)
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
  "Render a scan! receipt as one concise operator line, plus caller paths when
   `--callers` matched."
  [receipt]
  (if-not (:ok? receipt)
    (str "blood-codegraph (" (name (or (:engine receipt) :unknown)) ") failed: "
         (or (:err receipt) (:error receipt) "unknown error"))
    (let [{:keys [files lines defs tests edges caller_hits callers]} (:data receipt)
          head (str "blood-codegraph [" (name (:engine receipt)) "]: "
                    files " files (" lines " LOC) | defs=" defs
                    " tests=" tests " edges=" (if (nil? edges) "unmeasured (fallback does not resolve require edges)" (str edges))
                    (when (some? caller_hits) (str " | caller_hits=" caller_hits)))]
      (if (seq callers)
        (str head "\n" (str/join "\n" (map #(str "  " %) callers)))
        head))))
