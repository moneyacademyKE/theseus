(ns bb-agent.doom-loop
  "Failure-signature doom-loop circuit breaker (v1.32.0, ADR 0048).

   Unlike identical-argument detectors (`tool-repeat`), catches an agent running
   varying commands that keep hitting the exact same normalized failure
   signature (`action-receipts/failure-key`):
   - Streak == nudge-at (default 2) -> :nudge (injects strategy-shift prompt)
   - Streak >= trip-at  (default 3) -> :trip  (halts runaway loop cleanly)
   - Any clean :ok tool result resets the streak immediately."
  (:require [bb-agent.action-receipts :as receipts]
            [clojure.string :as str]))

(def default-nudge-at 2)
(def default-trip-at 3)

(def read-only-tools
  "Pure inspection tools whose :ok outcome does not mutate state and therefore
   must NOT reset an active failure streak (prevents fail -> read_file -> fail
   zombie loops from escaping detection; ADR 0060)."
  #{"read_file" "list_files" "grep" "glob" "find_files"
    "search" "search_files" "read_memory" "search_memory"
    "git_status" "git_diff" "git_log" "web_search" "browser_read"})

(defn new-tracker
  ([] (new-tracker {}))
  ([{:keys [nudge-at trip-at]
     :or {nudge-at default-nudge-at
          trip-at default-trip-at}}]
   {:last-key nil
    :streak 0
    :nudge-at (max 1 (long nudge-at))
    :trip-at (max 2 (long trip-at))}))

(defn- failed-result? [r]
  (or (= :error (:status r))
      (and (integer? (:exit/code r)) (not (zero? (:exit/code r))))))

(defn- result-error-text [r]
  (str/trim (str (or (:error/message r) "") " " (or (:stderr r) "") " " (or (:stdout r) ""))))

(defn- result-failure-key [r]
  (let [tname (or (:tool/name r) "tool")
        txt (result-error-text r)]
    (receipts/failure-key (keyword tname) txt)))

(defn- nudge-message [fkey streak]
  (str "[System: Doom-loop warning — " streak " consecutive tool calls hit the same failure signature ("
       fkey "). Stop retrying variations of the same failing command. Read the underlying error, "
       "inspect the relevant source file, change strategy, or revert to a checkpoint before continuing.]"))

(defn- trip-message [fkey streak]
  (str "🛑 Doom-loop circuit breaker tripped after " streak
       " consecutive tool failures with the same normalized signature (`" fkey "`). "
       "Halting turn to prevent wasted tokens — inspect the failing tool output above and adjust approach."))

(defn observe-results
  "Fold a round's `tool-results` into `tracker`.
   Returns {:verdict :ok|:nudge|:trip :tracker tracker* :failure-key k :nudge str :message str}."
  [tracker tool-results]
  (let [t (or tracker (new-tracker))
        results (or tool-results [])
        failed (filter failed-result? results)
        all-read-only? (and (seq results)
                            (every? #(contains? read-only-tools (str (:tool/name %))) results))]
    (if (empty? failed)
      {:verdict :ok
       :tracker (if all-read-only?
                  t
                  (assoc t :last-key nil :streak 0))}
      (let [fkey (result-failure-key (last failed))
            streak (if (= fkey (:last-key t))
                     (inc (long (:streak t)))
                     1)
            t* (assoc t :last-key fkey :streak streak)]
        (cond
          (>= streak (:trip-at t*))
          {:verdict :trip
           :tracker t*
           :failure-key fkey
           :streak streak
           :message (trip-message fkey streak)}

          (= streak (:nudge-at t*))
          {:verdict :nudge
           :tracker t*
           :failure-key fkey
           :streak streak
           :nudge (nudge-message fkey streak)}

          :else
          {:verdict :ok
           :tracker t*
           :failure-key fkey
           :streak streak})))))
