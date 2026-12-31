(ns bb-agent.doctor
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [bb-agent.blood-db :as blood-db]
            [bb-agent.config :as config]
            [bb-agent.memory :as memory]
            [bb-agent.model :as model]
            [bb-agent.orchestrator :as orchestrator]
            [bb-agent.outbox :as outbox]
            [bb-agent.pending-turns :as pending-turns]
            [bb-agent.platform :as platform]
            [bb-agent.provider :as provider]
            [bb-agent.semantic-memory :as semantic-memory]
            [bb-agent.usage :as usage]
            [bb-agent.version :as version]
            [bb-agent.what-changed :as what-changed]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private provider-required-keys
  {:openai-compatible [:base-url :api-key]
   :opencrabs [:base-url :api-key]
   :infered-local [:base-url]
   :infered-router [:base-url]
   :anthropic-compatible [:base-url :api-key]})

(defn check-provider-config [cfg]
  (let [provider (:provider cfg)
        providers (:providers cfg)
        provider-cfg (get providers provider)
        required (get provider-required-keys provider)]
    (cond
      (nil? required)
      {:status :ok :check :provider-config :message (str "Provider " provider " requires no external config")}

      (nil? provider-cfg)
      {:status :error :check :provider-config
       :message (str "Provider " provider " is configured but has no :providers entry")
       :provider provider}

      :else
      (let [missing (remove #(get provider-cfg %) required)]
        (if (seq missing)
          {:status :error
           :check :provider-config
           :message (str "Provider " provider " missing config keys: " (str/join ", " (map name missing)))
           :provider provider
           :missing missing}
          {:status :ok :check :provider-config :message (str "Provider " provider " config complete")})))))

(defn- check-session-model-drift [cfg]
  (let [session-id (:session/id cfg)
        session-model (model/load-session-model session-id)]
    (if session-model
      (let [cfg-provider (:provider cfg)
            cfg-model (:model cfg)
            session-provider (:provider session-model)
            session-model-id (:model session-model)]
        (if (or (not= cfg-provider session-provider)
                (not= cfg-model session-model-id))
          {:status :warning
           :check :session-model-drift
           :message (str "Session " session-id " uses " session-provider "/" session-model-id
                         " but config defaults to " cfg-provider "/" cfg-model)
           :session/id session-id
           :session/provider session-provider
           :session/model session-model-id}
          {:status :ok :check :session-model-drift :message (str "Session " session-id " model matches config")}))
      {:status :ok :check :session-model-drift :message (str "Session " session-id " has no model override")})))

(defn- check-config-file []
  (let [path (config/config-file)]
    (if (fs/regular-file? path)
      {:status :ok :check :config-file :message (str "Config file exists: " path)}
      {:status :warning
       :check :config-file
       :message (str "No config file found at " path ", using defaults")})))

(defn- check-config-parses [parse-error]
  (if parse-error
    {:status :error :check :config-parse
     :message (str "config.edn is not valid EDN: " parse-error
                   " — fix it or run: bb config restore-last-good")}
    {:status :ok :check :config-parse :message "config.edn parses"}))

(def ^:private known-config-keys
  "Top-level config.edn keys the application actually reads. Anything
   outside this set is decoration — no code consumes it. The guard exists
   because of :fallback-model-ids (2026-11-07): a fallback net that never
   existed while the owner believed it did; 7 brief runs and 2 RSI turns
   died on a single-provider path that looked guarded. Keep this list
   current in the same change that adds a new top-level config key."
  #{:providers :provider :model :models :session/id :provider/fallbacks
    :tools/enable-optional :tools/lazy? :tools/mode :nudge-final-rounds :nudge-interval :max-tool-rounds :max-rounds :max-turn-ms :max-stagnant-ms :stagnant-clock-nudge-ms :pacing-nudge-ms
    :vision-chain :vision-model :goal :goal/max-authoring-rounds
    :policy :policy/secret-firewall? :approval/mode :notify :delivery :telegram :web :miniapp
    :retry :cwd :max-tokens :max-cost-usd :reasoning-effort :repl/enforce
    :security/taint-gate? :aci/threshold :aci/max-chars
    :context/window-tokens :graceful-max-rounds? :hooks/enabled?
    :tool-breaker/enabled? :rules/enforce? :saver/active?})

(defn- format-config-key [k]
  (if (and (keyword? k) (namespace k))
    (str (namespace k) "/" (name k))
    (name k)))

(defn- check-unknown-config-keys [cfg]
  (let [unknown (remove known-config-keys (keys cfg))]
    (if (seq unknown)
      {:status :error :check :config-keys
       :message (str "config.edn carries keys nothing reads: "
                     (str/join ", " (map format-config-key unknown))
                     " — a key no code consumes is a capability you believe in that does not exist")}
      {:status :ok :check :config-keys
       :message "All config.edn keys are consumed by the application"})))

(defn- check-home-dir []
  (let [home (config/home)]
    (if (fs/exists? home)
      {:status :ok :check :home-dir :message (str "Home directory exists: " home)}
      {:status :warning :check :home-dir
       :message (str "Home directory does not exist yet: " home)})))

(defn- check-home-writable []
  (let [home (config/home)]
    (if (and (fs/exists? home) (fs/writable? home))
      {:status :ok :check :home-writable :message (str "Home is writable: " home)}
      {:status :warning :check :home-writable
       :message (str "Home is missing or not writable: " home)})))

(def ^:private probe-http-client
  "Dedicated HttpClient with real 1.5s TCP connect timeout so stalled local
   provider sockets can never hang `bb doctor` or daemon boot (ADR 0119)."
  (delay (http/client {:connect-timeout 1500})))

(defn- check-provider-reachable [cfg]
  (if (= :fake (:provider cfg))
    (try
      (if (= "status=ok" (:content (provider/complete :fake {:messages [{:role :user :content "status please"}]})))
        {:status :ok :check :provider-reachable :message "Fake provider responds status=ok"}
        {:status :error :check :provider-reachable :message "Fake provider gave an unexpected reply"})
      (catch Exception e
        {:status :error :check :provider-reachable :message (str "Fake provider probe failed: " (ex-message e))}))
    (let [base-url (get-in cfg [:providers (:provider cfg) :base-url])]
      (try {:status :ok :check :provider-reachable
            :message (str "Provider reachable: " base-url
                          " (status " (:status (http/get base-url {:throw false
                                                                   :client @probe-http-client
                                                                   :timeout 3000})) ")")}
           (catch Exception _
             {:status :warning :check :provider-reachable
              :message (str "Provider base-url not reachable right now: " base-url)})))))

(defn- check-edn-file [check-k path]
  (let [path (str path)
        name (fs/file-name path)]
    (if-not (fs/regular-file? path)
      {:status :ok :check check-k :message (str "No " name " yet")}
      (try (edn/read-string (slurp path))
           {:status :ok :check check-k :message (str name " parses")}
           (catch Exception e
             {:status :error :check check-k
              :message (str name " is not valid EDN: " (ex-message e))})))))

(defn check-telegram-config
  "Boot-time telegram-section validation (bk-1825): the poller's lifeblood
   is the bot token, and validate-telegram already knows what 'usable'
   means — surface its problems as doctor checks instead of discovering
   them as a silent dead poller."
  [cfg]
  (let [problems (config/validate-telegram (:telegram cfg))]
    (if (seq problems)
      {:status :error
       :check :telegram-config
       :message (str/join "; " (map :problem problems))
       :problems problems}
      {:status :ok :check :telegram-config :message "Telegram config usable"})))

(defn degraded-summary
  "Pure: nil when no check errored, else a loud one-paragraph boot summary
   naming every error check. The poller prints this and DMs it to the
   owner — silent limping is the production enemy (bk-1825)."
  [checks]
  (let [errors (filter #(= :error (:status %)) checks)]
    (when (seq errors)
      (str "🚨 EILEEN BOOT DEGRADED — "
           (count errors) " health check(s) failed: "
           (str/join " | " (map #(str (name (:check %)) ": " (:message %))
                                errors))
           ". Poller keeps running; fix and kickstart."))))

(defn check-plan-health
  "Scan `<home>/state/plans/*.edn` for corrupt EDN or active resumable plans (ADR 0138)."
  []
  (let [plans-dir (fs/path (config/home) "state" "plans")]
    (if-not (fs/directory? plans-dir)
      {:status :ok
       :ok? true
       :check :plan-health
       :message "No plans directory yet (clean)"}
      (let [files (->> (fs/list-dir plans-dir)
                       (filter #(and (fs/regular-file? %)
                                     (str/ends-with? (str %) ".edn"))))
            parsed (map (fn [f]
                          (try
                            (let [v (edn/read-string (slurp (str f)))]
                              (if (map? v)
                                {:ok? true :file (str (fs/file-name f)) :plan v}
                                {:ok? false :file (str (fs/file-name f)) :error "not a map"}))
                            (catch Exception e
                              {:ok? false :file (str (fs/file-name f)) :error (or (ex-message e) (str e))})))
                        files)
            corrupt (filter (complement :ok?) parsed)
            active (count (filter #(and (:ok? %) (not= :completed (:status (:plan %)))) parsed))]
        (if (seq corrupt)
          {:status :error
           :ok? false
           :check :plan-health
           :message (str (count corrupt) " corrupt plan file(s): "
                         (str/join ", " (map :file corrupt)))
           :corrupt (vec corrupt)}
          {:status :ok
           :ok? true
           :check :plan-health
           :message (str (count files) " plan file(s), " active " active")})))))

(defn check-provider-completion
  "Opt-in deep probe (`bb doctor --deep`): send a tiny 1-token completion to
   prove the active provider actually generates text rather than merely
   answering HTTP on /v1."
  [cfg]
  (let [prov (:provider cfg)
        mdl (:model cfg)
        prov-cfg (get-in cfg [:providers prov])]
    (if (nil? prov)
      {:status :error :check :provider-completion :message "No active :provider configured"}
      (let [t0 (System/nanoTime)]
        (try
          (let [resp (provider/complete
                      prov
                      {:model mdl
                       :messages [{:role :user :content "Reply with only: ok"}]
                       :provider/config (assoc (or prov-cfg {})
                                               :max-tokens 16
                                               :timeout-ms 15000)})
                ms (long (/ (- (System/nanoTime) t0) 1000000))
                content (str/trim (str (or (:content resp) "")))]
            (if (or (not (str/blank? content)) (seq (:tool/requests resp)))
              {:status :ok
               :check :provider-completion
               :message (str "Provider " (name prov) "/" mdl " completed probe in " ms "ms")
               :latency-ms ms}
              {:status :error
               :check :provider-completion
               :message (str "Provider " (name prov) "/" mdl " returned empty completion")
               :latency-ms ms}))
          (catch Exception e
            (let [ms (long (/ (- (System/nanoTime) t0) 1000000))]
              {:status :error
               :check :provider-completion
               :message (str "Provider completion probe failed: " (or (ex-message e) (str e)))
               :provider prov
               :model mdl
               :latency-ms ms})))))))

(defn check-social-video-health
  "Fail-soft health summary of TikTok + Instagram social-video watchers/routes."
  []
  (let [sv-dir (fs/path (config/home) "state" "social-video")
        ig-state (fs/path (config/home) "state" "instagram-watch" "state.edn")
        read-safe (fn [p]
                    (when (fs/regular-file? p)
                      (try (edn/read-string (slurp (str p)))
                           (catch Exception _ ::corrupt))))]
    (if (and (not (fs/exists? sv-dir)) (not (fs/exists? ig-state)))
      {:status :ok :check :social-video :message "Social-video module not configured (optional)"}
      (let [creators (read-safe (fs/path sv-dir "creators.edn"))
            jobs (read-safe (fs/path sv-dir "jobs.edn"))
            ig (read-safe ig-state)
            corrupt? (some #(= ::corrupt %) [creators jobs ig])]
        (if corrupt?
          {:status :error :check :social-video :message "One or more social-video state files failed to parse"}
          (let [creator-n (if (map? creators) (count creators) 0)
                ig-seen (if (map? ig) (count (:seen-ids ig)) 0)
                job-vals (cond
                           (map? jobs) (vals jobs)
                           (sequential? jobs) jobs
                           :else [])
                statuses (frequencies (keep #(when (map? %) (:status %)) job-vals))
                queued-n (get statuses :queued 0)
                sending-n (get statuses :sending 0)
                unconfirmed-n (get statuses :unconfirmed 0)
                failed-n (get statuses :failed 0)]
            {:status (if (or (pos? sending-n) (pos? queued-n)) :warning :ok)
             :check :social-video
             :message (format "TikTok/creators=%d, IG seen=%d, jobs queued=%d sending=%d unconfirmed=%d failed=%d"
                              creator-n ig-seen queued-n sending-n unconfirmed-n failed-n)}))))))

(defn check-session-bloat
  "Warn when any hot Telegram session file exceeds 2 MB (indicates uncompacted bloat)."
  []
  (let [sdir (fs/path (config/home) "state" "sessions")]
    (if-not (fs/directory? sdir)
      {:status :ok :check :session-bloat :message "No session files yet"}
      (let [big (->> (fs/glob (str sdir) "*.edn")
                     (filter #(> (fs/size %) (* 2 1024 1024)))
                     vec)]
        (if (seq big)
          {:status :warning :check :session-bloat
           :message (str (count big) " session file(s) > 2 MB (max "
                         (format "%.1f" (/ (apply max (map fs/size big)) 1048576.0)) " MB)")}
          {:status :ok :check :session-bloat
           :message "All hot session files <= 2 MB"})))))

(defn check-usage-bloat
  "Warn when hot state/usage.edn exceeds 5 MB (causes per-tool-call rewrite latency)."
  []
  (let [p (usage/usage-file)]
    (if-not (fs/regular-file? p)
      {:status :ok :check :usage-bloat :message "No usage.edn yet"}
      (let [sz (fs/size p)]
        (if (> sz (* 5 1024 1024))
          {:status :warning :check :usage-bloat
           :message (format "usage.edn is %.1f MB (> 5 MB) — run compact-usage-file!" (/ sz 1048576.0))}
          {:status :ok :check :usage-bloat
           :message (format "usage.edn is %.2f MB (<= 5 MB)" (/ sz 1048576.0))})))))

(defn check-state-hygiene
  "Report stale .lock files (>1h) and total archive disk footprint in state/."
  []
  (let [st-dir (fs/path (config/home) "state")]
    (if-not (fs/directory? st-dir)
      {:status :ok :check :state-hygiene :message "No state directory yet"}
      (let [cutoff (- (System/currentTimeMillis) (* 60 60 1000))
            stale-locks (->> (fs/glob (str st-dir) "**/*.lock")
                             (filter #(< (.toMillis (fs/last-modified-time %)) cutoff))
                             vec)
            arch-bytes (reduce + 0
                               (for [p [(fs/path st-dir "usage-archive.edn")
                                        (fs/path st-dir "social-video" "jobs-archive.edn")]
                                     :when (fs/regular-file? p)]
                                 (fs/size p)))]
        {:status (if (seq stale-locks) :warning :ok)
         :check :state-hygiene
         :message (format "stale-locks=%d, archives=%.1f MB"
                          (count stale-locks) (/ arch-bytes 1048576.0))}))))

(defn check-codegraph-cache
  "Report ~/.cache/theseus/graph persisted CodeGraph fact count & disk size."
  []
  (let [gdir (fs/path (System/getProperty "user.home") ".cache" "theseus" "graph")]
    (if-not (fs/directory? gdir)
      {:status :ok :check :codegraph-cache :message "CodeGraph cache not warmed yet (optional)"}
      (let [files (vec (fs/glob (str gdir) "**/*"))
            reg (filterv fs/regular-file? files)
            bytes (reduce + 0 (map fs/size reg))]
        {:status :ok
         :check :codegraph-cache
         :message (format "%d cached graph file(s) (%.2f MB)" (count reg) (/ bytes 1048576.0))}))))

(defn check-eval-trajectories
  "Report saved eval_harness trajectories count & size."
  []
  (let [tdir (fs/path (config/home) "state" "eval" "trajectories")]
    (if-not (fs/directory? tdir)
      {:status :ok :check :eval-trajectories :message "0 saved eval trajectories"}
      (let [files (vec (fs/glob (str tdir) "*.edn"))
            bytes (reduce + 0 (map fs/size files))]
        {:status :ok
         :check :eval-trajectories
         :message (format "%d trajectory fixture(s) (%.1f KB)" (count files) (/ bytes 1024.0))}))))

(defn- check-docs-drift []
  (let [{:keys [applicable? ok? adr-count unindexed-adrs broken-index-links
                what-changed-stubs version-mismatch]}
        (try (what-changed/audit-docs-drift) (catch Exception _ {:applicable? false :ok? true}))]
    (cond
      (not applicable?)
      {:check :docs-drift :status :ok :message "Non-repo cwd (skipped)"}

      ok?
      {:check :docs-drift :status :ok
       :message (str "All " adr-count " ADRs indexed; 0 broken links; version synced; what-changed clean")}

      :else
      {:check :docs-drift :status :warning
       :message (str (count unindexed-adrs) " unindexed ADR(s), "
                     (count broken-index-links) " broken INDEX link(s), "
                     (count what-changed-stubs) " stubbed what-changed point(s)"
                     (when version-mismatch
                       (str ", version mismatch (version.clj=" (:version-clj version-mismatch)
                            " vs CHANGELOG=" (:changelog version-mismatch) ")")))})))

(defn run-checks
  ([] (run-checks {}))
  ([{:keys [deep?]}]
   (let [cfg-path (config/config-file)
         result (try
                  (when (fs/regular-file? cfg-path)
                    (let [raw (edn/read-string (slurp (str cfg-path)))]
                      (when-not (map? raw)
                        (throw (ex-info "config.edn must be a map" {})))))
                  {:cfg (config/load-config)}
                  (catch Exception e {:error (ex-message e)}))]
     (if-let [parse-error (:error result)]
       [(check-config-file)
        (check-config-parses parse-error)]
       (let [cfg (:cfg result)]
         (cond-> [(check-config-file)
                  (check-config-parses nil)
                  (check-unknown-config-keys cfg)
                  (check-telegram-config cfg)
                  (check-home-dir)
                  (check-home-writable)
                  (check-provider-reachable cfg)
                  (check-provider-config cfg)
                  (check-session-model-drift cfg)
                  (check-edn-file :memory-store (memory/memory-file))
                  (check-edn-file :semantic-store (semantic-memory/store-file))
                  (let [db (blood-db/default-db-path)]
                    (cond
                      (not (blood-db/db-exists? db)) {:check :blooddb :status :ok :message "not initialized (using EDN/SQLite)"}
                      (not (blood-db/available?)) {:check :blooddb :status :warning :message (str db " exists but blooddb binary missing")}
                      :else (let [r (blood-db/verify db)]
                              (if (:ok? r)
                                {:check :blooddb :status :ok :message (str "theseus.bdb ok (rev=" (:latest_rev (:data r)) ", pages=" (:pages (:data r)) ", bytes=" (:bytes (:data r)) ")")}
                                {:check :blooddb :status :error :message (str "theseus.bdb verify failed: " (:err r))}))))
                  (check-edn-file :usage-store (usage/usage-file))
                  (check-plan-health)
                  (check-social-video-health)
                  (check-session-bloat)
                  (check-usage-bloat)
                  (check-state-hygiene)
                  (check-codegraph-cache)
                  (check-eval-trajectories)
                  (check-docs-drift)]
           deep? (conj (check-provider-completion cfg))))))))

(defn format-check [check]
  (let [status (:status check)
        icon (case status
               :ok "[OK]"
               :warning "[WARN]"
               :error "[ERROR]")]
    (str icon " " (:check check) ": " (:message check))))

(defn has-errors? [checks]
  (some #(= :error (:status %)) checks))

(defn runtime-health
  "Fast, local-only live runtime telemetry snapshot for /doctor and /api/health.
   Never blocks on external HTTP so operators can diagnose outages instantly."
  ([] (runtime-health {}))
  ([{:keys [outbox-cfg]}]
   (let [ob-cfg (or outbox-cfg {})
         tg-pending (count (try (pending-turns/recoverable :telegram) (catch Exception _ [])))
         web-pending (count (try (pending-turns/recoverable :web) (catch Exception _ [])))
         runs (try (orchestrator/list-runs) (catch Exception _ []))
         running-runs (count (filter #(= :running (:status %)) runs))
         ob-pending (try (outbox/pending-count ob-cfg) (catch Exception _ 0))
         ob-dead (try (outbox/dead-count ob-cfg) (catch Exception _ 0))]
     {:version version/v
      :timestamp (str (java.time.Instant/now))
      :ok? (zero? ob-dead)
      :outbox {:pending ob-pending :dead ob-dead}
      :pending-turns {:count (+ tg-pending web-pending)
                      :telegram tg-pending
                      :web web-pending}
      :orchestrator {:total (count runs) :running running-runs}
      :platform (platform/shell-runtime-info)})))

(defn format-runtime-health
  "Render `runtime-health` as a concise multi-line diagnostic report."
  [{:keys [version ok? outbox pending-turns orchestrator]}]
  (str (if ok? "🩺" "⚠️") " Theseus " version " runtime health:\n"
       "• outbox: " (:pending outbox) " pending, " (:dead outbox) " dead-letter(s)"
       (when (pos? (long (:dead outbox 0))) " (run `/outbox replay` to retry)") "\n"
       "• pending turns: " (:count pending-turns)
       " (telegram=" (:telegram pending-turns) ", web=" (:web pending-turns) ")\n"
       "• orchestrator: " (:running orchestrator) " running / " (:total orchestrator) " total"))
