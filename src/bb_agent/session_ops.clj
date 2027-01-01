(ns bb-agent.session-ops
  "High-cohesion session operations: per-turn persistence budgeting, compact turn
   provenance, per-session runtime overrides, fork/rewind, and status summaries
   (ADR 0270)."
  (:require [babashka.fs :as fs]
            [bb-agent.aci :as aci]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.session-journal :as journal]
            [clojure.string :as str]))

(def default-turn-results-budget-bytes
  "Maximum serialized size of a single turn's :tool/results vector in the hot
   session EDN file (128 KB). Excess bulky results are losslessly spilled to
   state/tool-outputs/ so 200-tool turns never create multi-MB hot files."
  131072)

(def ^:private mutating-tools #{"write_file" "edit_file" "clj_edit"})
(def ^:private read-tools #{"read_file" "search" "code_graph"})

(defn extract-turn-provenance
  "Pure: extract a compact (<250 B) provenance summary from a completed turn
   that survives `slim-old-turn`: {:turn/outcome :verified|:failed|:unverified,
   :turn/files-read [...], :turn/files-edited [...]}."
  [turn]
  (let [reqs (or (:tool/requests turn) [])
        results (or (:tool/results turn) [])
        extract-paths (fn [tool-set]
                        (->> reqs
                             (keep (fn [r]
                                     (let [tn (str (or (:tool/name r) (:name r) ""))
                                           args (:tool/args r)
                                           p (or (:path args) (:file args))]
                                       (when (and (contains? tool-set tn)
                                                  (string? p)
                                                  (not (str/blank? p)))
                                         (str/trim p)))))
                             distinct
                             (take 10)
                             vec))
        files-edited (extract-paths mutating-tools)
        files-read (extract-paths read-tools)
        has-err? (boolean (some #(= :error (:status %)) results))
        has-ok? (boolean (some #(= :ok (:status %)) results))
        outcome (cond
                  (false? (:turn/ok turn)) :failed
                  (and has-err? (not has-ok?)) :failed
                  (or has-ok? (seq (:assistant/final turn))) :verified
                  :else :unverified)]
    (cond-> {:turn/outcome outcome}
      (seq files-read) (assoc :turn/files-read files-read)
      (seq files-edited) (assoc :turn/files-edited files-edited))))

(defn- spill-result-entry [session-id r]
  (let [raw (pr-str r)
        offloaded (try
                    (aci/offload-output! session-id
                                         (str "turn_budget_" (or (:tool/name r) "tool"))
                                         raw)
                    (catch Exception e
                      (binding [*out* *err*]
                        (println (str "[session-ops] spill offload failed: " (.getMessage e))))
                      nil))]
    (cond-> {:tool/name (:tool/name r)
             :status (:status r)
             :turn-budget/spilled? true
             :orig-chars (count raw)}
      (= :error (:status r))
      (assoc :error/message
             (let [m (str (or (:error/message r) ""))]
               (subs m 0 (min 240 (count m)))))
      offloaded
      (assoc :aci/offload-path offloaded))))

(defn cap-turn-results-budget
  "Bound total serialized size of `results` to `max-bytes` (default 128 KB).
   When over budget, losslessly spills bulky non-error results oldest-first
   (then bulky error results if still over budget) to `state/tool-outputs/`."
  ([session-id results]
   (cap-turn-results-budget session-id results default-turn-results-budget-bytes))
  ([session-id results max-bytes]
   (let [rs (vec (or results []))
         budget (max 4096 (long (or max-bytes default-turn-results-budget-bytes)))]
     (if (<= (count (pr-str rs)) budget)
       rs
       (let [sizes (mapv #(count (pr-str %)) rs)
             total (volatile! (reduce + 0 sizes))
             out (volatile! rs)
             ;; Spill oldest non-error bulky entries first, then bulky errors if still over.
             order (concat
                    (keep-indexed (fn [i r] (when (and (not= :error (:status r)) (> (nth sizes i) 512)) i)) rs)
                    (keep-indexed (fn [i r] (when (and (= :error (:status r)) (> (nth sizes i) 1024)) i)) rs))]
         (doseq [idx order]
           (when (> @total budget)
             (let [cur (nth @out idx)
                   old-sz (nth sizes idx)
                   spilled (spill-result-entry session-id cur)
                   new-sz (count (pr-str spilled))]
               (vswap! out assoc idx spilled)
               (vswap! total - (- old-sz new-sz)))))
         @out)))))

(def allowed-override-keys
  #{:provider :model :tools/mode :reasoning-effort})

(defn apply-session-overrides
  "Overlay per-session `:session/overrides` from `metadata` onto `cfg` without
   mutating global config.edn. Only keys in `allowed-override-keys` apply."
  [cfg metadata]
  (let [ov (when (map? metadata) (:session/overrides metadata))]
    (if (and (map? ov) (seq ov))
      (reduce-kv (fn [acc k v]
                   (if (and (contains? allowed-override-keys k) (some? v))
                     (assoc acc k v)
                     acc))
                 cfg
                 ov)
      cfg)))

(defn- safe-id [sid]
  (let [s (str/replace (str (or sid "")) #"[^A-Za-z0-9._-]" "_")]
    (if (str/blank? s) "default" s)))

(defn- sess-file [sid]
  (fs/path (config/home) "state" "sessions" (str (safe-id sid) ".edn")))

(defn- meta-file [sid]
  (fs/path (config/home) "state" "session-metadata" (str (safe-id sid) ".edn")))

(defn- ckpt-file [sid]
  (fs/path (config/home) "state" "session-compaction" (str (safe-id sid) ".edn")))

(defn- read-turns-raw [sid]
  (let [p (sess-file sid)]
    (if (fs/regular-file? p)
      (let [v (aio/read-edn-safe p [])]
        (if (sequential? v) (vec v) []))
      [])))

(defn set-session-override!
  "Persist a per-session runtime override (`:provider`, `:model`, `:tools/mode`,
   `:reasoning-effort`) in `session-metadata/<id>.edn`."
  [session-id k v]
  (when-not (contains? allowed-override-keys k)
    (throw (ex-info (str "Unsupported session override key: " k) {:key k})))
  (let [p (meta-file session-id)
        now (str (java.time.Instant/now))
        existing (or (aio/read-edn-safe p nil) {:session/id session-id :created/at now})
        updated (-> existing
                    (assoc :session/id session-id :updated/at now)
                    (assoc-in [:session/overrides k] v))]
    (aio/write-private-file! p (pr-str updated))
    updated))

(defn fork-session!
  "Non-destructively fork `src-id` into `dst-id` (optional `:up-to-turn` inclusive
   count, `:overwrite?` boolean). Copies turns, metadata (with `:parent/session-id`),
   and valid compaction checkpoint.

   The destination write is a whole-file replace like every other session-file
   write, so it takes the same lock: an `:overwrite?` fork racing an append on the
   destination would otherwise destroy that turn. The destination's turns-cache
   entry is evicted for the same reason reset! evicts its own."
  ([src-id dst-id] (fork-session! src-id dst-id {}))
  ([src-id dst-id {:keys [up-to-turn overwrite?]}]
   (let [src-p (sess-file src-id)
         dst-p (sess-file dst-id)]
     (cond
       (not (fs/regular-file? src-p))
       {:ok? false :error (str "Source session not found: " src-id)}

       (and (fs/regular-file? dst-p) (not overwrite?))
       {:ok? false :reason :already-exists :error (str "Target session already exists: " dst-id)}

       :else
       (journal/with-session-path-lock
        dst-p
        (fn []
          (let [turns (read-turns-raw src-id)
                sliced (if (number? up-to-turn)
                         (subvec turns 0 (min (count turns) (max 0 (long up-to-turn))))
                         turns)
                now (str (java.time.Instant/now))
                src-meta (or (aio/read-edn-safe (meta-file src-id) nil) {})
                dst-meta (merge src-meta
                                {:session/id dst-id
                                 :parent/session-id src-id
                                 :root/session-id (or (:root/session-id src-meta) src-id)
                                 :forked/at now
                                 :updated/at now})]
            (aio/write-private-file! dst-p (pr-str sliced))
            (aio/write-private-file! (meta-file dst-id) (pr-str dst-meta))
            (when-let [cp (aio/read-edn-safe (ckpt-file src-id) nil)]
              (when (and (map? cp)
                         (integer? (:last-summarized-turn cp))
                         (< (:last-summarized-turn cp) (count sliced)))
                (aio/write-private-file! (ckpt-file dst-id) (pr-str cp))))
            (journal/evict-turns-cache-path! dst-p)
            {:ok? true
             :src-id src-id
             :dst-id dst-id
             :turns (count sliced)})))))))

(defn rewind-session!
  "Snapshot `session-id` to `state/sessions/archive/` and drop the newest `n`
   turns (default 1). Automatically clears `state/session-compaction/<id>.edn`
   if its watermark now exceeds the remaining turn count.

   ONE locked read-modify-write on the hot session path: the read, the snapshot,
   the truncating rewrite and the checkpoint clear all happen inside
   `journal/with-session-path-lock`. Before this, rewind read the turns unlocked
   and replaced the whole file unlocked, so an append or compaction holding the
   lock renamed its own version straight back over the rewind — the reset was
   silently undone and pre-rewind turns survived. The turns-cache entry is
   evicted because a wholesale replace can share mtime+size with the file it
   replaced."
  ([session-id] (rewind-session! session-id 1))
  ([session-id n]
   (let [p (sess-file session-id)
         drop-n (max 1 (long (or n 1)))]
     (journal/with-session-path-lock
      p
      (fn []
        (if-not (fs/regular-file? p)
          {:ok? false :error (str "Session not found: " session-id)}
          (let [turns (read-turns-raw session-id)
                total (count turns)]
            (if (zero? total)
              {:ok? false :error "Session is already empty"}
              (let [keep-n (max 0 (- total drop-n))
                    kept (subvec turns 0 keep-n)
                    arch-dir (fs/path (fs/parent p) "archive")
                    snap (fs/path arch-dir (str (safe-id session-id) ".rewind-" (System/currentTimeMillis) ".edn"))
                    cp-p (ckpt-file session-id)
                    cp (aio/read-edn-safe cp-p nil)
                    cleared-cp? (and (map? cp)
                                     (integer? (:last-summarized-turn cp))
                                     (>= (:last-summarized-turn cp) keep-n))]
                (fs/create-dirs arch-dir)
                (aio/write-private-file! snap (slurp (str p)))
                (aio/write-private-file! p (pr-str kept))
                (when cleared-cp?
                  (fs/delete-if-exists cp-p))
                (journal/evict-turns-cache-path! p)
                {:ok? true
                 :session/id session-id
                 :dropped (- total keep-n)
                 :remaining keep-n
                 :snapshot (str snap)
                 :checkpoint-cleared? cleared-cp?})))))))))

(defn session-summary
  "Read-only diagnostic summary of `session-id` for `/session` and CLI."
  [session-id]
  (let [p (sess-file session-id)
        turns (read-turns-raw session-id)
        n (count turns)
        compacted (count (filter :session/compacted? turns))
        sz (if (fs/regular-file? p) (fs/size p) 0)
        meta* (aio/read-edn-safe (meta-file session-id) nil)
        cp (aio/read-edn-safe (ckpt-file session-id) nil)
        wm (when (map? cp) (:last-summarized-turn cp))]
    {:session/id session-id
     :turns n
     :compacted compacted
     :uncompacted (- n compacted)
     :bytes sz
     :checkpoint-watermark wm
     :watermark-drift? (and (integer? wm) (>= wm n))
     :overrides (:session/overrides meta*)
     :annotations (:annotations meta*)
     :run-state (get-in meta* [:state :run-state])
     :artifacts (count (journal/list-artifacts session-id))
     :provider (:provider meta*)
     :model (:model meta*)
     :cwd (:cwd meta*)
     :parent/session-id (:parent/session-id meta*)
     :root/session-id (:root/session-id meta*)}))

(defn format-session-summary
  "Format `session-summary` map for Telegram / CLI display."
  [{:keys [session/id turns compacted uncompacted bytes checkpoint-watermark
           watermark-drift? overrides annotations run-state artifacts provider model cwd]
    parent-id :parent/session-id}]
  (str "🧵 Session: " (or (:title annotations) id)
       (when (:pinned? annotations) " 📌")
       (when run-state (str " [" (name run-state) "]"))
       "\n• Turns: " turns " (" compacted " slimmed, " uncompacted " hot)"
       " · " (format "%.1f KB" (/ (double (or bytes 0)) 1024.0))
       (when (pos? (long (or artifacts 0))) (str " · " artifacts " artifact(s)"))
       (when (seq (:tags annotations))
         (str "\n• Tags: " (str/join ", " (:tags annotations))))
       (when (some? checkpoint-watermark)
         (str "\n• Compaction watermark: turn " checkpoint-watermark
              (when watermark-drift? " ⚠️ DRIFT")))
       (when (or provider model)
         (str "\n• Model: " (some-> provider name) "/" (or model "?")))
       (when (seq overrides)
         (str "\n• Overrides: " (pr-str overrides)))
       (when parent-id
         (str "\n• Forked from: " parent-id))
       (when cwd
         (str "\n• CWD: " cwd))
       "\n\nCommands: /session title|tag|pin · /compact · /rewind [n] · /fork <name> · /new"))

(defn- log-hygiene-err [label e]
  (binding [*out* *err*]
    (println (str "[session-hygiene] " label ": " (.getMessage e)))))

(defn prune-tool-outputs-lru!
  "Enforce a total byte cap (default 100 MB) on `state/tool-outputs/` by deleting
   oldest files first so runaway dumps cannot fill disk inside the 7-day TTL."
  ([] (prune-tool-outputs-lru! {}))
  ([{:keys [max-total-bytes] :or {max-total-bytes (* 100 1024 1024)}}]
   (let [dir (fs/path (config/home) "state" "tool-outputs")]
     (if-not (fs/directory? dir)
       {:deleted 0 :reclaimed-bytes 0}
       (let [files (->> (fs/list-dir dir)
                        (filter fs/regular-file?)
                        (map (fn [f] {:path f :size (long (fs/size f))
                                      :mtime (.toMillis (fs/last-modified-time f))}))
                        (sort-by :mtime))
             total (reduce + 0 (map :size files))
             cap (long max-total-bytes)]
         (if (<= total cap)
           {:deleted 0 :reclaimed-bytes 0}
           (loop [rem files cur total del 0 reclaimed 0]
             (if (or (empty? rem) (<= cur cap))
               {:deleted del :reclaimed-bytes reclaimed}
               (let [{:keys [path size]} (first rem)]
                 (try (fs/delete-if-exists path)
                      (catch Exception e (log-hygiene-err "lru delete failed" e)))
                 (recur (rest rem) (- cur size) (inc del) (+ reclaimed size)))))))))))

(defn heal-session-hygiene!
  "1) Move legacy top-level `.archived-*`/`.corrupt-*`/`.bak*` files out of
      `state/sessions/` into `state/sessions/archive/`.
   2) Delete stale `state/session-compaction/<id>.edn` checkpoints whose
      `:last-summarized-turn` >= actual turn count (watermark drift).
   3) Prune orphan `state/session-metadata/<id>.edn` files with no session."
  []
  (let [home (config/home)
        sdir (fs/path home "state" "sessions")
        arch-dir (fs/path sdir "archive")
        cp-dir (fs/path home "state" "session-compaction")
        meta-dir (fs/path home "state" "session-metadata")
        moved (atom 0)
        drifted (atom 0)
        orphans (atom 0)]
    (when (fs/directory? sdir)
      (doseq [f (fs/list-dir sdir)]
        (let [nm (str (fs/file-name f))]
          (when (and (fs/regular-file? f)
                     (not (str/starts-with? nm "."))
                     (or (str/includes? nm ".archived-")
                         (str/includes? nm ".corrupt-")
                         (str/includes? nm ".bak")))
            (fs/create-dirs arch-dir)
            (try (fs/move f (fs/path arch-dir nm) {:replace-existing true})
                 (swap! moved inc)
                 (catch Exception e (log-hygiene-err "move litter failed" e)))))))
    (when (fs/directory? cp-dir)
      (doseq [f (fs/glob (str cp-dir) "*.edn")]
        (let [sid (str/replace (str (fs/file-name f)) #"\.edn$" "")
              sf (fs/path sdir (str sid ".edn"))
              cp (aio/read-edn-safe (str f) nil)
              wm (when (map? cp) (:last-summarized-turn cp))
              n-turns (if (fs/regular-file? sf)
                        (let [v (aio/read-edn-safe (str sf) nil)]
                          (if (sequential? v) (count v) -1))
                        -1)]
          (when (or (neg? n-turns)
                    (and (integer? wm) (>= wm n-turns)))
            (try (fs/delete-if-exists f)
                 (swap! drifted inc)
                 (catch Exception e (log-hygiene-err "checkpoint delete failed" e)))))))
    (when (and (fs/directory? meta-dir) (fs/directory? sdir))
      (let [live-ids (set (map #(str/replace (str (fs/file-name %)) #"\.edn$" "")
                               (fs/glob (str sdir) "*.edn")))]
        (doseq [f (fs/glob (str meta-dir) "*.edn")]
          (let [sid (str/replace (str (fs/file-name f)) #"\.edn$" "")]
            (when-not (contains? live-ids sid)
              (try (fs/delete-if-exists f)
                   (swap! orphans inc)
                   (catch Exception e (log-hygiene-err "orphan metadata delete failed" e))))))))
    {:moved-litter @moved :healed-checkpoints @drifted :pruned-orphan-metadata @orphans}))
