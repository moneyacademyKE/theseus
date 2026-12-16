(ns bb-agent.tool.file-io
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.brain-verify :as bv]
            [bb-agent.conflict-blocks :as conflict-blocks]
            [bb-agent.hashline :as hashline]
            [bb-agent.knowledge :as knowledge]
            [bb-agent.knowledge-usage :as ku]
            [bb-agent.path-lock :as path-lock]
            [bb-agent.platform :as platform]
            [bb-agent.repl :as repl]
            [bb-agent.repl-ops :as repl-ops]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.file-search :as search]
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

(defn read-file! [{:keys [path paths start_line end_line offset limit hashlines] :as args}]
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

      (or (= ::common/invalid s-line) (= ::common/invalid e-line) (= ::common/invalid lim))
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
  (search/evict-search-text-cache! target)
  (merge (common/ok-result "write_file"
                           {:path (str target)
                            :bytes bytes
                            :append? (boolean append?)})
         (when snapshot {:snapshot snapshot})))

(defn write-file! [{:keys [path content append? create-dirs?] :as args}]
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
