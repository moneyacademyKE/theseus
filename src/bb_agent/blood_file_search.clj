(ns bb-agent.blood-file-search
  "Babashka adapter over the native Blood `blood-file-search` fast literal /
  case-insensitive workspace file search kernel, with a graceful pure-Babashka
  fallback when the native binary is absent."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_FILE_SEARCH_BIN")
(def default-timeout-ms 15000)

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-file-search"))

(defn resolve-bin
  "Precedence: (:bin opts) > $BLOOD_FILE_SEARCH_BIN > ~/.local/bin/blood-file-search."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env]
   (let [non-blank (fn [s] (when (and (string? s) (not (str/blank? s))) s))]
     (or (non-blank (:bin (when (map? opts) opts)))
         (non-blank (get env bin-env-var))
         (default-bin)))))

(defn available?
  "True when the resolved `blood-file-search` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(def ^:private skipped-dirs
  #{"node_modules" "target" "dist" "build" "venv" "__pycache__" "coverage"})

(def ^:private binary-exts
  #{".png" ".jpg" ".jpeg" ".gif" ".webp" ".ico" ".pdf"
    ".zip" ".tar" ".gz" ".bz2" ".xz" ".7z" ".jar" ".class"
    ".wasm" ".o" ".a" ".so" ".dylib" ".dll" ".exe" ".bin"
    ".db" ".sqlite" ".sqlite3" ".mp3" ".mp4" ".mov" ".wav" ".flac"
    ".ttf" ".otf" ".woff" ".woff2" ".pyc" ".beam" ".k2"})

(defn- skip-dir-name? [name]
  (or (str/starts-with? name ".")
      (contains? skipped-dirs name)))

(defn- binary-ext? [name]
  (let [low (str/lower-case name)]
    (boolean (some #(str/ends-with? low %) binary-exts))))

(defn- normalize-ext [ext]
  (let [s (str/lower-case (str/trim (str (or ext ""))))]
    (cond
      (str/blank? s) ""
      (str/starts-with? s ".") s
      :else (str "." s))))

(defn- has-null-byte? [^bytes bs]
  (let [lim (min 512 (alength bs))]
    (loop [i 0]
      (if (< i lim)
        (if (zero? (aget bs i))
          true
          (recur (inc i)))
        false))))

(defn- clip-line [line]
  (if (<= (count line) 500)
    line
    (subs line 0 500)))

(defn- walk-fallback-files [root norm-ext]
  (let [base-p (fs/path root)
        found (java.util.ArrayList.)]
    (fs/walk-file-tree
     base-p
     {:pre-visit-dir
      (fn [dir _attrs]
        (let [dname (str (fs/file-name dir))]
          (if (and (not= dir base-p) (skip-dir-name? dname))
            :skip-subtree
            :continue)))
      :visit-file
      (fn [file ^java.nio.file.attribute.BasicFileAttributes attrs]
        (when (.isRegularFile attrs)
          (let [fname (str (fs/file-name file))]
            (when (and (not (str/starts-with? fname "."))
                       (not (binary-ext? fname))
                       (or (str/blank? norm-ext)
                           (str/ends-with? (str/lower-case fname) norm-ext)))
              (.add found (str file)))))
        :continue)
      :visit-file-failed (fn [_ _] :continue)})
    (vec (sort found))))

(defn- fallback-search! [dir pattern {:keys [limit ignore-case? ext]}]
  (let [root (str dir)
        pat (str pattern)
        ci? (boolean ignore-case?)
        pat-low (when ci? (str/lower-case pat))
        norm-ext (normalize-ext ext)]
    (cond
      (not (fs/exists? root))
      {:ok? false :engine :babashka :error :not-found :err (str "path not found: " root)}

      (str/blank? pat)
      {:ok? true :engine :babashka
       :data {:files_scanned 0 :total_matches 0 :truncated false :matches []}}

      :else
      (let [files (walk-fallback-files root norm-ext)
            state (reduce
                   (fn [{:keys [files-scanned total matches] :as acc} f]
                     (let [bs (try (java.nio.file.Files/readAllBytes (fs/path f))
                                   (catch Exception _ nil))]
                       (if (or (nil? bs) (has-null-byte? bs))
                         acc
                         (let [text (String. ^bytes bs java.nio.charset.StandardCharsets/UTF_8)
                               hit-file? (if ci?
                                           (str/includes? (str/lower-case text) pat-low)
                                           (str/includes? text pat))]
                           (if-not hit-file?
                             (assoc acc :files-scanned (inc files-scanned))
                             (let [lines (str/split-lines text)
                                   [total' matches']
                                   (reduce
                                    (fn [[tot ms] [idx ln]]
                                      (let [col (if ci?
                                                  (str/index-of (str/lower-case ln) pat-low)
                                                  (str/index-of ln pat))]
                                        (if (and col (not (neg? col)))
                                          [(inc tot)
                                           (if (< (count ms) limit)
                                             (conj ms {:path f
                                                       :line (inc idx)
                                                       :col (inc col)
                                                       :text (clip-line ln)})
                                             ms)]
                                          [tot ms])))
                                    [total matches]
                                    (map-indexed vector lines))]
                               {:files-scanned (inc files-scanned)
                                :total total'
                                :matches matches'}))))))
                   {:files-scanned 0 :total 0 :matches []}
                   files)]
        {:ok? true :engine :babashka
         :data {:files_scanned (:files-scanned state)
                :total_matches (:total state)
                :truncated (> (:total state) (count (:matches state)))
                :matches (:matches state)}}))))

(defn search!
  "Recursively search `dir` for literal `pattern`, returning matches
  `{:path :line :col :text}` along with `:files_scanned`, `:total_matches`,
  and `:truncated`.

  Options:
  - `:limit`        max matches returned (default 50)
  - `:ignore-case?` case-insensitive ASCII matching (default false)
  - `:ext`          optional file extension filter (e.g. \"clj\" or \".clj\")
  - `:bin`          override path to `blood-file-search` binary
  - `:no-fallback?` return error instead of falling back to pure Babashka
  - `:timeout-ms`   subprocess timeout in ms (default 15000)"
  ([dir pattern] (search! dir pattern {}))
  ([dir pattern opts]
   (let [opts (or opts {})
         limit (long (max 1 (or (:limit opts) 50)))
         ignore-case? (boolean (:ignore-case? opts))
         ext (when (and (string? (:ext opts)) (not (str/blank? (:ext opts))))
               (str/trim (:ext opts)))
         bin (resolve-bin opts)
         timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
     (if-not (available? opts)
       (if (:no-fallback? opts)
         {:ok? false :engine :blood :error :binary-missing :bin bin
          :err (str "binary not found: " bin)}
         (fallback-search! dir pattern {:limit limit :ignore-case? ignore-case? :ext ext}))
       (let [cmd (cond-> [bin "--json" "--limit" (str limit)]
                   ignore-case? (conj "--ignore-case")
                   ext (conj "--ext" ext)
                   true (conj (str dir) (str pattern)))
             proc (apply p/process {:out :string :err :string} cmd)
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
    (str "blood-file-search (" (name (or (:engine receipt) :unknown)) ") failed: "
         (or (:err receipt) (:error receipt) "unknown error"))
    (let [{:keys [files_scanned total_matches truncated matches]} (:data receipt)
          hdr (str "blood-file-search [" (name (:engine receipt)) "]: scanned "
                   files_scanned " files, " total_matches " matches"
                   (when truncated (str " (showing first " (count matches) ", truncated)"))
                   (when (and (not truncated) (pos? total_matches))
                     (str " (showing " (count matches) ")")))]
      (if (empty? matches)
        hdr
        (str hdr "\n"
             (str/join "\n"
                       (map (fn [{:keys [path line col text]}]
                              (str "  " path ":" line ":" col ": " text))
                            matches)))))))
