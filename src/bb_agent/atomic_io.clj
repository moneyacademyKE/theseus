(ns bb-agent.atomic-io
  "Shared born-0600 atomic file writes and companion-file locking.

   Centralizes the Java NIO POSIX file-creation, atomic-rename, and
   JVM + FileChannel companion-lock primitives so config, sessions,
   approvals, web auth, outbox, notes, and subagents share one tested seam."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import (java.nio ByteBuffer)
           (java.nio.channels FileChannel)
           (java.nio.charset StandardCharsets)
           (java.nio.file AtomicMoveNotSupportedException
                          FileAlreadyExistsException Files OpenOption Paths
                          StandardCopyOption StandardOpenOption)
           (java.nio.file.attribute FileAttribute PosixFilePermissions)
           (java.util.concurrent ConcurrentHashMap)
           (java.util.concurrent.locks ReentrantLock)))

(def ^:private empty-attrs (into-array FileAttribute []))
(def ^:private empty-open-opts (into-array OpenOption []))
(def ^:private atomic-move-opts
  (into-array java.nio.file.CopyOption
              [StandardCopyOption/REPLACE_EXISTING
               StandardCopyOption/ATOMIC_MOVE]))
(def ^:private replace-move-opts
  (into-array java.nio.file.CopyOption
              [StandardCopyOption/REPLACE_EXISTING]))
(def ^:private lock-open-opts
  (into-array OpenOption
              [StandardOpenOption/CREATE
               StandardOpenOption/READ
               StandardOpenOption/WRITE]))

(def ^:private ^ConcurrentHashMap jvm-locks (ConcurrentHashMap.))

(defn- jvm-lock-for ^ReentrantLock [lock-path]
  (let [k (str lock-path)]
    (or (.get jvm-locks k)
        (let [fresh (ReentrantLock.)]
          (or (.putIfAbsent jvm-locks k fresh) fresh)))))

(defn- create-private-file! [^java.nio.file.Path p]
  (try
    (let [attr (PosixFilePermissions/asFileAttribute
                (PosixFilePermissions/fromString "rw-------"))]
      (Files/createFile p (into-array FileAttribute [attr])))
    (catch UnsupportedOperationException _
      (Files/createFile p empty-attrs))))

(defn ensure-private-file!
  "Create path with owner-only (0600) permissions if it does not yet exist."
  [path]
  (let [p (.toPath (java.io.File. (str path)))]
    (when-not (Files/exists p (into-array java.nio.file.LinkOption []))
      (try
        (create-private-file! p)
        (catch FileAlreadyExistsException _ nil)))))

(def ^:private write-sync-opts
  (into-array OpenOption
              [StandardOpenOption/WRITE
               StandardOpenOption/TRUNCATE_EXISTING]))

(defn- write-and-fsync! [^java.nio.file.Path p ^bytes data]
  (with-open [ch (FileChannel/open p write-sync-opts)]
    (let [buf (ByteBuffer/wrap data)]
      (while (.hasRemaining buf)
        (.write ch buf))
      (.force ch true))))

(defn- files-move!
  "Thin wrapper over `Files/move` so tests can exercise fallback and error paths."
  [^java.nio.file.Path tmp ^java.nio.file.Path target opts]
  (Files/move tmp target opts))

(defn move-atomic-or-replace!
  "Move `tmp` -> `target` with `ATOMIC_MOVE`. Falls back to `REPLACE_EXISTING`
   only on `AtomicMoveNotSupportedException` or `UnsupportedOperationException`
   so real I/O errors (disk full, permission denied) propagate honestly."
  [^java.nio.file.Path tmp ^java.nio.file.Path target]
  (try
    (files-move! tmp target atomic-move-opts)
    (catch AtomicMoveNotSupportedException _
      (files-move! tmp target replace-move-opts))
    (catch UnsupportedOperationException _
      (files-move! tmp target replace-move-opts))))

(defn- move-with-retry!
  "Move tmp -> target atomically, falling back to REPLACE_EXISTING only when
   atomic move is unsupported, and retrying briefly on transient Windows
   AccessDeniedException (Defender / indexer lock)."
  [^java.nio.file.Path tmp ^java.nio.file.Path target]
  (loop [attempt 0]
    (let [err (try
                (move-atomic-or-replace! tmp target)
                nil
                (catch java.io.IOException e e))]
      (when err
        (if (< attempt 5)
          (do (Thread/sleep (* 15 (inc attempt)))
              (recur (inc attempt)))
          (throw err))))))

(defn write-private-file!
  "Atomically write UTF-8 content to path with owner-only (0600) permissions
   from birth and fsync before rename (ADR 0081). Cleans up temp file on error."
  [path content]
  (let [target (.toPath (java.io.File. (str path)))
        parent (.getParent target)]
    (when parent
      (Files/createDirectories parent empty-attrs))
    (let [tmp (Paths/get (str (or parent "."))
                         (into-array String [(str "." (.getFileName target)
                                                  ".tmp." (System/nanoTime)
                                                  "-" (rand-int 100000))]))
          bytes (.getBytes (str content) StandardCharsets/UTF_8)]
      (try
        (create-private-file! tmp)
        (write-and-fsync! tmp bytes)
        (move-with-retry! tmp target)
        (finally
          (try (Files/deleteIfExists tmp)
               (catch Exception _e
                 ;; Best-effort temp cleanup after rename or failure.
                 nil)))))))

(defn write-atomic-file!
  "Atomically write UTF-8 content to path with default workspace permissions
   (temp file + atomic rename; omits fsync for 15x faster workspace edits since
   git + shadow-git back workspace files, ADR 0088). Cleans up temp file on error."
  [path content]
  (let [target (.toPath (java.io.File. (str path)))
        parent (.getParent target)]
    (when parent
      (Files/createDirectories parent empty-attrs))
    (let [tmp (Paths/get (str (or parent "."))
                         (into-array String [(str "." (.getFileName target)
                                                  ".tmp." (System/nanoTime)
                                                  "-" (rand-int 100000))]))
          bytes (.getBytes (str content) StandardCharsets/UTF_8)]
      (try
        (Files/write tmp bytes empty-open-opts)
        (move-with-retry! tmp target)
        (finally
          (try (Files/deleteIfExists tmp)
               (catch Exception _e
                 ;; Best-effort temp cleanup after rename or failure.
                 nil)))))))

(defn with-file-lock
  "Serialize f across both JVM threads and OS processes using a companion
   lock file (never locking the target data file directly, which breaks under
   atomic rename-replace and POSIX fcntl close-drop semantics)."
  [lock-path f]
  (let [lock-str (str lock-path)
        lock-p (.toPath (java.io.File. lock-str))
        ^ReentrantLock jlock (jvm-lock-for lock-str)]
    (.lock jlock)
    (try
      (when-let [parent (.getParent lock-p)]
        (Files/createDirectories parent empty-attrs))
      (with-open [ch (FileChannel/open lock-p lock-open-opts)
                  _lock (.lock ch)]
        (f))
      (finally
        (.unlock jlock)))))

(def ^:private edn-file-cache (atom {}))
(def ^:private edn-cache-metrics (atom {:hits 0 :misses 0}))
(def ^:private max-edn-cache-entries 256)

(defn cache-stats
  "Return {:hits N :misses M :entries K} for `read-edn-cached`."
  []
  (assoc @edn-cache-metrics :entries (count @edn-file-cache)))

(defn invalidate-edn-cache!
  "Evict one path (or all paths) from the `read-edn-cached` map."
  ([] (reset! edn-file-cache {}))
  ([path] (swap! edn-file-cache dissoc (str path))))

(defn read-edn-safe
  "Read EDN from path, returning default-val if missing, blank, or corrupt."
  [path default-val]
  (if (fs/regular-file? path)
    (try
      (let [raw (slurp (str path))]
        (if (str/blank? raw)
          default-val
          (let [parsed (edn/read-string raw)]
            (if (nil? parsed) default-val parsed))))
      (catch Exception _ default-val))
    default-val))

(defn read-edn-strict
  "Read EDN from `path`, but never mistake a corrupt file for an empty one.

   Missing or blank yields `default-val` — absence is legitimate. A file that is
   present with bytes that do not parse THROWS: `read-edn-safe`'s silent default
   is how a 211 KB ledger of 134 beads reported zero beads to every reader."
  [path default-val]
  (if-not (fs/regular-file? path)
    default-val
    (let [raw (slurp (str path))]
      (if (str/blank? raw)
        default-val
        (try
          (let [parsed (edn/read-string raw)]
            (if (nil? parsed) default-val parsed))
          (catch Exception e
            (throw (ex-info (str "unreadable EDN: " path " — " (ex-message e))
                            {:type :unreadable-edn :path (str path)
                             :reason (ex-message e)}
                            e))))))))

(defn- cached-read
  "Shared (mtime, size) memo body. `read-fn` decides what a bad file means, so a
   strict reader throws instead of memoizing a fallback for every later caller."
  [read-fn path default-val]
  (let [p-str (str path)]
    (if-not (fs/regular-file? path)
      default-val
      (let [mtime (.toMillis (fs/last-modified-time path))
            sz (fs/size path)
            cached (get @edn-file-cache p-str)]
        (if (and cached (= mtime (:mtime cached)) (= sz (:size cached)))
          (do (swap! edn-cache-metrics update :hits inc)
              (:val cached))
          (let [val (read-fn path default-val)]
            (swap! edn-cache-metrics update :misses inc)
            (swap! edn-file-cache
                   (fn [m]
                     (assoc (if (>= (count m) max-edn-cache-entries) {} m)
                            p-str {:mtime mtime :size sz :val val})))
            val))))))

(defn read-edn-cached
  "Bounded (mtime, size) cached wrapper around `read-edn-safe`.
   Avoids re-parsing unchanged EDN files on hot paths (plan, beads, taste, episodic)."
  [path default-val]
  (cached-read read-edn-safe path default-val))

(defn read-edn-cached-strict
  "Cached wrapper around `read-edn-strict`: same memo, but a corrupt file throws
   rather than caching a fallback for every later reader."
  [path default-val]
  (cached-read read-edn-strict path default-val))

(defn atomic-mutate-edn!
  "Apply (f current-state) -> {:state' new-state :result r} under both JVM and
   companion-file locks. Writes new-state atomically (born 0600) only when
   :state' is non-nil. Returns :result."
  ([path default-val f]
   (atomic-mutate-edn! path (str path ".lock") default-val f))
  ([path lock-path default-val f]
   (with-file-lock lock-path
     (fn []
       (let [state (read-edn-safe path default-val)
             {:keys [state' result]} (f state)]
         (when (some? state')
           (write-private-file! path (pr-str state')))
         result)))))

(defn update-edn!
  "Locked atomic read-modify-write for an EDN file. Returns the updated state."
  ([path default-val f]
   (update-edn! path (str path ".lock") default-val f))
  ([path lock-path default-val f]
   (atomic-mutate-edn! path lock-path default-val
     (fn [state]
       (let [next-state (f state)]
         {:state' next-state :result next-state})))))
