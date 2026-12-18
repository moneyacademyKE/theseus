(ns bb-agent.cli-agent
  (:require [bb-agent.approval :as approval]
            [bb-agent.core :as core]
            [bb-agent.rich :as rich]
            [bb-agent.session :as session]
            [clojure.string :as str]))

(defn thread-session-id
  "Resolve a valid CLI thread name to its persisted session identity."
  [thread-name]
  (when (and (string? thread-name) (re-matches #"[a-z0-9][a-z0-9-]{0,63}" thread-name))
    (str "cli-thread-" thread-name)))

(defn run-prompt!
  "Run the prompt command, reporting usage and execution errors through `usage!`."
  [args load-config usage!]
  (let [ask? (= "--ask" (first args))
        args (if ask? (rest args) args)
        threaded? (= "--thread" (first args))
        id (when threaded? (thread-session-id (second args)))
        prompt-args (cond
                      threaded? (drop 2 args)
                      (= "--" (first args)) (rest args)
                      :else args)
        prompt (str/join " " prompt-args)]
    (cond
      (and threaded? (nil? id))
      (usage! "Thread name must be 1–64 lowercase letters, digits or hyphens, starting with a letter or digit." 2)

      (str/blank? prompt)
      (usage! "Usage: bb agent [--ask] [--thread NAME | --] PROMPT" 2)

      :else
      (try
        (let [base (load-config)
              saved-cwd (when id (:cwd (session/load-metadata id)))
              cfg (cond-> base
                    id (assoc :session/id id)
                    saved-cwd (assoc :cwd saved-cwd)
                    ask? (assoc :approval/ask (approval/interactive-approver)))]
          (if (and saved-cwd (not (core/resolve-turn-cwd {} {:cwd saved-cwd})))
            (usage! "Saved thread workspace is unavailable; restore it or choose a new thread." 1)
            (let [turn (core/run-turn! cfg prompt)]
              (println (rich/terminal (rich/final-message (:assistant/final turn)))))))
        (catch Exception e
          (usage! (str "Error: " (ex-message e)) 1))))))
