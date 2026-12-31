(ns bb-agent.tool
  (:require [bb-agent.graph-advice :as graph]
            [bb-agent.graph-runtime :as runtime]
            [bb-agent.recovered-failure :as recovered]
            [babashka.fs :as fs]
            [bb-agent.bash-failure :as bash-failure]
            [bb-agent.clj-edit :as clj-edit]
            [bb-agent.config :as config]
            [bb-agent.datalog :as datalog]
            [bb-agent.image-gen :as image-gen]
            [bb-agent.plan :as plan]
            [bb-agent.redact :as redact]
            [bb-agent.repl :as repl]
            [bb-agent.repo-map :as repo-map]
            [bb-agent.rtk :as rtk]
            [bb-agent.security :as sec]
            [bb-agent.skill :as skill]
            [bb-agent.subagent :as subagent]
            [bb-agent.telegram-delight :as tg-delight]
            [bb-agent.telegram-polls :as tg-polls]
            [bb-agent.a2a-tool :as a2a-tool]
            [bb-agent.net-search :as net-search]
            [bb-agent.browser-tool :as browser-tool]
            [bb-agent.tool-telemetry :as tool-telemetry]
            [bb-agent.tools :as tools]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.bb-eval :as bb-eval]
            [bb-agent.tool.beads :as beads]
            [bb-agent.tool.blood :as blood]
            [bb-agent.tool-efficiency :as tool-efficiency]
            [bb-agent.tool-hints :as hints]
            [bb-agent.tool-name-heal :as name-heal]
            [bb-agent.tool.file :as file]
            [bb-agent.tool.goal :as goal]
            [bb-agent.tool.process :as process]
            [bb-agent.tool.telegram :as telegram]
            [bb-agent.tool.web :as web]
            [bb-agent.usage :as usage]
            [bb-agent.userbot :as userbot]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.workflow :as workflow]
            [clojure.string]))

(def normalize-request common/normalize-request)
(def approval-decision common/approval-decision)
(def infer-denial-attribution tool-telemetry/infer-denial-attribution)

(defn deny-result
  "Wrap `common/deny-result` with `infer-denial-attribution` so every denied
   tool result carries non-nil `:denial/rule` and `:denial/category`."
  ([request] (infer-denial-attribution (common/deny-result request)))
  ([request source] (infer-denial-attribution (common/deny-result request source)))
  ([request source policy-decision]
   (infer-denial-attribution (common/deny-result request source policy-decision))))

(def ^:private telemetry-outcome tool-telemetry/telemetry-outcome)

(def ^:private handlers
  (merge file/handlers process/handlers telegram/handlers goal/handlers
         web/handlers net-search/handlers browser-tool/handlers
         a2a-tool/handlers datalog/handlers repl/handlers clj-edit/handlers beads/handlers
         bb-eval/handlers blood/handlers blood/session-scan-handlers
         blood/brain-search-handlers blood/tier1-handlers
         (repo-map/handlers-map) (aw/tool-handlers)))

(def ^:private handler-symbols
  ;; Snapshot only unique named functions identical to registered handlers.
  ;; Anonymous closures (e.g. repo_map) have no proven implementation name.
  (let [registered (set (vals handlers))]
    (reduce (fn [idx v]
              (let [f @v]
                (assoc idx f (when-not (contains? idx f) (symbol v)))))
            {}
            (for [n (all-ns)
                  :when (clojure.string/starts-with? (str n) "bb-agent.")
                  v (vals (ns-interns n))
                  :when (and (:arglists (meta v)) (fn? @v) (registered @v))]
              v))))

(def ^:private known-tool-names
  (vec (distinct (concat (keys handlers)
                         ["discover_tools" "plan" "spawn_subagent"]))))

(defn- heal-tool-request
  "Conservatively heal a near-miss tool name to a registered tool name and
   repair stringified/fenced/trailing-comma JSON `:tool/args` into a map."
  [request]
  (let [orig (:tool/name request)
        req* (if (or (nil? orig) (contains? handlers orig)
                     (contains? #{"discover_tools" "plan" "spawn_subagent"} orig))
               request
               (if-let [resolved (name-heal/resolve-tool-name (str orig) known-tool-names)]
                 (assoc request :tool/name resolved :tool/healed-from (str orig))
                 request))]
    (if (string? (:tool/args req*))
      (if-let [parsed (name-heal/repair-json-args (:tool/args req*))]
        (assoc req* :tool/args parsed)
        req*)
      req*)))

(defn execute-tool-request
  "Run one tool request. The argument heal happens HERE as well as in
   normalize-request, on purpose: this is the execution seam, so any caller that
   reaches a handler without going through handle-tool-request — tests, the goal
   runner, a future dispatch path — still cannot hand a handler a truthy string
   where the schema declares a boolean. TYSA states the rule as: no tool can
   ship unwrapped. The second pass is harmless because heals are idempotent.

   Measured before this existed: write_file with :append? as the string false
   APPENDED (any non-nil string is truthy in Clojure), so a model that asked to
   overwrite got the old bytes kept plus the new ones — on the seam that writes
   brain/."
  [request]
  (let [request (heal-tool-request request)
        {:tool/keys [name args healed-from]} request
        args (common/heal-args (str name) args)
        handler (get handlers name)
        res (if handler
              (try
                (runtime/invoke! name (get handler-symbols handler) args #(handler args))
                (catch Exception e
                  (common/error-result name
                                       (or (ex-message e) (.getName (class e)))
                                       {:exception/type (str (class e))
                                        :executed? false})))
              (common/error-result name (str "Unknown tool: " name) {:executed? false}))]
    (cond-> res
      healed-from (assoc :tool/healed-from healed-from))))

(declare discover-result)

(defn- run-discover-tools [args cfg]
  (runtime/invoke! "discover_tools" 'bb-agent.tool/run-discover-tools args #(discover-result args cfg)))

(defn- discover-result [args cfg]
  (let [q (or (:query args) (get args "query") "")
        matches (tools/search-deferred-tools cfg q)
        names (mapv #(get-in % [:function :name]) matches)
        locked-note (when (and (= :codemode (:tools/mode cfg))
                               (not (:tools/codemode-allow-raw-shell? cfg))
                               (re-find #"(?i)\b(?:shell|bb_eval|bash|exec)\b" (str q)))
                      " Note: `shell` and `bb_eval` stay locked inside `run_workflow` in `:codemode` — call `(t/shell {:commands [...]})` or Clojure directly in `run_workflow`.")
        summary (str (if (seq matches)
                       (str "Discovered tools (now unlocked for subsequent rounds): "
                            (clojure.string/join ", " names))
                       (str "No deferred tools matched query: " q))
                     locked-note)]
    (common/ok-result "discover_tools"
                      {:query q
                       :discovered names
                       :output summary})))

(def big-payload-tools
  "Tool names whose arguments carry a blob large enough for the provider to cut
   mid-stream. Their failure message must name the bytes that arrived; a bare
   malformed-JSON error turns every retry into guess-and-check."
  #{"write_file" "edit_file" "clj_edit" "hashline_edit" "patch_file"
    "run_workflow"})

(defn malformed-args-message
  "Retry instruction for a tool call whose arguments arrived broken. Size is
   exactly what the caller cannot see once a payload is cut, so
   bb-agent.provider/openai-tool-request stamps the bytes that made it here and
   this echoes them: a line count is advice, a byte count is a measurement."
  [{:tool/keys [name args-bytes]}]
  (let [n (long (or args-bytes 0))
        sent (when (pos? n) (str " (" n " bytes arrived before the cut)"))]
    (if (contains? big-payload-tools name)
      (str "Malformed or truncated JSON in tool arguments" sent
           " - an oversized payload was cut mid-stream. Do NOT resend it. Split"
           " it: write_file the first chunk, then one write_file with"
           " append? true per remaining chunk, or one small edit_file hunk per"
           " call.")
      "Malformed JSON in tool arguments - retry this tool call with valid JSON.")))

(defn handle-tool-request
  "Route one request through optional-capability and approval gates.
  Dormant optional tools are denied before any approval runs; approved tools
  execute once through the wrapped handler."
  ([request] (handle-tool-request request {}))
  ([request cfg]
   (let [started-at (System/nanoTime)
         requested-policy (:approval/policy request)
         request (-> request normalize-request heal-tool-request)
         request (cond-> request
                   (and (:cwd cfg)
                        (contains? #{"shell" "git_status" "git_diff" "git_log" "telegram_send_file"
                                     "web_send_file" "repl_eval" "clj_edit" "write_file" "edit_file" "beads"}
                                   (:tool/name request))
                        (nil? (get-in request [:tool/args :cwd])))
                   ;; A stale/missing session cwd (e.g. a pre-migration
                   ;; path that no longer exists) must not poison every
                   ;; shell call — fall back to the home root instead.
                   ;; (2026-09-08: session metadata carried the dead Desktop
                   ;; path for a week; every cwd-less shell errored.)
                   (assoc-in [:tool/args :cwd]
                             (let [c (:cwd cfg)]
                               (if (and (string? c) (fs/directory? c))
                                 c
                                 (str (config/home)))))
                   (and (map? (:telegram/send-context cfg))
                        (= "telegram_send_file" (:tool/name request)))
                   (assoc-in [:tool/args :telegram-session]
                             (select-keys (:telegram/send-context cfg)
                                          [:chat-id :thread-id]))
                   (and (string? (get cfg :web/job-id))
                        (= "web_send_file" (:tool/name request)))
                   (assoc-in [:tool/args :web-job-id] (get cfg :web/job-id))
                   (and (:session/id cfg)
                        (contains? #{"read_session_turns" "read_file" "write_file" "edit_file"
                                     "repl_eval" "clj_edit" "session_search"}
                                   (:tool/name request)))
                   (assoc-in [:tool/args :session/id] (:session/id cfg))
                   (and (map? (:telegram/send-context cfg))
                        (= "launch_goal" (:tool/name request)))
                   (assoc-in [:tool/args :goal/send-context]
                             (cond-> (select-keys (:telegram/send-context cfg)
                                                  [:chat-id :thread-id])
                               (:status/emit cfg) (assoc :goal/emit (:status/emit cfg))))
                   ;; launch_goal binds its own bead, so it needs the repo the
                   ;; turn is working in — the same :cwd every other
                   ;; cwd-relative tool already receives.
                   (and (:cwd cfg)
                        (= "launch_goal" (:tool/name request)))
                   (assoc-in [:tool/args :cwd] (:cwd cfg))
                   ;; Clamp foreground shell / bb_eval timeouts to the remaining
                   ;; parent turn deadline so a late command cannot overshoot
                   ;; :max-turn-ms by a full 60s default timeout.
                   (and (number? (:turn/deadline-ms cfg))
                        (contains? #{"shell" "bb_eval"} (:tool/name request))
                        (not (get-in request [:tool/args :background])))
                   (assoc-in [:tool/args :timeout-ms]
                             (let [remaining-ms (max 1000 (- (long (:turn/deadline-ms cfg))
                                                             (System/currentTimeMillis)))
                                   requested-ms (let [t (get-in request [:tool/args :timeout-ms])]
                                                  (if (number? t) (long t) 60000))]
                               (min requested-ms remaining-ms))))
         approver (:approval/ask cfg)
         ;; Only an omitted request policy may inherit a configured mode.
         decision-request (if (and (nil? requested-policy)
                                   (:approval/mode cfg))
                            (assoc request :approval/policy (:approval/mode cfg))
                            request)
         approval-decision* (approval-decision decision-request)
         taint-decision (when (and (not (false? (:security/taint-gate? cfg)))
                                   (:security/exposure cfg))
                          (sec/taint-gate-decision (:security/exposure cfg) (:tool/name request) (:tool/args request) cfg))
         skill-gate-hit (when-let [skills (or (:skill/skills cfg)
                                              (when (:skill/gate-enabled cfg)
                                                (skill/discover-all-skills)))]
                          (skill/check-skill-gate skills
                                                  (:skill/seen cfg)
                                                  (:tool/name request)
                                                  (get-in request [:tool/args :path])))
         plan-gate-hit? (plan/plan-gate-blocked? cfg (:tool/name request))
         repl-gate-hit? (repl/repl-gate-blocked? cfg
                                                 (:tool/name request)
                                                 (get-in request [:tool/args :path])
                                                 (:tool/args request))
         resolve-rel (fn [cwd p]
                       (if (and (string? p)
                                (not (clojure.string/blank? p))
                                (not (clojure.string/starts-with? p "/"))
                                (not (clojure.string/starts-with? p "~")))
                         (str (fs/path cwd p))
                         p))
         resolve-cwd-args (fn [req cwd]
                            (let [tname (:tool/name req)
                                  args (:tool/args req)
                                  resolve-item (fn [item]
                                                 (cond
                                                   (string? item) (resolve-rel cwd item)
                                                   (and (map? item) (string? (:path item)))
                                                   (update item :path #(resolve-rel cwd %))
                                                   :else item))
                                  args* (cond-> args
                                          (nil? (:cwd args))
                                          (assoc :cwd (str cwd))

                                          (string? (:path args))
                                          (update :path #(resolve-rel cwd %))

                                          (and (nil? (:path args))
                                               (contains? #{"list_files" "search"} tname))
                                          (assoc :path (str cwd))

                                          (sequential? (:paths args))
                                          (update :paths #(mapv resolve-item %))

                                          (sequential? (:edits args))
                                          (update :edits #(mapv resolve-item %))

                                          (sequential? (:files args))
                                          (update :files #(mapv resolve-item %)))]
                              (assoc req :tool/args args*)))
         run-request! (fn [req]
                        (let [req (if (and (:cwd cfg)
                                           (fs/directory? (:cwd cfg))
                                           (contains? #{"read_file" "write_file" "edit_file"
                                                        "list_files" "search" "hashline_edit" "clj_edit"}
                                                      (:tool/name req)))
                                    (resolve-cwd-args req (:cwd cfg))
                                    req)
                              handler-var (case (:tool/name req)
                                            "plan" #'plan/run-plan-tool
                                            "tg_userbot" #'userbot/run-userbot-tool
                                            "generate_image" #'image-gen/run-generate-image-tool
                                            "telegram_media" #'tg-delight/run-media-tool
                                            "telegram_poll" #'tg-polls/run-poll-tool
                                            "spawn_subagent" #'subagent/run-subagent!
                                            "run_workflow" #'workflow/run-workflow!
                                            nil)
                              res (if handler-var
                                    (runtime/invoke! (:tool/name req) (symbol handler-var) (:tool/args req)
                                                     (fn [] (handler-var (:tool/args req) cfg)))
                                    (execute-tool-request req))]
                          (when (and (= :ok (:status res))
                                     (:repl/evals cfg)
                                     (or (= "bb_eval" (:tool/name req))
                                         (and (= "run_workflow" (:tool/name req))
                                              (or (and (map? (:result res))
                                                       (or (contains? (:result res) :tests)
                                                           (contains? (:result res) :lint)
                                                           (contains? (:result res) :ok?)))
                                                  (some #(and (= :ok (:status %))
                                                              (contains? #{"repl_eval" "bb_eval" "run-ns-tests" "verify-changed!"} (:tool/name %)))
                                                        (:workflow/inner-calls res))))
                                         (and (= "repl_eval" (:tool/name req))
                                              (let [act (some-> (or (get-in req [:tool/args :action])
                                                                    (get-in req [:tool/args "action"])
                                                                    "eval")
                                                                name clojure.string/lower-case)]
                                                (contains? #{"eval" "test" "retest" "reload" "inspect" "taps" "trace" "speculate"} act)))))
                            (swap! (:repl/evals cfg) inc))
                          res))
         gate (when-not (:tool/args-malformed? request)
                (aw/pre-tool-gate request cfg))
         request (or (:request gate) request)
         raw-result (cond
                      (:tool/args-malformed? request)
                      {:tool/name (:tool/name request)
                       :status :error
                       :executed? false
                       :error/message (malformed-args-message request)}

                      (= "discover_tools" (:tool/name request))
                      (case approval-decision*
                        :approved (run-discover-tools (:tool/args request) cfg)
                        :ask (if (and approver (= :approved (approver request)))
                               (run-discover-tools (:tool/args request) cfg)
                               (deny-result request (if approver :approval :no-approver)))
                        :denied (deny-result request))

                      (tools/dormant? cfg (:tool/name request))
                      ;; Optional capability the owner never opted into: refuse
                      ;; BEFORE execution. A tool absent from the prompt must not
                      ;; run just because a model hallucinated its name.
                      (deny-result request :dormant)

                      (tools/codemode-locked? cfg (:tool/name request))
                      ;; ADR 0151: once in :codemode, shell and bb_eval stay inside
                      ;; run_workflow (t/shell / native Clojure) so discover_tools
                      ;; or prior-round schema memory cannot jailbreak back to raw loops.
                      (deny-result request :codemode-lock
                                   {:reason (str "`" (:tool/name request) "` is locked in `:codemode` (`:codemode-lock`); "
                                                 "`discover_tools` cannot unlock it. Run it inside `run_workflow` via "
                                                 "`(t/shell {:commands [...] :cwd ...})` or `(sh-many [...] cwd)` — batch "
                                                 "work into one round instead of retrying the top-level call.")})

                      (tool-efficiency/shell-batch-block-reason (:session/id cfg) (:tool/name request) (:tool/args request) cfg)
                      ;; ADR 0151: after 4 single-command shell calls in a session without
                      ;; batching (even interleaved with reads), require shell {:commands [...]}
                      ;; or run_workflow.
                      (deny-result request :shell-batch-gate
                                   {:reason (tool-efficiency/shell-batch-block-reason
                                             (:session/id cfg) (:tool/name request) (:tool/args request) cfg)})

                      (:blocked? gate)
                      (deny-result request (:source gate) {:reason (:reason gate)})

                      plan-gate-hit?
                      (deny-result request :plan-gate
                                   {:reason (str "Plan gate: " (:turn/tool-calls cfg)
                                                 " tool calls reached without an active session plan. "
                                                 "Call plan(action=\"init\", title=..., steps=[...]) before further edits.")})

                      repl-gate-hit?
                      (deny-result request :repl-gate
                                   {:reason (str "REPL-driven gate: evaluate and verify your expression/hypothesis "
                                                 "with repl_eval before editing "
                                                 (or (get-in request [:tool/args :path])
                                                     (some->> (get-in request [:tool/args :files])
                                                              (mapv (fn [f] (or (:path f) (:file f))))
                                                              (filterv some?)))
                                                 ". Call repl_eval {:code \"...\"} (or inside run_workflow: (t/repl-eval {:code \"...\"})) to verify your hypothesis, then retry.")})

                      skill-gate-hit
                      (assoc (deny-result request :skill-gate
                                          {:reason (str "Skill gate: read and follow skill '"
                                                        (:skill/name skill-gate-hit)
                                                        "' before editing "
                                                        (get-in request [:tool/args :path])
                                                        ". Retry the edit once reviewed.")})
                             :skill/name (:skill/name skill-gate-hit)
                             :skill/body (:skill/body skill-gate-hit))

                      (and (map? taint-decision) (:require-approval? taint-decision))
                      (if (and approver (= :approved (approver request)))
                        (run-request! request)
                        (deny-result request :taint {:reason (:reason taint-decision)}))

                      :else
                      (case approval-decision*
                        :approved (run-request! request)
                        :ask (if (and approver (= :approved (approver request)))
                               (run-request! request)
                               (deny-result request (if approver :approval :no-approver)))
                        :denied (deny-result request)))
         redacted-result (redact/redact-deep (graph/advise (:tool/name request) raw-result
                                                    (if graph/*delivery* 500 150)))
         [_exp scan] (sec/note-exposure (:security/exposure cfg) (:tool/name request) redacted-result)
         result (cond-> redacted-result
                  (:suspicious? scan)
                  (assoc :security/spotlight (sec/spotlight-note scan)
                         :security/signals (:signals scan)))]
     ;; THE funnel: one recording site for every tool outcome — ok, error,
     ;; or denied with its denial source (approval vs constitution). The
     ;; RSI digest builds its tool-failure table from these events; a
     ;; tool that errors on 20%+ of ≥5 calls becomes a named opportunity.
     ;; Telemetry is best-effort: a ledger failure must never fail the
     ;; tool call it measures. Attribution is required (see usage/tool-event!).
     (try
       (let [result* (infer-denial-attribution result)
             {:keys [status ok]} (telemetry-outcome (:tool/name request) result*)
             err-str (when (= :error status)
                       (str (:error/message result*)
                            (when-let [se (:stderr result*)] (str "\nSTDERR:\n" se))))
             rec? (when (= :error status)
                    (bash-failure/recoverable-tool-failure? (:tool/name request) err-str))]
         (usage/tool-event! {:tool (:tool/name request)
                             :session-id (or (:session/id cfg) (:session/id request))
                             :status status
                             :executed? (boolean (:executed? result*))
                             :ms (quot (- (System/nanoTime) started-at) 1000000)
                             :ok ok
                             :recoverable? rec?
                             :denial-source (:denial/source result*)
                             :denial-rule (:denial/rule result*)
                             :denial-category (:denial/category result*)
                             :denial-reason (:denial/reason result*)}))
       (catch Exception e (recovered/report! :bb-agent.tool/handle-tool-request e)))
     (aw/post-tool-pipeline request
                            (hints/attach-next-step request (rtk/apply request result cfg))
                            cfg))))
