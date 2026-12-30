(ns bb-agent.blood-brain-search
  "Babashka adapter over the native Blood `blood-brain-search` ranked full-text
  search kernel for Theseus brain/memory markdown corpora, with a graceful
  pure-Babashka fallback when the native binary is absent."
  (:require [bb-agent.blood-bin :as blood-bin]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_BRAIN_SEARCH_BIN")
(def default-timeout-ms 15000)

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-brain-search"))

(defn resolve-bin
  "Precedence: (:bin opts) > this adapter's env var > default, unchanged."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn available?
  "True when the resolved `blood-brain-search` binary is an executable file."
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
          (if (neg? idx) c (recur (+ idx nlen) (inc c))))))))

(defn- fallback-search! [dir query limit]
  (let [terms (->> (str/split (str/lower-case (str query)) #"\s+")
                   (map str/trim)
                   (remove str/blank?)
                   vec)]
    (cond
      (not (fs/directory? (str dir)))
      {:ok? false :engine :babashka :error :not-found :err (str "not a directory: " dir)}

      (empty? terms)
      {:ok? true :engine :babashka :data {:files_scanned 0 :total_hits 0 :hits []}}

      :else
      (let [files (->> (concat (fs/glob (str dir) "**.md") (fs/glob (str dir) "**.txt"))
                       (map str)
                       (remove #(str/includes? % "/."))
                       sort
                       vec)
            hits (->> files
                      (keep (fn [f]
                              (when-let [text (try (slurp f) (catch Exception _ nil))]
                                (let [low (str/lower-case text)
                                      plow (str/lower-case f)
                                      {:keys [matched score]}
                                      (reduce (fn [{:keys [matched score]} t]
                                                (let [bh (count-occurrences low t)
                                                      ph (count-occurrences plow t)]
                                                  (if (or (pos? bh) (pos? ph))
                                                    {:matched (inc matched)
                                                     :score (+ score (min 10 bh) (* 5 ph))}
                                                    {:matched matched :score score})))
                                              {:matched 0 :score 0}
                                              terms)]
                                  (when (pos? matched)
                                    (let [lines (str/split-lines text)
                                          [best-ln best-txt]
                                          (reduce (fn [[bl bt bh] [idx ln]]
                                                    (let [ll (str/lower-case ln)
                                                          h (count (filter #(str/includes? ll %) terms))]
                                                      (if (> h bh) [idx (str/trim ln) h] [bl bt bh])))
                                                  [1 "" 0]
                                                  (map-indexed (fn [i ln] [(inc i) ln]) lines))
                                          snip (if (> (count best-txt) 140) (subs best-txt 0 140) best-txt)]
                                      {:path f
                                       :score (+ score (* matched matched 3))
                                       :matched_terms matched
                                       :line best-ln
                                       :snippet snip}))))))
                      (sort-by (comp - :score))
                      vec)]
        {:ok? true :engine :babashka
         :data {:files_scanned (count files)
                :total_hits (count hits)
                :hits (vec (take limit hits))}}))))

(defn search!
  "Search `dir` for `query` returning ranked hits `{:path :score :matched_terms :line :snippet}`.
  Uses the native Blood `blood-brain-search` binary when available; falls back
  to pure Babashka when absent (unless `:no-fallback? true`)."
  ([dir query] (search! dir query {}))
  ([dir query opts]
   (let [opts (or opts {})
         limit (long (max 1 (or (:limit opts) 10)))
         bin (resolve-bin opts)
         timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
     (if-not (available? opts)
       (if (:no-fallback? opts)
         {:ok? false :engine :blood :error :binary-missing :bin bin
          :err (str "binary not found: " bin)}
         (fallback-search! dir query limit))
       (let [proc (p/process {:out :string :err :string}
                             bin "--json" "--limit" (str limit) (str dir) (str query))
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

(defn format-results
  "Render a search! receipt as concise operator text."
  [receipt]
  (if-not (:ok? receipt)
    (str "blood-brain-search (" (name (or (:engine receipt) :unknown)) ") failed: "
         (or (:err receipt) (:error receipt) "unknown error"))
    (let [{:keys [files_scanned total_hits hits]} (:data receipt)
          hdr (str "blood-brain-search [" (name (:engine receipt)) "]: scanned "
                   files_scanned " files, " total_hits " hits (top " (count hits) ")")]
      (if (empty? hits)
        hdr
        (str hdr "\n"
             (str/join "\n"
                       (map (fn [{:keys [score path line snippet]}]
                              (str "  [" score "] " path ":" line " — " snippet))
                            hits)))))))
