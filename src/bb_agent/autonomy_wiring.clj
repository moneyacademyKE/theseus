(ns bb-agent.autonomy-wiring
  "Cohesive mediator wiring all v1.10-v1.29 autonomy & guard subsystems into the live execution loop (v1.30.0).

   Keeps tool.clj, core.clj, orchestrator.clj, subagent.clj, and daemon/lifecycle
   loosely coupled by composing modes, policy, hooks, rules, time-travel, ACI,
   anti-slop, episodic memory, context-budget, eval-harness, beads, blackboard,
   recipes, review-queue, self-heal, and certification at one clean seam."
  (:require [babashka.fs :as fs]
            [bb-agent.aci :as aci]
            [bb-agent.action-receipts :as action-receipts]
            [bb-agent.anti-slop :as anti-slop]
            [bb-agent.beads-context :as beads-ctx]
            [bb-agent.blackboard :as blackboard]
            [bb-agent.canonical-roots :as roots-ctx]
            [bb-agent.compression :as compression]
            [bb-agent.config :as config]
            [bb-agent.context-budget :as cb]
            [bb-agent.crystallizer :as crystallizer]
            [bb-agent.episodic :as episodic]
            [bb-agent.eval-harness :as eval-harness]
            [bb-agent.hooks :as hooks]
            [bb-agent.modes :as modes]
            [bb-agent.orchestrator :as orchestrator]
            [bb-agent.plan :as plan]
            [bb-agent.policy :as policy]
            [bb-agent.recipes :as recipes]
            [bb-agent.rules :as rules]
            [bb-agent.security :as security]
            [bb-agent.self-heal :as self-heal]
            [bb-agent.sensor-loop :as sensor-loop]
            [bb-agent.shell-lexer :as shell-lexer]
            [bb-agent.taste :as taste]
            [bb-agent.time-travel :as time-travel]
            [bb-agent.tool-breaker :as tool-breaker]
            [bb-agent.tool-efficiency :as tool-efficiency]
            [bb-agent.tool.beads :as beads-tool]
            [bb-agent.tool.common :as common]
            [clojure.string :as str]))

(defn- log-err [ctx ^Throwable t]
  (binding [*out* *err*]
    (println (str "[autonomy:" ctx "] " (.getMessage t)))))

(def ^:private write-tools #{"write_file" "edit_file"})
(def ^:private firewall-tools #{"shell" "web_search" "browser_read" "browser_cli" "a2a_task" "telegram_send_file" "web_send_file"})

(defn- mutating-write-call?
  [tname args]
  (or (contains? write-tools tname)
      (and (= "clj_edit" tname)
           (not (#{"list_forms" "list-forms" "read_form" "read-form"}
                 (some-> (or (:op args) (get args "op") "list_forms") name str/lower-case))))))

;; ── Pre-Tool Execution Gate ──────────────────────────────────────────────────

(defn- normalize-hook-input [args]
  (cond-> (or args {})
    (and (:cmd args) (nil? (:command args))) (assoc :command (:cmd args))))

(defn- project-hooks [cwd cfg]
  (let [loaded (hooks/load-hooks {:project-dir (or cwd (System/getProperty "user.dir"))
                                  :home-dir (str (config/home))
                                  :include-presets? (boolean (:hooks/enforce-presets? cfg))})]
    (vec (concat (:hooks/list cfg) loaded))))

(defn- live-provider? [cfg completed]
  (let [p (or (:provider completed) (:provider cfg))]
    (and (some? p) (not= :fake p))))

(defn- maybe-auto-checkpoint! [request cfg]
  (let [sid (:session/id cfg)
        cwd (:cwd cfg)
        cp-atom (:time-travel/checkpointed? cfg)]
    (when (and sid cwd (fs/directory? cwd)
               (or (live-provider? cfg nil) (:autonomy/record-in-tests? cfg))
               (not (false? (:time-travel/auto? cfg)))
               (if cp-atom (compare-and-set! cp-atom false true) true))
      (try
        (time-travel/record-checkpoint! sid cwd (str "pre-" (:tool/name request)))
        (catch Throwable t (log-err "checkpoint" t))))))

(defn pre-tool-gate
  "Enforce mode fence, secret firewall, explicit policy profile, :pre-tool-use hooks,
   direction forbid rules, and automatic pre-write shadow-git checkpoint.
   Returns {:blocked? bool :source kw :reason str :request updated-req}."
  [request cfg]
  (let [tname (str (:tool/name request))
        args (:tool/args request)
        sid (:session/id cfg)
        cwd (:cwd cfg)
        mode (or (:mode cfg) (:mode/active cfg) (when sid (modes/get-session-mode sid)) :code)
        breaker-chk (when (and (not (false? (:tool-breaker/enabled? cfg)))
                               (tool-breaker/guarded-tool? tname))
                      (tool-breaker/allow? tname
                                           (cond-> {}
                                             (:tool-breaker/now-ms cfg)
                                             (assoc :now-ms (:tool-breaker/now-ms cfg)))))
        shell-verdict (when (and (= "shell" tname)
                                 (not (false? (:shell-lexer/enabled? cfg))))
                        (shell-lexer/catastrophic-command? (str (or (:cmd args) (:command args) ""))))
        ssrf-chk (when (and (not (false? (:ssrf/enabled? cfg)))
                            (contains? #{"browser_read" "browser_cli" "a2a_task"} tname))
                   (when-let [u (or (:url args) (:endpoint args) (:target_url args))]
                     (let [allow-local? (if (contains? cfg :ssrf/allow-localhost?)
                                          (boolean (:ssrf/allow-localhost? cfg))
                                          (= "a2a_task" tname))]
                       (security/check-url-ssrf u {:allow-localhost? allow-local?}))))]
    (cond
      (and (not (:owner/veto? cfg))
           (not= :code mode)
           (not (modes/tool-allowed? mode tname)))
      {:blocked? true :source :mode-fence :request request
       :reason (str "Mode `" (name mode) "` does not permit tool `" tname "`. Switch to `:code` or read-only tools.")}

      (and breaker-chk (not (:allowed? breaker-chk)))
      {:blocked? true :source :tool-breaker :request request
       :reason (str "Tool circuit breaker OPEN for `" tname "` after " (:failures breaker-chk)
                    " consecutive failures — retry in " (long (Math/ceil (/ (double (or (:retry-in-ms breaker-chk) 0)) 1000.0))) "s.")}

      (:catastrophic? shell-verdict)
      {:blocked? true :source :shell-safety :request request
       :reason (str "Shell safety floor blocked command (" (name (or (:reason shell-verdict) :catastrophic)) ").")}

      (and (not (false? (:policy/secret-firewall? cfg)))
           (contains? firewall-tools tname)
           (:blocked? (policy/scan-secrets (pr-str args))))
      (do
        (try (policy/record-audit! {:session sid :tool tname :decision :deny :reason "secret-firewall"})
             (catch Throwable t (log-err "policy-audit" t)))
        {:blocked? true :source :secret-firewall :request request
         :reason (str "Secret Firewall blocked `" tname "` — remove raw API keys/credentials from tool arguments.")})

      (and ssrf-chk (not (:allowed? ssrf-chk)))
      (do
        (try (policy/record-audit! {:session sid :tool tname :decision :deny
                                    :reason (str "ssrf-guard:" (name (or (:reason ssrf-chk) :blocked)))})
             (catch Throwable t (log-err "ssrf-audit" t)))
        {:blocked? true :source :ssrf-guard :request request
         :reason (str "SSRF guard blocked `" tname "`: " (:detail ssrf-chk))})

      (and (or (:policy/profile cfg) (:policy/enforce? cfg))
           (= :deny (:decision (policy/evaluate-profile
                                (or (:policy/profile cfg) (policy/get-profile (or sid "default")))
                                {:workspace cwd :tool tname
                                 :path (or (:path args) (:file args))
                                 :command (or (:cmd args) (:command args))}))))
      {:blocked? true :source :policy-deny :request request
       :reason (str "Permission policy profile denied tool `" tname "`.")}

      :else
      (let [hook-res (when-not (false? (:hooks/enabled? cfg))
                       (let [hs (project-hooks cwd cfg)]
                         (when (seq hs)
                           (hooks/run-hooks! hs {:event :pre-tool-use
                                                 :tool tname
                                                 :mode mode
                                                 :session-id sid
                                                 :cwd (or cwd (System/getProperty "user.dir"))
                                                 :input (normalize-hook-input args)}))))]
        (if (and hook-res (false? (:allowed? hook-res)))
          {:blocked? true :source :hook-block :request request
           :reason (or (:reason hook-res) (str "Blocked by hook `" (:blocked-by hook-res) "`"))}
          (let [updated-args (if-let [upd (:input hook-res)]
                               (merge args upd (when (and (:command upd) (:cmd args)) {:cmd (:command upd)}))
                               args)
                req* (assoc request :tool/args updated-args)
                target-fp (or (:path updated-args) (:file updated-args))
                manifest-chk (when (and (mutating-write-call? tname updated-args) sid target-fp)
                               (plan/may-touch-check sid target-fp cwd))
                dir-bad (when (and (mutating-write-call? tname updated-args) cwd (fs/directory? cwd)
                                   (not (false? (:rules/enforce? cfg))) target-fp)
                          (let [body (str (or (:content updated-args) (:new_text updated-args) (:form updated-args) ""))
                                chk (rules/check-direction-compliance cwd (str target-fp) body)]
                            (when-not (:compliant? chk) chk)))]
            (cond
              (and manifest-chk (false? (:allowed? manifest-chk)))
              {:blocked? true :source :plan-manifest :request req* :reason (:reason manifest-chk)}
              dir-bad
              {:blocked? true :source :direction-forbid :request req*
               :reason (str "Rule `" (get-in dir-bad [:violations 0 :rule-id]) "` forbids `"
                            (get-in dir-bad [:violations 0 :pattern]) "` in " (:file dir-bad))}
              :else
              (do (when (mutating-write-call? tname updated-args) (maybe-auto-checkpoint! req* cfg))
                  {:blocked? false :request req*}))))))))

;; ── Post-Tool Compression, Anti-Slop Advisory & Hooks ────────────────────────

(def ^:private output-scrub-tools #{"shell" "repl_eval" "search" "web_search" "browser_read" "browser_cli" "a2a_task"})

(defn- scrub-output-secrets
  "Redact raw credentials from tool outputs before ACI offload and LLM ingestion."
  [tname result cfg]
  (if (or (false? (:policy/secret-firewall? cfg))
          (not (contains? output-scrub-tools tname)))
    result
    (reduce
     (fn [acc k]
       (let [v (get acc k)]
         (if (and (string? v) (not (str/blank? v)))
           (let [scan (policy/scan-secrets v)]
             (if (:blocked? scan)
               (-> acc
                   (assoc k (:redacted scan))
                   (update :security/redacted-secrets (fnil + 0) (count (:findings scan))))
               acc))
           acc)))
     result
     [:stdout :stderr :output :text :content :value])))

(defn- compress-tool-field
  "Semantically compress and optionally file-offload one oversized string field
   (`:stdout`, `:output`, or `:stderr`) on a tool result."
  [result field tname thresh max-chars cfg offload-key]
  (let [raw (get result field)]
    (if (and (string? raw) (> (count raw) thresh))
      (let [comp (aci/compress-tool-output raw {:max-chars max-chars})
            offload-tag (if (= :stderr field) (str tname "-stderr") tname)
            offload-path (when (or (live-provider? cfg nil) (:autonomy/record-in-tests? cfg))
                           (try (aci/offload-output! (:session/id cfg) offload-tag raw)
                                (catch Throwable t (log-err "aci-offload" t) nil)))
            out-str (if offload-path
                      (str (:output comp)
                           "\n[Full output saved: " offload-path " (" (count raw) " chars) — use read_file to inspect omitted middle]")
                      (:output comp))]
        (cond-> (assoc result field out-str
                       :aci/compressed? true
                       :aci/ratio (or (:aci/ratio result) (:ratio comp)))
          offload-path (assoc offload-key offload-path)
          (and offload-path (nil? (:aci/offload-path result))) (assoc :aci/offload-path offload-path)))
      result)))

(defn- sanitize-shell-output
  "Unconditionally strip ANSI CSI/OSC escapes and C0 control bytes from shell
   stdout/stderr regardless of output length (ADR 0084)."
  [tname result]
  (if-not (= "shell" tname)
    result
    (reduce (fn [acc k]
              (let [v (get acc k)]
                (if (string? v)
                  (assoc acc k (aci/strip-ansi v))
                  acc)))
            result
            [:stdout :stderr])))

(defn post-tool-pipeline
  "Apply shell ANSI/OSC sanitization, secret scrubbing, exit-code diagnosis,
   status-agnostic ACI semantic compression & file spillover on verbose outputs
   (stdout/stderr/output), post-write anti-slop advisories, and :post-tool-use hooks."
  [request result cfg]
  (let [tname (str (:tool/name request))
        args (:tool/args request)
        result (scrub-output-secrets tname (sanitize-shell-output tname result) cfg)
        hint (when (and (= "shell" tname)
                        (integer? (:exit/code result))
                        (not (zero? (:exit/code result))))
               (aci/diagnose-exit (:exit/code result)
                                  (str (or (:stderr result) "") "\n" (or (:stdout result) ""))))
        result (cond-> result hint (assoc :aci/exit-hint hint))
        thresh (long (or (:aci/threshold cfg) 4000))
        max-chars (long (or (:aci/max-chars cfg) 3200))
        res* (if (and (contains? #{:ok :error} (:status result))
                      (contains? #{"shell" "search" "repo_map"} tname))
               (-> result
                   (compress-tool-field :stdout tname thresh max-chars cfg :aci/offload-path)
                   (compress-tool-field :output tname thresh max-chars cfg :aci/offload-path)
                   (compress-tool-field :stderr tname thresh max-chars cfg :aci/stderr-offload-path))
               result)
        res* (if (and (= :ok (:status res*))
                      (contains? security/external-source-tools tname))
               (let [k (some #(when (string? (get res* %)) %) [:output :text :content :stdout])]
                 (if k
                   (let [san (security/sanitize-untrusted-text (get res* k) {:tool tname :wrap? true})]
                     (cond-> (assoc res* k (:text san))
                       (pos? (long (:stripped-count san))) (assoc :security/stripped-chars (:stripped-count san))
                       (seq (:signals san)) (assoc :security/signals (:signals san))))
                   res*))
               res*)
        res** (if (and (= :ok (:status res*))
                       (mutating-write-call? tname args)
                       (or (:path args) (:file args)))
                (let [fp (str (or (:path args) (:file args)))
                      body (str (or (:content args) (:new_text args) (:form args) ""))
                      hits (when-not (str/blank? body) (anti-slop/detect-file-slop fp body))
                      sensor (when-not (false? (:sensor/enabled? cfg))
                               (try (sensor-loop/after-edit! fp {:cwd (:cwd cfg)
                                                                 :run-kondo? (not (false? (:sensor/kondo? cfg)))})
                                    (catch Throwable t (log-err "sensor-loop" t) nil)))]
                  (cond-> res*
                    (seq hits) (assoc :anti-slop/warnings (vec (take 5 hits)))
                    sensor (assoc :sensor/report sensor)))
                res*)
        eff-hint (tool-efficiency/record-and-advise! (:session/id cfg) tname args res**)
        cryst (try
                (crystallizer/observe-outcome!
                 {:session-id (:session/id cfg)
                  :tool tname :args args :ok? (= :ok (:status res**))
                  :error (when (not= :ok (:status res**))
                           (or (:error/message res**) (:stderr res**) (:output res**)))
                  :persist? (boolean (or (live-provider? cfg nil) (:autonomy/record-in-tests? cfg)))})
                (catch Throwable t (log-err "crystallizer" t) nil))
        res** (cond-> res**
                eff-hint (assoc :efficiency/hint eff-hint)
                (:hint cryst) (assoc :crystallizer/recovery-hint (:hint cryst)))]
    (when-not (false? (:hooks/enabled? cfg))
      (try
        (let [hs (project-hooks (:cwd cfg) cfg)]
          (when (seq hs)
            (hooks/run-hooks! hs {:event :post-tool-use :tool tname
                                  :session-id (:session/id cfg)
                                  :cwd (or (:cwd cfg) (System/getProperty "user.dir"))
                                  :input {:status (name (or (:status res**) :unknown))}})))
        (catch Throwable t (log-err "post-hook" t))))
    (when (and (not (false? (:tool-breaker/enabled? cfg)))
               (tool-breaker/guarded-tool? tname))
      (try
        (tool-breaker/record-outcome! tname (= :ok (:status res**))
                                      (cond-> {}
                                        (:tool-breaker/now-ms cfg)
                                        (assoc :now-ms (:tool-breaker/now-ms cfg))))
        (catch Throwable t (log-err "tool-breaker" t))))
    (when (or (live-provider? cfg nil) (:autonomy/record-in-tests? cfg))
      (try
        (action-receipts/append-receipt!
         (cond-> {:session/id (:session/id cfg)
                  :tool tname
                  :kind (if (= :ok (:status res**)) :ok :error)
                  :ok? (= :ok (:status res**))
                  :ms (long (or (:ms res**) 0))}
           (not= :ok (:status res**))
           (assoc :error (or (:error/message res**) (:stderr res**) (:output res**)))))
        (catch Throwable t (log-err "action-receipt" t))))
    res**))

;; ── Native Autonomy Tools for LLM Dispatch ───────────────────────────────────

(defn- handle-blackboard-tool [args]
  (let [act (str (or (:action args) "status"))
        owner (str (or (:owner args) "agent"))]
    (case act
      "put" (let [r (blackboard/cas-put! (:key args) (:value args) (long (or (:expected_version args) 0)) owner)]
              (if (:ok? r)
                (common/ok-result "blackboard_ops" {:entry r :output (str "CAS v" (:version r))})
                (common/error-result "blackboard_ops" (str "CAS conflict: " (:error r)) r)))
      "lease" (let [r (blackboard/acquire-lease! (:resource args) owner {:mode (keyword (or (:mode args) "exclusive"))})]
                (if (:ok? r)
                  (common/ok-result "blackboard_ops" {:lease r :output (str "Leased " (:resource args))})
                  (common/error-result "blackboard_ops" "Lease conflict" r)))
      "release" (let [r (blackboard/release-lease! (:resource args) owner)]
                  (common/ok-result "blackboard_ops" {:released r :output "Released"}))
      "status" (common/ok-result "blackboard_ops" {:output (blackboard/format-blackboard-status)})
      (common/error-result "blackboard_ops" (str "Unknown blackboard action: " act) {}))))

(defn- handle-recipe-tool [args]
  (let [ws (or (:cwd args) (System/getProperty "user.dir"))
        all (recipes/discover-recipes ws (str (config/home)))
        act (str (or (:action args) "list"))]
    (if (= "list" act)
      (common/ok-result "run_recipe" {:recipes (mapv :id all) :output (recipes/format-recipes-report ws (str (config/home)))})
      (if-let [rec (first (filter #(= (str (:id args)) (str (:id %))) all))]
        (let [res (if (= "run" act)
                    (recipes/run-recipe! rec (or (:params args) {}) {:cwd ws :save? true})
                    (recipes/plan-recipe rec (or (:params args) {})))]
          (if (:ok? res)
            (common/ok-result "run_recipe" {:recipe res :output (str act " ok (" (count (:steps res)) " steps)")})
            (common/error-result "run_recipe" (str "Recipe " act " failed") res)))
        (common/error-result "run_recipe" (str "Unknown recipe: " (:id args)) {})))))

(defn- handle-episodic-tool [args]
  (let [act (str (or (:action args) "recall"))]
    (case act
      "remember" (let [m (episodic/remember! (str (:text args)) {:tier (keyword (or (:tier args) "working"))
                                                                 :pinned? (boolean (:pinned args))})]
                   (common/ok-result "episodic_memory" {:memory m :output (str "Remembered " (:id m))}))
      "recall" (let [hits (episodic/recall (str (or (:query args) "")) {:limit (long (or (:limit args) 6))})]
                 (common/ok-result "episodic_memory" {:memories hits :output (str (count hits) " memory hit(s)")}))
      "forget" (let [r (episodic/forget! (str (:id args)) {})]
                 (common/ok-result "episodic_memory" {:result r :output (str "Deleted=" (:deleted? r))}))
      (common/error-result "episodic_memory" (str "Unknown episodic action: " act) {}))))

(defn tool-handlers
  "Return handler map for native autonomy tools."
  []
  {"beads_task" beads-tool/legacy-tool
   "blackboard_ops" handle-blackboard-tool
   "run_recipe" handle-recipe-tool
   "episodic_memory" handle-episodic-tool
   "taste_profile" taste/handle-tool})

;; ── Turn Context Enrichment, Completion & Daemon Boot Helpers ────────────────

(defn compute-turn-telemetry
  "Compute 7-slot Context Budget accounting, cache-buster check, and rot health."
  [slots {:keys [window-tokens turns]}]
  (let [acct (cb/account-slots slots (cond-> {} window-tokens (assoc :window-tokens window-tokens)))
        cache-chk (cb/detect-cache-busters slots)
        rot (cb/rot-health-score (cond-> {:total-tokens (:total-tokens acct)
                                          :window-tokens (:window-tokens acct)}
                                   turns (assoc :turns turns)))]
    {:account acct :cache cache-chk :rot rot}))

(defn enrich-turn-context
  "Apply mode tool filtering, compile rules + episodic context, compute 7-slot
   telemetry (unless `:skip-telemetry? true`), and run :session-start hooks."
  ([cfg prompt active-tools] (enrich-turn-context cfg prompt active-tools {}))
  ([cfg prompt active-tools {:keys [skip-telemetry?]}]
   (let [sid (:session/id cfg)
         cwd (:cwd cfg)
         mode (or (:mode cfg) (:mode/active cfg) (when sid (modes/get-session-mode sid)) :code)
         mode-addendum (:overlay (modes/resolve-mode mode))
         filtered-tools (modes/filter-tools-for-mode mode active-tools)
         rules-bundle (when (and cwd (fs/directory? cwd))
                        (rules/compile-rules-for-files cwd [] {:max-tokens 1200}))
         ep-raw (when-not (:session/shared? cfg)
                  (try (episodic/pack-context prompt {:budget-chars 2400})
                       (catch Throwable t (log-err "episodic-pack" t) nil)))
         ep-text (let [t (some-> (cond (map? ep-raw) (:text ep-raw) (string? ep-raw) ep-raw) str/trim)]
                   (when (and t (not (str/blank? t)) (not= "[Episodic Memory]" t)) t))
         taste-block (when-not (:session/shared? cfg)
                       (try (taste/pack-context prompt {:budget-chars 900})
                            (catch Throwable t (log-err "taste-pack" t) nil)))
         roots-block (roots-ctx/roots-block cwd)
         beads-block (beads-ctx/task-plane-block cwd)
         parts (cond-> []
                 roots-block (conj roots-block)
                 beads-block (conj beads-block)
                 (not= :code mode) (conj mode-addendum)
                 (and rules-bundle (not (str/blank? (:text rules-bundle)))) (conj (:text rules-bundle))
                 taste-block (conj taste-block)
                 ep-text (conj (str "## Episodic Recall\n" ep-text)))
         extra-system (when (seq parts) (str/join "\n\n" parts))
         rules-text (str (or (:text rules-bundle) ""))
         win (or (:context/window-tokens cfg)
                 (when (:model cfg) (compression/model-context-tokens (:model cfg))))
         telemetry (when-not skip-telemetry?
                     (compute-turn-telemetry
                      {:system (str (or extra-system "")) :rules rules-text :tools filtered-tools
                       :repo-map "" :memory (str (or ep-text "")) :history (str (or prompt "")) :scratchpad ""}
                      {:window-tokens win}))]
     (when-not (false? (:hooks/enabled? cfg))
       (try
         (when-let [hs (seq (project-hooks cwd cfg))]
           (hooks/run-hooks! hs {:event :session-start :session-id sid :mode mode
                                 :cwd (or cwd (System/getProperty "user.dir")) :input {:prompt prompt}}))
         (catch Throwable t (log-err "session-start-hook" t))))
     {:mode mode :tools filtered-tools :extra-system extra-system :rules-text rules-text
      :episodic-text ep-text :checkpointed-atom (atom false) :telemetry telemetry})))

(defn on-turn-finished!
  "Persist scrubbed .traj.edn trajectory, distill durable episodic memories, and fire :stop hooks."
  [cfg prompt completed]
  (let [sid (:session/id cfg)
        cwd (:cwd cfg)
        record? (or (live-provider? cfg completed)
                    (:autonomy/record-in-tests? cfg))]
    (when-not (false? (:hooks/enabled? cfg))
      (try
        (let [hs (project-hooks cwd cfg)]
          (when (seq hs)
            (hooks/run-hooks! hs {:event :stop :session-id sid
                                  :cwd (or cwd (System/getProperty "user.dir"))
                                  :input {:ok? (boolean (:turn/ok completed true))}})))
        (catch Throwable t (log-err "stop-hook" t))))
    (when record?
      (try
        (let [t0 (eval-harness/new-trajectory (str (or sid "turn") "-" (System/currentTimeMillis))
                                              {:model (:model cfg) :mode (:mode cfg)})
              t1 (reduce (fn [tr res]
                           (eval-harness/record-step!
                            tr {:tool (:tool/name res) :output (or (:stdout res) (:output res) (:error/message res) "")
                                :error? (not= :ok (:status res))}))
                         t0
                         (:tool/results completed))
              fin (eval-harness/finalize-trajectory! t1 {:status (if (:turn/ok completed true) :ok :failed)
                                                         :summary (:assistant/final completed)})]
          (eval-harness/save-trajectory! fin))
        (catch Throwable t (log-err "eval-traj" t)))
      (try
        (when-not (:session/shared? cfg)
          (doseq [fact (episodic/distill-turn completed)]
            (episodic/remember! fact {:session-id sid :source :distill}))
          (taste/distill-turn! {:user/input prompt}))
        (catch Throwable t (log-err "episodic-distill" t))))
    (let [unbacked (try
                     (action-receipts/unbacked-claims (:assistant/final completed)
                                                       (:tool/results completed))
                     (catch Throwable t (log-err "unbacked-claims" t) []))]
      (when (seq unbacked)
        (log-err "unbacked-claims" (ex-info (str "Unbacked claim kinds in reply: " (pr-str unbacked)) {})))
      {:unbacked-claims unbacked})))

(defn boot-self-heal!
  "Safe startup auto-repair for corrupt EDN schemas, expired leases, and stale locks."
  []
  (try
    (let [res (self-heal/heal! {:apply? true :boot? true})]
      (println (str "boot self-heal: " (self-heal/format-heal-report res)))
      res)
    (catch Throwable t
      (log-err "boot-self-heal" t)
      nil)))

(defn recover-orchestrators-async!
  "Resume interrupted orchestrator runs asynchronously on daemon boot."
  [on-complete]
  (try
    (when-let [interrupted (seq (orchestrator/recoverable-runs))]
      (println (str "boot orchestrator auto-resume: queuing " (count interrupted) " run(s)"))
      (doseq [r interrupted]
        (future
          (try
            (let [res (orchestrator/resume! (:run-id r) {})]
              (when (fn? on-complete) (on-complete res)))
            (catch Throwable t (log-err "orch-boot-resume" t))))))
    (catch Throwable t
      (log-err "orch-recover" t))))
