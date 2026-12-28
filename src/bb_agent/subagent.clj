(ns bb-agent.subagent
  "Subagent ledger & isolated executor: pure record transitions
  (:pending -> :claimed -> :completed/:failed), file-backed shell in
  state/subagents.edn, and run-subagent! with optional detached git
  worktree isolation and inherited parent taint exposure."
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.archetypes :as archetypes]
            [bb-agent.atomic-io :as aio]
            [bb-agent.blackboard :as blackboard]
            [bb-agent.compression :as compression]
            [bb-agent.config :as config]
            [bb-agent.platform :as platform]
            [clojure.string :as str]))

(defn- ->id [x]
  (if (map? x) (:subagent/id x) x))

(defn spawn
  "([ledger prompt] [ledger id prompt] [ledger id prompt opts]) -> [ledger record].
  Explicit id replaces an existing record instead of duplicating.
  Optional :exposure in opts propagates parent turn taint into the subagent."
  ([ledger prompt]
   (spawn ledger (str (java.util.UUID/randomUUID)) prompt {}))
  ([ledger id prompt]
   (spawn ledger id prompt {}))
  ([ledger id prompt {:keys [exposure]}]
   (let [record (cond-> {:subagent/id     (->id id)
                         :subagent/prompt prompt
                         :subagent/status :pending}
                  exposure (assoc :subagent/exposure exposure))]
     [(conj (vec (remove #(= (:subagent/id record) (:subagent/id %)) ledger))
            record)
      record])))

(defn by-id [ledger id]
  (first (filter #(= (->id id) (:subagent/id %)) ledger)))

(defn- transition
  "Rewrite the record for `id` when its status is in `froms`;
  otherwise the ledger is returned unchanged."
  [ledger id froms f]
  (let [id (->id id)]
    (mapv (fn [r] (if (and (= id (:subagent/id r))
                           (contains? froms (:subagent/status r)))
                    (f r) r)) ledger)))

(defn claim
  "([ledger id assignee t] [ledger id assignee t capacity]).
  pending -> claimed. No-op on unknown id or non-pending record; the
  capacity arity also no-ops when `capacity` claims are outstanding."
  ([ledger id assignee t]
   (transition ledger id #{:pending}
               #(assoc % :subagent/status :claimed
                         :subagent/assignee assignee
                         :subagent/at t)))
  ([ledger id assignee t capacity]
   (if (< (count (filterv #(= :claimed (:subagent/status %)) ledger))
          (long capacity))
     (claim ledger id assignee t)
     ledger)))

(defn complete
  "claimed -> completed with :subagent/result. No-op otherwise."
  [ledger id result t]
  (transition ledger id #{:claimed}
              #(assoc % :subagent/status :completed
                        :subagent/result result
                        :subagent/at t)))

(defn fail
  "claimed -> failed with :subagent/reason. No-op otherwise."
  [ledger id reason t]
  (transition ledger id #{:claimed}
              #(assoc % :subagent/status :failed
                        :subagent/reason reason
                        :subagent/at t)))

(defn pending [ledger]
  (filterv #(= :pending (:subagent/status %)) ledger))

(defn claimed [ledger]
  (filterv #(= :claimed (:subagent/status %)) ledger))

(defn can-claim? [ledger capacity]
  (< (count (claimed ledger)) (long capacity)))

;; --- file shell: each bang is load -> pure transition -> save ---

(defn- ledger-file []
  (fs/path (config/home) "state" "subagents.edn"))

(defn- apply! [f & args]
  (aio/update-edn! (ledger-file) []
                   (fn [ledger]
                     (vec (apply f (if (sequential? ledger) (vec ledger) []) args)))))

(defn spawn!
  ([id prompt] (spawn! id prompt {}))
  ([id prompt opts]
   (aio/update-edn! (ledger-file) []
                    (fn [ledger]
                      (let [[ledger' _record]
                            (spawn (if (sequential? ledger) (vec ledger) [])
                                   (->id id) prompt opts)]
                        (vec ledger'))))))

(defn claim! [id assignee t]
  (apply! claim (->id id) assignee t))

(defn complete! [id result]
  (apply! complete (->id id) result (System/currentTimeMillis)))

(defn fail! [id reason]
  (apply! fail (->id id) reason (System/currentTimeMillis)))

;; --- live isolated subagent executor ---

(defn- git-repo? [dir]
  (and (string? dir)
       (fs/directory? dir)
       (try
         (zero? (:exit (p/sh {:dir dir} "git" "rev-parse" "--is-inside-work-tree")))
         (catch Exception _ false))))

(defn- create-worktree!
  ([repo-dir id] (create-worktree! repo-dir id nil))
  ([repo-dir id branch]
   (let [wt-dir (str (fs/create-temp-dir {:prefix (str "theseus-wt-" id "-")}))
         _ (platform/delete-tree-safe! wt-dir)
         res (if branch
               (p/sh {:dir repo-dir} "git" "worktree" "add" "-b" branch wt-dir "HEAD")
               (p/sh {:dir repo-dir} "git" "worktree" "add" "--detach" wt-dir "HEAD"))]
     (if (zero? (:exit res))
       wt-dir
       (throw (ex-info (str "git worktree add failed: " (str/trim (str (:err res))))
                       {:exit (:exit res)}))))))

(defn- remove-worktree! [repo-dir wt-dir]
  (try
    (p/sh {:dir repo-dir} "git" "worktree" "remove" "--force" wt-dir)
    (catch Exception e (recovered/report! :bb-agent.subagent/remove-worktree! e)))
  (when (fs/exists? wt-dir)
    (try (platform/delete-tree-safe! wt-dir) (catch Exception e (recovered/report! :bb-agent.subagent/remove-worktree! e)))))

(def ^:private max-worktree-diff-chars 8000)
(def ^:private max-untracked-preview-chars 1500)

(defn- parse-status-line
  "Parse a `git status --short` line into {:code :path}, handling renames (`R  old -> new`)."
  [line]
  (when (> (count line) 3)
    (let [code (subs line 0 2)
          rest-s (str/trim (subs line 3))
          path (if (and (str/starts-with? code "R") (str/includes? rest-s " -> "))
                 (last (str/split rest-s #" -> "))
                 rest-s)
          unquoted (if (and (str/starts-with? path "\"") (str/ends-with? path "\"") (>= (count path) 2))
                     (subs path 1 (dec (count path)))
                     path)]
      {:code code :path unquoted})))

(defn- untracked-diff-snippet
  "Render a bounded unified-style preview for a newly created untracked file."
  [wt-dir rel-path]
  (try
    (let [f (fs/path wt-dir rel-path)]
      (when (fs/regular-file? f)
        (let [raw (slurp (str f))
              clipped (if (> (count raw) max-untracked-preview-chars)
                        (str (subs raw 0 max-untracked-preview-chars) "\n... [file truncated]")
                        raw)
              lines (str/split-lines clipped)]
          (str "diff --git a/" rel-path " b/" rel-path "\n"
               "new file\n"
               "--- /dev/null\n"
               "+++ b/" rel-path "\n"
               (str/join "\n" (map #(str "+" %) lines))))))
    (catch Exception e
      (recovered/report! :bb-agent.subagent/untracked-diff-snippet e)
      nil)))

(defn capture-worktree-diff
  "Inspect `wt-dir` via git status/diff and return bounded {:worktree/changed-files :worktree/diff-stat :worktree/diff},
   including bounded previews for newly created untracked files."
  [wt-dir]
  (try
    (let [st (p/sh {:dir wt-dir} "git" "status" "--short")
          entries (->> (str/split-lines (str (:out st)))
                       (remove str/blank?)
                       (keep parse-status-line)
                       vec)
          changed (mapv :path entries)
          untracked (mapv :path (filter #(= "??" (:code %)) entries))
          stat-out (str/trim (str (:out (p/sh {:dir wt-dir} "git" "diff" "--stat"))))
          tracked-diff (str (:out (p/sh {:dir wt-dir} "git" "diff")))
          untracked-diffs (->> untracked
                               (keep #(untracked-diff-snippet wt-dir %))
                               (str/join "\n"))
          combined (str/trim (str/join "\n" (remove str/blank? [tracked-diff untracked-diffs])))
          clipped (if (> (count combined) max-worktree-diff-chars)
                    (str (subs combined 0 max-worktree-diff-chars) "\n... [diff truncated]")
                    combined)]
      (cond-> {:worktree/changed-files changed}
        (not (str/blank? stat-out)) (assoc :worktree/diff-stat stat-out)
        (not (str/blank? clipped)) (assoc :worktree/diff clipped)))
    (catch Exception e
      (recovered/report! :bb-agent.subagent/capture-worktree-diff e)
      {:worktree/changed-files []})))

(defn prune-worktrees!
  "Run `git worktree prune` in `repo-dir` and remove stale `theseus-wt-*` temp worktrees."
  ([repo-dir] (prune-worktrees! repo-dir {}))
  ([repo-dir {:keys [remove-paths]}]
   (when (git-repo? repo-dir)
     (doseq [wt (or remove-paths [])]
       (remove-worktree! repo-dir wt))
     (let [res (p/sh {:dir repo-dir} "git" "worktree" "prune")]
       {:ok? (zero? (:exit res)) :removed (count (or remove-paths []))}))))

(def default-max-depth 3)
(def default-max-concurrent 6)
(def default-timeout-ms 300000)
(def max-timeout-ms 600000)
(def min-timeout-ms 50)

(defn effective-timeout-ms
  "Compute the bounded wall-clock timeout (ms) for a subagent run.
   Accepts explicit `requested` (`:timeout-ms`/`:timeout_ms`), optional
   `cfg-timeout-ms` (`:subagent/timeout-ms`), and optional `remaining-turn-ms`
   derived from the parent's `:turn/deadline-ms`. Defaults to
   `default-timeout-ms` (5 min), clamps to `[min-timeout-ms, max-timeout-ms]`
   (max 10 min), and never exceeds `remaining-turn-ms` when provided."
  ([requested] (effective-timeout-ms requested nil nil))
  ([requested cfg-timeout-ms] (effective-timeout-ms requested cfg-timeout-ms nil))
  ([requested cfg-timeout-ms remaining-turn-ms]
   (let [parse-long* (fn [v]
                       (cond
                         (number? v) (long v)
                         (string? v) (parse-long (str/trim v))
                         :else nil))
         raw (or (parse-long* requested) (parse-long* cfg-timeout-ms) default-timeout-ms)
         clamped (min max-timeout-ms (max min-timeout-ms raw))]
     (if (number? remaining-turn-ms)
       (min clamped (max min-timeout-ms (long remaining-turn-ms)))
       clamped))))

(def role-presets
  "Typed subagent role presets (ADRs 0117, 0124): delegates to `bb-agent.archetypes`
   while preserving all 6 legacy aliases (:reviewer, :researcher, :security-auditor,
   :architect, :tester, :release-manager)."
  (merge archetypes/builtin-archetypes
         (into {}
               (map (fn [[alias-k target-k]]
                      [alias-k (get archetypes/builtin-archetypes target-k)]))
               archetypes/legacy-role-aliases)))

(defn- resolve-role [role]
  (archetypes/resolve-archetype role))

(defn parallel-safe?
  "True when a `spawn_subagent` args map is isolated enough for concurrent execution:
   either explicitly `:read_only`, using a read-only role preset, or isolated in a
   git `:worktree`."
  [args]
  (let [m (if (map? args) args {})
        ro? (or (true? (:read_only m)) (true? (get m "read_only")))
        wt? (or (true? (:worktree m)) (true? (get m "worktree")))
        role-spec (resolve-role (or (:role m) (get m "role")))]
    (boolean (or ro? wt? (:read-only? role-spec)))))

(defn lease-spec
  "Compute {:resource :mode} for a subagent run so non-worktree writers actually
   contend on a shared workspace lease instead of a self-unique key."
  [{:keys [id parent-cwd child-cwd read-only? use-wt? explicit-resource]}]
  (cond
    explicit-resource {:resource (str explicit-resource) :mode :exclusive}
    read-only?        {:resource (str "workspace:" parent-cwd) :mode :shared}
    use-wt?           {:resource (str "worktree:" id ":" child-cwd) :mode :exclusive}
    :else             {:resource (str "workspace:" parent-cwd) :mode :exclusive}))

(defn- parent-handoff-text
  "Build a bounded parent-session handoff string from the parent session's
   compaction checkpoint when non-empty (ADR 0194). Returns nil when no
   checkpoint state exists or `include-handoff?` is false."
  [cfg raw-prompt include-handoff?]
  (when (and include-handoff? (:session/id cfg) (not (str/blank? raw-prompt)))
    (try
      (when-let [cp (compression/load-checkpoint (:session/id cfg))]
        (let [mem (:memory cp)
              has-mem? (some seq (vals (select-keys mem [:files :failed :decisions :pending :facts])))]
          (when (or has-mem? (seq (:tiers cp)))
            (let [pkt (compression/build-handoff-packet {:objective raw-prompt
                                                         :checkpoint cp
                                                         :max-chars 1600})]
              (when-not (str/blank? (:text pkt))
                (:text pkt))))))
      (catch Exception e
        (recovered/report! :bb-agent.subagent/parent-handoff-text e)
        nil))))

(defn run-subagent!
  "Spawn, claim, execute, and record a child turn in-process.
   Supports optional detached git worktree isolation (:worktree true),
   read-only Explore mode (:read_only true -> :mode :plan), typed :role presets
   & talk-grounded archetypes (`bb-agent.archetypes`), automatic priority-bounded
   parent checkpoint handoff (:include_handoff, default true), inherits parent
   :security/exposure taint, and enforces :subagent/max-depth &
   :subagent/max-concurrent."
  [{:keys [prompt worktree keep_worktree max_rounds read_only role include_handoff timeout_ms timeout-ms]} cfg]
  (let [role-spec (resolve-role role)
        raw-prompt (str/trim (str (or prompt "")))
        include-handoff? (if (nil? include_handoff) true (boolean include_handoff))
        handoff-text (parent-handoff-text cfg raw-prompt include-handoff?)
        base-prompt (if handoff-text
                      (str "[Parent Session Handoff]\n" handoff-text "\n\n" raw-prompt)
                      raw-prompt)
        prompt-s (if (and role-spec (seq raw-prompt))
                   (str "[" (archetypes/format-directive role-spec) "]\n\n" base-prompt)
                   base-prompt)
        depth (long (or (:subagent/depth cfg) 0))
        allow-nesting? (boolean (:subagent/allow-nesting cfg))
        max-depth (max 1 (long (or (:subagent/max-depth cfg) default-max-depth)))
        read-only? (boolean (or read_only (:read-only? role-spec)))
        cap (long (or (:subagent/max-concurrent cfg) default-max-concurrent))]
    (cond
      (str/blank? prompt-s)
      {:tool/name "spawn_subagent" :status :error :executed? false
       :error/message "spawn_subagent requires a non-empty :prompt"}

      (and (pos? depth) (not allow-nesting?))
      {:tool/name "spawn_subagent" :status :error :executed? false
       :error/message "Nested spawn_subagent is disabled"}

      (and allow-nesting? (>= depth max-depth))
      {:tool/name "spawn_subagent" :status :error :executed? false
       :error/message (str "Subagent max recursion depth reached (" max-depth ")")}

      :else
      (let [id (str "sub-" (subs (str (java.util.UUID/randomUUID)) 0 8))
            parent-exp (:security/exposure cfg)
            parent-cwd (or (:cwd cfg) (str (config/home)))
            use-wt? (boolean (and worktree (git-repo? parent-cwd)))
            keep-wt? (boolean (and use-wt? keep_worktree))
            wt-branch (when keep-wt? (str "theseus/wt-" id))
            now-ms (System/currentTimeMillis)
            stale-ms (long (or (:subagent/claim-ttl-ms cfg) 900000))
            claimed-ok? (atom false)
            _ (aio/update-edn!
               (ledger-file) []
               (fn [ledger]
                 (let [xs (if (sequential? ledger) (vec ledger) [])
                       pruned (mapv (fn [r]
                                      (if (and (= :claimed (:subagent/status r))
                                               (number? (:subagent/at r))
                                               (> (- now-ms (long (:subagent/at r))) stale-ms))
                                        (assoc r :subagent/status :failed :subagent/reason "stale-claim-ttl" :subagent/at now-ms)
                                        r))
                                    xs)]
                   (if (can-claim? pruned cap)
                     (let [[l1 _] (spawn pruned id prompt-s (when parent-exp {:exposure parent-exp}))
                           l2 (claim l1 id (str "worker-" id) now-ms)]
                       (reset! claimed-ok? true)
                       (vec l2))
                     (vec pruned)))))]
        (if-not @claimed-ok?
          {:tool/name "spawn_subagent" :status :error :executed? false
           :error/message (str "Subagent capacity reached (" cap " active)")}
          (let [wt-dir-a (atom nil)
                owner-id (str "worker-" id)
                lease-res-a (atom nil)]
            (try
              (let [t0 (System/currentTimeMillis)
                    wt-dir (when use-wt? (let [d (create-worktree! parent-cwd id wt-branch)] (reset! wt-dir-a d) d))
                    child-cwd (or wt-dir parent-cwd)
                    runner (or (:subagent/runner cfg)
                               (requiring-resolve 'bb-agent.core/run-turn!))
                    parent-deadline-ms (when (number? (:turn/deadline-ms cfg))
                                         (long (:turn/deadline-ms cfg)))
                    remaining-turn-ms (when parent-deadline-ms
                                        (max min-timeout-ms (- parent-deadline-ms t0)))
                    timeout-ms-eff (effective-timeout-ms (or timeout-ms timeout_ms)
                                                         (:subagent/timeout-ms cfg)
                                                         remaining-turn-ms)
                    child-deadline-ms (+ t0 timeout-ms-eff)
                    sub-cancelled? (atom false)
                    parent-cancelled? (:turn/cancelled? cfg)
                    child-cancelled?-fn (fn []
                                          (or @sub-cancelled?
                                              (boolean (when (fn? parent-cancelled?)
                                                         (try (parent-cancelled?) (catch Exception _ false))))))
                    child-cfg (cond-> (dissoc cfg :subagent/runner :plan/gate-after-tool-calls)
                                true (assoc :session/id (str "subagent-" id)
                                            :cwd child-cwd
                                            :subagent/depth (inc depth)
                                            :max-tool-rounds (min 36 (max 1 (long (or max_rounds 24))))
                                            :turn/deadline-ms child-deadline-ms
                                            :max-turn-ms (min (long (or (:max-turn-ms cfg) timeout-ms-eff))
                                                              timeout-ms-eff)
                                            :turn/cancelled? child-cancelled?-fn)
                                read-only? (assoc :mode :plan)
                                (and (not read-only?) (:mode role-spec)) (assoc :mode (:mode role-spec))
                                parent-exp (assoc :security/exposure parent-exp))
                    {:keys [resource mode]} (lease-spec {:id id
                                                         :parent-cwd parent-cwd
                                                         :child-cwd child-cwd
                                                         :read-only? read-only?
                                                         :use-wt? use-wt?
                                                         :explicit-resource (:lease/resource cfg)})]
                (reset! lease-res-a resource)
                (try (blackboard/acquire-lease! resource owner-id {:mode mode :ttl-ms (max 300000 timeout-ms-eff)})
                     (catch Exception e
                       (binding [*out* *err*] (println (str "[subagent] lease acquire: " (.getMessage e))))))
                (let [fut (future
                            (try
                              {:ok true :turn (runner child-cfg prompt-s)}
                              (catch Throwable t
                                {:ok false :throwable t})))
                      outcome (deref fut timeout-ms-eff ::timeout)]
                  (cond
                    (= ::timeout outcome)
                    (let [elapsed-ms (- (System/currentTimeMillis) t0)
                          hint "Split the work into smaller scoped subtasks (or narrow the prompt / lower :max_rounds)."
                          msg (str "Subagent " id " timed out after " elapsed-ms "ms (limit " timeout-ms-eff "ms). " hint)]
                      (reset! sub-cancelled? true)
                      (future-cancel fut)
                      (fail! id (str "timeout:" elapsed-ms "ms"))
                      {:tool/name "spawn_subagent"
                       :status :error
                       :error/kind :timeout
                       :timed-out? true
                       :executed? true
                       :subagent/id id
                       :worktree? use-wt?
                       :elapsed-ms elapsed-ms
                       :timeout-ms timeout-ms-eff
                       :hint hint
                       :error/message msg})

                    (not (:ok outcome))
                    (throw (:throwable outcome))

                    :else
                    (let [turn (:turn outcome)
                          final-text (str (or (:assistant/final turn) ""))
                          wt-summary (when wt-dir (capture-worktree-diff wt-dir))]
                      (complete! id final-text)
                      (try (blackboard/post-mail! owner-id "coordinator"
                                                  (str "Subagent " id " completed: "
                                                       (subs final-text 0 (min 120 (count final-text)))))
                           (catch Exception e
                             (binding [*out* *err*] (println (str "[subagent] mail: " (.getMessage e))))))
                      (cond-> (merge {:tool/name "spawn_subagent"
                                      :status :ok
                                      :executed? true
                                      :subagent/id id
                                      :worktree? use-wt?
                                      :subagent/handoff-attached? (boolean handoff-text)
                                      :subagent/handoff-chars (count (or handoff-text ""))
                                      :assistant/final final-text
                                      :turn/ok (not (false? (:turn/ok turn)))}
                                     wt-summary)
                        read-only? (assoc :read-only? true)
                        keep-wt? (assoc :worktree/path wt-dir :worktree/branch wt-branch))))))
              (catch Throwable e
                (fail! id (or (ex-message e) (str (class e))))
                (when-not (instance? Exception e) (throw e))
                {:tool/name "spawn_subagent"
                 :status :error
                 :executed? true
                 :subagent/id id
                 :worktree? use-wt?
                 :error/message (or (ex-message e) (str (class e)))})
              (finally
                (when-let [lr @lease-res-a]
                  (try (blackboard/release-lease! lr owner-id)
                       (catch Exception e
                         (binding [*out* *err*] (println (str "[subagent] lease release: " (.getMessage e)))))))
                (when-let [wd @wt-dir-a]
                  (when-not keep-wt?
                    (remove-worktree! parent-cwd wd)))))))))))
