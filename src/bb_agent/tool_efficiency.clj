(ns bb-agent.tool-efficiency
  "Lightweight, zero-I/O live tool-efficiency advisor (v1.123.0, ADR 0134).

   Eliminates the three dominant tool-call burn patterns measured in live
   production sessions without hard-blocking legitimate one-off commands:
   1. Consecutive stateless `bb_eval` streaks (>= 3) -> steer to sticky `repl_eval`.
   2. `shell` file micro-slicing (`sed -n`, `head -n`, `tail -n`) -> steer to `read_file` / `clj_edit read_form`.
   3. Zero-wait `job_output` polling while `:running` -> steer to `wait_ms`.")

(def ^:private max-tracked-sessions 256)
(def ^:private bb-eval-streak-threshold 3)

(defonce ^:private session-streaks (atom {}))

(defn reset-session!
  "Clear tracked tool-efficiency streaks for `session-id`."
  [session-id]
  (when session-id
    (swap! session-streaks dissoc (str session-id)))
  nil)

(defn shell-file-slicing?
  "True when a `shell` command is slicing a file with `sed -n`, `head -n`, or `tail -n`
   instead of using `read_file` or `clj_edit read_form`."
  [cmd]
  (let [s (str (or cmd ""))]
    (boolean
     (or (re-find #"(?:^|[;&|]\s*)sed\s+-n\b" s)
         (re-find #"(?:^|[;&|]\s*)(?:head|tail)\s+-n\s+\d+\s+[^\s|;&>]+" s)))))

(defn- bump-bb-eval-streak! [sid]
  (let [k (str (or sid "default"))
        next-map (swap! session-streaks
                        (fn [m]
                          (let [m* (if (>= (count m) max-tracked-sessions)
                                     (dissoc m (first (keys m)))
                                     m)]
                            (update m* k (fnil inc 0)))))]
    (long (get next-map k 1))))

(defn record-and-advise!
  "Update per-session streak state for `tool-name` and return a concise 1-line
   `:efficiency/hint` string when a known tool-call burn pattern is detected, or nil."
  [session-id tool-name args result]
  (let [sid (str (or session-id "default"))
        tname (str (or tool-name ""))]
    (cond
      (= "bb_eval" tname)
      (let [streak (bump-bb-eval-streak! sid)]
        (when (>= streak bb-eval-streak-threshold)
          (str "Efficiency tip: " streak " consecutive stateless bb_eval calls (cold process each time). "
               "Switch to repl_eval (sticky nREPL session) to keep namespaces/vars loaded and batch checks.")))

      :else
      (do
        (when (contains? @session-streaks sid)
          (swap! session-streaks dissoc sid))
        (cond
          (and (= "shell" tname)
               (shell-file-slicing? (or (:cmd args) (:command args))))
          "Efficiency tip: avoid slicing files with shell sed/head/tail — use read_file (with offset/limit) or clj_edit {op: \"read_form\"} for Clojure forms."

          (and (= "job_output" tname)
               (= :running (:status result))
               (not (pos? (long (or (:wait_ms args) (get args "wait_ms") 0)))))
          "Efficiency tip: job is still running — pass wait_ms (e.g. 5000–15000) to job_output instead of tight-loop polling."

          :else nil)))))
