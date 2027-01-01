(ns bb-agent.session-journal
  "Antigravity-inspired session primitives (ADR 0271):
   1) Per-round append-only `.ednl` turn WAL for mid-turn crash recovery and
      per-round KV-cache (`cache_read_tokens`) forensics.
   2) Per-session artifact manifest (`state/session-artifacts/<id>.edn`)
      auto-injected into compaction summaries alongside child forks.
   3) De-complected 3-layer metadata helpers: user `:annotations` (title, tags,
      pinned?, archived?) and derived `:state` (`:run-state` :idle|:running|:cancelling)."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private max-artifacts-per-session 12)
(def allowed-annotation-keys #{:title :tags :pinned? :archived?})
(def allowed-run-states #{:idle :running :cancelling})

(defn- safe-id [sid]
  (let [s (str/replace (str (or sid "")) #"[^A-Za-z0-9._-]" "_")]
    (if (str/blank? s) "default" s)))

(defn wal-file [session-id]
  (fs/path (config/home) "state" "sessions" "wal" (str (safe-id session-id) ".ednl")))

(defn artifact-file [session-id]
  (fs/path (config/home) "state" "session-artifacts" (str (safe-id session-id) ".edn")))

(defn- meta-file [session-id]
  (fs/path (config/home) "state" "session-metadata" (str (safe-id session-id) ".edn")))

;; --- 0. The one session lock (ADR 0103) ---
;; It lives in this LEAF namespace on purpose. session.clj requires session-ops,
;; and session-ops cannot require session.clj back; while the lock was private to
;; session.clj, every other module that rewrites a hot session .edn either
;; bypassed it or grew its own. This ns requires only fs/aio/config, so every
;; session-file writer in the tree can reach the SAME lock and the SAME turns
;; cache.

(defn session-file [session-id]
  (fs/path (config/home) "state" "sessions" (str (safe-id session-id) ".edn")))

(defn lock-file-for
  "The .lock file guarding an explicit hot session path: <dir>/x.edn ->
   <dir>/.x.lock, exactly the name session-lock-file has always used, so a binary
   cutover never hands the outgoing process a different lock."
  [path]
  (let [b (str (fs/file-name path))
        b (if (str/ends-with? b ".edn") (subs b 0 (- (count b) 4)) b)]
    (fs/path (fs/parent path) (str "." b ".lock"))))

(defn session-lock-file [session-id]
  (lock-file-for (session-file session-id)))

(defonce ^:private session-jvm-locks
  (java.util.concurrent.ConcurrentHashMap.))

(defn- session-jvm-lock ^java.util.concurrent.locks.ReentrantLock [path]
  (let [k (str path)]
    (or (.get session-jvm-locks k)
        (let [fresh (java.util.concurrent.locks.ReentrantLock.)]
          (or (.putIfAbsent session-jvm-locks k fresh) fresh)))))

(defn with-session-path-lock
  "Serialize both in-process threads (ReentrantLock) and cross-process writers
   (FileChannel lock on a separate .lock file) so one hot session .edn is only
   ever updated by atomic temp-write + fsync + rename (ADR 0103).

   Path-keyed, not id-keyed, because the bulk sweeps (compaction, teleport
   import) iterate a directory and know the file before they know the id.

   Any writer that replaces or relocates the hot file takes this lock AND evicts
   the turns cache it just invalidated. A lock nobody can reach is a lock nobody
   takes, which is how reset!, rewind and bulk compaction each shipped a way to
   destroy a turn."
  [path f]
  (let [lpath (lock-file-for path)
        jlock (session-jvm-lock path)]
    (fs/create-dirs (fs/parent path))
    (.lock jlock)
    (try
      (aio/with-file-lock (str lpath) f)
      (finally
        (.unlock jlock)))))

(defn with-session-lock [session-id f]
  (with-session-path-lock (session-file session-id) f))

(def ^:private max-turns-cache-entries 64)

;; path -> {:mtime :size :turns}. Keyed on mtime+size, so a wholesale rewrite or a
;; rename-aside has to evict: two different files can share both.
(defonce turns-file-cache (atom {}))

(defn cache-lookup
  "Cached turns for p-str while its mtime+size still match, else nil."
  [p-str mtime sz]
  (let [c (get @turns-file-cache p-str)]
    (when (and c (= mtime (:mtime c)) (= sz (:size c)))
      (:turns c))))

(defn cache-turns! [p-str mtime sz turns]
  (swap! turns-file-cache
         (fn [m] (assoc (if (>= (count m) max-turns-cache-entries) {} m)
                        p-str {:mtime mtime :size sz :turns turns})))
  turns)

(defn evict-turns-cache-path! [path]
  (swap! turns-file-cache dissoc (str path))
  nil)

(defn evict-turns-cache! [session-id]
  (evict-turns-cache-path! (session-file session-id)))



(defn append-round-wal!
  "O(1) append of one compact EDN line for an in-flight tool round."
  [session-id entry]
  (when (and (string? session-id) (not (str/blank? session-id)) (map? entry))
    (let [p (wal-file session-id)
          rec (assoc entry :ts-ms (long (or (:ts-ms entry) (System/currentTimeMillis))))]
      (fs/create-dirs (fs/parent p))
      (spit (str p) (str (pr-str rec) "\n") :append true)
      (try (fs/set-posix-file-permissions p "rw-------")
           (catch Exception e
             (binding [*out* *err*]
               (println (str "[session-journal] chmod wal failed: " (.getMessage e))))))
      rec)))

(defn read-round-wal
  "Read any uncommitted tool-round entries left by a mid-turn crash."
  [session-id]
  (let [p (when (and (string? session-id) (not (str/blank? session-id)))
            (wal-file session-id))]
    (if (and p (fs/regular-file? p))
      (->> (str/split-lines (slurp (str p)))
           (remove str/blank?)
           (keep (fn [line]
                   (let [v (try (edn/read-string line) (catch Exception _e ::parse-err))]
                     (when (map? v) v))))
           vec)
      [])))

(defn clear-round-wal!
  "Remove the in-flight WAL once `finish-turn` commits cleanly."
  [session-id]
  (when (and (string? session-id) (not (str/blank? session-id)))
    (fs/delete-if-exists (wal-file session-id))))

(defn format-wal-recovery
  "Render a concise recovery note from uncommitted WAL entries, or nil if empty."
  [entries]
  (when (seq entries)
    (let [tail (take-last 6 entries)
          lines (mapv (fn [{:keys [round tools statuses cache-read-tokens ms]}]
                        (str "• round " (or round "?") ": "
                             (str/join ", " (map str (take 6 tools)))
                             (when (seq statuses) (str " [" (str/join "/" (map name (take 6 statuses))) "]"))
                             (when (number? cache-read-tokens) (str " cache-read=" cache-read-tokens))
                             (when (number? ms) (str " (" ms "ms)"))))
                      tail)]
      (str "[Interrupted Turn Recovery — prior turn crashed after " (count entries) " tool round(s)]\n"
           (str/join "\n" lines)))))

;; --- 2. Per-session artifact manifest ---

(defn list-artifacts [session-id]
  (if (and (string? session-id) (not (str/blank? session-id)))
    (let [v (aio/read-edn-safe (artifact-file session-id) [])]
      (if (sequential? v) (vec v) []))
    []))

(defn record-artifact!
  "Record a created report/doc/deliverable for `session-id` (deduped by :path,
   capped at newest 12)."
  [session-id {:keys [path summary kind]}]
  (when (and (string? session-id) (not (str/blank? session-id))
             (string? path) (not (str/blank? path)))
    (let [p (artifact-file session-id)
          existing (list-artifacts session-id)
          entry (cond-> {:path (str/trim path)
                         :kind (or kind :file)
                         :recorded/at (str (java.time.Instant/now))}
                  (and (string? summary) (not (str/blank? summary)))
                  (assoc :summary (let [s (str/trim summary)]
                                    (subs s 0 (min 120 (count s))))))
          deduped (conj (vec (remove #(= (:path %) (:path entry)) existing)) entry)
          bounded (if (> (count deduped) max-artifacts-per-session)
                    (vec (take-last max-artifacts-per-session deduped))
                    deduped)]
      (aio/write-private-file! p (pr-str bounded))
      bounded)))

(defn list-child-forks
  "Return session IDs whose `:parent/session-id` equals `session-id`."
  [session-id]
  (let [mdir (fs/path (config/home) "state" "session-metadata")]
    (if (or (str/blank? (str session-id)) (not (fs/directory? mdir)))
      []
      (->> (fs/glob (str mdir) "*.edn")
           (keep (fn [f]
                   (let [m (aio/read-edn-safe (str f) nil)]
                     (when (and (map? m) (= session-id (:parent/session-id m)))
                       (:session/id m)))))
           sort
           vec))))

(defn format-compaction-manifest
  "Compact footer for compaction messages listing recorded session artifacts
   and child forks, or nil when neither exists."
  [session-id]
  (let [arts (list-artifacts session-id)
        forks (list-child-forks session-id)
        parts (cond-> []
                (seq arts)
                (conj (str "Artifacts: "
                           (str/join " | " (map :path (take-last 8 arts)))))
                (seq forks)
                (conj (str "Child forks: "
                           (str/join ", " (take 6 forks)))))]
    (when (seq parts)
      (str "[Session Manifest]\n" (str/join "\n" parts)))))

;; --- 3. De-complected metadata (:annotations + :state) ---

(defn annotate-session!
  "Update user-editable `:annotations` (`:title`, `:tags`, `:pinned?`, `:archived?`)
   on `session-id` without clobbering runtime metadata."
  [session-id patch]
  (let [clean (select-keys (or patch {}) allowed-annotation-keys)
        p (meta-file session-id)
        now (str (java.time.Instant/now))
        existing (or (aio/read-edn-safe p nil) {:session/id session-id :created/at now})
        updated (-> existing
                    (assoc :session/id session-id :updated/at now)
                    (update :annotations (fnil merge {}) clean))]
    (aio/write-private-file! p (pr-str updated))
    updated))

(defn set-run-state!
  "Update derived live `:state` (`:idle`, `:running`, `:cancelling`) on `session-id`."
  [session-id run-state]
  (when (and (string? session-id) (not (str/blank? session-id))
             (contains? allowed-run-states run-state))
    (let [p (meta-file session-id)
          now (str (java.time.Instant/now))
          existing (or (aio/read-edn-safe p nil) {:session/id session-id :created/at now})
          updated (assoc existing
                         :session/id session-id
                         :state {:run-state run-state :updated/at now})]
      (aio/write-private-file! p (pr-str updated))
      updated)))
