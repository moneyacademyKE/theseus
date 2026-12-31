(ns bb-agent.tool.file-io
  (:require [babashka.fs :as fs]
            [babashka.process :as bp]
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

(declare read-file!)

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
(defn- write-file-unguarded
  [target content bytes append? create-dirs? snapshot args]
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
  (let [final-text (if append? (slurp (str target)) content)
        _ (when-let [sid (:session/id args)]
            (mark-fully-read! sid target final-text))
        append-seam (when append?
                      (let [lines (str/split-lines (str final-text))]
                        {:total-lines (count lines)
                         :tail-lines (vec (take-last 3 lines))}))
        vcmd (or (:verify_cmd args) (get args "verify_cmd"))
        vcwd (or (:cwd args) (str (fs/parent target)) (System/getProperty "user.dir"))
        verify-res (when (and (string? vcmd) (not (str/blank? vcmd)))
                     ((requiring-resolve 'bb-agent.tool.process/run-verify-cmd!) vcmd vcwd 60000))]
    (merge (common/ok-result "write_file"
                             (cond-> {:path (str target)
                                      :bytes bytes
                                      :append? (boolean append?)}
                               append-seam (merge append-seam)
                               verify-res (assoc :verify verify-res)))
           (when snapshot {:snapshot snapshot}))))

(declare write-file!)

(defn- extract-item-path
  "Return the first non-blank string path across common path key aliases."
  [m]
  (when (map? m)
    (some (fn [k]
            (let [v (get m k)]
              (when (and (string? v) (not (str/blank? v)))
                v)))
          [:path :file :file_path :filepath "path" "file" "file_path" "filepath"])))

(defn- extract-item-content
  "Return the first present content string across common content key aliases."
  [m]
  (when (map? m)
    (some (fn [k]
            (when (contains? m k)
              (let [v (get m k)]
                (when (some? v) (str v)))))
          [:content :text "content" "text"])))

(defn- first-present [m ks]
  (reduce (fn [_ k]
            (when (and (map? m) (contains? m k))
              (reduced [true (get m k)])))
          [false nil]
          ks))

(defn- resolve-batch-opt [item args ks]
  (let [[found? v] (first-present item ks)]
    (if found?
      v
      (second (first-present args ks)))))

(defn- resolve-item-path [item-path cwd]
  (if (and (string? item-path)
           (string? cwd)
           (not (str/blank? cwd))
           (not (fs/absolute? item-path))
           (not (str/starts-with? item-path "~")))
    (str (fs/path cwd item-path))
    item-path))

(defn- run-batch-verify-cmd!
  "Run `:verify_cmd` once after a successful multi-file batch write with a 30s
   timeout in `vcwd`, returning {:verify/exit :verify/ok? :verify/ms :verify/output}."
  [vcmd vcwd]
  (when (and (string? vcmd) (not (str/blank? vcmd)))
    (let [t0 (System/nanoTime)
          dir (or vcwd (System/getProperty "user.dir"))
          argv (platform/shell-argv vcmd)
          fut (future
                (try
                  (apply bp/shell {:out :string :err :string :continue true :dir dir} argv)
                  (catch Throwable t
                    {:exit -1 :out "" :err (str (.getMessage t))})))
          res (deref fut 30000 ::timeout)
          ms (max 0 (long (/ (- (System/nanoTime) t0) 1000000)))]
      (if (= ::timeout res)
        (do
          (future-cancel fut)
          {:verify/exit -1
           :verify/ok? false
           :verify/ms ms
           :verify/output "verify_cmd timed out after 30000ms"})
        (let [exit-code (long (or (:exit res) 1))
              out-s (str (or (:out res) ""))
              err-s (str (or (:err res) ""))
              combined (str/trim (str out-s
                                      (when (and (not (str/blank? out-s))
                                                 (not (str/blank? err-s)))
                                        "\n")
                                      err-s))
              capped (if (> (count combined) 4000)
                       (str (subs combined 0 4000) " ...[capped]")
                       combined)]
          {:verify/exit exit-code
           :verify/ok? (zero? exit-code)
           :verify/ms ms
           :verify/output capped})))))

(defn- write-files-batch! [args files]
  (let [items (vec (take 12 files))]
    (if (empty? items)
      (common/error-result "write_file" "write_file :files must be a non-empty array of file objects" {})
      (loop [idx 0
             rem items
             acc []]
        (if (empty? rem)
          (let [vcmd (or (:verify_cmd args) (get args "verify_cmd"))
                vcwd (or (:cwd args) (get args "cwd") (System/getProperty "user.dir"))
                verify-info (run-batch-verify-cmd! vcmd vcwd)]
            (common/ok-result
             "write_file"
             (cond-> {:batch? true
                      :count (count acc)
                      :files acc}
               verify-info (merge verify-info))))
          (let [item (first rem)]
            (if-not (map? item)
              (let [res (common/error-result "write_file"
                                             "Every item in write_file :files must be a file object"
                                             {:index idx})]
                (common/error-result
                 "write_file"
                 (str "Batch write failed on item #" idx ": " (:error/message res))
                 {:batch? true
                  :failed-index idx
                  :applied acc
                  :failed res}))
              (let [raw-path (extract-item-path item)
                    item-cwd (resolve-batch-opt item args [:cwd "cwd"])
                    item-path (resolve-item-path raw-path item-cwd)
                    item-content (extract-item-content item)
                    create-dirs? (resolve-batch-opt item args [:create-dirs? :create_dirs "create-dirs?" "create_dirs"])
                    append? (resolve-batch-opt item args [:append? :append "append?" "append"])
                    sid (resolve-batch-opt item args [:session/id])
                    item-args (-> item
                                  (dissoc :files "files" :verify_cmd "verify_cmd"
                                          :file :file_path :filepath "path" "file" "file_path" "filepath"
                                          :text "content" "text"
                                          :create_dirs "create-dirs?" "create_dirs"
                                          :append "append?" "append" "cwd")
                                  (assoc :path item-path
                                         :content (or item-content "")
                                         :create-dirs? (boolean create-dirs?)
                                         :append? (boolean append?))
                                  (cond-> item-cwd (assoc :cwd item-cwd)
                                          sid (assoc :session/id sid)))
                    res (write-file! item-args)]
                (if (= :error (:status res))
                  (common/error-result
                   "write_file"
                   (str "Batch write failed on " (or raw-path item-path (str "item #" idx)) ": " (:error/message res))
                   {:batch? true
                    :failed-index idx
                    :applied acc
                    :failed res})
                  (let [row (cond-> (select-keys res [:path :status :bytes :append?])
                              (:snapshot res) (assoc :snapshot (:snapshot res))
                              (:total-lines res) (assoc :total-lines (:total-lines res)))]
                    (recur (inc idx) (rest rem) (conj acc row))))))))))))

(defn write-file! [{:keys [path file content append? create-dirs?] :as args}]
  (let [batch-files (cond
                      (sequential? (:files args)) (:files args)
                      (sequential? (get args "files")) (get args "files")
                      :else nil)]
    (if (some? batch-files)
      (write-files-batch! args batch-files)
      (let [path (or path file)
            sid (:session/id args)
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
                                                  (:snapshot guard) args)]
                    (when (and sid (not append?) (= :ok (:status res)))
                      (mark-fully-read! sid target content))
                    (if (and (not append?) (= :ok (:status res)) (repl/clojure-file? target))
                      (merge res (repl-ops/try-reload-file-ns!
                                  target
                                  (or (:cwd args) (System/getProperty "user.dir"))
                                  sid))
                      res)))))))))))
