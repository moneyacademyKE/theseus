(ns bb-agent.tool-breaker
  "Per-tool runtime circuit breaker (Closed -> Open -> Half-Open -> Closed) (v1.36.0, ADR 0052).

   Fails fast when external network/MCP tools suffer consecutive upstream outages,
   preventing wasted turns and token burn across daemon sessions while excluding
   local development tools (shell/edit_file/read_file) so normal TDD failures
   never false-trip."
  (:refer-clojure :exclude [reset!])
  (:require [clojure.string :as str]))

(def default-threshold 3)
(def default-cooldown-ms 60000)

(def ^:private guarded-external-tools
  #{"web_search" "browser_read" "browser_cli" "a2a_task"})

(defonce ^:private circuits (atom {}))

(defn guarded-tool?
  "True when `tool-name` is an external network or MCP tool subject to circuit breaking."
  [tool-name]
  (let [t (str (or tool-name ""))]
    (or (contains? guarded-external-tools t)
        (str/starts-with? t "mcp_"))))

(defn reset!
  "Clear all circuit breaker state (for tests or operator reset)."
  []
  (clojure.core/reset! circuits {})
  :ok)

(defn allow?
  "Check whether `tool-name` may execute at `:now-ms`.
   Returns {:allowed? bool :state :closed|:open|:half-open :failures n :retry-in-ms ms}."
  ([tool-name] (allow? tool-name {}))
  ([tool-name {:keys [now-ms cooldown-ms]
               :or {now-ms (System/currentTimeMillis)
                    cooldown-ms default-cooldown-ms}}]
   (let [t (str tool-name)
         entry (get @circuits t)]
     (if-not (= :open (:state entry))
       {:allowed? true :state (or (:state entry) :closed) :failures (long (or (:failures entry) 0))}
       (let [elapsed (- (long now-ms) (long (or (:opened-at entry) 0)))
             rem-ms (- (long cooldown-ms) elapsed)]
         (if (<= rem-ms 0)
           {:allowed? true :state :half-open :failures (long (:failures entry))}
           {:allowed? false :state :open :failures (long (:failures entry)) :retry-in-ms rem-ms}))))))

(defn record-outcome!
  "Record tool execution success/failure and transition the circuit state."
  ([tool-name ok?] (record-outcome! tool-name ok? {}))
  ([tool-name ok? {:keys [now-ms threshold]
                   :or {now-ms (System/currentTimeMillis)
                        threshold default-threshold}}]
   (let [t (str tool-name)
         lim (max 1 (long threshold))]
     (get (swap! circuits
                 (fn [m]
                   (if ok?
                     (assoc m t {:state :closed :failures 0 :last-ok-at (long now-ms)})
                     (let [prev (get m t)
                           fails (inc (long (or (:failures prev) 0)))
                           open? (>= fails lim)]
                       (assoc m t (cond-> {:state (if open? :open :closed)
                                           :failures fails
                                           :last-fail-at (long now-ms)}
                                    open? (assoc :opened-at (long now-ms))))))))
          t))))

(defn snapshot
  "Return a map of all tracked tool circuits keyed by tool name."
  []
  @circuits)

(defn format-report
  "Concise human/Telegram status summary of all tracked tool circuit breakers."
  []
  (let [snap (snapshot)]
    (if (empty? snap)
      "🔌 **Tool Breakers:** all closed (0 tripped)."
      (let [lines (for [[t {:keys [state failures]}] (sort-by key snap)]
                    (str "• `" t "` [" (name (or state :closed)) "] failures=" (long (or failures 0))))]
        (str "🔌 **Tool Breakers** (" (count snap) " tracked):\n"
             (str/join "\n" lines)
             "\nSend `/breakers reset` to clear.")))))
