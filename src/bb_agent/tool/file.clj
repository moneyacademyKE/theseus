(ns bb-agent.tool.file
  (:require [babashka.fs :as fs]
            [bb-agent.aci :as aci]
            [bb-agent.atomic-io :as aio]
            [bb-agent.brain-verify :as bv]
            [bb-agent.conflict-blocks :as conflict-blocks]
            [bb-agent.hashline :as hashline]
            [bb-agent.tool.common :as common]
            [bb-agent.knowledge :as knowledge]
            [bb-agent.knowledge-usage :as ku]
            [bb-agent.path-lock :as path-lock]
            [bb-agent.platform :as platform]
            [bb-agent.repl :as repl]
            [bb-agent.repl-ops :as repl-ops]
            [bb-agent.session :as session]
            [bb-agent.tool.path :as path]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.io PushbackReader StringReader]))

(defn syntax-check-content
  "Check-first pure syntax validator for structured files (.clj/.cljs/.cljc/.bb,
   .json, .edn) before atomic disk writes. Returns {:ok? true} or
   {:ok? false :kind str :error str}."
  [path content]
  (let [p (str/lower-case (str (or path "")))
        s (str (or content ""))]
    (cond
      (repl/clojure-file? p)
      (let [chk (repl/parse-check-clojure s)]
        (if (:ok? chk) {:ok? true} {:ok? false :kind "Clojure" :error (:error chk)}))

      (str/ends-with? p ".json")
      (if (str/blank? s)
        {:ok? false :kind "JSON" :error "empty JSON document"}
        (try
          (json/parse-string s)
          {:ok? true}
          (catch Throwable t
            {:ok? false :kind "JSON" :error (.getMessage t)})))

      (str/ends-with? p ".edn")
      (try
        (with-open [r (PushbackReader. (StringReader. s))]
          (loop []
            (when-not (identical? ::eof (edn/read {:eof ::eof :default tagged-literal} r))
              (recur))))
        {:ok? true}
        (catch Throwable t
          {:ok? false :kind "EDN" :error (.getMessage t)}))

      :else
      {:ok? true})))

(defn- parse-opt-long [v]
  (cond
    (nil? v) nil
    (integer? v) (long v)
    (string? v) (or (parse-long (str/trim v)) ::invalid)
    :else ::invalid))

;; ---------- Session-scoped fully-read path tracking (OpenCrabs read_state.rs) ----------

(defonce ^:private fully-read-paths (atom {}))
(defonce ^:private read-line-ranges (atom {}))

(defn- canonical-key-path [p]
  (try
    (str (fs/canonicalize p))
    (catch Exception _
      (str (fs/absolutize p)))))

(defn content-sha256
  "Return lowercase hex SHA-256 digest of string `s` (UTF-8)."
  [^String s]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")
        digest (.digest md (.getBytes (str (or s "")) "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) digest))))

(defn- file-sha256 [path]
  (when (and path (fs/regular-file? path))
    (try
      (content-sha256 (slurp (str path)))
      (catch Exception _ ::read-error))))

(defn mark-fully-read!
  "Record that `session-id` has been shown the full contents of `path`,
   capturing its SHA-256 content hash for external-modification detection (ADR 0065)."
  ([session-id path]
   (mark-fully-read! session-id path (when (and path (fs/regular-file? path))
                                       (try (slurp (str path))
                                            (catch Exception _ ::read-error)))))
  ([session-id path content]
   (when (and session-id path)
     (let [h (if (string? content) (content-sha256 content) :recorded)]
       (swap! fully-read-paths assoc [(str session-id) (canonical-key-path path)] h)))
   nil))

(defn- merge-intervals [intervals]
  (reduce (fn [acc [a b]]
            (if (empty? acc)
              [[a b]]
              (let [[la lb] (peek acc)]
                (if (<= a (inc lb))
                  (conj (pop acc) [la (max lb b)])
                  (conj acc [a b])))))
          []
          (sort-by first intervals)))

(defn- record-read-range!
  "Record a 1-based inclusive line range [from-i to-i] read for session-id/path;
   once merged ranges cover 1..total, mark the file fully read (ADR 0088)."
  [session-id path from-i to-i total full]
  (when (and session-id path (pos? (long total)) (<= from-i to-i))
    (let [k [(str session-id) (canonical-key-path path)]
          merged (get (swap! read-line-ranges update k #(merge-intervals (conj (or % []) [from-i to-i]))) k)]
      (when (and (= 1 (count merged))
                 (= 1 (ffirst merged))
                 (>= (second (first merged)) total))
        (mark-fully-read! session-id path full)))))

(defn was-fully-read?
  "True when `session-id` was shown the full contents of `path` this run."
  [session-id path]
  (boolean
   (and session-id path
        (contains? @fully-read-paths [(str session-id) (canonical-key-path path)]))))

(defn externally-modified?
  "True when `path` was previously read in `session-id` with a recorded SHA-256
   hash and its current on-disk bytes differ (immune to identical-byte mtime bumps)."
  [session-id path]
  (boolean
   (when (and session-id path (fs/regular-file? path))
     (let [recorded (get @fully-read-paths [(str session-id) (canonical-key-path path)])]
       (and (string? recorded)
            (let [current (file-sha256 path)]
              (and (string? current) (not= recorded current))))))))

(def ^:private default-max-read-lines 2000)
(def ^:private default-max-read-chars 65536)

(defn- auto-paginate-full-read
  "Bound range-less read_file output to default-max-read-lines / default-max-read-chars
   so giant logs or lockfiles never blow up turn context in one call (ADR 0072)."
  [full]
  (let [lines (str/split-lines full)
        total (count lines)
        over-lines? (> total default-max-read-lines)
        over-chars? (> (count full) default-max-read-chars)]
    (if-not (or over-lines? over-chars?)
      {:truncated? false :content full}
      (let [capped-lines (subvec (vec lines) 0 (min total default-max-read-lines))
            [kept end-line]
            (loop [idx 0 acc [] chars 0]
              (if (>= idx (count capped-lines))
                [(str/join "\n" acc) idx]
                (let [ln (nth capped-lines idx)
                      add-len (+ (count ln) (if (pos? idx) 1 0))]
                  (cond
                    (and (zero? idx) (> (count ln) default-max-read-chars))
                    [(subs ln 0 default-max-read-chars) 1]

                    (> (+ chars add-len) default-max-read-chars)
                    [(str/join "\n" acc) idx]

                    :else
                    (recur (inc idx) (conj acc ln) (+ chars add-len))))))]
        {:truncated? true
         :content kept
         :start-line 1
         :end-line end-line
         :total-lines total
         :hint (str "File truncated at line " end-line " of " total
                    " (default cap: " default-max-read-lines " lines / " default-max-read-chars
                    " chars). Pass start_line=" (inc end-line) " and end_line to continue reading.")}))))

(declare read-file!)

(defn- read-files-batch! [{:keys [paths] :as args}]
  (let [items (vec (take 12 paths))
        sid (:session/id args)
        results (mapv (fn [item]
                        (let [m (if (string? item) {:path item} item)
                              r (read-file! (assoc m :session/id sid))]
                          (if (= :ok (:status r))
                            (select-keys r [:path :content :bytes :start-line :end-line :total-lines :truncated?])
                            {:path (:path m) :status :error :error/message (:error/message r)})))
                      items)]
    (common/ok-result "read_file"
                      {:batch? true
                       :count (count results)
                       :files results})))

(defn- read-file! [{:keys [path paths start_line end_line offset limit hashlines] :as args}]
  (if (seq paths)
    (read-files-batch! args)
    (let [sid (:session/id args)
        target (path/checked-read-path "read_file" path)
        raw-s (if (some? start_line) start_line offset)
        s-line (parse-opt-long raw-s)
        lim (parse-opt-long limit)
        e-line (cond
                 (some? end_line) (parse-opt-long end_line)
                 (and (integer? lim) (>= lim 1)) (+ (if (integer? s-line) s-line 1) (dec lim))
                 :else nil)]
    (cond
      (= :error (:status target)) target

      (or (= ::invalid s-line) (= ::invalid e-line) (= ::invalid lim))
      (common/error-result "read_file" "start_line, end_line, offset, and limit must be positive integers" {:path path})

      (and lim (< lim 1))
      (common/error-result "read_file" "limit must be >= 1" {:path path :limit lim})

      (and s-line (< s-line 1))
      (common/error-result "read_file" "start_line/offset must be >= 1" {:path path :start-line s-line})

      (and e-line (< e-line 1))
      (common/error-result "read_file" "end_line must be >= 1" {:path path :end-line e-line})

      (and s-line e-line (> s-line e-line))
      (common/error-result "read_file" "start_line cannot exceed end_line"
                           {:path path :start-line s-line :end-line e-line})

      (not (fs/exists? target))
      (path/not-found-error "read_file" path)

      (fs/directory? target)
      (common/error-result "read_file" (str "Path is a directory: " path) {:path path})

      (path/protected-secret-path? target)
      (common/error-result "read_file"
                           (str "Refused: protected secret path: " path)
                           {:path path :executed? false})

      (path/file-too-large? target common/max-read-bytes)
      (common/error-result "read_file"
                           (str "File too large: " path)
                           {:path path :max/bytes common/max-read-bytes})

      (path/binary-file? target)
      (common/error-result "read_file"
                           (str "Refused: binary file (use shell tools like file/strings/hexdump): " path)
                           {:path path :executed? false :binary? true})

      :else
      (let [full (slurp (str target))
            tstr (str target)
            _ (when (and (str/includes? (platform/posix-slashes tstr) "/brain/knowledge/")
                         (str/ends-with? tstr ".md"))
                (ku/record! {:page (str (fs/file-name target))
                             :action :read
                             :surface :chat
                             :session-id sid}))
            conflicts (when (str/includes? full "<<<<<<<")
                        (not-empty (conflict-blocks/extract-blocks tstr full)))]
        (if (or s-line e-line)
          (let [lines (str/split-lines full)
                total (count lines)
                from-i (max 1 (or s-line 1))
                to-i (min total (or e-line total))
                truncated? (or (> from-i 1) (< to-i total))
                sliced (if (or (zero? total) (> from-i total) (> from-i to-i))
                         ""
                         (str/join "\n" (subvec (vec lines) (dec from-i) to-i)))]
            (if (and sid (not truncated?))
              (mark-fully-read! sid target full)
              (record-read-range! sid target from-i to-i total full))
            (let [out-str (if hashlines (hashline/annotate-lines sliced from-i) sliced)]
              (common/ok-result "read_file"
                                (cond-> {:path tstr
                                         :content out-str
                                         :bytes (count (.getBytes out-str "UTF-8"))
                                         :start-line from-i
                                         :end-line (max (dec from-i) to-i)
                                         :total-lines total
                                         :truncated? truncated?}
                                  hashlines (assoc :hashlines? true)
                                  conflicts (assoc :conflict/blocks conflicts)))))
          (let [{:keys [truncated? content start-line end-line total-lines hint]}
                (auto-paginate-full-read full)]
            (if (and sid (not truncated?))
              (mark-fully-read! sid target full)
              (when (and sid end-line total-lines (< end-line total-lines))
                (record-read-range! sid target 1 end-line total-lines full)))
            (let [out-str (if hashlines (hashline/annotate-lines content 1) content)]
              (common/ok-result "read_file"
                                (cond-> {:path tstr
                                         :content out-str
                                         :bytes (count (.getBytes out-str "UTF-8"))}
                                  truncated? (assoc :truncated? true
                                                    :start-line start-line
                                                    :end-line end-line
                                                    :total-lines total-lines
                                                    :pagination/hint hint)
                                  hashlines (assoc :hashlines? true)
                                  conflicts (assoc :conflict/blocks conflicts)))))))))) )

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

(defn- write-file-unguarded
  [target content bytes append? create-dirs? snapshot]
  (path-lock/with-path-lock
    (str target)
    (fn [_]
      (when-let [parent (fs/parent target)]
        (when (or create-dirs? append?)
          (fs/create-dirs parent)))
      (if append?
        (spit (str target) content :append true)
        (aio/write-atomic-file! target content))))
  (evict-search-text-cache! target)
  (merge (common/ok-result "write_file"
                           {:path (str target)
                            :bytes bytes
                            :append? (boolean append?)})
         (when snapshot {:snapshot snapshot})))

(defn- write-file! [{:keys [path content append? create-dirs?] :as args}]
  (let [sid (:session/id args)
        target (path/checked-write-path "write_file" path)
        content (or content "")
        bytes (count (.getBytes content "UTF-8"))]
    (cond
      (= :error (:status target)) target

      (path/protected-write-path? target)
      (common/error-result "write_file"
                           (str "Refused: protected secret path: " path)
                           {:path path :executed? false})

      (and sid
           (not append?)
           (fs/exists? target)
           (not (was-fully-read? sid target)))
      (common/error-result "write_file"
                           (str "Refused: existing file was not read in full this session (" path
                                "). Call read_file for the full file first, or use edit_file / append?=true.")
                           {:path path :executed? false})

      (and sid
           (not append?)
           (fs/exists? target)
           (externally-modified? sid target))
      (common/error-result "write_file"
                           (str "Refused: file was modified externally since your last read_file (" path
                                "). Re-read the file first before overwriting.")
                           {:path path :executed? false :stale-read? true})

      (> bytes common/max-write-bytes)
      (common/error-result "write_file"
                           (str "Content too large for write_file: " path)
                           {:path path :max/bytes common/max-write-bytes :bytes bytes})

      :else
      (let [bv-res (when-not append? (bv/check-brain-write target content))
            syn (when (and (not append?) (or (nil? bv-res) (:ok? bv-res)))
                  (syntax-check-content path content))]
        (cond
          (and bv-res (not (:ok? bv-res)))
          (common/error-result "write_file"
                               (:reason bv-res)
                               {:path path :executed? false :missing (:missing bv-res)})

          (and syn (not (:ok? syn)))
          (common/error-result "write_file"
                               (str "Refused: invalid " (:kind syn) " syntax in " path ": " (:error syn))
                               {:path path :executed? false})

          :else
          (let [guard (knowledge/guard-write! path)]
            (if (= :refused (:verdict guard))
              (common/error-result "write_file"
                                   (str "write refused by protection tier ("
                                        (name (:tier guard)) "): " path)
                                   {:path path :tier (:tier guard)})
              (let [res (write-file-unguarded target content bytes append? create-dirs?
                                              (:snapshot guard))]
                (when (and sid (not append?) (= :ok (:status res)))
                  (mark-fully-read! sid target content))
                (if (and (not append?) (= :ok (:status res)) (repl/clojure-file? target))
                  (merge res (repl-ops/try-reload-file-ns!
                              target
                              (or (:cwd args) (System/getProperty "user.dir"))
                              sid))
                  res)))))))))

;; ---------- surgical edit_file ----------

(defn- count-occurrences [haystack needle]
  (if (empty? needle)
    0
    (loop [idx 0 cnt 0]
      (let [found (.indexOf ^String haystack ^String needle (int idx))]
        (if (neg? found)
          cnt
          (recur (+ found (count needle)) (inc cnt)))))))

(defn- exact-match-lines
  "Return up to 10 1-based starting line numbers for exact occurrences of needle."
  [haystack needle]
  (if (empty? needle)
    []
    (loop [idx 0 acc []]
      (if (>= (count acc) 10)
        acc
        (let [found (.indexOf ^String haystack ^String needle (int idx))]
          (if (neg? found)
            acc
            (let [line-no (inc (count (re-seq #"\n" (subs haystack 0 found))))]
              (recur (+ found (count needle)) (conj acc line-no)))))))))

(defn- line-tokens [s]
  (set (re-seq #"[A-Za-z0-9_/?!$*+=<>.~:-]{2,}" (str/lower-case (str s)))))

(defn- nearest-line-hint
  "Find the 1-based line in file-lines with highest token overlap (>= 0.4)
   against the first non-blank line of needle-lines, or nil if no close line."
  [file-lines needle-lines]
  (when-let [anchor (first (remove str/blank? needle-lines))]
    (let [a-toks (line-tokens anchor)]
      (when (seq a-toks)
        (let [best (reduce-kv
                    (fn [acc idx line]
                      (let [l-toks (line-tokens line)
                            shared (count (filter l-toks a-toks))
                            score (/ (double shared) (double (count a-toks)))]
                        (if (> score (:score acc))
                          {:score score :line (inc idx) :text (str/trim line)}
                          acc)))
                    {:score 0.0 :line nil :text nil}
                    file-lines)]
          (when (>= (:score best) 0.4)
            (let [snippet (:text best)
                  line-no (:line best)
                  lo (max 0 (- line-no 3))
                  hi (min (count file-lines) (+ line-no 2))
                  ctx-str (->> (range lo hi)
                               (map (fn [i]
                                      (let [ln (nth file-lines i)
                                            clipped (if (> (count ln) 120)
                                                      (str (subs ln 0 120) "…")
                                                      ln)]
                                        (str (inc i) ": " clipped))))
                               (str/join "\n"))]
              {:line line-no
               :text (if (> (count snippet) 100)
                       (str (subs snippet 0 100) "...")
                       snippet)
               :context ctx-str})))))))

(defn- leading-ws [s]
  (or (re-find #"^[ \t]*" (str s)) ""))

(defn- reindent-replacement
  "Adjust `rep-lines` by the leading-whitespace delta between the matched
   file block (`matched-lines`) and `needle-lines` so fuzzy-line edits never
   corrupt file indentation."
  [matched-lines needle-lines rep-lines]
  (let [m-anchor (first (remove str/blank? matched-lines))
        n-anchor (first (remove str/blank? needle-lines))]
    (if (or (nil? m-anchor) (nil? n-anchor))
      rep-lines
      (let [m-ws (leading-ws m-anchor)
            n-ws (leading-ws n-anchor)]
        (cond
          (= m-ws n-ws) rep-lines

          (and (> (count m-ws) (count n-ws))
               (str/starts-with? m-ws n-ws))
          (let [add-prefix (subs m-ws (count n-ws))]
            (mapv (fn [ln] (if (str/blank? ln) ln (str add-prefix ln))) rep-lines))

          (and (> (count n-ws) (count m-ws))
               (str/starts-with? n-ws m-ws))
          (let [drop-prefix (subs n-ws (count m-ws))]
            (mapv (fn [ln]
                    (cond
                      (str/blank? ln) ln
                      (str/starts-with? ln drop-prefix) (subs ln (count drop-prefix))
                      :else ln))
                  rep-lines))

          :else rep-lines)))))

(defn- fuzzy-line-matches
  "Find 0-based start line indices where trimmed lines match needle-lines."
  [file-lines needle-lines]
  (let [n (count needle-lines)
        f-len (count file-lines)
        norm-needle (mapv str/trim needle-lines)]
    (if (or (zero? n) (> n f-len))
      []
      (filterv (fn [i]
                 (= norm-needle
                    (mapv #(str/trim (nth file-lines (+ i %))) (range n))))
               (range (inc (- f-len n)))))))

(defn- apply-edit-transform
  "Pure transform returning {:ok true :content ... :mode ... :replacements ...}
   or {:error \"...\"}."
  [original {:keys [old_text new_text replace_all start_line end_line start_anchor end_anchor]}]
  (let [new-s (str (or new_text ""))
        s-line (parse-opt-long start_line)
        e-line (parse-opt-long end_line)]
    (cond
      (some? start_anchor)
      (hashline/apply-hashline-edit original {:start_anchor start_anchor
                                              :end_anchor end_anchor
                                              :new_text new-s})

      (or (= ::invalid s-line) (= ::invalid e-line))
      {:error "start_line and end_line must be positive integers"}

      (and s-line e-line)
      (let [trailing-nl? (str/ends-with? original "\n")
            lines (vec (str/split-lines original))
            total (count lines)]
        (cond
          (or (< s-line 1) (< e-line s-line) (> e-line total))
          {:error (str "Invalid line range " s-line ".." e-line " for file with " total " lines")}

          :else
          (let [before (subvec lines 0 (dec s-line))
                after (subvec lines e-line)
                replacement-lines (if (empty? new-s) [] (str/split-lines new-s))
                joined (str/join "\n" (concat before replacement-lines after))
                final-s (if (and trailing-nl? (not (str/ends-with? joined "\n")))
                          (str joined "\n")
                          joined)]
            {:ok true :content final-s :mode :line-range :replacements 1})))

      (and (string? old_text) (not (empty? old_text)))
      (let [cnt (count-occurrences original old_text)]
        (cond
          (and (> cnt 1) (not replace_all))
          (let [mlines (exact-match-lines original old_text)]
            {:error (str "Ambiguous match: old_text matched " cnt
                         " times (on lines " (str/join ", " mlines)
                         "). Provide more surrounding context, use start_line/end_line, or set replace_all=true.")
             :match-lines mlines})

          (pos? cnt)
          (let [updated (if replace_all
                          (str/replace original old_text new-s)
                          (str/replace-first original old_text new-s))]
            {:ok true :content updated :mode :exact :replacements (if replace_all cnt 1)})

          :else
          ;; Whitespace-trimmed line-block fallback (unique match only).
          (let [trailing-nl? (str/ends-with? original "\n")
                file-lines (vec (str/split-lines original))
                needle-lines (vec (str/split-lines old_text))
                hits (fuzzy-line-matches file-lines needle-lines)]
            (cond
              (zero? (count hits))
              (if-let [hint (nearest-line-hint file-lines needle-lines)]
                {:error (str "old_text not found in file (exact or trimmed-line match). "
                             "Closest match near line " (:line hint) ":\n" (:context hint))
                 :nearest-line (:line hint)
                 :nearest-context (:context hint)}
                {:error "old_text not found in file (exact or trimmed-line match)"})

              (> (count hits) 1)
              (let [mlines (vec (take 10 (map inc hits)))]
                {:error (str "Ambiguous fuzzy match: old_text matched " (count hits)
                             " line blocks (on lines " (str/join ", " mlines)
                             "). Provide more surrounding context or use start_line/end_line.")
                 :match-lines mlines})

              :else
              (let [start-idx (first hits)
                    end-idx (+ start-idx (count needle-lines))
                    before (subvec file-lines 0 start-idx)
                    matched-block (subvec file-lines start-idx end-idx)
                    after (subvec file-lines end-idx)
                    raw-rep (if (empty? new-s) [] (vec (str/split-lines new-s)))
                    rep-lines (reindent-replacement matched-block needle-lines raw-rep)
                    joined (str/join "\n" (concat before rep-lines after))
                    final-s (if (and trailing-nl? (not (str/ends-with? joined "\n")))
                              (str joined "\n")
                              joined)]
                {:ok true :content final-s :mode :fuzzy-lines :replacements 1})))))

      :else
      {:error "edit_file requires either (old_text + new_text), (start_line + end_line + new_text), (start_anchor + new_text), or a non-empty edits vector"})))

(defn- normalize-edit-arg-lf [norm-lf arg]
  (cond-> arg
    (string? (:old_text arg)) (update :old_text norm-lf)
    (string? (:new_text arg)) (update :new_text norm-lf)))

(defn- apply-edits-transform
  "Atomically apply a non-empty sequential vector of edit maps in memory.
   Returns {:ok true :content ... :mode :multi-edit :replacements n :edits-applied m}
   or {:error ... :edit-index i ...} on the first failing edit without touching disk."
  [original edits norm-lf?]
  (let [norm-lf (fn [s] (if (string? s) (str/replace s "\r\n" "\n") s))]
    (cond
      (not (and (sequential? edits) (seq edits)))
      {:error "edit_file :edits must be a non-empty vector of edit maps"}

      (not (every? map? edits))
      {:error "Every item in edit_file :edits must be a map"}

      :else
      (let [res (reduce
                 (fn [{:keys [content replacements]} [idx item]]
                   (let [norm-item (if norm-lf? (normalize-edit-arg-lf norm-lf item) item)
                         tx (apply-edit-transform content norm-item)]
                     (if (:error tx)
                       (reduced (assoc tx
                                       :edit-index idx
                                       :error (str "Edit #" (inc idx) " failed: " (:error tx))))
                       {:content (:content tx)
                        :replacements (+ replacements (long (or (:replacements tx) 1)))})))
                 {:content original :replacements 0}
                 (map-indexed vector edits))]
        (if (:error res)
          res
          {:ok true
           :content (:content res)
           :mode :multi-edit
           :replacements (:replacements res)
           :edits-applied (count edits)})))))

(defn- edit-file! [{:keys [path] :as args}]
  (let [sid (:session/id args)
        target (path/checked-write-path "edit_file" path)]
    (cond
      (= :error (:status target)) target

      (path/protected-write-path? target)
      (common/error-result "edit_file"
                           (str "Refused: protected secret path: " path)
                           {:path path :executed? false})

      (not (fs/exists? target))
      (path/not-found-error "edit_file" path)

      (fs/directory? target)
      (common/error-result "edit_file" (str "Path is a directory: " path) {:path path})

      (path/file-too-large? target common/max-read-bytes)
      (common/error-result "edit_file" (str "File too large: " path)
                           {:path path :max/bytes common/max-read-bytes})

      (path/binary-file? target)
      (common/error-result "edit_file"
                           (str "Refused: binary file cannot be text-edited: " path)
                           {:path path :executed? false :binary? true})

      (and sid (externally-modified? sid target))
      (common/error-result "edit_file"
                           (str "Refused: file was modified externally since your last read_file (" path
                                "). Re-read the file first before editing.")
                           {:path path :executed? false :stale-read? true})

      :else
      (let [original (slurp (str target))
            bom? (str/starts-with? original "\uFEFF")
            crlf-n (count (re-seq #"\r\n" original))
            lf-n (count (re-seq #"\n" original))
            crlf? (and (pos? crlf-n) (>= (* 2 crlf-n) lf-n))
            norm-lf (fn [s] (if (string? s) (str/replace s "\r\n" "\n") s))
            stripped (cond-> original
                       bom? (subs 1)
                       (pos? crlf-n) norm-lf)
            norm-args (if (or (pos? crlf-n) bom?)
                        (normalize-edit-arg-lf norm-lf args)
                        args)
            tx (if (contains? args :edits)
                 (apply-edits-transform stripped (:edits args) (or (pos? crlf-n) bom?))
                 (apply-edit-transform stripped norm-args))]
        (cond
          (:error tx)
          (common/error-result "edit_file" (:error tx)
                               (cond-> {:path path}
                                 (some? (:edit-index tx)) (assoc :edit-index (:edit-index tx))
                                 (:match-lines tx) (assoc :match-lines (:match-lines tx))
                                 (:nearest-line tx) (assoc :nearest-line (:nearest-line tx))
                                 (:nearest-context tx) (assoc :nearest-context (:nearest-context tx))))

          (= stripped (:content tx))
          (common/error-result "edit_file"
                               "No-op edit: new_text is identical to existing content — no changes made."
                               {:path path :no-op? true :executed? false})

          :else
          (let [updated (cond-> (:content tx)
                          crlf? (str/replace "\n" "\r\n")
                          bom? (->> (str "\uFEFF")))
                bytes (count (.getBytes ^String updated "UTF-8"))
                syn (syntax-check-content path updated)]
            (cond
              (> bytes common/max-write-bytes)
              (common/error-result "edit_file"
                                   (str "Result too large for edit_file: " path)
                                   {:path path :max/bytes common/max-write-bytes :bytes bytes})

              (not (:ok? syn))
              (common/error-result "edit_file"
                                   (str "Refused: invalid " (:kind syn) " syntax after edit in " path ": " (:error syn))
                                   {:path path :executed? false})

              :else
              (let [guard (knowledge/guard-write! path)]
                (if (= :refused (:verdict guard))
                  (common/error-result "edit_file"
                                       (str "edit refused by protection tier ("
                                            (name (:tier guard)) "): " path)
                                       {:path path :tier (:tier guard)})
                  (do
                    (path-lock/with-path-lock
                      (str target)
                      (fn [_] (aio/write-atomic-file! target updated)))
                    (evict-search-text-cache! target)
                    (when-let [sid (:session/id args)]
                      (when (was-fully-read? sid target)
                        (mark-fully-read! sid target updated)))
                    (let [verify-cmd (or (:verify_cmd args) (get args "verify_cmd"))
                          verify-res (when (and (string? verify-cmd) (not (str/blank? verify-cmd)))
                                       (let [run-v! (requiring-resolve 'bb-agent.tool.process/run-verify-cmd!)
                                             vcwd (or (:cwd args) (str (fs/parent target)) (System/getProperty "user.dir"))]
                                         (run-v! verify-cmd vcwd 30000)))]
                      (merge (common/ok-result "edit_file"
                                               (merge (cond-> {:path (str target)
                                                               :bytes bytes
                                                               :mode (:mode tx)
                                                               :replacements (:replacements tx)
                                                               :changed? (not= original updated)}
                                                        (:edits-applied tx) (assoc :edits-applied (:edits-applied tx))
                                                        verify-res (assoc :verify verify-res))
                                                      (when (repl/clojure-file? target)
                                                        (repl-ops/try-reload-file-ns!
                                                         target
                                                         (or (:cwd args) (System/getProperty "user.dir"))
                                                         (:session/id args)))))
                             (when-let [snap (:snapshot guard)]
                               {:snapshot snap})))))))))))))

;; ---------- search (literal + regex + glob) ----------

(def ^:private max-search-line-chars 500)

(def ^:private default-ignored-search-dirs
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

(defn- grep-line [query compiled-re line-number line]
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

(defn- searchable-file?
  ([file] (searchable-file? nil file))
  ([base file]
   (and (fs/regular-file? file)
        (not (git-internal-path? file))
        (not (ignored-relative-dir? base file))
        (not (path/protected-secret-path? file))
        (not (path/file-too-large? file common/max-read-bytes))
        (not (path/binary-file? file)))))

(def ^:private max-search-context-lines 10)

(defn- clip-plain-line [line]
  (if (<= (count line) max-search-line-chars)
    line
    (let [omitted (- (count line) max-search-line-chars)]
      (str (subs line 0 max-search-line-chars) " ... [truncated " omitted " chars]"))))

(defn- context-slice [lines start-idx end-idx]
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

(defn- read-searchable-text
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
               st-mtime (or mtime (try (.toMillis (fs/last-modified-time p)) (catch Exception _ nil)))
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

(defn- search-file [file mtime size query q-lower compiled-re matcher ctx-lines]
  (if-let [raw (read-searchable-text file mtime size)]
    (let [skip? (and (nil? compiled-re)
                     (if q-lower
                       (not (str/includes? (str/lower-case raw) q-lower))
                       (not (str/includes? raw query))))]
      (if skip?
        []
        (let [lines (vec (str/split-lines raw))
              total (count lines)]
          (->> (range total)
               (keep (fn [idx]
                       (let [line (nth lines idx)]
                         (when (matcher line)
                           (let [hit (grep-line query compiled-re (inc idx) line)]
                             (if (pos? ctx-lines)
                               (assoc hit
                                      :context/before (context-slice lines (max 0 (- idx ctx-lines)) idx)
                                      :context/after (context-slice lines (inc idx) (min total (+ idx 1 ctx-lines))))
                               hit))))))))))
    []))

(defn- compile-glob-matchers [glob-pat]
  (let [pat (when (and (string? glob-pat) (not (str/blank? glob-pat)))
              (str/trim glob-pat))]
    (when pat
      (let [fs-def (java.nio.file.FileSystems/getDefault)
            pats (if (str/includes? pat "/")
                   [pat]
                   [pat (str "**/" pat)])]
        (mapv #(.getPathMatcher fs-def (str "glob:" %)) pats)))))

(defn- visit-file-candidate?
  "Fast attribute-based candidate check during walk-file-tree (ADR 0109):
   reuses BasicFileAttributes for non-symlink regular files and falls back to
   full symlink resolution + protected-secret-path? for symlinks."
  [file ^java.nio.file.attribute.BasicFileAttributes attrs check-secrets? check-size?]
  (cond
    (.isRegularFile attrs)
    (and (or (not check-size?) (<= (.size attrs) common/max-read-bytes))
         (or (not check-secrets?) (not (path/protected-secret-path? file))))

    (.isSymbolicLink attrs)
    (and (fs/regular-file? file)
         (not (path/protected-secret-path? file))
         (or (not check-size?) (not (path/file-too-large? file common/max-read-bytes))))

    :else false))

(defn- glob-files
  "Walk `base` pruning `.git` and `default-ignored-search-dirs` subtrees at
   pre-visit-dir (never descending into .git/objects or node_modules, ADR 0089),
   reusing BasicFileAttributes and deferring file reads + NUL checks to lazy
   scanning (ADR 0109)."
  [base glob-pat]
  (let [base-p (fs/path base)
        matchers (compile-glob-matchers glob-pat)
        check-secrets? (path/subtree-may-contain-secrets? base-p)
        found (java.util.ArrayList.)]
    (fs/walk-file-tree
     base-p
     {:pre-visit-dir
      (fn [dir _attrs]
        (let [dname (str (fs/file-name dir))]
          (if (and (not= dir base-p)
                   (or (= ".git" dname)
                       (contains? default-ignored-search-dirs dname)))
            :skip-subtree
            :continue)))
      :visit-file
      (fn [file ^java.nio.file.attribute.BasicFileAttributes attrs]
        (when (and (visit-file-candidate? file attrs check-secrets? true)
                   (or (nil? matchers)
                       (let [rel (fs/relativize base-p file)]
                         (some #(.matches ^java.nio.file.PathMatcher % rel) matchers))))
          (.add found (if (.isRegularFile attrs)
                        {:file file
                         :mtime (.toMillis (.lastModifiedTime attrs))
                         :size (.size attrs)}
                        {:file file :mtime nil :size nil})))
        :continue)
      :visit-file-failed (fn [_ _] :continue)})
    (vec found)))

(defn- file-matches? [file mtime size query q-lower compiled-re matcher]
  (if-let [raw (read-searchable-text file mtime size)]
    (cond
      (nil? compiled-re)
      (if q-lower
        (str/includes? (str/lower-case raw) q-lower)
        (str/includes? raw query))

      :else
      (boolean (some matcher (str/split-lines raw))))
    false))

(defn- search! [{:keys [path query regex glob context_lines case_insensitive files_only]}]
  (let [base (path/checked-read-path "search" path)
        query (or query "")
        ci? (boolean case_insensitive)
        fo? (boolean files_only)
        ctx-raw (parse-opt-long context_lines)
        compiled (when (and regex (not (str/blank? query)))
                   (try {:re (if ci?
                               (java.util.regex.Pattern/compile query java.util.regex.Pattern/CASE_INSENSITIVE)
                               (re-pattern query))}
                        (catch Exception e {:err (str "Invalid regex: " (.getMessage e))})))]
    (cond
      (str/blank? query)
      (common/error-result "search" "search requires non-empty :query" {})

      (= ::invalid ctx-raw)
      (common/error-result "search" "context_lines must be a non-negative integer" {:context_lines context_lines})

      (:err compiled)
      (common/error-result "search" (:err compiled) {:query query})

      (= :error (:status base)) base

      (not (fs/exists? base))
      (common/error-result "search" (str "Search path not found: " path) {:path path})

      (and (not (fs/directory? base)) (path/protected-secret-path? base))
      (common/error-result "search"
                           (str "Refused: protected secret path: " path)
                           {:path path :executed? false})

      :else
      (let [ctx-lines (long (max 0 (min max-search-context-lines (or ctx-raw 0))))
            compiled-re (:re compiled)
            q-lower (when (and ci? (nil? compiled-re)) (str/lower-case query))
            matcher (cond
                      compiled-re #(boolean (re-find compiled-re %))
                      q-lower #(str/includes? (str/lower-case %) q-lower)
                      :else #(str/includes? % query))
            files (if (fs/directory? base)
                    (glob-files base glob)
                    (if (searchable-file? nil base)
                      [{:file base :mtime nil :size nil}]
                      []))
            cap (common/bounded-count nil common/max-search-results)]
        (if fo?
          (let [raw-files (->> files
                               (filter (fn [{:keys [file mtime size]}]
                                         (file-matches? file mtime size query q-lower compiled-re matcher)))
                               (map (comp str :file))
                               (take (inc cap))
                               vec)
                truncated? (> (count raw-files) cap)
                matched-files (if truncated? (subvec raw-files 0 cap) raw-files)]
            (common/ok-result "search" (cond-> {:path (str base)
                                                :query query
                                                :files matched-files
                                                :files-only true}
                                         truncated? (assoc :truncated? true)
                                         regex (assoc :regex true)
                                         ci? (assoc :case-insensitive true)
                                         glob (assoc :glob glob))))
          (let [raw-matches (->> files
                                 (mapcat (fn [{:keys [file mtime size]}]
                                           (map #(assoc % :path (str file))
                                                (search-file file mtime size query q-lower compiled-re matcher ctx-lines))))
                                 (take (inc cap))
                                 vec)
                truncated? (> (count raw-matches) cap)
                matches (if truncated? (subvec raw-matches 0 cap) raw-matches)
                ci-files (when (and (empty? matches) (not ci?) (not regex))
                           (let [ql (str/lower-case query)
                                 ci-m #(str/includes? (str/lower-case %) ql)]
                             (->> files
                                  (filter (fn [{:keys [file mtime size]}]
                                            (file-matches? file mtime size query ql nil ci-m)))
                                  (map (comp str :file))
                                  (take 3)
                                  vec)))]
            (common/ok-result "search" (cond-> {:path (str base)
                                                :query query
                                                :matches matches}
                                         truncated? (assoc :truncated? true)
                                         regex (assoc :regex true)
                                         ci? (assoc :case-insensitive true)
                                         (pos? ctx-lines) (assoc :context-lines ctx-lines)
                                         glob (assoc :glob glob)
                                         (seq ci-files)
                                         (assoc :case-insensitive-files ci-files
                                                :hint (str "0 exact matches, but case-insensitive matches exist in "
                                                           (str/join ", " ci-files)
                                                           " — retry with case_insensitive=true"))))))))))

;; ---------- list_files (depth/glob/ignore-pruned discovery) ----------

(def ^:private default-list-max-depth 3)
(def ^:private max-list-depth 20)
(def ^:private default-list-max-results 100)
(def ^:private max-list-results 500)

(defn- list-files! [{:keys [path glob max_depth max_results]}]
  (let [target-path (if (str/blank? (str (or path ""))) "." path)
        base (path/checked-read-path "list_files" target-path)
        depth-raw (parse-opt-long max_depth)
        res-raw (parse-opt-long max_results)]
    (cond
      (= ::invalid depth-raw)
      (common/error-result "list_files" "max_depth must be a positive integer" {:max_depth max_depth})

      (= ::invalid res-raw)
      (common/error-result "list_files" "max_results must be a positive integer" {:max_results max_results})

      (= :error (:status base)) base

      (not (fs/directory? base))
      (common/error-result "list_files" (str "Path is not a directory: " target-path) {:path target-path})

      :else
      (let [depth (long (max 1 (min max-list-depth (or depth-raw default-list-max-depth))))
            cap (long (max 1 (min max-list-results (or res-raw default-list-max-results))))
            base-p (fs/path base)
            matchers (compile-glob-matchers glob)
            check-secrets? (path/subtree-may-contain-secrets? base-p)
            found (java.util.ArrayList.)]
        (fs/walk-file-tree
         base-p
         {:max-depth depth
          :pre-visit-dir
          (fn [dir _attrs]
            (let [dname (str (fs/file-name dir))]
              (if (and (not= dir base-p)
                       (or (= ".git" dname)
                           (contains? default-ignored-search-dirs dname)))
                :skip-subtree
                :continue)))
          :visit-file
          (fn [file attrs]
            (when (visit-file-candidate? file attrs check-secrets? false)
              (let [rel (fs/relativize base-p file)]
                (when (or (nil? matchers)
                          (some #(.matches ^java.nio.file.PathMatcher % rel) matchers))
                  (.add found (platform/posix-slashes rel)))))
            :continue)
          :visit-file-failed (fn [_ _] :continue)})
        (let [all-sorted (vec (sort found))
              total (count all-sorted)
              truncated? (> total cap)
              kept (if truncated? (subvec all-sorted 0 cap) all-sorted)]
          (common/ok-result "list_files"
                            (cond-> {:path (str base-p)
                                     :files kept
                                     :total-seen total
                                     :max-depth depth}
                              truncated? (assoc :truncated? true)
                              glob (assoc :glob glob))))))))

(def ^:private max-session-turns-slice 10)
(def ^:private max-session-turns-chars 20000)

(defn- read-session-turns! [{:keys [from to query] :session/keys [id]}]
  (let [index (fn [v] (cond (integer? v) (parse-long (str v))
                            (string? v) (parse-long (str/trim v))))
        search? (some? query)
        from-n (if (and search? (nil? from)) 0 (index from))
        to-n (index to)]
    (cond
      (str/blank? (str (or id "")))
      (common/error-result "read_session_turns"
                           "read_session_turns requires an active session"
                           {:executed? false})

      (and search? (or (not (string? query)) (str/blank? query)))
      (common/error-result "read_session_turns" "query must be a non-blank string"
                           {:executed? false})

      (or (nil? from-n) (neg? from-n)
          (if (nil? to-n) (or (not search?) (some? to)) (< to-n from-n)))
      (common/error-result "read_session_turns"
                           "from and to must be non-negative integers with from <= to"
                           {:executed? false})

      :else
      (let [capped-to (when-not search?
                        (min to-n (+' from-n (dec max-session-turns-slice))))
            {:keys [turns next-from]} (if search?
                                       (session/search-turns id query from-n to-n max-session-turns-slice)
                                       {:turns (session/load-turn-range id from-n capped-to)})
            indexes (when search? (mapv :turn/index turns))
            rendered (str/join
                      "\n\n"
                      (map (fn [{:keys [turn/index user/input assistant/final]}]
                             (str "[Turn " index "]\n"
                                  "User: " (or input "") "\n"
                                  "Assistant: " (or final "")))
                           turns))
            header (when search?
                     (str (if (seq indexes) (str "Matching turns: " (str/join ", " indexes))
                              "No matching turns.")
                          (when next-from (str ". Repeat query with from=" next-from " to continue."))
                          (when (seq indexes) "\n\n")))
            {:keys [text truncated? offload-path]}
            (aci/bounded-with-offload!
             rendered
             (- max-session-turns-chars (count header))
             {:session-id id
              :tag "session_turns"
              :label "[truncated]"
              :strict-cap? search?})]
        (common/ok-result "read_session_turns"
                          (cond-> {:from from-n
                                   :to (if search? to-n capped-to)
                                   :count (count turns)
                                   :output (str header text)}
                            search? (assoc :matches indexes)
                            next-from (assoc :next-from next-from)
                            truncated? (assoc :truncated? true)
                            offload-path (assoc :offload/path offload-path)))))))

(def handlers
  {"read_file" read-file!
   "write_file" write-file!
   "edit_file" edit-file!
   "search" search!
   "list_files" list-files!
   "read_session_turns" read-session-turns!})
