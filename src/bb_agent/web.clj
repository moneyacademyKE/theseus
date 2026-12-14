(ns bb-agent.web
  "Theseus web deck: the read-only columns plus the interactive cockpit
  (bb-agent.web-turn). Run with: bb src/bb_agent/web.clj"
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [org.httpkit.server :as server]
            [bb-agent.config :as config]
            [bb-agent.telegram-miniapp :as miniapp]
            [bb-agent.web-auth :as auth]
            [bb-agent.web-a2a :as a2a]
            [bb-agent.web-data :as data]
            [bb-agent.web-beads :as web-beads]
            [bb-agent.web-extras :as extras]
            [bb-agent.web-http :as http]
            [bb-agent.web-routes :as routes]
            [bb-agent.web-search :as search]
            [bb-agent.web-turn :as turn]))

(def ^:private max-login-bytes 65536)
(def ^:private max-upload-bytes (* 20 1024 1024))

(def ^:private static-files
  "Whitelist of servable static assets: exact paths only — a lookup table,
  so path traversal has no grammar to exploit."
  {"/"             ["web/index.html"    "text/html; charset=utf-8"]
   "/index.html"   ["web/index.html"    "text/html; charset=utf-8"]
   "/css/tokens.css" ["web/css/tokens.css" "text/css; charset=utf-8"]
   "/css/deck.css" ["web/css/deck.css"  "text/css; charset=utf-8"]
   "/css/content.css" ["web/css/content.css" "text/css; charset=utf-8"]
   "/css/cockpit.css" ["web/css/cockpit.css" "text/css; charset=utf-8"]
   "/css/pinball.css" ["web/css/pinball.css" "text/css; charset=utf-8"]
   "/js/api.js"    ["web/js/api.js"     "text/javascript; charset=utf-8"]
   "/js/fsm.js"    ["web/js/fsm.js"     "text/javascript; charset=utf-8"]
   "/js/columns.js" ["web/js/columns.js" "text/javascript; charset=utf-8"]
   "/js/cockpit.js" ["web/js/cockpit.js" "text/javascript; charset=utf-8"]
   "/js/cockpit-jobs.js" ["web/js/cockpit-jobs.js" "text/javascript; charset=utf-8"]
   "/js/cockpit-ux.js" ["web/js/cockpit-ux.js" "text/javascript; charset=utf-8"]
   "/js/command-palette.js" ["web/js/command-palette.js" "text/javascript; charset=utf-8"]
   "/js/ops-drawer.js" ["web/js/ops-drawer.js" "text/javascript; charset=utf-8"]
   "/js/agent-canvas.js" ["web/js/agent-canvas.js" "text/javascript; charset=utf-8"]
   "/js/deck-drawers.js" ["web/js/deck-drawers.js" "text/javascript; charset=utf-8"]
   "/js/pinball-deck.js" ["web/js/pinball-deck.js" "text/javascript; charset=utf-8"]
   "/vendor/pinball/toggle.js" ["web/vendor/pinball/toggle.js" "text/javascript; charset=utf-8"]
   "/vendor/pinball/plunger.js" ["web/vendor/pinball/plunger.js" "text/javascript; charset=utf-8"]
   "/vendor/pinball/targets.js" ["web/vendor/pinball/targets.js" "text/javascript; charset=utf-8"]
   "/vendor/pinball/drain.js" ["web/vendor/pinball/drain.js" "text/javascript; charset=utf-8"]
   "/js/media.js"   ["web/js/media.js"  "text/javascript; charset=utf-8"]
   "/js/paging.js"  ["web/js/paging.js" "text/javascript; charset=utf-8"]
   "/js/schedules.js" ["web/js/schedules.js" "text/javascript; charset=utf-8"]
   "/js/transcript.js" ["web/js/transcript.js" "text/javascript; charset=utf-8"]
   "/js/main.js"   ["web/js/main.js"    "text/javascript; charset=utf-8"]
   "/js/miniapp.js" ["web/js/miniapp.js" "text/javascript; charset=utf-8"]
   "/vendor/telegram-web-app.js" ["web/vendor/telegram-web-app.js" "text/javascript; charset=utf-8"]
   "/js/layout.js" ["web/js/layout.js"  "text/javascript; charset=utf-8"]
   "/js/md.js"    ["web/js/md.js"      "text/javascript; charset=utf-8"]
   "/js/search.js" ["web/js/search.js" "text/javascript; charset=utf-8"]
   "/js/state.js" ["web/js/state.js" "text/javascript; charset=utf-8"]
   "/js/pip.js"   ["web/js/pip.js" "text/javascript; charset=utf-8"]
   "/js/time.js"  ["web/js/time.js"    "text/javascript; charset=utf-8"]
   "/js/usage.js" ["web/js/usage.js"   "text/javascript; charset=utf-8"]
   "/vendor/marked.min.js" ["web/vendor/marked.min.js" "text/javascript; charset=utf-8"]
   "/vendor/purify.min.js" ["web/vendor/purify.min.js" "text/javascript; charset=utf-8"]
   "/vendor/highlight.min.js" ["web/vendor/highlight.min.js" "text/javascript; charset=utf-8"]
   "/vendor/highlight-clojure.min.js" ["web/vendor/highlight-clojure.min.js" "text/javascript; charset=utf-8"]
   "/vendor/uplot.min.js"  ["web/vendor/uplot.min.js" "text/javascript; charset=utf-8"]
   "/vendor/uplot.min.css" ["web/vendor/uplot.min.css" "text/css; charset=utf-8"]})

(def ^:private asset-rev
  "Per-boot cache-busting revision stamped onto /css/* and /js/main.js in index.html."
  (str (quot (System/currentTimeMillis) 1000)))

(defn- stamp-shell-assets
  "Rewrite /css/*.css and /js/main.js URLs in index.html with ?v=<asset-rev>
   so every daemon restart busts browser & CDN caches automatically."
  [html]
  (str/replace html
               #"((?:href|src)=\"/(?:css/[A-Za-z0-9._-]+\.css|js/main\.js))(?:\?v=[^\"]*)?\""
               (str "$1?v=" asset-rev "\"")))

(defn- static-cache-control
  [uri]
  (if (str/starts-with? uri "/vendor/")
    "public, max-age=31536000, immutable"
    "no-store, no-cache, must-revalidate, max-age=0"))

(def ^:private html-csp-header
  "HTTP Content-Security-Policy header for the Web Deck shell, adding
  object-src 'none' and frame-ancestors 'none' (which meta CSP cannot enforce)."
  "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: https:; connect-src 'self'; font-src 'self'; object-src 'none'; base-uri 'self'; form-action 'self'; frame-ancestors 'none'")

(defn- static-res [uri]
  (let [[rel type] (static-files uri)
        path (fs/path (System/getProperty "user.dir") rel)]
    (if (fs/regular-file? path)
      (let [html? (= rel "web/index.html")
            raw (slurp (str path))
            body (if html? (stamp-shell-assets raw) raw)]
        (cond-> (-> (http/respond 200 body type)
                    (assoc-in [:headers "Cache-Control"] (static-cache-control uri)))
          html? (assoc-in [:headers "Content-Security-Policy"] html-csp-header)))
      (http/respond 404 "not found" "text/plain; charset=utf-8"))))

(defn- handle-login
  "POST /api/login {password: ...} — bounded body read, fail-closed until
  password set."
  [req]
  (let [parsed (try {:ok (http/parse-json-body req max-login-bytes)}
                    (catch Exception e
                      {:status (or (get (ex-data e) :status) 400)
                       :error (.getMessage e)}))]
    (if (:status parsed)
      (http/json-res (:status parsed) {:error (or (:error parsed) "bad-request")})
      (let [payload (:ok parsed)
            password (get payload :password)]
        (cond
          (not (auth/password-set?))
          (http/json-res 401 {:error "not-set"
                              :hint "on the host: bb scripts/set_web_password.bb"})

          (not (string? password))
          (http/json-res 400 {:error "missing-password"})

          :else
          (let [session (auth/login! password)]
            (cond
              (:locked session)
              (let [retry-sec (max 1 (long (Math/ceil (/ (double (or (:retry-ms session) 1000)) 1000.0))))]
                (assoc-in (http/json-res 429 {:error "rate-limited"
                                              :retry-ms (:retry-ms session)})
                          [:headers "Retry-After"]
                          (str retry-sec)))

              session
              (http/json-res 200 session)

              :else
              (http/json-res 401 {:error "bad-password"}))))))))

(defn- handle-miniapp-auth
  "POST /api/miniapp-auth with JSON {initData: <telegram init data>}.
   Telegram Mini App login.

   This is a SECOND door into the same deck session table, not a second
   security model: the only thing it can mint is what the allowlist in
   config.edn already permits. No password is involved because Telegram
   itself is the authenticator — the initData HMAC proves the caller is a
   real Telegram user, and the user id proves WHICH one.

   Failures are deliberately uniform (401 + a bare reason) so a probing
   client cannot tell 'bad signature' from 'not on the allowlist'."
  [req]
  (let [parsed (try {:ok (http/parse-json-body req max-login-bytes)}
                    (catch Exception e
                      {:status (or (get (ex-data e) :status) 400)
                       :error (.getMessage e)}))]
    (if (:status parsed)
      (http/json-res (:status parsed) {:error (or (:error parsed) "bad-request")})
      (let [init-data (get-in parsed [:ok :initData])
            result (if (string? init-data)
                     (miniapp/authenticate! (config/load-config) init-data)
                     {:error :bad-init-data})]
        (if (:token result)
          (http/json-res 200 result)
          (http/json-res 401 {:error (name (or (:error result) :bad-init-data))}))))))

(def ^:private sse-clients
  "Live SSE channels -> {:token bearer-token :fp-sent last-snapshot-fingerprint}."
  (atom {}))

(def ^:private sse-seq
  "Monotonic SSE event sequence ID for Last-Event-ID gapless replay (ADR 0091)."
  (atom 0))

(def ^:private sse-history-cap 16)

(def ^:private sse-history
  "Bounded ring buffer of recent {:id :fp :frame} SSE state snapshots."
  (atom []))

(def ^:private sse-pulse-ms 1000)
(def ^:private sse-keepalive-ms 15000)
(def ^:private job-grace-ms 30000)
(def max-sse-clients 32)

(def ^:private broadcaster
  (atom {:running false :last-ping 0 :error-count 0 :last-error nil}))

(defn- sse-token
  [req]
  (or (http/bearer req)
      (some-> (http/query-params req) :token not-empty)))

(defn- sse-write!
  "Write one SSE chunk. Returns true on success, false if the channel errored."
  [ch chunk]
  (try
    (server/send! ch chunk false)
    true
    (catch Exception _ false)))

(defn- sse-close! [ch]
  (try (server/close ch) (catch Exception _ nil)))

(defn- sse-frame
  ([event payload]
   (str "event: " event "\ndata: " payload "\n\n"))
  ([id event payload]
   (str "id: " id "\nevent: " event "\ndata: " payload "\n\n")))

(defn- parse-last-event-id
  "Extract positive integer Last-Event-ID from request headers or ?last_event_id=."
  [req]
  (let [hdrs (:headers req)
        raw-hdr (when (map? hdrs)
                  (some (fn [[k v]]
                          (when (= "last-event-id" (str/lower-case (name k)))
                            v))
                        hdrs))
        raw (or raw-hdr
                (some-> (http/query-params req) :last_event_id))]
    (when (and (string? raw) (not (str/blank? raw)))
      (let [n (parse-long (str/trim raw))]
        (when (and n (pos? n)) n)))))

(defn- record-sse-history!
  [entry]
  (swap! sse-history
         (fn [hist]
           (let [next-hist (conj hist entry)]
             (if (> (count next-hist) sse-history-cap)
               (subvec next-hist (- (count next-hist) sse-history-cap))
               next-hist)))))

(defn- replay-entry-for
  "Return the latest buffered SSE state entry newer than `last-id`, or nil."
  [last-id]
  (when (and last-id (pos? (long last-id)))
    (let [latest (peek @sse-history)]
      (when (and latest (> (:id latest) (long last-id)))
        latest))))

(defn- close-all-sse-clients!
  "Broadcast a graceful `server_shutdown` frame to all open SSE clients before
   closing channels and clearing the registry (ADR 0091)."
  ([] (close-all-sse-clients! "restarting"))
  ([reason]
   (let [frame (sse-frame "server_shutdown"
                          (json/generate-string {:reason (str (or reason "restarting"))}))
         chs (keys @sse-clients)]
     (doseq [ch chs]
       (sse-write! ch frame)
       (sse-close! ch))
     (reset! sse-clients {})
     (count chs))))

(defn- check-sse-client!
  "Re-verify session liveness on an open SSE channel; revoke & close when dead."
  [ch token]
  (if (auth/session-live? token)
    true
    (do (sse-write! ch (sse-frame "unauthorized" "{}"))
        (sse-close! ch)
        (swap! sse-clients dissoc ch)
        false)))

(defn- snapshot-jobs
  []
  (let [now (System/currentTimeMillis)]
    (->> (vals @turn/jobs)
         (filter (fn [j]
                   (or (not (contains? #{:done :failed} (:status j)))
                       (> (+ (or (:finished-at j) 0) job-grace-ms) now)))))))

(defn deck-snapshot
  []
  {:status       (data/status)
   :turns        (data/recent-turns 60)
   :tools        (data/tool-rows)
   :rsi          (data/rsi-snapshot)
   :sessions     (data/session-rows)
   :plans        (data/plan-rows)
   :goals        (data/goal-rows)
   :schedules    (data/schedule-rows 40)
   :session-list (data/session-list)
   :jobs         (into {} (keep (fn [j]
                                  (when-let [v (turn/job-view (:job/id j))]
                                    [(str (:job/id j)) v]))
                                (snapshot-jobs)))})

(def ^:private api-routes
  {"/api/status"    data/status
   "/api/state"     deck-snapshot
   "/api/usage"     data/usage-series
   "/api/turns"     #(data/recent-turns 60)
   "/api/tools"     data/tool-rows
   "/api/rsi"       data/rsi-snapshot
   "/api/sessions"  data/session-rows
   "/api/plans"     data/plan-rows
   "/api/goals"     data/goal-rows
   "/api/schedules" #(data/schedule-rows 40)})

(defn- fingerprint [snap]
  (hash (update snap :status dissoc :now)))

(defn- prune-and-verify-sse-clients!
  "Drop any SSE channel whose token was logged out, expired, or rotated away."
  []
  (doseq [[ch {:keys [token]}] @sse-clients]
    (check-sse-client! ch token)))

(defn- push-snapshot!
  [snap]
  (let [fp    (fingerprint snap)
        prev  (peek @sse-history)
        entry (if (and prev (= (:fp prev) fp))
                prev
                (let [id (swap! sse-seq inc)
                      frame (sse-frame id "state" (json/generate-string snap))
                      e {:id id :fp fp :frame frame}]
                  (record-sse-history! e)
                  e))
        frame (:frame entry)]
    (doseq [[ch {:keys [token fp-sent]}] @sse-clients]
      (when (and (check-sse-client! ch token)
                 (not= fp-sent fp))
        (if (sse-write! ch frame)
          (swap! sse-clients (fn [m]
                               (if (contains? m ch)
                                 (assoc-in m [ch :fp-sent] fp)
                                 m)))
          (do (sse-close! ch)
              (swap! sse-clients dissoc ch)))))))

(defn- broadcaster-loop!
  []
  (loop []
    (when (:running @broadcaster)
      (try
        (when (seq @sse-clients)
          (prune-and-verify-sse-clients!)
          (when (seq @sse-clients)
            (push-snapshot! (deck-snapshot))))
        (let [now (System/currentTimeMillis)]
          (when (> (- now (:last-ping @broadcaster)) sse-keepalive-ms)
            (swap! broadcaster assoc :last-ping now)
            (doseq [[ch {:keys [token]}] @sse-clients]
              (when (check-sse-client! ch token)
                (when-not (sse-write! ch (sse-frame "ping" "{}"))
                  (sse-close! ch)
                  (swap! sse-clients dissoc ch))))))
        (catch Exception e
          (swap! broadcaster (fn [b]
                               (assoc b
                                      :error-count (inc (long (or (:error-count b) 0)))
                                      :last-error (or (.getMessage e) (str (class e))))))))
      (Thread/sleep sse-pulse-ms)
      (recur))))

(defn- handle-events
  [req]
  (let [headers {"Content-Type" "text/event-stream; charset=utf-8"
                 "Cache-Control" "no-cache, no-transform"
                 "X-Accel-Buffering" "no"}
        tok     (sse-token req)
        live?   (auth/session-live? tok)
        cap     (max 1 (long (or max-sse-clients 32)))
        replay  (when live? (replay-entry-for (parse-last-event-id req)))]
    (if (and live? (>= (count @sse-clients) cap))
      (assoc-in (http/json-res 503 {:error "too-many-sse-clients" :max cap})
                [:headers "Retry-After"]
                "5")
      (server/with-channel req ch
        (server/send! ch {:status 200 :headers headers} false)
        (sse-write! ch "retry: 2000\n\n")
        (if-not live?
          (do (sse-write! ch (sse-frame "unauthorized" "{}"))
              (sse-close! ch))
          (let [replayed-fp (when (and replay (sse-write! ch (:frame replay)))
                              (:fp replay))]
            (swap! sse-clients assoc ch {:token tok :fp-sent replayed-fp})
            (server/on-close ch (fn [_] (swap! sse-clients dissoc ch)))))))))

(defn- handle-turn
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [payload (http/parse-json-body req)]
       (when-not payload
         (throw (ex-info "invalid-json" {:status 400})))
       (if-let [bypass (turn/approval-bypass! (:session payload)
                                             (:text payload))]
         (assoc bypass :bypassed true)
         (turn/submit-turn!
          {:session (:session payload)
           :text (:text payload)
           :attachments (:attachments payload)
           :edit (boolean (:edit payload))}))))))

(defn- handle-job-control
  [id verb]
  (let [result (case verb
                 "cancel" (turn/cancel! id)
                 "retry" (turn/retry! id)
                 (throw (ex-info "unknown verb" {:status 404})))]
    (if-let [err (:error result)]
      (throw (ex-info err
                      {:status (case err
                                 "unknown-job" 404
                                 "not-retryable" 409
                                 500)}))
      result)))

(defn- handle-approval
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [payload (http/parse-json-body req)]
       (when-not payload
         (throw (ex-info "invalid-json" {:status 400})))
       (let [result (turn/decide! (:id payload)
                                  (keyword (str (:decision payload))))]
         (if-let [err (:error result)]
           (throw (ex-info err
                           {:status (if (= "invalid-decision" err) 400 404)}))
           result))))))

(defn- handle-upload
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [q (http/query-params req)
           bytes (http/read-bounded-bytes (:body req) max-upload-bytes)]
       (turn/save-upload! (get q :name) (get q :mime) bytes)))))

(defn- parse-long-or
  [s default]
  (if (nil? s)
    default
    (try
      (Long/parseLong (str s))
      (catch NumberFormatException _ ::invalid))))

(defn app
  "The whole HTTP surface as one pure function request->response."
  [{:keys [uri request-method] :as req}]
  (or (a2a/routes req)
      (when (http/cross-origin-mutation? req)
        (http/json-res 403 {:error "cross-origin-forbidden"}))
      (cond
         (and (= :post request-method) (= "/api/login" uri))
         (handle-login req)

         (and (= :post request-method) (= "/api/miniapp-auth" uri))
         (handle-miniapp-auth req)

        (and (= :post request-method) (= "/api/turn" uri))
        (handle-turn req)

        (and (= :post request-method) (= "/api/approval" uri))
        (handle-approval req)

        (and (= :put request-method) (= "/api/attachment" uri))
        (handle-upload req)

        (and (= :post request-method) (= "/api/logout" uri))
        (routes/handle-logout req)

        (and (= :post request-method) (= "/api/password" uri))
        (routes/handle-rotate-password req)

        (and (= :get request-method) (= "/api/models" uri))
        (extras/handle-models req)

        (and (= :post request-method) (= "/api/model" uri))
        (extras/handle-set-model req)

        (and (= :get request-method) (= "/api/skills" uri))
        (extras/handle-skills req)

        (and (= :post request-method) (= "/api/session/fork" uri))
        (extras/handle-fork req)

        (and (= :get request-method) (= "/api/diff" uri))
        (extras/handle-diff req)

        (and (= :post request-method) (= "/api/ro-password" uri))
        (routes/handle-ro-password req false)

        (and (= :delete request-method) (= "/api/ro-password" uri))
        (routes/handle-ro-password req true)

        (and (= :post request-method) (= "/api/schedule" uri))
        (routes/handle-schedule-create req)

        (and (= :delete request-method) (str/starts-with? uri "/api/schedule/"))
        (routes/handle-schedule-delete req (subs uri (count "/api/schedule/")))

        (and (= :get request-method) (= "/api/session-list" uri))
        (http/guarded req data/session-list)

        (and (= :get request-method) (= "/api/search" uri))
        (let [q (get (http/query-params req) :q)]
          (if-not (not-empty q)
            (http/json-res 400 {:error "missing-query"})
            (http/guarded req #(search/search q))))

        (and (= :get request-method) (= "/api/transcript" uri))
        (let [{:keys [id page size]} (http/query-params req)
              parsed-size (parse-long-or size 60)
              parsed-page (parse-long-or page 1)]
          (cond
            (not (not-empty id))
            (http/json-res 400 {:error "missing-id"})

            (or (= ::invalid parsed-size) (= ::invalid parsed-page))
            (http/json-res 400 {:error "invalid-pagination"})

            :else
            (http/guarded req #(data/transcript id parsed-size parsed-page))))

        (and (= :get request-method) (= "/api/goal-detail" uri))
        (routes/handle-goal-detail req)

        (and (= :post request-method) (= "/api/goal-control" uri))
        (routes/handle-goal-control req)

        (and (= :get request-method) (= "/api/orchestrator" uri))
        (routes/handle-orchestrator-list req)

        (and (= :post request-method) (= "/api/orchestrator/run" uri))
        (routes/handle-orchestrator-run req)

        (and (= :post request-method) (= "/api/orchestrator/resume" uri))
        (routes/handle-orchestrator-resume req)

        (and (= :post request-method) (= "/api/orchestrator/stop" uri))
        (routes/handle-orchestrator-stop req)

        (and (= :get request-method) (= "/api/health" uri))
        (routes/handle-health req)

        (and (= :get request-method) (= "/api/cost-guard" uri))
        (routes/handle-cost-guard req)

        (and (= :get request-method) (= "/api/tool-breakers" uri))
        (routes/handle-tool-breakers req)

        (and (= :post request-method) (= "/api/tool-breakers/reset" uri))
        (routes/handle-tool-breakers-reset req)

        (and (= :post request-method) (= "/api/outbox/replay" uri))
        (routes/handle-outbox-replay req)

        (and (= :get request-method) (= "/api/beads" uri))
        (web-beads/handle-beads-list req)

        (and (= :post request-method) (= "/api/beads" uri))
        (web-beads/handle-beads-action req)

        (and (= :get request-method) (= "/api/modes" uri))
        (routes/handle-modes-list req)

        (and (= :post request-method) (= "/api/mode" uri))
        (routes/handle-mode-set req)

        (and (= :get request-method) (= "/api/checkpoints" uri))
        (routes/handle-checkpoints-list req)

        (and (= :post request-method) (= "/api/checkpoints/restore" uri))
        (routes/handle-checkpoints-restore req)

        (and (= :get request-method) (= "/api/episodic" uri))
        (routes/handle-episodic-list req)

        (and (= :post request-method) (= "/api/episodic" uri))
        (routes/handle-episodic-mutate req)

        (and (= :get request-method) (= "/api/hooks" uri))
        (routes/handle-hooks-list req)

        (and (= :post request-method) (= "/api/hooks" uri))
        (routes/handle-hooks-action req)

        (and (= :get request-method) (= "/api/policy" uri))
        (routes/handle-policy-get req)

        (and (= :post request-method) (= "/api/policy" uri))
        (routes/handle-policy-action req)

        (and (= :get request-method) (= "/api/rules" uri))
        (routes/handle-rules-list req)

        (and (= :get request-method) (= "/api/context-budget" uri))
        (routes/handle-context-budget req)

        (and (= :get request-method) (= "/api/eval" uri))
        (routes/handle-eval-status req)

        (and (= :get request-method) (= "/api/reviews" uri))
        (routes/handle-reviews-list req)

        (and (= :post request-method) (= "/api/reviews" uri))
        (routes/handle-reviews-action req)

        (and (= :get request-method) (= "/api/recipes" uri))
        (routes/handle-recipes-list req)

        (and (= :post request-method) (= "/api/recipes" uri))
        (routes/handle-recipes-action req)

        (and (= :get request-method) (= "/api/blackboard" uri))
        (routes/handle-blackboard-get req)

        (and (= :post request-method) (= "/api/blackboard" uri))
        (routes/handle-blackboard-action req)

        (and (= :post request-method) (= "/api/heal" uri))
        (routes/handle-heal req)

        (and (= :get request-method) (str/starts-with? uri "/api/job/"))
        (let [id (subs uri (count "/api/job/"))]
          (http/guarded req (fn []
                              (or (turn/job-view id)
                                  (throw (ex-info "no such job" {:status 404}))))))

        (and (= :get request-method) (str/starts-with? uri "/api/artifact/"))
        (routes/handle-artifact req (subs uri (count "/api/artifact/")))

        (and (= :post request-method) (re-matches #"/api/job/[^/]+/(cancel|retry)" uri))
        (let [id (subs uri (count "/api/job/") (str/last-index-of uri "/"))
              verb (subs uri (inc (str/last-index-of uri "/")))]
          (http/guarded-owner req #(handle-job-control id verb)))

        (and (= :get request-method) (= "/api/events" uri))
        (handle-events req)

        (and (= :get request-method) (contains? api-routes uri))
        (if (http/authorized? req)
          (try
            (http/json-res 200 ((api-routes uri)))
            (catch Exception _
              (http/json-res 500 {:error "internal-error"})))
          (http/json-res 401 {:error "unauthorized"}))

        (contains? static-files uri)
        (static-res uri)

        :else (http/respond 404 "not found" "text/plain; charset=utf-8"))))

(defn start-deck!
  [port]
  (auth/load-sessions!)
  (let [stop-http (server/run-server app {:ip "127.0.0.1" :port port})
        thread    (doto (Thread. (bound-fn [] (broadcaster-loop!))
                                 "theseus-sse-broadcast")
                    (.setDaemon true))]
    (reset! broadcaster {:running true
                         :last-ping (System/currentTimeMillis)})
    (.start thread)
    (fn []
      (swap! broadcaster assoc :running false)
      (close-all-sse-clients! "restarting")
      (stop-http))))

(defn parse-port
  "Parse an integer TCP port in 1..65535, falling back to `default`."
  [raw default]
  (if (str/blank? (str (or raw "")))
    default
    (try
      (let [p (Integer/parseInt (str/trim (str raw)))]
        (if (<= 1 p 65535) p default))
      (catch Exception _ default))))

(defonce ^:private active-http-stop (atom nil))

(defn- install-shutdown-hook!
  "Graceful SIGTERM shutdown for Web Deck: stop accepting new HTTP requests first,
   close SSE clients, drain active web-lanes up to grace-ms, and flush state/web-lane.edn."
  [grace-ms]
  (.addShutdownHook
   (Runtime/getRuntime)
   (Thread.
    (fn []
      (when-let [stop-fn @active-http-stop]
        (try (stop-fn) (catch Exception _ nil)))
      (swap! broadcaster assoc :running false)
      (close-all-sse-clients! "restarting")
      (let [{:keys [flushed? remaining-lanes]}
            (turn/drain-and-shutdown! {:grace-ms grace-ms :shutdown-pool? true})]
        (println (str "web deck: graceful shutdown (flushed=" flushed?
                      ", remaining-lanes=" remaining-lanes ") @ "
                      (java.time.Instant/now)))
        (flush))))))

(defn -main
  [& _]
  (install-shutdown-hook! 10000)
  (let [port (parse-port (System/getenv "THESEUS_WEB_PORT") 8787)
        recovery (turn/recover-lane! {:auto-resume? true})]
    (when (seq (:resumed recovery))
      (println (str "web lane auto-resume: queued " (count (:resumed recovery))
                    " interrupted job(s) for continuation")))
    (when (seq (:interrupted recovery))
      (println (str "web lane recovery: " (count (:interrupted recovery))
                    " interrupted job(s) seen — resumed=" (count (:resumed recovery)))))
    (reset! active-http-stop (start-deck! port))
    (println "theseus web deck on http://127.0.0.1:" port)
    (println "auth:" (if (auth/password-set?)
                       "master password set"
                       "NO MASTER PASSWORD — run: bb scripts/set_web_password.bb"))
    (flush)
    (deref (promise))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
