(ns bb-agent.tool-efficiency
  "Lightweight, zero-I/O live tool-efficiency advisor (v1.123.0 ADR 0134,
   expanded v1.132.0 ADR 0141).

   Eliminates the dominant tool-call burn patterns measured across 15,850 live
   production tool calls without hard-blocking legitimate commands:
   1. Consecutive stateless `bb_eval` streaks (>= 3) -> steer to sticky `repl_eval`.
   2. Consecutive `shell` streaks (>= 3) -> steer to `shell {:commands [...]}` or `run_workflow` (`t/*`).
   3. Consecutive `read_file` streaks (>= 3) -> steer to `read_file {:paths [...]}` or `run_workflow` `(parallel ...)`.
   4. `shell` file micro-slicing (`sed -n`, `head -n`, `tail -n`) -> steer to `read_file` / `clj_edit read_form`.
   5. Zero-wait `job_output` polling while `:running` -> steer to `wait_ms`.")

(def ^:private max-tracked-sessions 256)
(def ^:private streak-threshold 3)
(def ^:private shell-streak-threshold 2)
(def ^:private shell-batch-enforce-threshold 4)
(def ^:private micro-workflow-threshold 3)
(def ^:private tracked-streak-tools #{"bb_eval" "shell" "read_file"})

(defonce ^:private session-streaks (atom {}))
(defonce ^:private single-shell-counts (atom {}))
(defonce ^:private micro-workflow-streaks (atom {}))

(defn reset-session!
  "Clear tracked tool-efficiency streaks and counters for `session-id`."
  [session-id]
  (when session-id
    (let [k (str session-id)]
      (swap! session-streaks dissoc k)
      (swap! single-shell-counts dissoc k)
      (swap! micro-workflow-streaks dissoc k)))
  nil)

(defn- bump-micro-workflow! [sid]
  (let [k (str (or sid "default"))
        next-map (swap! micro-workflow-streaks
                        (fn [m]
                          (let [m* (if (>= (count m) max-tracked-sessions)
                                     (dissoc m (first (keys m)))
                                     m)]
                            (update m* k (fnil inc 0)))))]
    (long (get next-map k 1))))

(defn- reset-micro-workflow! [sid]
  (when sid
    (swap! micro-workflow-streaks dissoc (str sid)))
  nil)

(defn- bump-single-shell! [sid]
  (let [k (str (or sid "default"))
        next-map (swap! single-shell-counts
                        (fn [m]
                          (let [m* (if (>= (count m) max-tracked-sessions)
                                     (dissoc m (first (keys m)))
                                     m)]
                            (update m* k (fnil inc 0)))))]
    (long (get next-map k 1))))

(defn- reset-single-shell! [sid]
  (when sid
    (swap! single-shell-counts dissoc (str sid)))
  nil)

(defn shell-batch-block-reason
  "Mechanical shell-batch gate (ADR 0151): after `threshold` (default 4)
   single-command `shell` calls in a session without batching (even if
   interleaved with reads), refuse further single-command `shell` calls until
   the model batches via `shell {:commands [...]}` or uses `run_workflow`.
   Never blocks inside `run_workflow` (`:workflow/depth` > 0), background jobs,
   or when `:tools/shell-batch-enforce? false`."
  [session-id tool-name args cfg]
  (when (and session-id
             (= "shell" (str tool-name))
             (not (false? (:tools/shell-batch-enforce? cfg)))
             (not (pos? (long (or (:workflow/depth cfg) 0))))
             (nil? (or (:commands args) (get args "commands")))
             (not (or (:background args) (get args "background"))))
    (let [threshold (max 1 (long (or (:tools/shell-batch-enforce-after cfg)
                                     shell-batch-enforce-threshold)))
          cnt (long (get @single-shell-counts (str session-id) 0))]
      (when (>= cnt threshold)
        (str "Shell batch gate: " cnt " single-command shell calls in this session without batching. "
             "Combine commands in ONE call via shell {:commands [\"cmd1\" \"cmd2\"]} "
             "(even a 1-item vector resets this gate) or use run_workflow (`(t/shell ...)`).")))))

(defn shell-file-slicing?
  "True when a `shell` command is slicing a file with `sed -n`, `head -n`, or `tail -n`
   instead of using `read_file` or `clj_edit read_form`."
  [cmd]
  (let [s (str (or cmd ""))]
    (boolean
     (or (re-find #"(?:^|[;&|]\s*)sed\s+-n\b" s)
         (re-find #"(?:^|[;&|]\s*)(?:head|tail)\s+-n\s+\d+\s+[^\s|;&>]+" s)))))

(defn- bump-tool-streak! [sid tname]
  (let [k (str (or sid "default"))
        next-map (swap! session-streaks
                        (fn [m]
                          (let [m* (if (>= (count m) max-tracked-sessions)
                                     (dissoc m (first (keys m)))
                                     m)
                                prev (get m* k)]
                            (assoc m* k (if (= tname (:tool prev))
                                          {:tool tname :count (inc (long (:count prev 0)))}
                                          {:tool tname :count 1})))))]
    (long (get-in next-map [k :count] 1))))

(defn record-and-advise!
  "Update per-session streak state for `tool-name` and return a concise 1-line
   `:efficiency/hint` string when a known tool-call burn pattern is detected, or nil."
  [session-id tool-name args result]
  (let [sid (str (or session-id "default"))
        tname (str (or tool-name ""))
        batched-shell? (and (= "shell" tname)
                            (seq (or (:commands args) (get args "commands"))))
        single-shell? (and (= "shell" tname)
                           (not batched-shell?)
                           (not (or (:background args) (get args "background"))))]
    (cond
      (or (= "run_workflow" tname)
          batched-shell?
          (and (= :ok (:status result))
               (contains? #{"edit_file" "write_file" "clj_edit" "patch_file"} tname)))
      (reset-single-shell! sid)

      (and single-shell? (not (false? (:executed? result))))
      (bump-single-shell! sid))
    (if (contains? tracked-streak-tools tname)
      (let [streak (bump-tool-streak! sid tname)]
        (cond
          (and (= "shell" tname)
               (shell-file-slicing? (or (:cmd args) (:command args))))
          "Efficiency tip: avoid slicing files with shell sed/head/tail — use read_file (with offset/limit or paths) or clj_edit {op: \"read_form\"}."

          (and (= "shell" tname)
               (nil? (or (:commands args) (get args "commands")))
               (>= streak shell-streak-threshold))
          (str "Efficiency tip: " streak " consecutive single-command shell calls. "
               "Batch commands in ONE call via shell {:commands [\"cmd1\" \"cmd2\"]} or run_workflow (`(t/shell ...)` Code Mode).")

          (>= streak streak-threshold)
          (case tname
            "bb_eval"
            (str "Efficiency tip: " streak " consecutive stateless bb_eval calls (cold process each time). "
                 "Switch to repl_eval (sticky nREPL session) to keep namespaces/vars loaded and batch checks.")
            "read_file"
            (str "Efficiency tip: " streak " consecutive read_file calls. "
                 "Batch reads with read_file {:paths [...]} or run_workflow `(parallel files #(t/ok! (t/read-file {:path %})))`.")
            nil)

          :else nil))
      (do
        (when (contains? @session-streaks sid)
          (swap! session-streaks dissoc sid))
        (cond
          (and (= "run_workflow" tname)
               (= :ok (:status result)))
          (let [inner-calls (+ (long (or (:tool-calls result) 0))
                               (long (or (:agent-calls result) 0)))]
            (if (<= inner-calls 1)
              (let [streak (bump-micro-workflow! sid)]
                (when (>= streak micro-workflow-threshold)
                  (str "Efficiency tip: " streak " consecutive 1-call run_workflow scripts. "
                       "Batch 4–8 related reads, checks, or shell steps inside ONE run_workflow script "
                       "(using `(let [...])` or `(parallel ...)`) instead of one tool per round.")))
              (do (reset-micro-workflow! sid)
                  nil)))

          (and (= "job_output" tname)
               (= :running (:status result))
               (not (pos? (long (or (:wait_ms args) (get args "wait_ms") 0)))))
          "Efficiency tip: job is still running — pass wait_ms (e.g. 5000–15000) to job_output instead of tight-loop polling."

          :else nil)))))
