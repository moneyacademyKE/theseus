(ns bb-agent.blood-bankai
  "Thin Babashka adapter over the native `bloodbankai` binary.

  Nothing here re-implements task-plane semantics: each wrapper builds argv and
  hands it to `run-cmd!`, which returns one uniform result map:

      {:ok? bool :exit int :out str :data parsed-or-nil :err str :bin str}

  A missing binary is a value, not an exception (`:error :binary-missing`).
  The binary keys its store off the working directory (`<cwd>/.bankai/tasks.bdb`),
  so every call accepts :cwd and `init!` is what creates the `.bankai` directory."
  (:require [babashka.process :as p]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.walk :as walk]))

(def default-bin
  "Fallback path when neither :bin nor $BLOODBANKAI_BIN is supplied."
  "/Users/moe/.local/bin/bloodbankai")

(def default-timeout-ms
  "Wall-clock ceiling for one invocation when :timeout is not given."
  15000)

(def ^:private timeout-exit 124)

;; --- pure helpers -----------------------------------------------------------

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn default-cwd
  "Store directory for calls that do not pass :cwd.

  When the populated shared `~/bankai/.bankai/tasks.bdb` exists, use `~/bankai`
  so the two harnesses see the same task mesh; otherwise let the binary key off
  the caller's working directory (`.`). An explicit :cwd always wins."
  [opts]
  (or (non-blank (:cwd opts))
      (let [home (System/getProperty "user.home")
            shared (fs/path home "bankai" ".bankai" "tasks.bdb")]
        (if (fs/exists? shared)
          (str (fs/path home "bankai"))
          "."))))

(defn resolve-bin
  "Resolve the binary path. Precedence: (:bin opts) > $BLOODBANKAI_BIN > default.

  The env map is injectable so the precedence is testable without mutating
  process state."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env]
   (or (non-blank (:bin opts))
       (non-blank (get env "BLOODBANKAI_BIN"))
       default-bin)))

(defn parse-output
  "Parse command stdout. JSON-looking text (leading `{` or `[`) decodes to
  keyword-keyed data; anything else — including malformed JSON — comes back as
  the raw string. Blank output is nil.

  Cheshire parses arrays lazily, so the decoded value is walked to force
  realization here: a truncated array otherwise throws at first seq, outside
  the try and far from this function."
  [s]
  (when (non-blank s)
    (let [t (str/trim s)]
      (if (or (str/starts-with? t "{") (str/starts-with? t "["))
        (try (let [v (json/parse-string t true)]
               (if (coll? v) (walk/postwalk identity v) v))
             (catch Throwable _ s))
        s))))

(defn- priority-str [p]
  (cond
    (number? p) (str p)
    (keyword? p) (let [n (name p)]
                   (if (re-matches #"[pP]\d+" n) (subs n 1) n))
    :else (str p)))

(defn- as-labels [labels]
  (cond (string? labels) [labels]
        (sequential? labels) labels
        :else nil))

;; --- argv builders (pure, so argument construction is testable) -------------

(defn create-args
  "CLI argv for `create`. Needs :title; honours :description :priority :kind
  :parent :labels (:labels may be one string or a collection)."
  [{:keys [title description priority kind parent labels]}]
  (let [labels (as-labels labels)]
    (cond-> ["create" (str title)]
      description (into ["--description" (str description)])
      (some? priority) (into ["--priority" (priority-str priority)])
      kind (into ["--kind" (str kind)])
      parent (into ["--parent" (str parent)])
      (seq labels) (into (mapcat (fn [l] ["--label" (str l)]) labels)))))

(defn list-args
  "CLI argv for `list`. :label filters; :human? asks for the one-line-per-task
  text rendering instead of JSON."
  [{:keys [label human?]}]
  (cond-> ["list"]
    label (into ["--label" (str label)])
    human? (into ["--human"])))

(defn ready-args
  "CLI argv for `ready`."
  [{:keys [label]}]
  (cond-> ["ready"]
    label (into ["--label" (str label)])))

(defn update-args
  "CLI argv for `update`: optional status positional, then flags."
  [{:keys [id status claim priority labels remove-labels force reopen release
           heartbeat ttl close]}]
  (let [labels (as-labels labels)
        removes (as-labels remove-labels)]
    (cond-> ["update" (str id)]
      status (conj (str status))
      claim (into ["--claim" (str claim)])
      (some? priority) (into ["--priority" (priority-str priority)])
      (seq labels) (into (mapcat (fn [l] ["--label" (str l)]) labels))
      (seq removes) (into (mapcat (fn [l] ["--remove-label" (str l)]) removes))
      force (conj "--force")
      reopen (conj "--reopen")
      release (conj "--release")
      heartbeat (conj "--heartbeat")
      (some? ttl) (into ["--ttl" (str ttl)])
      close (into ["--close" (str close)]))))

(defn dep-add-args
  "CLI argv for `dep add`."
  [{:keys [id depends-on type]}]
  (cond-> ["dep" "add" (str id) (str depends-on)]
    type (into ["--type" (str type)])))

(defn search-args
  "CLI argv for `search`."
  [{:keys [query limit]}]
  (cond-> ["search" (str query)]
    (some? limit) (into ["--limit" (str limit)])))

(defn stale-args
  "CLI argv for `stale`."
  [{:keys [days]}]
  (cond-> ["stale"]
    (some? days) (into ["--days" (str days)])))

;; --- process seam -----------------------------------------------------------

(defn available?
  "True when the resolved bloodbankai binary exists, is a file, and is
  executable."
  ([] (available? {}))
  ([opts]
   (let [f (java.io.File. ^String (resolve-bin opts))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn- exec-argv
  "Spawn argv under a hard deadline. Never throws: a timeout or a spawn failure
  comes back as an exit code plus a diagnostic on :err."
  [argv timeout-ms opts]
  (let [proc (p/process argv (cond-> {:out :string :err :string :continue true}
                              (:cwd opts) (assoc :dir (str (:cwd opts)))
                              (:extra-env opts) (assoc :extra-env (:extra-env opts))))]
    (try
      (let [res (deref proc timeout-ms ::timeout)]
        (if (identical? ::timeout res)
          (do (try (p/destroy-tree proc) (catch Exception _ nil))
              {:timeout? true
               :exit timeout-exit
               :out ""
               :err (str "timed out after " timeout-ms "ms")})
          {:timeout? false
           :exit (or (:exit res) 1)
           :out (or (:out res) "")
           :err (or (:err res) "")}))
      (catch Exception e
        {:timeout? false :exit 1 :out "" :err (str e)}))))

(defn- payload-error? [data]
  (and (map? data) (contains? data :error)))

(defn run-cmd!
  "Run bloodbankai with `args` (a seq of strings) under `opts`.

  Opts: :bin :timeout (ms, default 15000) :cwd :extra-env.
  Returns {:ok? bool :exit int :out str :data parsed-or-nil :err str :bin str},
  plus :error :binary-missing when the binary is absent, :timeout? true with
  :exit 124 when the deadline passes. A JSON payload carrying \"error\" counts
  as a failure even though this binary exits 0 for those."
  [args opts]
  (let [opts (or opts {})
        bin (resolve-bin opts)
        timeout-ms (or (:timeout opts) default-timeout-ms)]
    (if-not (available? opts)
      {:ok? false
       :exit 127
       :out ""
       :data nil
       :err (str "binary not found: " bin)
       :bin bin
       :error :binary-missing}
      (let [cwd (default-cwd opts)
            {:keys [exit out err timeout?]}
            (exec-argv (into [bin] (map str (remove nil? args))) timeout-ms
                       (assoc opts :cwd cwd))
            data (parse-output out)]
        (cond-> {:ok? (and (not timeout?) (zero? exit) (not (payload-error? data)))
                 :exit exit
                 :out out
                 :data data
                 :err err
                 :bin bin}
          timeout? (assoc :timeout? true))))))

;; --- ergonomic wrappers -----------------------------------------------------

(declare prime)

(defn init!
  "Prepare a workspace for the native store: create `<cwd>/.bankai`, then read
  the briefing so the store is known to open. Returns the `prime` result map
  with :dir added."
  ([] (init! {}))
  ([opts]
   (let [dir (str (or (:cwd opts) "."))]
     (fs/create-dirs (fs/path dir ".bankai"))
     (assoc (prime (assoc opts :cwd dir)) :dir dir))))

(defn create!
  "File a task. One map carries task fields and run opts together:
  :title :description :priority :kind :parent :labels, plus :bin :timeout :cwd
  :extra-env."
  [m]
  (run-cmd! (create-args m) m))

(defn list-tasks
  "List live tasks as parsed data. :label filters; :human? returns the text
  rendering; :bin :timeout :cwd :extra-env are the run opts."
  [opts]
  (run-cmd! (list-args opts) opts))

(defn ready
  "Tasks an agent may start now, in policy order."
  ([opts] (run-cmd! (ready-args opts) opts)))

(defn show
  "Show one task by id (JSON payload, or the binary's error payload)."
  ([id] (show id {}))
  ([id opts] (run-cmd! ["show" (str id)] opts)))

(defn prime
  "The one-screen briefing an agent reads before it writes."
  ([] (prime {}))
  ([opts] (run-cmd! ["prime"] opts)))

(defn pipeline
  "The per-task pipeline view."
  ([] (pipeline {}))
  ([opts] (run-cmd! ["pipeline"] opts)))

(defn formula-presets
  "The built-in formula names (`formula presets`)."
  ([] (formula-presets {}))
  ([opts] (run-cmd! ["formula" "presets"] opts)))

(defn snapshot!
  "Freeze the current tip under `name`."
  ([name] (snapshot! name {}))
  ([name opts] (run-cmd! ["snapshot" "create" (str name)] opts)))

(defn branch-list
  "List branches. The binary currently ships only `branch create`, so callers
  should expect the binary's own `unknown branch subcommand` payload here; the
  wrapper stays verbatim so it works the day the verb lands."
  ([] (branch-list {}))
  ([opts] (run-cmd! ["branch" "list"] opts)))

;; --- task lifecycle ---------------------------------------------------------

(defn claim!
  "Claim `id` for `agent` (default \"opencrabs\")."
  ([id] (claim! id {}))
  ([id opts]
   (run-cmd! ["update" (str id) "--claim" (str (or (:agent opts) "opencrabs"))] opts)))

(defn complete!
  "Mark `id` completed."
  ([id] (complete! id {}))
  ([id opts] (run-cmd! ["update" (str id) "completed"] opts)))

(defn update!
  "Update task fields: :status :claim :priority :labels :remove-labels :force
  :reopen :release :heartbeat :ttl :close."
  [m]
  (run-cmd! (update-args m) m))

(defn add-dep!
  "Add a typed relation from :id to :depends-on."
  [m]
  (run-cmd! (dep-add-args m) m))

(defn blocked [opts] (run-cmd! ["blocked"] opts))
(defn stale [opts] (run-cmd! (stale-args opts) opts))
(defn count-tasks [opts] (run-cmd! ["count"] opts))
(defn search-tasks [m] (run-cmd! (search-args m) m))
(defn history
  ([id] (history id {}))
  ([id opts] (run-cmd! ["history" (str id)] opts)))

(def retrieve show)
