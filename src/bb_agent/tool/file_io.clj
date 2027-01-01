(ns bb-agent.tool.file-io
  "read_file and the read-side state every write guard depends on.

   The write half of this module moved to bb-agent.tool.file-write under
   bd-366c; what remains is bounded paging, read-state tracking, and content
   hashing, each inside the 500 LOC ceiling with no exemption."
  (:require [babashka.fs :as fs]
            [bb-agent.conflict-blocks :as conflict-blocks]
            [bb-agent.hashline :as hashline]
            [bb-agent.clj-load :as clj-load]
            [bb-agent.knowledge-usage :as ku]
            [bb-agent.platform :as platform]
            [bb-agent.repl :as repl]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.path :as path]
            [bb-agent.tool.read-args :as read-args]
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
      (let [chk (repl/parse-check-clojure s)
            ld (when (:ok? chk) (clj-load/load-check s))]
        (cond
          (not (:ok? chk)) {:ok? false :kind "Clojure" :error (:error chk)}
          (not (:ok? ld)) {:ok? false :kind "Clojure" :reason :unloadable :error (:error ld)}
          :else {:ok? true}))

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

(defn syntax-refusal-message
  "The refusal every write door gives when `syntax-check-content` says no.

   A load fault must never be reported as a syntax fault: the two have different
   fixes, and \"invalid syntax\" is precisely what sent the last investigation the
   wrong way while the parentheses were already balanced (bd-978f). The wording
   lives here so no door can drift from it."
  [path syn]
  (let [unloadable? (= :unloadable (:reason syn))
        base (if unloadable?
               (str "Refused: " path " will not load: " (:error syn))
               (str "Refused: invalid " (:kind syn) " syntax in " path ": " (:error syn)))]
    (if (and (not unloadable?) (contains? (set ["Clojure" "EDN"]) (:kind syn)))
      (str base "\nTip: use clj_edit (replace_form / update_form) for structural Clojure/EDN edits to avoid delimiter imbalance.")
      base)))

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

(def ^:private max-page-lines 2000)
(def ^:private max-page-bytes 65536)

(defn- utf8-size [s]
  (alength (.getBytes ^String s "UTF-8")))

(defn- utf8-preview [s]
  (let [bs (.getBytes ^String s "UTF-8")]
    (if (<= (alength bs) max-page-bytes)
      s
      (loop [end max-page-bytes]
        (if (= 0x80 (bit-and 0xc0 (aget bs end)))
          (recur (dec end))
          (String. bs 0 end "UTF-8"))))))

(defn- read-page [lines from through hashlines?]
  (loop [n from, kept [], bytes 0]
    (if (or (> n through) (= max-page-lines (count kept)))
      {:content (str/join "\n" kept) :end-line (dec n) :resume n}
      (let [raw (nth lines (dec n))
            rendered (if hashlines? (str n ":" (hashline/line-hash raw) "| " raw) raw)
            total (+ bytes (utf8-size rendered) (if (seq kept) 1 0))]
        (cond
          (<= total max-page-bytes)
          (recur (inc n) (conj kept rendered) total)

          (empty? kept)
          {:content (utf8-preview raw) :end-line (dec n) :resume (inc n) :partial-line n}

          :else
          {:content (str/join "\n" kept) :end-line (dec n) :resume n})))))

(defn- paged-read [full target sid from requested-end hashlines? explicit-range?]
  (let [lines (vec (str/split-lines full))
        total (count lines)
        through (min total (or requested-end total))
        {:keys [content end-line resume partial-line]} (read-page lines from through hashlines?)
        whole? (and (= 1 from) (= total end-line) (nil? partial-line))
        content (if (and whole? (not explicit-range?) (not hashlines?)
                         (<= (utf8-size full) max-page-bytes)) full content)
        next-args (when (<= resume through)
                    (cond-> {:path (str target) :start_line resume}
                      requested-end (assoc :end_line requested-end)
                      hashlines? (assoc :hashlines true)))]
    (if whole?
      (mark-fully-read! sid target full)
      (record-read-range! sid target from end-line total full))
    (cond-> {:path (str target) :content content :bytes (utf8-size content)}
      (or (not whole?) explicit-range?)
      (assoc :start-line from :end-line end-line :total-lines total :truncated? (not whole?))
      (and hashlines? (not partial-line)) (assoc :hashlines? true)
      next-args (assoc :pagination/next next-args)
      (or partial-line next-args)
      (assoc :pagination/hint
             (str (when partial-line
                    (str "Line " partial-line " exceeds the page budget; preview only, with no edit anchor. "
                         "Use a targeted local command if you need the full line."))
                  (when next-args
                    (str (when partial-line " ") "Pass pagination/next to read_file to continue."))))
      partial-line (assoc :pagination/partial-line partial-line))))

(declare read-file! read-file-inner!)

(defn- read-files-batch! [{:keys [paths] :as args}]
  (let [items (vec (take 12 paths))
        sid (:session/id args)
        results (mapv (fn [item]
                        (let [m (if (string? item) {:path item} item)
                              r (read-file! (assoc m :session/id sid))]
                          (if (= :ok (:status r))
                            (select-keys r [:path :content :bytes :start-line :end-line :total-lines :truncated?
                                            :hashlines? :pagination/next :pagination/hint :pagination/partial-line])
                            {:path (:path m) :status :error :error/message (:error/message r)})))
                      items)]
    (common/ok-result "read_file"
                      {:batch? true
                       :count (count results)
                       :files results})))

(defn read-file!
  "read_file handler.

   An argument the handler does not read is an argument the caller believes was
   honoured, so unknown keys are rejected at the door rather than dropped:
   dropping a mis-keyed bound (:start-line for :start_line) silently widens a
   bounded read into a whole-file read, which is the same defect class as the
   search max_results and edit_file path-alias bugs fixed in 7ac00fe."
  [args]
  (if-let [unknown (read-args/guard args)]
    unknown
    (read-file-inner! args)))

(defn- read-file-inner! [{:keys [path paths start_line end_line offset limit hashlines] :as args}]
  (if (seq paths)
    (read-files-batch! args)
    (let [sid (:session/id args)
        target (path/checked-read-path "read_file" path)
        raw-s (if (some? start_line) start_line offset)
        s-line (common/parse-opt-long raw-s)
        lim (common/parse-opt-long limit)
        e-line (cond
                 (some? end_line) (common/parse-opt-long end_line)
                 (and (integer? lim) (>= lim 1)) (+ (if (integer? s-line) s-line 1) (dec lim))
                 :else nil)]
    (cond
      (= :error (:status target)) target

      (or (= :bb-agent.tool.common/invalid s-line) (= :bb-agent.tool.common/invalid e-line) (= :bb-agent.tool.common/invalid lim))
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
        (common/ok-result "read_file"
                          (cond-> (paged-read full target sid (or s-line 1) e-line hashlines
                                              (or s-line e-line))
                            conflicts (assoc :conflict/blocks conflicts))))))))
