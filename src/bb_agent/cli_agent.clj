(ns bb-agent.cli-agent
  (:require [bb-agent.approval :as approval]
            [bb-agent.core :as core]
            [bb-agent.osc7501 :as osc]
            [bb-agent.rich :as rich]
            [bb-agent.session :as session]
            [clojure.string :as str]))

(def ^:private thread-name-pattern #"[a-z0-9][a-z0-9-]{0,63}")
(def ^:private thread-prefix "cli-thread-")
(def ^:private ephemeral-prefix "cli-ephemeral-")
(def ^:private isolate-flags #{"--new" "--ephemeral"})
(def ^:private isolate-env-var "THESEUS_CLI_ISOLATE")
(def ^:private isolate-truthy #{"1" "true" "on" "yes"})

(defn isolate-requested?
  "True when the caller asked for an isolated CLI session.

   Pure over the raw env value so the rule is testable without mutating the
   process environment; the no-arg arity reads THESEUS_CLI_ISOLATE."
  ([env-val]
   (contains? isolate-truthy (some-> env-val str str/trim str/lower-case)))
  ([] (isolate-requested? (System/getenv isolate-env-var))))

(defn ephemeral-session-id
  "A unique isolated session id for one headless CLI worker.

   Parallel workers each get their own file under state/sessions/, so they
   never append to each other's history (the default.edn collision)."
  []
  (str ephemeral-prefix (subs (str/replace (str (java.util.UUID/randomUUID)) "-" "") 0 12)))

(defn thread-session-id
  "Resolve a valid CLI thread name to its persisted session identity."
  [thread-name]
  (when (and (string? thread-name) (re-matches thread-name-pattern thread-name))
    (str thread-prefix thread-name)))

(defn- history-options [args]
  (when (even? (count args))
    (reduce (fn [opts [flag value]]
              (let [n (when (re-matches #"[0-9]+" value) (parse-long value))]
                (cond
                  (and (= "--from" flag) n (not (contains? opts :from)))
                  (assoc opts :from n)
                  (and (= "--limit" flag) n (<= 1 n 100) (not (contains? opts :limit)))
                  (assoc opts :limit n)
                  (and (= "--query" flag) (not (str/blank? value)) (not (contains? opts :query)))
                  (assoc opts :query value)
                  :else (reduced nil))))
            {} (partition 2 args))))

(defn show-history!
  "Print saved CLI thread dialogue without starting a turn."
  [args usage!]
  (let [[thread & flags] args
        id (thread-session-id thread)
        opts (history-options flags)]
    (if (and id opts)
      (try
        (if-let [page (session/dialogue-page id (merge {:limit 20} opts))]
          (println (pr-str (assoc page :thread thread)))
          (usage! "No saved history for that CLI thread." 1))
        (catch Exception _
          (usage! "Could not read saved CLI thread history; no repair attempted." 1)))
      (usage! "Usage: bb session history THREAD [--from INDEX] [--limit 1-100] [--query TEXT]" 2))))

(defn- find-options [args]
  (when (even? (count args))
    (reduce (fn [opts [flag value]]
              (case flag
                "--limit" (let [n (when (re-matches #"[0-9]+" value) (parse-long value))]
                            (if (and n (<= 1 n 100) (not (contains? opts :limit)))
                              (assoc opts :limit n)
                              (reduced nil)))
                "--after" (if (and (thread-session-id value) (not (contains? opts :after)))
                            (assoc opts :after value)
                            (reduced nil))
                (reduced nil)))
            {} (partition 2 args))))

(defn- find-threads [query {:keys [limit after] :or {limit 20}}]
  (let [id-pattern (re-pattern (str thread-prefix "(" thread-name-pattern ")"))
        entries (session/dialogue-session-ids id-pattern)
        candidates (drop-while #(and after (not (pos? (compare (first %) after)))) entries)]
    (loop [remaining (seq candidates), matches [], unreadable 0, last-thread nil]
      (if (and remaining (< (count matches) limit))
        (let [[thread id] (first remaining)
              page (try (session/dialogue-page id {:query query :limit 1})
                        (catch Exception _ {:unreadable? true}))
              turn (first (:turns page))]
          (recur (next remaining)
                 (cond-> matches turn (conj {:thread thread :turn/index (:turn/index turn)}))
                 (if (and page (not (:unreadable? page))) unreadable (inc unreadable))
                 thread))
        (cond-> {:matches matches :unreadable-threads unreadable}
          remaining (assoc :next-after last-thread))))))

(defn show-find!
  "Locate a named CLI thread by saved user or assistant text, without starting a turn."
  [args usage!]
  (let [[query & flags] args
        opts (find-options flags)]
    (if (and (not (str/blank? query)) opts)
      (try
        (println (pr-str (find-threads query opts)))
        (catch Exception _
          (usage! "Could not search saved CLI threads; no repair attempted." 1)))
      (usage! "Usage: bb session find QUERY [--limit 1-100] [--after THREAD]" 2))))

(defn- leading-flags
  "Strip the leading --ask / --new / --ephemeral flags.

   Returns {:ask? bool :isolate? bool :args remaining}. --ask is stripped at
   most once — a second --ask stays in :args and is reported as an unknown
   flag, exactly as it was before isolation existed — while the isolate flags
   may repeat and may appear in any order with --ask."
  [args]
  (loop [args (seq args), ask? false, isolate? false]
    (cond
      (nil? args) {:ask? ask? :isolate? isolate? :args []}
      (= "--ask" (first args)) (if ask?
                                {:ask? ask? :isolate? isolate? :args args}
                                (recur (next args) true isolate?))
      (contains? isolate-flags (first args)) (recur (next args) ask? true)
      :else {:ask? ask? :isolate? isolate? :args args})))

(defn run-prompt!
  "Run the prompt command, reporting usage and execution errors through `usage!`.

   Isolation: `--new` / `--ephemeral` (or THESEUS_CLI_ISOLATE=1) runs the turn
   under a freshly minted session id (`cli-ephemeral-<uuid prefix>`) so
   parallel headless CLI workers never append to the same default.edn. An
   explicit --thread/--session always wins: isolation never overrides a named
   thread. Without either, the prompt lands in the configured session exactly
   as it always has."
  [args load-config usage!]
  (let [{:keys [ask? isolate?] args :args} (leading-flags args)
        threaded? (contains? #{"--thread" "--session"} (first args))
        id (when threaded? (thread-session-id (second args)))
        after-thread (if threaded? (drop 2 args) args)
        isolate-after? (contains? isolate-flags (first after-thread))
        after-flags (if isolate-after? (rest after-thread) after-thread)
        isolate? (or isolate? isolate-after? (isolate-requested?))
        session-id (cond
                     id id
                     (and isolate? (not threaded?)) (ephemeral-session-id)
                     :else nil)
        unknown-flag (when (and (seq after-flags)
                                (not= "--" (first after-flags))
                                (str/starts-with? (str (first after-flags)) "--"))
                       (first after-flags))
        prompt-args (if (= "--" (first after-flags)) (rest after-flags) after-flags)
        prompt (str/join " " prompt-args)]
    (cond
      (and threaded? (nil? id))
      (usage! "Thread name must be 1–64 lowercase letters, digits or hyphens, starting with a letter or digit." 2)

      unknown-flag
      (usage! (str "Unknown flag: " unknown-flag ". Usage: bb agent [--ask] [--new] [--thread|--session NAME] [--] PROMPT") 2)

      (str/blank? prompt)
      (usage! "Usage: bb agent [--ask] [--new] [--thread|--session NAME | --] PROMPT" 2)

      :else
      (try
        (let [base (load-config)
              raw-saved-cwd (when id (:cwd (session/load-metadata id)))
              saved-cwd (when (and (string? raw-saved-cwd)
                                   (not (str/blank? raw-saved-cwd)))
                          raw-saved-cwd)
              cfg (cond-> base
                    session-id (assoc :session/id session-id)
                    saved-cwd (assoc :cwd saved-cwd)
                    (not (contains? base :stream/enabled?)) (assoc :stream/enabled? true)
                    ask? (assoc :approval/ask (approval/interactive-approver)))]
          (if (and saved-cwd (not (core/resolve-turn-cwd {} {:cwd saved-cwd})))
            (usage! "Saved thread workspace is unavailable; restore it or choose a new thread." 1)
            (do
              (osc/emit! {:state :working :app "theseus" :msg prompt})
              (let [turn (core/run-turn! cfg prompt)]
                (osc/emit! {:state (if (false? (:turn/ok turn)) :error :done) :app "theseus"})
                (println (rich/terminal (rich/final-message (:assistant/final turn))))))))
        (catch Exception e
          (let [d (ex-data e)
                fails (or (:fallback/tried d) (:failures d))
                detail (when (seq fails)
                         (str " ("
                              (str/join "; " (map #(str (name (or (:provider %) :unknown)) ": "
                                                        (or (:reason %) (:error %) (:message %) (pr-str %)))
                                                  fails))
                              ")"))]
            (osc/emit! {:state :error :app "theseus" :msg (ex-message e)})
            (usage! (str "Error: " (ex-message e) detail) 1)))))))
