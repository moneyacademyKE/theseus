(ns bb-agent.beads
  "Git-native `.beads/tasks.edn` DAG task graph, multi-agent claim/lease
   protocol, parallel wave planner & isolated git worktree swarm (v1.13.0).

   Inspired by Steve Yegge's Beads & Gas Town: tasks live atomically in the
   repo alongside code, dependencies are cycle-checked, workers claim ready
   beads with TTL leases and isolated git worktrees, and completions carry
   explicit witness receipts."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.atomic-io :as aio]
            [bb-agent.beads-claim :as claim]
            [bb-agent.beads-ledger :as ledger]
            [bb-agent.workspace :as workspace]
            [clojure.string :as str]))

(def priority-order {:p0 0 :p1 1 :p2 2 :p3 3})
(def default-ttl-ms (* 15 60 1000))

(def rel-path ".beads/tasks.edn")

(defn store-path
  "Absolute path of the bead ledger for a workspace. Public so git custody and
   any outside reader address the same file instead of re-deriving the path and
   drifting from it."
  [ws] (str (fs/path ws rel-path)))

(defn- lock-path [ws] (str (fs/path ws ".beads" ".tasks.lock")))
(defn- now-iso [] (str (java.time.Instant/now)))

(defn repo-root
  "Working repo for a beads call: an explicit path wins, then
   $THESEUS_BEADS_REPO, then the nearest ancestor of $PWD holding `.git`.
   A data-home cwd (injected by tool.clj for topic sessions) is
   normalized to the working repo so it cannot mint a second store."
  ([] (repo-root nil))
  ([explicit] (workspace/resolve-repo-root explicit)))

(defn enum-keyword
  "Normalize an enum to a plain keyword; `:keywords`-named values print as `::p2`."
  [v]
  (let [s0 (str/trim (str (if (keyword? v) (name v) v)))
        s (loop [s s0] (if (str/starts-with? s ":") (recur (subs s 1)) s))]
    (when-not (str/blank? s) (keyword s))))

(defn- read-store [read-fn ws]
  (let [p (store-path ws) d (ledger/normalize-store (read-fn p {:beads {}}))]
    (when-not (map? (:beads d))
      (throw (ex-info (str "bead store has the wrong shape: " p)
                      {:type :malformed-beads-store :path p})))
    d))

(defn load-store
  "Read `.beads/tasks.edn`; missing or blank yields `{:beads {}}`, corrupt THROWS."
  [ws] (read-store aio/read-edn-cached-strict ws))

(defn- load-store-raw
  "Un-cached read for mutations: never inherit the (mtime,size) memo."
  [ws] (read-store aio/read-edn-strict ws))

(defn migrate-ledger!
  "Contract a legacy single-line ledger into one bead per line; idempotent."
  [ws]
  (fs/create-dirs (fs/path ws ".beads"))
  (aio/with-file-lock (lock-path ws)
    (fn []
      (let [path (store-path ws)]
        (if-not (fs/exists? path)
          {:phase :refused :reason :no-ledger :path path}
          (let [before (load-store-raw ws)
                res (ledger/migrate-file! path)]
            (when (= :migrated (:phase res))
              (ledger/commit-ledger! ws path before before))
            (assoc res :path path)))))))

(defn- mutate! [ws f]
  (fs/create-dirs (fs/path ws ".beads"))
  (aio/with-file-lock (lock-path ws)
    (fn []
      (let [path (store-path ws)
            cur (load-store-raw ws)
            nxt (f cur)]
        ;; A refused transition (already-leased claim, unknown id) used to
        ;; rewrite the file anyway, so every no-op dirtied the ledger and
        ;; invited a commit that changed nothing. Nothing changed, nothing is
        ;; written — and a real change takes git custody in the same breath.
        (when (not= cur nxt)
          (ledger/write-store! path nxt)
          (ledger/commit-ledger! ws path cur nxt))
        nxt))))

(defn- gen-id [existing title]
  (let [hex (format "%04x" (bit-and 0xffff (Math/abs (long (hash [title (System/nanoTime)])))))
        cand (str "bd-" hex)]
    (if (contains? existing cand)
      (str "bd-" (subs (str (random-uuid)) 0 6))
      cand)))

;; ── DAG Validation & Planning ────────────────────────────────────────────────

(defn would-cycle?
  "True if adding dependency edge `bead-id` depends-on `dep-id` introduces a cycle."
  [beads-map bead-id dep-id]
  (or (= bead-id dep-id)
      (loop [stack [dep-id] seen #{}]
        (when-let [cur (peek stack)]
          (if (= cur bead-id)
            true
            (if (contains? seen cur)
              (recur (pop stack) seen)
              (let [deps (get-in beads-map [cur :depends-on] [])]
                (recur (into (pop stack) deps) (conj seen cur)))))))))

(defn- sort-beads [xs]
  (->> xs
       (sort-by (fn [b] [(get priority-order (:priority b) 9) (str (:created/at b "")) (str (:id b))]))
       vec))

(defn add-bead!
  "Create a new bead task in `ws`."
  [ws {:keys [id title description priority depends-on labels epic owner acceptance-criteria]}]
  (let [created (volatile! nil)]
    (mutate!
     ws
     (fn [store]
       (let [bm (:beads store)
             bid (or id (gen-id bm title))
             deps (vec (distinct (or depends-on [])))]
         (doseq [d deps]
           (when (would-cycle? bm bid d)
             (throw (ex-info (str "Dependency cycle adding " bid " -> " d) {:bead bid :dep d}))))
         (let [bead (cond-> {:id bid
                             :title (str (or title "Untitled bead"))
                             :description (str (or description ""))
                             :status :open
                             :priority (or (enum-keyword priority) :p2)
                             :depends-on deps
                             :labels (vec (or labels []))
                             :epic epic
                             :owner owner
                             :created/at (now-iso)
                             :created-at (now-iso)
                             :history [{:event :created :at (now-iso)}]}
                      (seq acceptance-criteria) (assoc :acceptance-criteria (vec acceptance-criteria)))]
           (vreset! created bead)
           (assoc-in store [:beads bid] bead)))))
    @created))

(defn list-beads
  "List beads optionally filtered by {:status :epic :label :owner}."
  ([ws] (list-beads ws {}))
  ([ws {:keys [status epic label owner]}]
   (->> (vals (:beads (load-store ws)))
        (filter (fn [b]
                  (and (or (nil? status) (= status (:status b)))
                       (or (nil? epic) (= epic (:epic b)))
                       (or (nil? label) (contains? (set (:labels b)) label))
                       (or (nil? owner) (= owner (:owner b))))))
        sort-beads)))

(defn update-bead! [ws id patch]
  (let [updated (volatile! nil)]
    (mutate!
     ws
     (fn [store]
       (if-let [b (get-in store [:beads (str id)])]
         (let [b* (merge b (cond-> patch
                                 (:priority patch) (update :priority enum-keyword)
                                 (:status patch) (update :status enum-keyword))
                              {:updated/at (now-iso)})]
           (vreset! updated b*)
           (assoc-in store [:beads (str id)] b*))
         store)))
    @updated))

(defn add-dependency!
  "Add `bead-id` depends-on `dep-id`, throwing if it would create a cycle."
  [ws bead-id dep-id]
  (mutate!
   ws
   (fn [store]
     (let [bm (:beads store)]
       (when (would-cycle? bm bead-id dep-id)
         (throw (ex-info (str "Dependency cycle: " bead-id " -> " dep-id) {:bead bead-id :dep dep-id})))
       (update-in store [:beads (str bead-id) :depends-on]
                  (fn [ds] (vec (distinct (conj (vec ds) dep-id)))))))))

(defn blocked-reason
  "Return {:blocked? bool :blocked-by [ids]} for bead `id`."
  [ws id]
  (let [bm (:beads (load-store ws))
        b (get bm (str id))
        blockers (->> (:depends-on b)
                      (filter #(not= :done (get-in bm [% :status])))
                      vec)]
    {:blocked? (boolean (seq blockers))
     :blocked-by blockers}))

(defn ready-queue
  "Beads ready to work: every :open bead whose dependencies are all :done,
   plus every :in-progress bead whose lease has expired -- the same lapse
   claim-bead! tolerates. An expired lease used to make a bead invisible to
   every ready surface while it stayed claimable. Read-only: it reports, it
   does not reclaim."
  ([ws] (ready-queue ws {}))
  ([ws {:keys [now-ms] :or {now-ms (System/currentTimeMillis)}}]
   (let [bm (:beads (load-store ws))]
     (->> (vals bm)
          (filter (fn [b]
                    (and (claim/ready-eligible? b now-ms)
                         (every? #(= :done (get-in bm [% :status])) (:depends-on b)))))
          sort-beads))))




(def placeholder-witness-text?
  "Kept public where callers have always found it; the predicate itself now
   lives in bb-agent.beads-claim (bd-0b09) so this namespace stays inside its
   LOC ceiling."
  claim/placeholder-witness-text?)

(def valid-witness?
  "True when a witness has the pre-bd-0b09 shape: a non-empty map with at least
   one concrete value. The typed refinement lives in bb-agent.beads-claim."
  claim/valid-witness?)

(defn close-bead!
  "Mark a bead :done with an optional structured witness map and Ralph-loop
   criteria policy (:downgrade default | :strict | :off, ADR 0117).
   Rejects explicit placeholder/blank witnesses fail-closed (ADR 0227).
   Typed claim kinds (bd-0b09) are refused at this seam: an :inferred claim
   alone can never close a bead, an ambiguous citation is refused, and prose
   is grandfathered and marked :legacy-grandfathered.
   When a bead declares :acceptance-criteria without a :witness, :downgrade
   records :verification/status :uncertain ('silence is not proof') and :strict
   throws."
  ([ws id] (close-bead! ws id nil {}))
  ([ws id witness] (close-bead! ws id witness {}))
  ([ws id witness {:keys [criteria-policy] :or {criteria-policy :downgrade}}]
   (when (and (some? witness) (not (valid-witness? witness)))
     (throw (ex-info (str "Bead " id " witness rejected: supply concrete verification evidence, not a blank/placeholder token")
                     {:id id :reason :placeholder-witness :witness witness})))
   (when (some? witness)
     (claim/refuse-witness! id witness))
   (let [existing (get-in (load-store ws) [:beads (str id)])
         has-criteria? (boolean (seq (:acceptance-criteria existing)))
         has-witness? (valid-witness? witness)]
     (when (and has-criteria? (not has-witness?) (= :strict criteria-policy))
       (throw (ex-info (str "Bead " id " declares acceptance criteria but was closed without a verification witness")
                       {:id id :acceptance-criteria (:acceptance-criteria existing)})))
     (let [v-status (cond
                      has-witness? :verified
                      (and has-criteria? (not= :off criteria-policy)) :uncertain
                      :else nil)
           claim-kinds (claim/claim-kinds witness)]
       (update-bead! ws id (cond-> {:status :done :closed/at (now-iso)}
                             witness (assoc :witness witness)
                             v-status (assoc :verification/status v-status)
                             (seq claim-kinds) (assoc :verification/claim-kinds claim-kinds)))))))

(defn epic-progress [ws epic]
  (let [items (list-beads ws {:epic epic})
        total (count items)
        done (count (filter #(= :done (:status %)) items))]
    {:total total
     :done done
     :open (- total done)
     :pct (if (pos? total) (quot (* 100 done) total) 0)}))

(defn plan-waves
  "Partition open beads into topologically ordered parallel execution waves."
  [ws]
  (let [bm (:beads (load-store ws))
        init-done (set (keep (fn [[id b]] (when (= :done (:status b)) id)) bm))]
    (loop [remaining (into {} (remove (fn [[_ b]] (= :done (:status b))) bm))
           done-ids init-done
           waves []]
      (if (empty? remaining)
        waves
        (let [ready (->> (vals remaining)
                         (filter (fn [b] (every? #(contains? done-ids %) (:depends-on b))))
                         sort-beads)]
          (if (empty? ready)
            (conj waves (sort-beads (vals remaining)))
            (let [r-ids (set (map :id ready))]
              (recur (apply dissoc remaining r-ids)
                     (into done-ids r-ids)
                     (conj waves ready)))))))))

(defn plan-waves-report
  "Partition open beads into topologically ordered parallel waves capped at
   `:max-parallel` (optional positive integer) while separating unmet/cyclic
   dependencies cleanly into `:blocked`."
  ([ws] (plan-waves-report ws {}))
  ([ws {:keys [max-parallel]}]
   (let [bm (:beads (load-store ws))
         init-done (set (keep (fn [[id b]] (when (= :done (:status b)) id)) bm))
         cap (when (and (integer? max-parallel) (pos? (long max-parallel)))
               (long max-parallel))]
     (loop [remaining (into {} (remove (fn [[_ b]] (= :done (:status b))) bm))
            done-ids init-done
            waves []]
       (if (empty? remaining)
         {:waves waves :blocked [] :max-parallel cap :total-waves (count waves)}
         (let [ready (->> (vals remaining)
                          (filter (fn [b] (every? #(contains? done-ids %) (:depends-on b))))
                          sort-beads)]
           (if (empty? ready)
             {:waves waves
              :blocked (sort-beads (vals remaining))
              :max-parallel cap
              :total-waves (count waves)}
             (let [batch (if cap (vec (take cap ready)) ready)
                   r-ids (set (map :id batch))]
               (recur (apply dissoc remaining r-ids)
                      (into done-ids r-ids)
                      (conj waves batch))))))))))

;; ── Multi-Agent Claim/Lease Protocol ─────────────────────────────────────────

(defn claim-bead!
  "Atomically claim an :open bead with owner + TTL lease. Returns nil if already
   claimed with an active lease or not :open."
  ([ws id worker] (claim-bead! ws id worker {}))
  ([ws id worker {:keys [ttl-ms now-ms]
                  :or {ttl-ms default-ttl-ms
                       now-ms (System/currentTimeMillis)}}]
   (let [claimed (volatile! nil)]
     (mutate!
      ws
      (fn [store]
        (let [b (get-in store [:beads (str id)])]
          (if (and b (claim/claimable? b now-ms))
            (let [b* (assoc b
                            :status :in-progress
                            :claimed-by worker
                            :lease-until-ms (+ (long now-ms) (long ttl-ms))
                            :claimed/at (now-iso))]
              (vreset! claimed b*)
              (assoc-in store [:beads (str id)] b*))
            store))))
     @claimed)))

(defn reclaim-stale!
  "Reset expired :in-progress leases back to :open; returns reclaimed bead IDs."
  ([ws] (reclaim-stale! ws {}))
  ([ws {:keys [now-ms] :or {now-ms (System/currentTimeMillis)}}]
   (let [reclaimed (volatile! [])]
     (mutate!
      ws
      (fn [store]
        (reduce-kv
         (fn [acc id b]
           (if (and (= :in-progress (:status b))
                    (:lease-until-ms b)
                    (>= (long now-ms) (long (:lease-until-ms b))))
             (do (vswap! reclaimed conj id)
                 (assoc-in acc [:beads id]
                           (assoc b :status :open :claimed-by nil :lease-until-ms nil)))
             acc))
         store
         (:beads store))))
     @reclaimed)))

(defn renew-lease!
  ([ws id worker] (renew-lease! ws id worker {}))
  ([ws id worker {:keys [ttl-ms now-ms]
                  :or {ttl-ms default-ttl-ms now-ms (System/currentTimeMillis)}}]
   (let [res (volatile! nil)]
     (mutate!
      ws
      (fn [store]
        (let [b (get-in store [:beads (str id)])]
          (if (and b (= worker (:claimed-by b)))
            (let [b* (assoc b :lease-until-ms (+ (long now-ms) (long ttl-ms)))]
              (vreset! res b*)
              (assoc-in store [:beads (str id)] b*))
            store))))
     @res)))

;; ── Git Worktree Swarm Isolation ─────────────────────────────────────────────

(defn valid-worktree-slug?
  "Strict allowlist preventing path traversal / bad branch names."
  [slug]
  (boolean (and (string? slug) (re-matches #"[A-Za-z0-9_-]{1,64}" slug))))

(defn worktree-path [repo slug]
  (let [canon (try (str (fs/canonicalize repo)) (catch Exception _ (str repo)))]
    (str (fs/path canon ".beads" "worktrees" slug))))

(defn worktree-create! [repo slug]
  (if-not (valid-worktree-slug? slug)
    {:ok? false :error "invalid-worktree-slug"}
    (let [wt-dir (worktree-path repo slug)
          branch (str "bead/" slug)]
      (fs/create-dirs (fs/parent wt-dir))
      (let [{:keys [exit err]} (p/sh {:dir (str repo) :continue true}
                                     "git" "worktree" "add" "-B" branch wt-dir)]
        {:ok? (zero? exit) :path wt-dir :branch branch :error (when-not (zero? exit) err)}))))

(defn worktree-list [repo]
  (let [{:keys [exit out]} (p/sh {:dir (str repo) :continue true} "git" "worktree" "list" "--porcelain")]
    (if-not (zero? exit)
      []
      (->> (str/split out #"\n\n")
           (keep (fn [blk]
                   (when-let [[_ path] (re-find #"(?m)^worktree (.+)$" blk)]
                     {:path (try (str (fs/canonicalize path)) (catch Exception _ path))
                      :branch (second (re-find #"(?m)^branch refs/heads/(.+)$" blk))})))
           vec))))

(defn worktree-remove! [repo slug]
  (if-not (valid-worktree-slug? slug)
    {:ok? false :error "invalid-worktree-slug"}
    (let [wt-dir (worktree-path repo slug)
          {:keys [exit err]} (p/sh {:dir (str repo) :continue true}
                                   "git" "worktree" "remove" "--force" wt-dir)]
      {:ok? (zero? exit) :path wt-dir :error (when-not (zero? exit) err)})))

;; ── Board Renderer & Command Dispatch ────────────────────────────────────────

(defn format-board [ws]
  (let [all (list-beads ws)
        ready (ready-queue ws)]
    (if (empty? all)
      "No beads yet — `/beads add <title>` to create one."
      (str "🪨 Beads (" (count all) " total, " (count ready) " ready):\n"
           (str/join "\n"
                     (map (fn [b]
                            (str "• `" (:id b) "` [" (name (:status b)) " " (name (:priority b)) "] "
                                 (:title b)))
                          (take 15 all)))))))

;; ── Chat surface ─────────────────────────────────────────────────────────────
;; Telegram's `/beads` and the Web Deck call this. The CLI owns argv parsing and
;; rendering, so this must not grow a second verb table: beads-cli requires this
;; namespace, which is why the resolve below is late (a top-level require would
;; be a cycle).

(defn- run-cli
  "Invoke the CLI in-process and capture its stdout. Returns {:code :text} —
   the same functions and exit codes the shell surface uses."
  [argv]
  (let [w (java.io.StringWriter.)
        code (binding [*out* w]
               ((requiring-resolve 'bb-agent.beads-cli/run) argv))]
    {:code code :text (str w)}))

(def ^:private mutating-commands
  "Verbs that change the store. Read-only verbs stay open to any authorized
   sender; these need an operator."
  #{"add" "claim" "renew" "reclaim" "complete" "done" "dep"})

(defn- decorate
  "The CLI prints a bare id for `add` because scripts capture it; a chat
   surface should say what happened."
  [cmd out]
  (let [t (str/trim (str out))]
    (if (and (= "add" cmd) (re-matches #"bd-[A-Za-z0-9]+" t))
      (str "✅ Added `" t "`")
      t)))

(defn handle-command!
  "Shared `/beads` command for Telegram & Web Deck.

   Delegates to bb-agent.beads-cli, so a verb means one thing whether it came
   from a terminal, the agent tool, or a chat window: one parser, one set of
   verbs, one set of exit codes. Mutating verbs need {:operator? true} in opts
   and refuse otherwise rather than silently no-opping. Full output is returned
   untruncated (Telegram delivery splits cleanly across 4096-char messages)."
  ([text ws] (handle-command! text ws {}))
  ([text ws opts]
   (let [arg (str/trim (str/replace (str (or text "")) #"^/beads(?:@\S+)?\s*" ""))
         argv (if (str/blank? arg) [] (str/split arg #"\s+"))
         cmd (first argv)]
     (cond
       (and (contains? mutating-commands cmd) (not (:operator? opts)))
       (str "🔒 `" cmd "` changes the task plane — operators only.\n"
            "Read-only verbs: board, list, ready, waves, show, blocked.")

       :else
       (let [{:keys [code text]} (run-cli (cond-> (vec argv) ws (conj "--repo" (str ws))))
             rendered (str/trim (str (decorate cmd text)
                                     (when-not (zero? code) (str "\n(exit " code ")"))))]
         (if (str/blank? rendered) "✅ done" rendered))))))

(defn -main [& args]
  ;; Dispatch lives in bb-agent.beads-cli (argv parsing + rendering); this
  ;; namespace stays the data layer. Resolved at call time because beads-cli
  ;; requires beads — a top-level require would be a cycle.
  (System/exit ((requiring-resolve 'bb-agent.beads-cli/run) (vec args))))
