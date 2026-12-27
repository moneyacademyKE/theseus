(ns bb-agent.cli-agent
  (:require [bb-agent.approval :as approval]
            [bb-agent.core :as core]
            [bb-agent.osc7501 :as osc]
            [bb-agent.rich :as rich]
            [bb-agent.session :as session]
            [clojure.string :as str]))

(def ^:private thread-name-pattern #"[a-z0-9][a-z0-9-]{0,63}")
(def ^:private thread-prefix "cli-thread-")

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

(defn run-prompt!
  "Run the prompt command, reporting usage and execution errors through `usage!`."
  [args load-config usage!]
  (let [ask? (= "--ask" (first args))
        args (if ask? (rest args) args)
        threaded? (contains? #{"--thread" "--session"} (first args))
        id (when threaded? (thread-session-id (second args)))
        after-thread (if threaded? (drop 2 args) args)
        unknown-flag (when (and (seq after-thread)
                                (not= "--" (first after-thread))
                                (str/starts-with? (str (first after-thread)) "--"))
                       (first after-thread))
        prompt-args (if (= "--" (first after-thread)) (rest after-thread) after-thread)
        prompt (str/join " " prompt-args)]
    (cond
      (and threaded? (nil? id))
      (usage! "Thread name must be 1–64 lowercase letters, digits or hyphens, starting with a letter or digit." 2)

      unknown-flag
      (usage! (str "Unknown flag: " unknown-flag ". Usage: bb agent [--ask] [--thread|--session NAME] [--] PROMPT") 2)

      (str/blank? prompt)
      (usage! "Usage: bb agent [--ask] [--thread|--session NAME | --] PROMPT" 2)

      :else
      (try
        (let [base (load-config)
              saved-cwd (when id (:cwd (session/load-metadata id)))
              cfg (cond-> base
                    id (assoc :session/id id)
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
