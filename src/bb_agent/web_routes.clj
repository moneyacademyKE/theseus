(ns bb-agent.web-routes
  "The deck's management HTTP routes, split out of web.clj (2026-11-10):
  one namespace per concern, the app dispatches here.

  - artifact: authenticated download of web_send_file deliveries
  - goal-detail / goal-control: the Telegram /goal verbs over HTTP
  - schedules: browser CRUD over the same schedule registry the
    scheduler daemon reads (parity row 20)
  - account: logout, password rotation, the optional read-only
    password (parity rows 18-19). Write routes demand the owner role."
  (:require [bb-agent.beads :as beads]
            [bb-agent.blackboard :as blackboard]
            [bb-agent.brain :as brain]
            [bb-agent.compression :as compression]
            [bb-agent.config :as config]
            [bb-agent.context-budget :as cb]
            [bb-agent.cost-guard :as cost-guard]
            [bb-agent.cron :as cron]
            [bb-agent.doctor :as doctor]
            [bb-agent.episodic :as episodic]
            [bb-agent.eval-harness :as eval-harness]
            [bb-agent.goal-bridge :as goal-bridge]
            [bb-agent.goal.control :as goal-control]
            [bb-agent.goal.registry :as goal-registry]
            [bb-agent.hooks :as hooks]
            [bb-agent.modes :as modes]
            [bb-agent.orchestrator :as orchestrator]
            [bb-agent.outbox :as outbox]
            [bb-agent.policy :as policy]
            [bb-agent.recipes :as recipes]
            [bb-agent.review-queue :as review-queue]
            [bb-agent.rules :as rules]
            [bb-agent.tool-breaker :as tool-breaker]
            [bb-agent.schedule :as schedule]
            [bb-agent.self-heal :as self-heal]
            [bb-agent.session :as session]
            [bb-agent.time-travel :as time-travel]
            [bb-agent.tools :as tools]
            [bb-agent.web-artifacts :as artifacts]
            [bb-agent.web-auth :as auth]
            [bb-agent.web-data :as data]
            [bb-agent.web-http :as http]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [babashka.fs :as fs]))

(defn- safe-disposition-name [s]
  (str/replace (or (some-> s str) "artifact") #"[\r\n\"\\]" "_"))

(defn handle-artifact
  "GET /api/artifact/<id> — serve one registered artifact's bytes.
  Auth accepts Bearer OR ?token= (a browser download link cannot set
  headers — the EventSource precedent, this route only). Serve-time
  revalidation: the file must still exist and still resolve under the
  delivery roots."
  [req id]
  (let [token (or (http/bearer req)
                  (some-> (http/query-params req) :token not-empty))]
    (if-not (auth/session-live? token)
      (http/json-res 401 {:error "unauthorized"})
      (if-let [art (artifacts/lookup id)]
        (try
          (let [bytes (java.nio.file.Files/readAllBytes
                       (java.nio.file.Paths/get (:path art)
                                                (into-array String [])))]
            {:status 200
             :headers {"Content-Type" (artifacts/content-type (:name art))
                       "Content-Length" (str (alength bytes))
                       "Content-Disposition"
                       (str "attachment; filename=\"" (safe-disposition-name (:name art)) "\"")
                       "Cache-Control" "no-store"
                       "Content-Security-Policy" "default-src 'none'; sandbox"
                       "X-Frame-Options" "DENY"
                       "Referrer-Policy" "no-referrer"
                       "X-Content-Type-Options" "nosniff"}
             :body bytes})
          (catch Exception _
            (http/json-res 404 {:error "artifact-vanished"})))
        (http/json-res 404 {:error "no such artifact"})))))

(defn handle-goal-detail
  "GET /api/goal-detail?id=<slug> — one workspace's operator view."
  [req]
  (let [slug (get (http/query-params req) :id)]
    (cond
      (str/blank? (str (or slug "")))
      (http/json-res 400 {:error "missing-id"})

      (not (data/valid-goal-slug? slug))
      (http/json-res 400 {:error "invalid-id"})

      :else
      (http/guarded req (fn []
                          (or (data/goal-detail slug)
                              (throw (ex-info "no such goal" {:status 404}))))))))

(defn- goal-workdir
  "The goal's RUN workdir from its workspace config.edn — where control
  files land and where the runner looks for them."
  [slug]
  (when (data/valid-goal-slug? slug)
    (let [goals-root (fs/path (config/home) "goals")
          ws (fs/path goals-root (str slug))]
      (when (and (fs/directory? goals-root) (fs/directory? ws))
        (let [canon-root (fs/canonicalize goals-root)
              canon-ws (fs/canonicalize ws)]
          (when (and (fs/starts-with? canon-ws canon-root)
                     (not= canon-ws canon-root))
            (let [cfg (try (edn/read-string (slurp (str (fs/path canon-ws "config.edn"))))
                           (catch Exception _ nil))]
              (or (when (map? cfg) (:workdir cfg)) (str canon-ws)))))))))

(defn- goal-registry-entry
  "The goal's registry run entry (pid, owning chat/topic), if any."
  [slug]
  (some (fn [[_ r]] (when (= (str slug) (str (:name r))) r))
        (goal-registry/read-runs)))

(defn handle-goal-control
  "POST /api/goal-control {id, action} — the Telegram /goal verbs over
  HTTP. pause/stop write the same control files `bb goal pause` writes
  (goal.control, into the goal's run workdir); resume/cancel route
  through the goal bridge with the goal's own registered chat/topic."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [payload (http/parse-json-body req)]
       (when-not payload
         (throw (ex-info "invalid-json" {:status 400})))
       (let [slug (str (:id payload))
             action (keyword (str (:action payload)))]
         (when (str/blank? slug)
           (throw (ex-info "missing id" {:status 400})))
         (when-not (data/valid-goal-slug? slug)
           (throw (ex-info "invalid id" {:status 400})))
         (case action
           (:pause :stop)
           (if-let [workdir (goal-workdir slug)]
             (let [result (goal-control/apply-command!
                           {:workdir workdir} action)]
               (assoc result :goal slug))
             (throw (ex-info "no such goal" {:status 404})))
           (:resume :cancel)
           (let [entry (goal-registry-entry slug)]
             (case action
               :resume (goal-bridge/resume!
                        slug
                        (or (:chat-id entry) (get-in (config/load-config) [:web :goal-chat-id]))
                        (or (:thread-id entry) (get-in (config/load-config) [:web :goal-thread-id]))
                        (fn [& _]))
               :cancel (if entry
                         (goal-bridge/cancel! (:chat-id entry)
                                              (:thread-id entry))
                         (str "No registered run for `" slug
                              "` — it is not running."))))
           (throw (ex-info (str "unknown action: " (:action payload))
                           {:status 400}))))))))

;; ---------- account: logout, rotation, the read-only role ----------

(defn handle-logout
  "POST /api/logout — revoke THIS session. Any role may log itself out."
  [req]
  (http/guarded req (fn []
                      (auth/logout! (http/bearer req))
                      {:logged-out true})))

(defn handle-rotate-password
  "POST /api/password {current, new} — owner-only. Kills every session,
  returns a fresh owner token so the rotating browser stays logged in."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [payload (http/parse-json-body req)]
       (when-not payload
         (throw (ex-info "invalid-json" {:status 400})))
       (auth/rotate-password!
        {:current (:current payload)
         :new (:new payload)})))))

(defn handle-ro-password
  "POST /api/ro-password {password} — owner-only, defines the read-only
  password. DELETE /api/ro-password removes it. Blank password = clear."
  [req clear?]
  (http/guarded-owner
   req
   (fn []
     (if clear?
       (do (auth/set-ro-password! nil)
           {:ro-password "cleared"})
       (let [payload (http/parse-json-body req)]
         (when-not payload
           (throw (ex-info "invalid-json" {:status 400})))
         (auth/set-ro-password! (str (:password payload)))
         (if (str/blank? (str (:password payload)))
           {:ro-password "cleared"}
           {:ro-password "set"}))))))

;; ---------- schedules: browser CRUD over the shared registry ----------

(defn- valid-cron?
  "5 fields that match at least one minute in the coming year. The same
  matcher the scheduler daemon will evaluate — validation can never
  disagree with execution."
  [expr]
  (boolean (when (string? expr)
             (some? (try (cron/next-match expr (java.time.ZonedDateTime/now))
                         (catch Exception _ nil))))))

(defn handle-schedule-create
  "POST /api/schedule {id, prompt, cron} — owner-only. Same
  add-schedule! the CLI/Telegram lanes use; the daemon sees it on its
  next read."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [payload (http/parse-json-body req)]
       (when-not payload
         (throw (ex-info "invalid-json" {:status 400})))
       (let [id (str/trim (str (or (:id payload) "")))
             prompt (str/trim (str (or (:prompt payload) "")))
             cron-expr (some-> (:cron payload) str str/trim)]
         (cond
           (not (re-matches #"[A-Za-z0-9_-]{1,64}" id))
           (throw (ex-info "id must be 1-64 chars of [A-Za-z0-9_-]"
                           {:status 400}))
           (str/blank? prompt)
           (throw (ex-info "prompt must not be empty"
                           {:status 400}))
           (and cron-expr (not (valid-cron? cron-expr)))
           (throw (ex-info "cron must be a 5-field expression"
                           {:status 400}))
           :else
           (schedule/add-schedule! id prompt cron-expr)))))))

(defn handle-schedule-delete
  "DELETE /api/schedule/<id> — owner-only."
  [req id]
  (http/guarded-owner req (fn []
                            (schedule/remove-schedule! (str id))
                            {:deleted (str id)})))

(defn handle-orchestrator-list
  "GET /api/orchestrator — list autonomous orchestrator runs (newest first)."
  [req]
  (http/guarded req (fn [] {:runs (orchestrator/list-runs)})))

(defn handle-orchestrator-run
  "POST /api/orchestrator/run {goal, release?} — owner-only detached launch."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [payload (http/parse-json-body req)
           goal (str/trim (str (or (:goal payload) "")))]
       (when (str/blank? goal)
         (throw (ex-info "goal must not be empty" {:status 400})))
       (let [{:keys [run-id]} (orchestrator/launch-async!
                               goal
                               {:release? (boolean (:release payload))})]
         {:launched true :run-id run-id :goal goal})))))

(defn handle-orchestrator-resume
  "POST /api/orchestrator/resume {run_id} — owner-only detached resume."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [payload (http/parse-json-body req)
           rid (str/trim (str (or (:run_id payload) (:run-id payload) "")))]
       (when (str/blank? rid)
         (throw (ex-info "run_id required" {:status 400})))
       (when-not (orchestrator/load-state rid)
         (throw (ex-info "unknown orchestrator run" {:status 404})))
       (future (try (orchestrator/resume! rid {}) (catch Throwable _ nil)))
       {:resumed true :run-id rid}))))

(defn handle-orchestrator-stop
  "POST /api/orchestrator/stop {run_id} — owner-only cooperative cancel."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [payload (http/parse-json-body req)
           rid (str/trim (str (or (:run_id payload) (:run-id payload) "")))]
       (when (str/blank? rid)
         (throw (ex-info "run_id required" {:status 400})))
       (if (orchestrator/request-stop! rid)
         {:stopping true :run-id rid}
         (throw (ex-info "unknown orchestrator run" {:status 404})))))))

(defn handle-health
  "GET /api/health — live local runtime health snapshot (authenticated)."
  [req]
  (http/guarded req (fn [] (doctor/runtime-health))))

(defn handle-outbox-replay
  "POST /api/outbox/replay — owner-only atomic replay of dead-lettered messages."
  [req]
  (http/guarded-owner req (fn [] (outbox/replay-dead! {}))))

(defn handle-beads-list
  "GET /api/beads — list git-native beads DAG + ready queue."
  [req]
  (http/guarded req (fn []
                      (let [ws (config/home)]
                        {:beads (beads/list-beads ws)
                         :ready (mapv :id (beads/ready-queue ws))}))))

(defn handle-beads-action
  "POST /api/beads {action: add|done|claim, ...} — owner-only bead mutations."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [p (http/parse-json-body req)
           ws (config/home)
           act (str (:action p))]
       (case act
         "add" (beads/add-bead! ws {:title (or (:title p) "Untitled")
                                    :priority (keyword (or (:priority p) "p2"))})
         "done" (beads/close-bead! ws (:id p) (:witness p))
         (throw (ex-info "invalid bead action" {:status 400})))))))

(defn handle-modes-list
  "GET /api/modes?session=... — list all modes + session active mode."
  [req]
  (http/guarded req (fn []
                      (let [sid (or (not-empty (str (get (http/query-params req) :session ""))) "web")]
                        {:active (modes/get-session-mode sid)
                         :modes (modes/all-modes)}))))

(defn handle-mode-set
  "POST /api/mode {session, mode} — owner-only mode switcher."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [p (http/parse-json-body req)
           sid (or (not-empty (str (or (:session p) ""))) "web")
           m (keyword (str/lower-case (str (or (:mode p) "code"))))]
       (when-not (contains? (modes/all-modes) m)
         (throw (ex-info "unknown mode" {:status 400})))
       (let [spec (modes/set-session-mode! sid m)]
         {:session sid :mode (:id spec) :label (:label spec)})))))

(defn handle-checkpoints-list
  "GET /api/checkpoints?session=... — list session time-travel checkpoints."
  [req]
  (http/guarded req (fn []
                      (let [sid (or (not-empty (str (get (http/query-params req) :session ""))) "web")]
                        {:session sid
                         :checkpoints (time-travel/list-checkpoints sid)}))))

(defn handle-checkpoints-restore
  "POST /api/checkpoints/restore {session, step_id, file?} — owner-only restore."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [p (http/parse-json-body req)
           sid (or (not-empty (str (or (:session p) ""))) "web")
           step-id (or (:step_id p) (:step-id p))
           ws (or (:cwd (config/load-config)) (System/getProperty "user.dir"))]
       (if-let [rel (:file p)]
         (time-travel/restore-file! sid ws step-id rel)
         (time-travel/restore-step! sid ws step-id))))))

(defn handle-episodic-list
  "GET /api/episodic?q=... — recall tiered episodic memories + stats."
  [req]
  (http/guarded req (fn []
                      (let [q (str (get (http/query-params req) :q ""))]
                        {:stats (episodic/stats)
                         :memories (episodic/recall q {:limit 16 :touch? false})}))))

(defn handle-episodic-mutate
  "POST /api/episodic {action: remember|forget, text, tier?, id?} — owner-only."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [p (http/parse-json-body req)]
       (case (str (or (:action p) "remember"))
         "remember" (episodic/remember! (:text p) {:tier (keyword (or (:tier p) "working"))
                                                   :pinned? (boolean (:pinned p))})
         "forget" (episodic/forget! (:id p) {:force? (boolean (:force p))})
         (throw (ex-info "invalid episodic action" {:status 400})))))))

(defn handle-hooks-list
  "GET /api/hooks — list active lifecycle hooks for workspace."
  [req]
  (http/guarded req (fn []
                      (let [ws (or (:cwd (config/load-config)) (System/getProperty "user.dir"))]
                        {:hooks (hooks/load-hooks {:project-dir ws})}))))

(defn handle-hooks-action
  "POST /api/hooks {action: explain|toggle, ...} — dry-run explain or owner toggle."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [p (http/parse-json-body req)
           ws (or (:cwd (config/load-config)) (System/getProperty "user.dir"))]
       (case (str (or (:action p) "explain"))
         "explain" (hooks/explain-hooks {:event (keyword (or (:event p) "pre-tool-use"))
                                         :tool (:tool p)
                                         :mode (some-> (:mode p) keyword)
                                         :input (or (:input p) {})}
                                        {:project-dir ws})
         "toggle" (hooks/toggle-hook! ws (str (:id p)) (boolean (:enabled p)))
         (throw (ex-info "invalid hooks action" {:status 400})))))))

(defn handle-policy-get
  "GET /api/policy?session=... — inspect sandbox profile, profiles catalog, and recent audit."
  [req]
  (http/guarded req (fn []
                      (let [sid (or (not-empty (str (get (http/query-params req) :session ""))) "web")]
                        {:session sid
                         :profile (policy/get-profile sid)
                         :profiles (mapv #(select-keys % [:id :label :require-jail?])
                                         (vals policy/sandbox-profiles))
                         :audit (policy/read-audit 10)}))))

(defn handle-policy-action
  "POST /api/policy {action: set-profile|evaluate|scan-secrets, ...} — owner-only."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [p (http/parse-json-body req)
           sid (or (not-empty (str (or (:session p) ""))) "web")
           ws (or (:cwd (config/load-config)) (System/getProperty "user.dir"))]
       (case (str (or (:action p) "set-profile"))
         "set-profile" (policy/set-profile! sid (:profile p))
         "evaluate" (policy/evaluate-profile (policy/get-profile sid)
                                             {:workspace ws
                                              :tool (:tool p)
                                              :path (:path p)
                                              :command (:command p)
                                              :domain (:domain p)})
         "scan-secrets" (policy/scan-secrets (str (:text p)))
         (throw (ex-info "invalid policy action" {:status 400})))))))

(defn handle-rules-list
  "GET /api/rules?files=a,b — list discovered and file-matched repo rules."
  [req]
  (http/guarded req (fn []
                      (let [ws (or (:cwd (config/load-config)) (System/getProperty "user.dir"))
                            raw-files (str (or (get (http/query-params req) :files) ""))
                            files (if (str/blank? raw-files) [] (str/split raw-files #","))
                            all (rules/discover-rules ws files)]
                        {:count (count all)
                         :rules (mapv #(select-keys % [:id :description :globs :always-apply? :priority :forbid :source])
                                      all)}))))

(defn handle-context-budget
  "GET /api/context-budget — 7-slot context breakdown, prompt-cache stability & rot health
   computed from live config, real active tool schemas, brain context, model window,
   and optional ?session=<id> history (ADR 0112)."
  [req]
  (http/guarded
   req
   (fn []
     (let [cfg (config/load-config)
           ws (or (:cwd cfg) (System/getProperty "user.dir"))
           q-sid (not-empty (str/trim (str (get (http/query-params req) :session ""))))
           compiled-rules (rules/compile-rules-for-files ws [] {:max-tokens 2000})
           mem-hits (episodic/recall "" {:limit 8 :touch? false})
           brain-ctx (brain/load-brain-context)
           active-tools (tools/active-definitions cfg)
           turns (when q-sid (session/load-turns q-sid))
           hist-payload (when (seq turns)
                          (mapv #(select-keys % [:user/input :assistant/final]) (take-last 12 turns)))
           win (or (:context/window-tokens cfg)
                   (compression/model-context-tokens (:model cfg)))
           slots {:system (str (or brain-ctx ""))
                  :rules (:text compiled-rules)
                  :tools active-tools
                  :repo-map (str "rules=" (count (:included compiled-rules)))
                  :memory (str/join "\n" (map :text mem-hits))
                  :history (or hist-payload "")
                  :scratchpad ""}
           acct (cb/account-slots slots {:window-tokens win})
           busters (cb/detect-cache-busters slots)
           rot (cb/rot-health-score (cond-> {:total-tokens (:total-tokens acct)
                                             :window-tokens (:window-tokens acct)}
                                      (seq turns) (assoc :turns (count turns))))
           fp (cb/prefix-fingerprint slots)
           econ (cb/estimate-turn-cost acct {:warm? true})]
       {:account acct
        :cache (assoc busters :fingerprint (:fingerprint fp))
        :rot rot
        :economics econ}))))

(defn handle-eval-status
  "GET /api/eval — list saved offline eval runs or builtin smoke summary."
  [req]
  (http/guarded req (fn []
                      (let [runs (eval-harness/list-eval-runs)]
                        {:runs runs
                         :count (count runs)}))))

(defn handle-reviews-list
  "GET /api/reviews?status=... — list async multi-lens review packets & queue stats."
  [req]
  (http/guarded req (fn []
                      (let [st (not-empty (str (get (http/query-params req) :status "")))]
                        {:stats (review-queue/queue-stats)
                         :reviews (review-queue/list-queue st)}))))

(defn handle-reviews-action
  "POST /api/reviews {action: enqueue|approve|reject|comment, ...} — owner-only."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [p (http/parse-json-body req)
           reviewer (or (not-empty (str (:reviewer p))) "owner")]
       (case (str (or (:action p) "enqueue"))
         "enqueue" (review-queue/enqueue! {:title (or (:title p) "Patch")
                                           :author (or (:author p) "web")
                                           :diff (str (:diff p))})
         "approve" (review-queue/approve! (:id p) reviewer)
         "reject" (review-queue/reject! (:id p) reviewer (or (:reason p) "Changes requested"))
         "comment" (review-queue/comment! (:id p) reviewer (str (:note p)))
         (throw (ex-info "invalid review action" {:status 400})))))))

(defn handle-recipes-list
  "GET /api/recipes — list typed automation recipes available in workspace & home."
  [req]
  (http/guarded req (fn []
                      (let [ws (or (:cwd (config/load-config)) (System/getProperty "user.dir"))
                            all (recipes/discover-recipes ws (str (config/home)))]
                        {:count (count all)
                         :recipes (mapv #(select-keys % [:id :title :description :mode :params :steps])
                                        all)}))))

(defn handle-recipes-action
  "POST /api/recipes {action: plan|run, id, params?} — dry-run plan or owner execution."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [p (http/parse-json-body req)
           ws (or (:cwd (config/load-config)) (System/getProperty "user.dir"))
           all (recipes/discover-recipes ws (str (config/home)))
           rec (first (filter #(= (str (:id p)) (str (:id %))) all))]
       (when-not rec
         (throw (ex-info "unknown recipe" {:status 404})))
       (case (str (or (:action p) "plan"))
         "plan" (recipes/plan-recipe rec (or (:params p) {}))
         "run" (recipes/run-recipe! rec (or (:params p) {}) {:cwd ws :save? true})
         (throw (ex-info "invalid recipe action" {:status 400})))))))

(defn handle-blackboard-get
  "GET /api/blackboard — inspect CAS KV keys, active TTL leases, handoffs & unread mail."
  [req]
  (http/guarded req (fn []
                      (let [snap (blackboard/bb-snapshot)
                            mail (vec (remove :ack? (:mail snap)))]
                        {:kv (:kv snap)
                         :leases (:leases snap)
                         :handoffs (:handoffs snap)
                         :unread-mail mail
                         :summary (blackboard/format-blackboard-status)}))))

(defn handle-blackboard-action
  "POST /api/blackboard {action: put|lease|release|sweep|mail, ...} — owner-only."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [p (http/parse-json-body req)]
       (case (str (or (:action p) "sweep"))
         "put" (blackboard/cas-put! (:key p) (:value p) (or (:expected-version p) 0) (or (:owner p) "web"))
         "lease" (blackboard/acquire-lease! (:resource p) (or (:owner p) "web")
                                            {:mode (keyword (or (:mode p) "exclusive"))
                                             :ttl-ms (or (:ttl-ms p) 300000)})
         "release" (blackboard/release-lease! (:resource p) (or (:owner p) "web"))
         "sweep" (blackboard/sweep-expired-leases!)
         "mail" (blackboard/post-mail! (or (:from p) "web") (or (:to p) "all") (str (:body p)))
         (throw (ex-info "invalid blackboard action" {:status 400})))))))

(defn handle-heal
  "POST /api/heal {apply?: false, replay-dead?: false} — dry-run by default; owner-only."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [p (or (http/parse-json-body req) {})]
       (self-heal/heal! {:apply? (boolean (or (:apply p) (:apply? p)))
                         :replay-dead? (boolean (or (:replay_dead p) (:replay-dead? p)))})))))

(defn handle-cost-guard
  "GET /api/cost-guard?session=<id> — real-time 24h and session spend vs configured caps."
  [req]
  (http/guarded
   req
   (fn []
     (let [sid (get (http/query-params req) :session)
           cfg (merge (config/load-config) (when sid {:session/id sid}))]
       (cost-guard/evaluate cfg)))))

(defn handle-tool-breakers
  "GET /api/tool-breakers — live per-tool runtime circuit breaker states."
  [req]
  (http/guarded
   req
   (fn []
     {:breakers (tool-breaker/snapshot)})))

(defn handle-tool-breakers-reset
  "POST /api/tool-breakers/reset — owner-only reset of tripped tool circuit breakers."
  [req]
  (http/guarded-owner
   req
   (fn []
     (tool-breaker/reset!)
     {:reset true :breakers (tool-breaker/snapshot)})))
