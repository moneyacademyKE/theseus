(ns bb-agent.beads-cli
  "Shell command surface for the git-native beads task plane.

   Data operations live in bb-agent.beads; this namespace only parses argv and
   renders. The `beads` agent tool (bb-agent.tool.beads) calls the same data
   functions in-process, so a verb means one thing whether a human or a model
   asked for it — the CLI is not a second implementation.

   Exit codes: 0 ok, 1 refused/not-found, 2 usage error."
  (:require [bb-agent.beads :as beads]
            [clojure.string :as str]))

(def usage
  (str/join
   "\n"
   ["bb beads <command> [args]"
    ""
    "  add <title> [--priority p0-p3] [--epic E] [--dep id,id] [--label a,b]"
    "              [--owner W] [--desc TEXT] [--criteria \"a;b\"]"
    "  list [--status S] [--epic E] [--label L] [--owner W]"
    "  ready                     unblocked open beads, priority order"
    "  show <id> [--raw]         bead detail (--raw prints the EDN record)"
    "  blocked                   open beads with unmet dependencies"
    "  claim <id> <worker> [--ttl-min N]"
    "  renew <id> <worker> [--ttl-min N]"
    "  reclaim                   return expired leases to open"
    "  complete <id> [--witness TEXT]"
    "  dep <id> <dep-id>         add dependency edge (cycle-checked)"
    "  waves [--max N]           topological execution waves"
    "  board                     compact board"
    ""
    "Global: --repo DIR (default: $THESEUS_BEADS_REPO, else git root of $PWD)"]))

;; ── argv ─────────────────────────────────────────────────────────────────────

(defn- usage-error [msg]
  (ex-info msg {:exit 2}))

(defn- split-flags
  "Split argv into {:positional [...] :flags {...}}. Unknown flags are a usage
   error rather than silently ignored: a typo that no-ops is worse than a typo
   that fails."
  [allowed argv]
  (loop [xs (vec argv) pos [] flags {}]
    (if-let [x (first xs)]
      (if (str/starts-with? x "--")
        (let [k (subs x 2)]
          (when-not (contains? allowed k)
            (throw (usage-error (str "unknown flag --" k))))
          (let [v (second xs)]
            (when (or (nil? v) (str/starts-with? v "--"))
              (throw (usage-error (str "flag --" k " needs a value"))))
            (recur (vec (drop 2 xs)) pos (assoc flags k v))))
        (recur (vec (rest xs)) (conj pos x) flags))
      {:positional pos :flags flags})))

(defn- opt-ttl [flags]
  (when-let [v (get flags "ttl-min")]
    (let [n (parse-long v)]
      (when-not (and n (pos? n))
        (throw (usage-error "--ttl-min needs a positive integer")))
      (* 60 1000 n))))

(defn- comma-list [v] (vec (remove str/blank? (str/split (str v) #","))))

;; ── repo resolution ─────────────────────────────────────────────────────────
;; bb-agent.beads/repo-root owns the rule (explicit > $THESEUS_BEADS_REPO >
;; git root of $PWD); the CLI and the `beads` tool must not drift apart.

(def repo-root beads/repo-root)

;; ── rendering ───────────────────────────────────────────────────────────────

(defn- fmt-bead [b]
  (str (:id b) " [" (name (:status b)) " " (name (:priority b)) "] " (:title b)))

(defn- print-beads [bs]
  (if (seq bs)
    (doseq [b bs] (println (fmt-bead b)))
    (println "no beads")))

;; ── commands ────────────────────────────────────────────────────────────────

(defn- cmd-add [ws {:keys [positional flags]}]
  (let [title (str/trim (str/join " " positional))]
    (when (str/blank? title)
      (throw (usage-error "add needs a title")))
    (let [b (beads/add-bead!
             ws
             (cond-> {:title title}
               (flags "priority") (assoc :priority (beads/enum-keyword (flags "priority")))
               (flags "epic") (assoc :epic (flags "epic"))
               (flags "dep") (assoc :depends-on (comma-list (flags "dep")))
               (flags "label") (assoc :labels (comma-list (flags "label")))
               (flags "owner") (assoc :owner (flags "owner"))
               (flags "desc") (assoc :description (flags "desc"))
               (flags "criteria") (assoc :acceptance-criteria (comma-list (flags "criteria")))))]
      (println (:id b)))))

(defn- cmd-list [ws {:keys [flags]}]
  (print-beads
   (beads/list-beads
    ws
    (cond-> {}
      (flags "status") (assoc :status (keyword (flags "status")))
      (flags "epic") (assoc :epic (flags "epic"))
      (flags "label") (assoc :label (flags "label"))
      (flags "owner") (assoc :owner (flags "owner"))))))

(defn- cmd-ready [ws _] (print-beads (beads/ready-queue ws)))

(defn- cmd-show [ws {:keys [positional flags]}]
  (let [[id] positional
        _ (when-not id (throw (usage-error "show needs an id")))
        b (get-in (beads/load-store ws) [:beads (str id)])]
    (if-not b
      (do (println "not-found" id) 1)
      (let [{:keys [blocked? blocked-by]} (beads/blocked-reason ws id)]
        (if (flags "raw")
          (println (pr-str b))
          ;; Readable by default: a chat window shows the same text a terminal
          ;; does, and raw EDN on a phone is noise. `--raw` keeps the EDN for
          ;; anything that needs the full record.
          (do (println (fmt-bead b))
              (when-let [e (:epic b)] (println "  epic:" e))
              (when-let [o (:owner b)] (println "  owner:" o))
              (when (seq (:labels b)) (println "  labels:" (str/join "," (:labels b))))
              (when (seq (:depends-on b)) (println "  depends-on:" (str/join "," (:depends-on b))))
              (when blocked? (println "  blocked-by:" (str/join "," blocked-by)))
              (when (seq (:acceptance-criteria b))
                (doseq [c (:acceptance-criteria b)] (println "  criterion:" c)))
              (when-not (str/blank? (str (:description b)))
                (println "  desc:" (:description b)))
              (when-let [v (:verification/status b)]
                (println "  verification:" (name v)))))))))

(defn- cmd-blocked [ws _]
  (let [blocked (->> (beads/list-beads ws {:status :open})
                     (keep (fn [b]
                             (let [{:keys [blocked? blocked-by]} (beads/blocked-reason ws (:id b))]
                               (when blocked? [(:id b) blocked-by b])))))]
    (if (seq blocked)
      (doseq [[id by b] blocked]
        (println id "blocked-by" (str/join "," by) "|" (:title b)))
      (println "nothing blocked"))))

(defn- cmd-claim [ws {:keys [positional flags]}]
  (let [[id worker] positional]
    (when-not (and id worker)
      (throw (usage-error "claim needs <id> <worker>")))
    (if-let [b (beads/claim-bead! ws id worker (cond-> {} (opt-ttl flags) (assoc :ttl-ms (opt-ttl flags))))]
      (println "claimed" (fmt-bead b) "| lease-until-ms" (:lease-until-ms b))
      (do (println "already-claimed-or-not-open" id) 1))))

(defn- cmd-renew [ws {:keys [positional flags]}]
  (let [[id worker] positional]
    (when-not (and id worker)
      (throw (usage-error "renew needs <id> <worker>")))
    (if-let [b (beads/renew-lease! ws id worker (cond-> {} (opt-ttl flags) (assoc :ttl-ms (opt-ttl flags))))]
      (println "renewed" (:id b) "| lease-until-ms" (:lease-until-ms b))
      (do (println "not-lease-holder" id) 1))))

(defn- cmd-reclaim [ws _]
  (let [ids (beads/reclaim-stale! ws)]
    (if (seq ids)
      (println "reclaimed" (str/join "," ids))
      (println "none"))))

(defn- cmd-complete [ws {:keys [positional flags]}]
  (let [[id] positional
        _ (when-not id (throw (usage-error "complete needs an id")))
        witness (when-let [w (flags "witness")] {:note w})]
    (if-let [b (beads/close-bead! ws id witness)]
      (println "closed" (:id b) "| verification"
               (or (some-> (:verification/status b) name) "none"))
      (do (println "not-found" id) 1))))

(defn- cmd-dep [ws {:keys [positional]}]
  (let [[id dep] positional]
    (when-not (and id dep)
      (throw (usage-error "dep needs <id> <dep-id>")))
    (beads/add-dependency! ws id dep)
    (println "linked" id "->" dep)))

(defn- cmd-waves [ws {:keys [flags]}]
  (let [max-par (when-let [v (flags "max")] (parse-long v))
        {:keys [waves blocked]} (beads/plan-waves-report
                                 ws (cond-> {} max-par (assoc :max-parallel max-par)))]
    (if (and (empty? waves) (empty? blocked))
      (println "no open beads")
      (do (doseq [[i w] (map-indexed vector waves)]
            ;; Titles, not just ids: a wave summary you cannot read on a phone
            ;; is a list of hashes.
            (println "wave" (inc i) "—" (str/join "; " (map fmt-bead w))))
          (when (seq blocked)
            (println "blocked —" (str/join "; " (map fmt-bead blocked))))))))

(defn- cmd-board [ws _] (println (beads/format-board ws)))

(defn- cmd-migrate
  "`bb beads migrate` — re-render the ledger one bead per line. The transition is
   the same door add/claim/complete already use, so the ledger cannot be
   half-migrated by a hand-written formatter."
  [ws _]
  (let [r (beads/migrate-ledger! ws)]
    (case (:phase r)
      :migrated (println "ledger migrated:" (:beads r) "beads ->" (:lines r) "lines")
      :unchanged (println "ledger already one bead per line:" (:lines r) "lines")
      (println "migrate refused" (:reason r) (or (:path r) "")))))

(def ^:private commands
  {"add"      {:fn cmd-add      :flags #{"priority" "epic" "dep" "label" "owner" "desc" "criteria"}}
   "list"     {:fn cmd-list     :flags #{"status" "epic" "label" "owner"}}
   "ready"    {:fn cmd-ready    :flags #{}}
   "show"     {:fn cmd-show     :flags #{"raw"}}
   "blocked"  {:fn cmd-blocked  :flags #{}}
   "claim"    {:fn cmd-claim    :flags #{"ttl-min"}}
   "renew"    {:fn cmd-renew    :flags #{"ttl-min"}}
   "reclaim"  {:fn cmd-reclaim  :flags #{}}
   "complete" {:fn cmd-complete :flags #{"witness"}}
   "done"     {:fn cmd-complete :flags #{"witness"}}
   "dep"      {:fn cmd-dep      :flags #{}}
   "waves"    {:fn cmd-waves    :flags #{"max"}}
   "board"    {:fn cmd-board    :flags #{}}
   "migrate"  {:fn cmd-migrate  :flags #{}}
   "list-all" {:fn cmd-list     :flags #{"status" "epic" "label" "owner"}}})

(defn- extract-global
  "Pull --repo out of argv wherever it appears, so `bb beads --repo D ready` and
   `bb beads ready --repo D` mean the same thing."
  [argv]
  (loop [xs (vec argv) out [] repo nil]
    (if-let [x (first xs)]
      (if (= x "--repo")
        (recur (vec (drop 2 xs)) out (second xs))
        (recur (vec (rest xs)) (conj out x) repo))
      {:argv out :repo repo})))

(defn run
  "Execute one beads CLI invocation. Returns the exit code instead of calling
   System/exit, so tests can drive it without killing the runner."
  [argv]
  (try
    (let [{:keys [argv repo]} (extract-global (if (string? argv) [argv] argv))
          [cmd & more] argv]
      (cond
        (contains? #{"help" "-h" "--help"} cmd)
        (do (println usage) 0)

        (nil? cmd)
        (do (println (beads/format-board (repo-root repo))) 0)

        :else
        (let [{:keys [fn flags]} (get commands cmd)]
          (when-not fn
            (throw (usage-error (str "unknown command " cmd "\n\n" usage))))
          (let [{:keys [flags] :as parsed} (split-flags (conj flags "repo") more)
                ws (repo-root (or (get flags "repo") repo))]
            (or (fn ws parsed) 0)))))
    (catch Exception e
      (let [code (or (:exit (ex-data e)) 1)]
        (println (or (ex-message e) (.getName (class e))))
        code))))

(defn -main [& args]
  (System/exit (run args)))
