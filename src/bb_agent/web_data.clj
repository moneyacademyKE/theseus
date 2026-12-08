(ns bb-agent.web-data
  "Read-only adapters: live Theseus state -> plain maps for the web deck.

  One reader per column, each tolerant of a missing or mid-append file:
  an empty column tells the truth, a 500 lies. No writes, no caching —
  state is read fresh on every request; the files are small and the deck
  polls slowly. Auth lives in bb-agent.web-auth; the master-password
  record sits at the home root as a dotfile (outside state/) so the
  state-hygiene gate stays untouched."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [bb-agent.config :as config]
            [bb-agent.goal.control :as control]
            [bb-agent.rsi :as rsi]
            [bb-agent.secret-mask :as secret-mask]
            [bb-agent.session :as session]))

(defn safe-config-view
  "Return a secret-masked projection of config.edn suitable for Web Deck / CLI APIs."
  []
  (let [cfg (or (try (config/load-config) (catch Exception _ nil)) {})]
    (-> cfg
        secret-mask/mask-config
        (update :providers (fn [ps]
                             (when (map? ps)
                               (into {} (map (fn [[k v]] [k (secret-mask/mask-config v)]) ps)))))
        (update :telegram secret-mask/mask-config)
        (update :notify secret-mask/mask-config))))

;; ---------- utilities ----------

(defn- home [] (config/home))

(defn valid-goal-slug?
  "True only for a single safe workspace directory name under goals/."
  [slug]
  (and (string? slug)
       (boolean (re-matches #"[A-Za-z0-9._-]+" slug))
       (not (contains? #{"." ".."} slug))))

(defn- goal-workspace-dir
  "Canonical workspace path under <home>/goals/<slug>, or nil when invalid
  or outside goals/."
  [slug]
  (when (valid-goal-slug? slug)
    (let [goals-root (fs/path (home) "goals")
          ws (fs/path goals-root slug)]
      (when (and (fs/directory? goals-root) (fs/directory? ws))
        (let [canon-root (fs/canonicalize goals-root)
              canon-ws (fs/canonicalize ws)]
          (when (and (fs/starts-with? canon-ws canon-root)
                     (not= canon-ws canon-root))
            canon-ws))))))

(def ^:private edn-cache
  "Bounded stat-keyed EDN cache: abs-path -> {:mtime ms :size bytes :val parsed} (ADR 0093)."
  (atom {}))

(def ^:private tool-rows-cache
  "Bounded stat-keyed tool-rows aggregate cache keyed by usage.edn stat (ADR 0093)."
  (atom {}))

(def ^:private checkout-cache
  "Bounded git-HEAD-stamped cache for checkout-identity (ADR 0093)."
  (atom {}))

(defn- file-stat [path]
  (try
    (let [f (java.io.File. (str path))]
      (when (.isFile f)
        {:abs (str (fs/absolutize path))
         :mtime (.lastModified f)
         :size (.length f)}))
    (catch Exception _ nil)))

(defn- read-edn [path]
  (try
    (when (fs/regular-file? path)
      (edn/read-string (slurp (str path))))
    (catch Exception _ nil)))

(defn- read-edn-cached [path]
  (when-let [{:keys [abs mtime size]} (file-stat path)]
    (let [hit (get @edn-cache abs)]
      (if (and hit (= mtime (:mtime hit)) (= size (:size hit)))
        (:val hit)
        (let [parsed (read-edn path)]
          (when (some? parsed)
            (swap! edn-cache (fn [m]
                               (assoc (if (>= (count m) 32) {} m)
                                      abs {:mtime mtime :size size :val parsed}))))
          parsed)))))

(defn- slurp-quiet [path]
  (try
    (when (fs/regular-file? path)
      (slurp (str path)))
    (catch Exception _ nil)))

(defn- file-ms [path]
  (try
    (when (fs/regular-file? path)
      (.lastModified (java.io.File. (str path))))
    (catch Exception _ nil)))

(defn- trunc [s n]
  (let [s (str (or s ""))]
    (if (> (count s) n) (subs s 0 n) s)))

(defn- pid-alive [pid]
  (boolean
   (when-let [pid (and pid (re-matches #"\d+" (str/trim (str pid))))]
     (try
       (let [opt (java.lang.ProcessHandle/of (Long/parseLong pid))]
         (and (.isPresent opt)
              (.isAlive ^java.lang.ProcessHandle (.get opt))))
       (catch Exception _ false)))))

(defn- usage-path []
  (fs/path (home) "state" "usage.edn"))

(defn- events []
  (or (read-edn-cached (usage-path)) []))

;; ---------- columns ----------

(defn recent-turns
  "Newest-first LLM turns from the usage ledger."
  [n]
  (->> (events)
       (filter #(= :turn (:usage/event %)))
       (take-last n)
       (reverse)
       (mapv (fn [e] {:ts      (:created/at e)
                      :model   (:model e)
                      :ok      (boolean (:ok e))
                      :session (:session/id e)
                      :tokens  (:tokens/total e)
                      :cost    (:cost/estimate-usd e)}))))

(defn tool-rows
  "Per-tool outcome rows via the RSI funnel aggregate (composition, not a
  second implementation of the same fold), cached by usage.edn stat (ADR 0093)."
  []
  (let [up (usage-path)]
    (if-let [{:keys [abs mtime size]} (file-stat up)]
      (let [hit (get @tool-rows-cache abs)]
        (if (and hit (= mtime (:mtime hit)) (= size (:size hit)))
          (:rows hit)
          (let [rows (mapv (fn [[t m]]
                             (assoc (select-keys m [:calls :ok :fail :denied])
                                    :tool (name t)))
                           (rsi/tools-aggregate (events)))]
            (swap! tool-rows-cache (fn [m]
                                     (assoc (if (>= (count m) 8) {} m)
                                            abs {:mtime mtime :size size :rows rows})))
            rows)))
      [])))

(defn rsi-snapshot
  []
  (let [path (fs/path (home) "state" "rsi" "digest.md")]
    {:md (or (slurp-quiet path) "")
     :ms (file-ms path)}))

(defn session-rows
  "Recent session summaries, newest first."
  []
  (->> (or (read-edn-cached (fs/path (home) "state" "session-summaries.edn")) {})
       (vals)
       (sort-by :updated/at >)
       (mapv (fn [s] {:id      (:session/id s)
                      :updated (:updated/at s)
                      :summary (-> (or (:summary s) "")
                                   (str/replace #"\s+" " ")
                                   (trunc 400))}))))

(defn goal-rows
  "Goal workspaces: name, liveness (watcher pid), last activity, last log line."
  []
  (->> (try (fs/list-dir (fs/path (home) "goals")) (catch Exception _ []))
       (filter fs/directory?)
       (mapv (fn [d]
               (let [dir-name (fs/file-name d)
                     proj     (or (read-edn (fs/path d "project.edn")) {})
                     run-path (fs/path d "run.log")
                     last-line (->> (str/split-lines (or (slurp-quiet run-path) ""))
                                    (remove str/blank?)
                                    (last))]
                 {:name    (or (:name proj) dir-name)
                  :dir     dir-name
                  :active  (pid-alive (slurp-quiet (fs/path d "watcher.pid")))
                  :updated (max (or (file-ms run-path) 0)
                                (or (file-ms (fs/path d "watch.log")) 0))
                  :last    (trunc last-line 140)})))
       (sort-by :updated >)))

(defn goal-detail
  "One goal workspace's operator view: run.log tail (bounded), the
  control state from the goal's OWN run workdir (config.edn :workdir —
  the same place `bb goal pause` writes), and a run verdict heuristic
  from the log's last line. Read-only."
  [slug]
  (when-let [ws (goal-workspace-dir slug)]
    (let [cfg      (or (read-edn (fs/path ws "config.edn")) {})
          workdir  (or (:workdir cfg) (str ws))
          lines    (->> (str/split-lines (or (slurp-quiet (fs/path ws "run.log")) ""))
                        (remove str/blank?))
          last-line (or (last lines) "")
          verdict  (cond
                     (str/includes? (str/upper-case last-line) "FULFILLED") :fulfilled
                     (str/includes? (str/upper-case last-line) "HALT") :halted
                     :else (if (seq lines) :running :authored))]
      {:dir           (str slug)
       :title         (or (:name (read-edn (fs/path ws "project.edn"))) (str slug))
       :config-exists (map? cfg)
       :workdir       workdir
       :verdict       (name verdict)
       :control       (control/state {:workdir workdir})
       :log           (mapv #(trunc % 400) (vec (take-last 80 lines)))
       :log-lines     (count lines)})))

(defn schedule-rows
  "Recent schedule runs, newest first."
  [n]
  (->> (or (read-edn-cached (fs/path (home) "state" "schedule-runs.edn")) [])
       (take-last n)
       (reverse)
       (mapv (fn [r] {:id     (str (:schedule/id r))
                      :status (some-> (:status r) name)
                      :at     (:at r)
                      :final  (trunc (:assistant/final r) 160)}))))

(defn- git-head-stamp [root]
  (let [git-dir (fs/path root ".git")]
    (when (fs/directory? git-dir)
      (let [head (some-> (slurp-quiet (fs/path git-dir "HEAD")) str/trim)
            ref-rel (when (and head (str/starts-with? head "ref:"))
                      (str/trim (subs head 4)))
            ref-val (when ref-rel
                      (some-> (slurp-quiet (fs/path git-dir ref-rel)) str/trim))
            packed-ms (file-ms (fs/path git-dir "packed-refs"))]
        [head ref-val packed-ms]))))

(defn checkout-identity
  "Return the repository actually serving the deck, not the data home.
   `root` is injectable for tests; production uses THESEUS_REPO or the process
   working directory supplied by launchd. Cached by .git/HEAD + ref stamp (ADR 0093)."
  ([] (checkout-identity (or (System/getenv "THESEUS_REPO")
                             (System/getProperty "user.dir"))))
  ([root]
   (let [canon (str (try (fs/canonicalize root) (catch Exception _ (fs/absolutize root))))
         stamp (git-head-stamp canon)
         hit (when stamp (get @checkout-cache canon))]
     (if (and hit (= stamp (:stamp hit)))
       (:val hit)
       (let [run (fn [& args]
                   (try
                     (apply p/shell {:out :string :err :string :continue true :dir root}
                            (into ["git" "rev-parse"] (remove nil? args)))
                     (catch Exception _ nil)))
             top (run "--show-toplevel")
             head (run "--short" "HEAD")
             val {:root (when (and top (zero? (:exit top)))
                          (str (fs/path (str/trim (:out top)))))
                  :git (when (and head (zero? (:exit head)))
                         (str/trim (:out head)))}]
         (when stamp
           (swap! checkout-cache (fn [m]
                                   (assoc (if (>= (count m) 16) {} m)
                                          canon {:stamp stamp :val val}))))
         val)))))
(defn status
  "System snapshot: poller liveness, ledger freshness, digest age, and runtime checkout identity."
  []
  (let [evts    (events)
        pids    (map #(str/trim (or (slurp-quiet (fs/path (home) "state" %)) ""))
                     ["telegram-poller.pid" "poller.pid" "gateway.pid"])
        pid     (some #(when (re-matches #"\d+" %) %) pids)
        alive   (boolean (some pid-alive pids))
        last-ts (->> evts (keep :created/at) (last))]
    {:now          (str (java.time.Instant/now))
     :checkout     (checkout-identity)
     :poller       {:alive alive :pid pid}
     :events       (count evts)
     :tool-events  (count (filter #(= :tool (:usage/event %)) evts))
     :last-event   last-ts
     :digest-ms    (file-ms (fs/path (home) "state" "rsi" "digest.md"))
     :schedules    (count (or (read-edn-cached (fs/path (home) "state" "schedules.edn")) []))
     :goal-count   (count (goal-rows))}))

(defn usage-series
  "Daily turn/token/cost buckets for the deck sparkline, zero-filled —
  a day with no turns is a zero bar, not a gap that lies about the
  past. Newest last, so time flows right on the chart. Unpriced turns
  contribute 0.0 cost, the honest number for them."
  ([] (usage-series 30))
  ([days]
   (let [by-day (->> (events)
                     (filter #(= :turn (:usage/event %)))
                     (keep (fn [e]
                             (let [ts (str (or (:created/at e) ""))]
                               (when (>= (count ts) 10)
                                 [(subs ts 0 10) e]))))
                     (reduce (fn [m [d e]] (update m d (fnil conj []) e)) {}))
         today  (java.time.LocalDate/now)
         bucket (fn [i]
                  (let [d  (str (.minusDays today i))
                        es (get by-day d)]
                    {:date   d
                     :turns  (count es)
                     :tokens (reduce + 0 (keep :tokens/total es))
                     :cost   (reduce + 0.0 (keep :cost/estimate-usd es))}))]
     (mapv bucket (range (dec days) -1 -1)))))

;; ---------- cockpit (interactive lane) ----------

(defn session-list
  "Live session metadata, newest first — the cockpit's session picker.
  Reads the same metadata files the turn engine touches, so a session
  created over Telegram appears here and vice versa."
  []
  (->> (session/list-metadata)
       (mapv (fn [m] {:id      (:session/id m)
                      :updated (:updated/at m)
                      :model   (:model m)
                      :cwd     (:cwd m)}))))

(defn transcript
  "One session's turn history, oldest first, paginated from the TAIL:
  page 1 is the newest `size` turns (the cockpit's landing view), page 2
  the batch before it. Text fields arrive UNTRUNCATED — parity row 12:
  Telegram reads the same session file without caps. The envelope
  carries page/total/has-more so the UI can offer 'load older' without
  guessing. The session file is the durable record both channels append
  to under the same lock — this reader never writes, it renders."
  ([session-id] (transcript session-id 60 1))
  ([session-id size]
   (transcript session-id size 1))
  ([session-id size page]
   (let [turns (vec (session/load-turns session-id))
         total (count turns)
         size (max 1 (long (or size 60)))
         page (max 1 (long (or page 1)))
         to (max 0 (- total (* (dec page) size)))
         from (max 0 (- to size))
         rows (mapv (fn [idx t]
                      (cond-> {:turnIndex (+ from idx)
                               :input  (:user/input t)
                               :final  (:assistant/final t)
                               :source (some-> (:source t) name)
                               :ok     (boolean (:turn/ok t true))
                               :tools  (mapv (fn [r]
                                               {:name (str (or (:tool/name r) "tool"))
                                                :ok   (= :ok (:status r))})
                                             (or (:tool/results t) []))}
                        (:model t) (assoc :model (:model t))
                        (:fallback/model t) (assoc :fallbackModel (:fallback/model t))
                        (:fallback/served-by t) (assoc :fallbackServedBy (name (:fallback/served-by t)))
                        (:turn/self-healed? t) (assoc :selfHealed true
                                                      :selfHealAttempts (or (:turn/self-heal-attempts t) 1))))
                    (range (count (subvec turns from to)))
                    (subvec turns from to))]
     {:page page
      :total total
      :has-more (pos? from)
      :rows rows})))
