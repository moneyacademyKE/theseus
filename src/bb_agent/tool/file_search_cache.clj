(ns bb-agent.tool.file-search-cache
  "The bounded searchable-text cache, the line-clipping helpers and the
   file-eligibility predicates the search matcher depends on.

   Split out of bb-agent.tool.file-search under bd-366c: this namespace owns
   one concern (read, cache, clip, qualify) and the search engine owns the
   other (match, page, report). It is the single owner of the bounded
   (mtime, size) searchable-text cache."
  (:require [babashka.fs :as fs]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.path :as path]
            [clojure.string :as str]))

(def ^:private max-search-cache-entries 2048)
(def ^:private max-search-cache-chars 24000000)
(defonce ^:private search-text-cache (atom {:entries {} :chars 0 :hits 0 :misses 0}))

(defn clear-search-text-cache!
  "Reset the bounded `(mtime, size)` searchable-text cache."
  []
  (reset! search-text-cache {:entries {} :chars 0 :hits 0 :misses 0})
  nil)

(defn search-text-cache-stats
  "Return {:entries :chars :hits :misses} for the bounded searchable-text cache."
  []
  (let [{:keys [entries chars hits misses]} @search-text-cache]
    {:entries (count entries) :chars chars :hits hits :misses misses}))

(defn- search-cache-key [p]
  (str (.normalize (.toAbsolutePath (fs/path p)))))

(defn evict-search-text-cache!
  "Evict a single path from the bounded searchable-text cache (ADR 0123)."
  [p]
  (let [k (search-cache-key p)]
    (swap! search-text-cache
           (fn [{:keys [entries chars] :as st}]
             (if-let [old (get entries k)]
               (let [old-len (if (string? (:val old)) (count (:val old)) 0)]
                 (-> st
                     (update :entries dissoc k)
                     (assoc :chars (max 0 (- chars old-len)))))
               st))))
  nil)

;; ---------- search (literal + regex + glob) ----------

(def ^:private max-search-line-chars 500)

(def default-ignored-search-dirs
  #{"node_modules" "target" "dist" "build" ".next" ".nuxt"
    ".venv" "venv" "__pycache__" ".clj-kondo" ".cpcache"
    ".lsp" ".cache" ".gradle" ".terraform" "coverage"})

(defn- match-offset [line query compiled-re]
  (if compiled-re
    (let [m (re-matcher compiled-re line)]
      (if (.find m) (.start m) 0))
    (let [idx (str/index-of line query)]
      (if (and idx (not (neg? idx))) idx 0))))

(defn- clip-search-line [line query compiled-re]
  (let [len (count line)]
    (if (<= len max-search-line-chars)
      {:text line :truncated? false}
      (let [hit (match-offset line query compiled-re)
            half (quot max-search-line-chars 2)
            start (max 0 (min (- len max-search-line-chars) (- hit half)))
            end (min len (+ start max-search-line-chars))
            omitted (- len (- end start))
            prefix (if (pos? start) "..." "")
            snippet (str prefix (subs line start end) " ... [truncated " omitted " chars]")]
        {:text snippet :truncated? true}))))

(defn grep-line [query compiled-re line-number line]
  (let [{:keys [text truncated?]} (clip-search-line line query compiled-re)]
    (cond-> {:line/number line-number
             :line/text text
             :match query}
      truncated? (assoc :line/truncated? true))))

(defn- git-internal-path? [file]
  (some #(= ".git" (str %)) (fs/components file)))

(defn- ignored-relative-dir?
  "True when `file`'s path relative to `base` traverses a noisy build/vendor
   directory (e.g. node_modules, target, dist, .venv). Explicit searches whose
   `base` is already inside such a directory remain allowed."
  [base file]
  (when (and base (fs/directory? base))
    (try
      (let [rel (fs/relativize base file)
            parent (fs/parent rel)]
        (when parent
          (boolean (some #(contains? default-ignored-search-dirs (str %))
                         (fs/components parent)))))
      (catch Exception _ false))))

(defn searchable-file?
  ([file] (searchable-file? nil file))
  ([base file]
   (and (fs/regular-file? file)
        (not (git-internal-path? file))
        (not (ignored-relative-dir? base file))
        (not (path/protected-secret-path? file))
        (not (path/file-too-large? file common/max-read-bytes))
        (not (path/binary-file? file)))))

(def max-search-context-lines 10)

(defn- clip-plain-line [line]
  (if (<= (count line) max-search-line-chars)
    line
    (let [omitted (- (count line) max-search-line-chars)]
      (str (subs line 0 max-search-line-chars) " ... [truncated " omitted " chars]"))))

(defn context-slice [lines start-idx end-idx]
  (mapv (fn [i]
          {:line/number (inc i)
           :line/text (clip-plain-line (nth lines i))})
        (range start-idx end-idx)))

(defn- bytes-binary? [^bytes bs]
  (let [lim (min 512 (alength bs))]
    (loop [i 0]
      (when (< i lim)
        (if (zero? (aget bs i))
          true
          (recur (inc i)))))))

(defn read-searchable-text
  "Read `file` via bounded `(mtime, size)` cache (ADR 0121) or single-syscall
   `Files/readAllBytes`, returning UTF-8 text or nil when binary/unreadable."
  ([file] (read-searchable-text file nil nil))
  ([file mtime size]
   (let [k (search-cache-key file)
         cached (when (and mtime size)
                  (let [e (get-in @search-text-cache [:entries k])]
                    (when (and e (= mtime (:mtime e)) (= size (:size e)))
                      e)))]
     (if cached
       (do
         (swap! search-text-cache update :hits inc)
         (when (string? (:val cached)) (:val cached)))
       (try
         (let [p (fs/path file)
               bs (java.nio.file.Files/readAllBytes p)
               bin? (bytes-binary? bs)
               txt (when-not bin? (String. bs java.nio.charset.StandardCharsets/UTF_8))
               st-mtime (or mtime (try (.toMillis (fs/last-modified-time p)) (catch java.io.IOException e
                                                              (binding [*out* *err*]
                                                                (println "[search] File metadata unavailable:" (.getMessage e)))
                                                              nil)))
               st-size (or size (long (alength bs)))
               val-entry (if bin? :binary txt)
               val-len (if (string? txt) (count txt) 0)]
           (swap! search-text-cache
                  (fn [{:keys [entries chars] :as st}]
                    (if (and st-mtime (<= val-len max-search-cache-chars))
                      (let [old (get entries k)
                            old-len (if (string? (:val old)) (count (:val old)) 0)
                            over? (or (>= (count entries) max-search-cache-entries)
                                      (> (+ (- chars old-len) val-len) max-search-cache-chars))
                            base-entries (if over? {} entries)
                            base-chars (if over? 0 (- chars old-len))]
                        (-> st
                            (update :misses inc)
                            (assoc :entries (assoc base-entries k {:mtime st-mtime :size st-size :val val-entry})
                                   :chars (+ base-chars val-len))))
                      (update st :misses inc))))
           txt)
         (catch Exception e
           (binding [*out* *err*]
             (println "[search] skipping unreadable file:" (str file) (.getMessage e)))
           nil))))))
