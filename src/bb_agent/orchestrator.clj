(ns bb-agent.orchestrator
  "Moe's 6-phase autonomous operator orchestrator.

   Models the exact closed-loop engineering cadence from live operation:
     1. :gap-analysis   — Rich Hickey Gap Analysis vs OpenCrabs (written to docs/)
     2. :implement      — Red/green TDD implementation (Babashka, zero new deps)
     3. :dogfood-stress — Bounded Stress Scout -> Fixer convergence loop
     4. :polish         — Second-pass fresh-eyes race/edge-case audit & fix
     5. :cleanup        — Absorb-after-verify (Rule 2), ADR update, repo hygiene
     6. :release        — Opt-in Rule 12 release ceremony + live binary/daemon deploy

   Every phase checkpoints atomically to <home>/state/orchestrator/<run-id>.edn
   so crashes or restarts resume at the exact unfinished phase without repeating
   completed work. All agent/gate transports are injectable for deterministic tests."
  (:refer-clojure :exclude [run!])
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.anti-slop :as anti-slop]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.review-queue :as review-queue]
            [bb-agent.run-timing :as run-timing]
            [bb-agent.time-travel :as time-travel]
            [clojure.string :as str]))

(def default-phases
  [:gap-analysis :implement :dogfood-stress :polish :cleanup :release])

(def gated-phases
  #{:implement :dogfood-stress :polish :cleanup})

(defn- orch-dir []
  (str (fs/path (config/home) "state" "orchestrator")))

(defn- state-path [run-id]
  (str (fs/path (orch-dir) (str run-id ".edn"))))

(defn- report-path [run-id]
  (str (fs/path (orch-dir) (str run-id "-report.md"))))

(defn- now-iso [] (str (java.time.Instant/now)))
(defn- now-ms [] (System/currentTimeMillis))

(defn- append-event [st ev-type node]
  (update st :events (fnil conj [])
          (cond-> {:type ev-type :at (now-ms)}
            node (assoc :node node))))

(defn- with-timing [st]
  (let [t (run-timing/compute-timing st (or (:events st) []) (now-ms))]
    (assoc st :timing t)))

(defn- new-run-id [goal]
  (let [slug (-> (str (or goal "work"))
                 str/lower-case
                 (str/replace #"[^a-z0-9]+" "-")
                 (str/replace #"^-+|-+$" ""))
        short-slug (if (str/blank? slug) "work" (subs slug 0 (min 24 (count slug))))]
    (str short-slug "-" (mod (System/currentTimeMillis) 1000000))))

(defn- save-state! [state]
  (fs/create-dirs (orch-dir))
  (aio/write-private-file! (state-path (:run-id state)) (pr-str state))
  state)

(defn valid-run-id?
  "Strict allowlist for orchestrator run IDs — defeats path traversal."
  [run-id]
  (boolean (and (string? run-id) (re-matches #"[A-Za-z0-9_-]{1,80}" run-id))))

(defn load-state
  "Load a persisted orchestrator run state by `run-id`, or nil if absent or invalid."
  [run-id]
  (when (valid-run-id? run-id)
    (aio/read-edn-safe (state-path run-id) nil)))

(defn list-runs
  "Return all readable orchestrator runs on disk, newest first. Poison/corrupt
   files are skipped honestly."
  []
  (let [dir (orch-dir)]
    (if-not (fs/directory? dir)
      []
      (->> (fs/glob dir "*.edn")
           (filter fs/regular-file?)
           (keep (fn [f]
                   (let [r (aio/read-edn-safe (str f) nil)]
                     (when (and (map? r) (:run-id r)) r))))
           (sort-by #(str (or (:started/at %) "")))
           reverse
           vec))))

(defn recoverable-runs
  "Return all runs left in :running status (interrupted by a crash/restart)."
  []
  (->> (list-runs)
       (filter #(= :running (:status %)))
       vec))

(defn- cancel-flag-path [run-id]
  (str (fs/path (orch-dir) (str run-id ".cancel"))))

(defn request-stop!
  "Cooperatively request cancellation of orchestrator `run-id`. Checked before
   every phase and stress round. Returns true if the run exists."
  [run-id]
  (when-let [st (load-state run-id)]
    (fs/create-dirs (orch-dir))
    (aio/write-private-file! (cancel-flag-path run-id) (now-iso))
    (save-state! (assoc st :cancel-requested? true))
    true))

(defn cancel-requested?
  "True when a cooperative stop has been requested for `run-id`."
  [run-id]
  (boolean
   (and (valid-run-id? run-id)
        (or (fs/exists? (cancel-flag-path run-id))
            (:cancel-requested? (load-state run-id))))))

(defn- clear-cancel-flag! [run-id]
  (try (fs/delete-if-exists (cancel-flag-path run-id)) (catch Exception e (recovered/report! :bb-agent.orchestrator/clear-cancel-flag! e))))

(defn- safe-callback! [f arg]
  (when (fn? f)
    (try (f arg) (catch Throwable e (recovered/report! :bb-agent.orchestrator/safe-callback! e)))))

;; ── Prompts encoding Moe's operator discipline ───────────────────────────────

(defn phase-prompt
  "Build the phase-specific instruction prompt encoding Moe's operating rules."
  [phase goal {:keys [round prior-summary gate-output findings-summary]}]
  (case phase
    :gap-analysis
    (str "Phase 1 (Rich Hickey Gap Analysis) for goal: " goal "\n"
         "- Benchmark against OpenCrabs (exclude AlcaponeCoder and hermes-beam).\n"
         "- Read relevant source files fresh (never assume from grep) and search the web for latest capabilities.\n"
         "- Write a concise, thorough Gap Analysis .md with Feature Diffs, Trade-offs, Complexity vs Utility, and P0 Recommendation.\n"
         "- Zero new bb.edn dependencies; Babashka only.")

    :implement
    (str "Phase 2 (Red/Green TDD Implementation) for goal: " goal "\n"
         (when prior-summary (str "Gap Analysis / prior context:\n" prior-summary "\n\n"))
         "- Write failing tests for the right reason FIRST, verify RED, then implement cleanly.\n"
         "- High cohesion, low coupling, intention-revealing names, Babashka only, zero new deps.\n"
         "- Verify with bare exit codes (clj-kondo + clojure.test) — never piped.")

    :dogfood-stress
    (str "Phase 3 (Adversarial Dogfood & Stress Round " (or round 1) ") for goal: " goal "\n"
         "- Probe live behavior, logs, concurrency, restart races, timeouts, and failure modes.\n"
         "- Hunt for real, concrete bugs (not style nits).\n"
         "- End your report with an explicit line: `FINDINGS: <integer>` (0 if clean).")

    :stress-fix
    (str "Phase 3b (Stress Fixer Round " (or round 1) ") for goal: " goal "\n"
         "Findings to fix:\n" (or findings-summary "") "\n\n"
         "- For every real finding, write a red->green regression test first, then fix cleanly.\n"
         "- Verify lint and tests pass with bare exit codes.")

    :polish
    (str "Phase 4 (Second-Pass Polish) for goal: " goal "\n"
         "- Re-read the full git diff and adjacent seams with fresh eyes.\n"
         "- Hunt for subtle races (duplicate execution, circuit breakers, cancel parity, stale GC, UX breadcrumbs).\n"
         "- Write red->green tests for any edge case found and fix cleanly.")

    :cleanup
    (str "Phase 5 (Cleanup & Absorb-After-Verify) for goal: " goal "\n"
         "- Check git status: inspect any parallel-session uncommitted files (read, lint, test, absorb-after-verify — never discard).\n"
         "- Add/update ADR in docs/adr/ and prune stale refs or build/ leftovers.\n"
         "- Commit and push cleanly on main; verify with git ls-remote.")

    :release
    (str "Phase 6 (Release & Live Deploy Ceremony — AGENTS.md Rule 12) for goal: " goal "\n"
         "- Bump src/bb_agent/version.clj and stamp CHANGELOG.md (## vX.Y.Z - YYYY-MM-DD).\n"
         "- Commit & push main -> verify git ls-remote -> annotated tag -> push tag -> gh release create -> verify gh release view.\n"
         "- Atomically rebuild ~/.local/bin/theseus, kickstart com.theseus.telegram and com.theseus.web, and verify live PIDs.")

    :gate-heal
    (str "Verification gate failed after phase " (some-> prior-summary str) ":\n"
         (or gate-output "") "\n\n"
         "- Fix the lint/test failure cleanly without weakening assertions or adding suppressions.")

    (str "Execute phase " (name phase) " for goal: " goal)))

;; ── Default live runners (injectable for tests) ──────────────────────────────

(defn- parse-findings-count [text]
  (if-let [[_ n] (re-find #"(?i)FINDINGS\s*:\s*(\d+)" (str text))]
    (parse-long n)
    0))

(defn- default-run-agent
  [{:keys [run-id phase role round prompt cfg]}]
  (let [run-turn! (requiring-resolve 'bb-agent.core/run-turn!)
        base-cfg (or cfg (config/load-config))
        sid (str "orch-" run-id "-" (name phase) (when round (str "-r" round)))
        turn (run-turn! (assoc base-cfg
                               :session/id sid
                               :session/shared? true
                               :stream/enabled? false
                               :turn/cancelled? #(cancel-requested? run-id)
                               :max-tool-rounds 72)
                        (str "[Orchestrator Role: " (or role (name phase)) "]\n" prompt))
        final (str (:assistant/final turn))]
    {:ok? (boolean (:turn/ok turn true))
     :findings (parse-findings-count final)
     :summary final}))

(defn- default-run-gate
  [{:keys [cwd]}]
  (let [proc (p/process ["bb" "lint"]
                        {:dir (or cwd (System/getProperty "user.dir"))
                         :in ""
                         :out :string
                         :err :string
                         :continue true})
        res (deref proc 60000 ::timeout)]
    (if (= ::timeout res)
      (do (p/destroy-tree proc)
          {:ok? false :exit 124 :output "bb lint timed out after 60000ms"})
      {:ok? (zero? (:exit res))
       :exit (:exit res)
       :output (str/trim (str (:out res) "\n" (:err res)))})))

;; ── Report renderer ──────────────────────────────────────────────────────────

(defn render-report
  "Render a concise, receipt-backed Markdown executive brief for an orchestrator run."
  [{:keys [run-id goal status failed-phase phases]
    started-at :started/at
    finished-at :finished/at}]
  (let [rows (->> default-phases
                  (keep (fn [ph]
                          (when-let [info (get phases ph)]
                            (str "| `" (name ph) "` | `" (name (:status info)) "` | "
                                 (-> (str (or (:summary info) "—"))
                                     (str/replace #"\s+" " ")
                                     (as-> s (if (> (count s) 100) (str (subs s 0 100) "…") s)))
                                 " |"))))
                  (str/join "\n"))]
    (str "# Autonomous Orchestrator Report — `" run-id "`\n\n"
         "- **Goal:** " goal "\n"
         "- **Status:** `" (name status) "`"
         (when failed-phase (str " (halted at `" (name failed-phase) "`)")) "\n"
         "- **Started:** " (or started-at "—") "\n"
         "- **Finished:** " (or finished-at "—") "\n\n"
         "## Phase Receipts\n\n"
         "| Phase | Status | Summary |\n"
         "|---|---|---|\n"
         rows "\n")))

(defn- write-report! [state]
  (let [rp (report-path (:run-id state))]
    (fs/create-dirs (orch-dir))
    (aio/write-private-file! rp (render-report state))
    rp))

;; ── Phase executors ──────────────────────────────────────────────────────────

(defn- verify-and-heal-gate!
  [state phase {:keys [run-agent run-gate cfg cwd anti-slop? anti-slop-paths]}]
  (let [check-gate (fn []
                     (let [g (run-gate {:phase phase :cwd cwd})]
                       (if (and (:ok? g) anti-slop?)
                         (let [targets (or anti-slop-paths
                                           (when (and cwd (fs/directory? cwd)) [(str cwd)])
                                           ["src/bb_agent/autonomy_wiring.clj"])
                               as-res (anti-slop/scan-paths targets)]
                           (if (:ok? as-res)
                             g
                             {:ok? false
                              :exit 1
                              :output (anti-slop/remediation-prompt (:findings as-res))}))
                         g)))
        g1 (check-gate)]
    (if (:ok? g1)
      {:ok? true :gate g1 :healed? false}
      (do
        (run-agent {:run-id (:run-id state)
                    :phase phase
                    :role "gate-healer"
                    :round 1
                    :cfg cfg
                    :prompt (phase-prompt :gate-heal (:goal state)
                                          {:prior-summary (name phase)
                                           :gate-output (:output g1)})})
        (let [g2 (check-gate)]
          {:ok? (boolean (:ok? g2)) :gate g2 :healed? true})))))

(defn- run-stress-phase!
  [state {:keys [run-agent max-stress-rounds cfg] :or {max-stress-rounds 2}}]
  (loop [round 1
         total-findings 0
         last-summary "clean"]
    (cond
      (cancel-requested? (:run-id state))
      {:status :canceled
       :rounds (dec round)
       :findings total-findings
       :summary (str "canceled before stress round " round)}

      (> round max-stress-rounds)
      {:status :done
       :rounds (dec round)
       :findings total-findings
       :summary (str "completed " (dec round) " stress round(s); last: " last-summary)}

      :else
      (let [scout (run-agent {:run-id (:run-id state)
                              :phase :dogfood-stress
                              :role "stress-scout"
                              :round round
                              :cfg cfg
                              :prompt (phase-prompt :dogfood-stress (:goal state) {:round round})})
            n (long (or (:findings scout) 0))]
        (if (zero? n)
          {:status :done
           :rounds round
           :findings total-findings
           :summary (str "converged clean on round " round ": " (:summary scout))}
          (let [fix (run-agent {:run-id (:run-id state)
                                :phase :dogfood-stress
                                :role "stress-fixer"
                                :round round
                                :cfg cfg
                                :prompt (phase-prompt :stress-fix (:goal state)
                                                      {:round round
                                                       :findings-summary (:summary scout)})})]
            (recur (inc round)
                   (+ total-findings n)
                   (str "fixed " n " finding(s): " (:summary fix)))))))))

(defn- execute-phases!
  [initial-state {:keys [phases run-agent run-gate certify-fn max-stress-rounds release? cfg cwd on-phase on-complete anti-slop? anti-slop-paths]
                  :or {phases default-phases
                       max-stress-rounds 2
                       release? false
                       anti-slop? true}}]
  (let [agent-fn (or run-agent default-run-agent)
        gate-fn (or run-gate default-run-gate)
        cert-fn (or certify-fn #((requiring-resolve 'bb-agent.certification/certify!)
                                 {:run-lint? false :run-roster? false :run-web-graph? false}))
        ctx {:run-agent agent-fn
             :run-gate gate-fn
             :max-stress-rounds max-stress-rounds
             :anti-slop? anti-slop?
             :anti-slop-paths anti-slop-paths
             :cfg cfg
             :cwd cwd}
        final-state
        (reduce
         (fn [st phase]
           (cond
             (cancel-requested? (:run-id st))
             (reduced (save-state! (assoc st
                                          :status :canceled
                                          :finished/at (now-iso))))

             (= :done (get-in st [:phases phase :status]))
             st

             (and (= :release phase) (not release?))
             (save-state! (assoc-in st [:phases :release]
                                    {:status :skipped
                                     :summary "skipped (pass :release? true to cut release)"}))

             (and (= :release phase) release? (not (:certified? (cert-fn))))
             (reduced (save-state! (assoc st
                                          :status :gate-failed
                                          :failed-phase :release
                                          :finished/at (now-iso))))

             :else
             (let [st0 (append-event st :node/started phase)
                   _ (when (and cwd (fs/directory? cwd) (contains? gated-phases phase))
                       (try (time-travel/record-checkpoint! (:run-id st0) cwd (name phase))
                            (catch Exception e
                              (binding [*out* *err*] (println (str "[orchestrator] checkpoint: " (.getMessage e)))))))
                   prior (some-> st0 :phases :gap-analysis :summary)
                   res (if (= :dogfood-stress phase)
                         (run-stress-phase! st0 ctx)
                         (let [r (agent-fn {:run-id (:run-id st0)
                                            :phase phase
                                            :role (name phase)
                                            :round 1
                                            :cfg cfg
                                            :prompt (phase-prompt phase (:goal st0)
                                                                  {:round 1 :prior-summary prior})})]
                           {:status (if (:ok? r true) :done :failed)
                            :summary (:summary r)}))
                   ev-type (if (= :done (:status res)) :node/succeeded :node/failed)
                   st* (save-state! (-> (assoc-in st0 [:phases phase]
                                                  (assoc res :finished/at (now-iso)))
                                        (append-event ev-type phase)))]
               (safe-callback! on-phase {:run-id (:run-id st*)
                                         :phase phase
                                         :status (:status res)
                                         :summary (:summary res)})
               (cond
                 (= :canceled (:status res))
                 (reduced (save-state! (-> st*
                                           (assoc :status :canceled :finished/at (now-iso))
                                           (append-event :run/cancelled nil))))

                 (contains? gated-phases phase)
                 (let [{:keys [ok? gate healed?]} (verify-and-heal-gate! st* phase ctx)
                       st** (save-state! (assoc-in st* [:phases phase :gate]
                                                   {:ok? ok? :exit (:exit gate) :healed? healed?}))]
                   (if ok?
                     st**
                     (reduced (save-state! (-> st**
                                               (assoc :status :gate-failed
                                                      :failed-phase phase
                                                      :finished/at (now-iso))
                                               (append-event :run/failed nil))))))

                 :else st*))))
         (save-state! initial-state)
         phases)
        completed (if (= :running (:status final-state))
                    (save-state! (-> final-state
                                     (assoc :status :done :anti-slop? (boolean anti-slop?) :finished/at (now-iso))
                                     (append-event :run/succeeded nil)
                                     with-timing))
                    (save-state! (with-timing final-state)))
        _ (when (= :done (:status completed))
            (try (review-queue/enqueue! {:title (str "Orchestrator: " (:goal completed))
                                         :author (:run-id completed)
                                         :diff ""})
                 (catch Exception e
                   (binding [*out* *err*] (println (str "[orchestrator] review enqueue: " (.getMessage e)))))))
        rp (write-report! completed)
        result (assoc completed
                      :state-path (state-path (:run-id completed))
                      :report-path rp)]
    (clear-cancel-flag! (:run-id completed))
    (safe-callback! on-complete result)
    result))

;; ── Public API ───────────────────────────────────────────────────────────────

(defn run!
  "Execute Moe's 6-phase autonomous orchestrator workflow for `goal`."
  ([goal] (run! goal {}))
  ([goal {:keys [run-id max-stress-rounds release?]
          :or {max-stress-rounds 2 release? false}
          :as opts}]
   (let [rid (or run-id (new-run-id goal))
         initial {:run-id rid
                  :goal (str goal)
                  :status :running
                  :release? (boolean release?)
                  :max-stress-rounds (long max-stress-rounds)
                  :created-at (now-ms)
                  :started/at (now-iso)
                  :events []
                  :phases {}}]
     (execute-phases! initial opts))))

(defn resume!
  "Resume an interrupted orchestrator run from disk, skipping already-completed phases."
  ([run-id] (resume! run-id {}))
  ([run-id opts]
   (if-let [st (load-state run-id)]
     (do
       (clear-cancel-flag! run-id)
       (execute-phases! (-> st
                            (assoc :status :running :resumed/at (now-iso))
                            (dissoc :cancel-requested?))
                        (merge {:max-stress-rounds (or (:max-stress-rounds st) 2)
                                :release? (boolean (:release? st))}
                               opts)))
     (throw (ex-info (str "Unknown orchestrator run-id: " run-id) {:run-id run-id})))))

(defn launch-async!
  "Start an orchestrator run detached in a background future so chat lanes
   and HTTP requests return immediately. Returns {:run-id :goal :future}."
  ([goal] (launch-async! goal {}))
  ([goal opts]
   (let [rid (or (:run-id opts) (new-run-id goal))
         opts* (assoc opts :run-id rid)
         f (future
             (try
               (run! goal opts*)
               (catch Throwable t
                 {:run-id rid :status :failed :error (.getMessage t)})))]
     {:run-id rid :goal (str goal) :future f})))

(defn handle-command!
  "Shared chat command handler for `/orchestrate` (used by both Telegram and Web Deck):
   - `/orchestrate status [run-id]`
   - `/orchestrate stop <run-id>`
   - `/orchestrate resume <run-id>`
   - `/orchestrate <goal> [--release]`"
  [text {:keys [chat-id thread-id on-phase on-complete]}]
  (let [raw (str/trim (str (or text "")))
        arg (str/trim (str/replace raw #"^/orchestrate(?:@\S+)?\s*" ""))]
    (cond
      (or (str/blank? arg) (= "help" arg))
      (str "🎛️ Orchestrator — Moe's 6-phase autonomous loop:\n"
           "• `/orchestrate <goal>` — launch detached (gap-analysis → TDD → stress → polish → cleanup)\n"
           "• `/orchestrate <goal> --release` — include Rule 12 release + live deploy\n"
           "• `/orchestrate status [run-id]` — inspect runs\n"
           "• `/orchestrate resume <run-id>` — resume interrupted run\n"
           "• `/orchestrate stop <run-id>` — cooperatively cancel active run")

      (or (= "status" arg) (str/starts-with? arg "status "))
      (let [rid (str/trim (subs arg (min (count arg) 6)))]
        (if (seq rid)
          (if-let [st (load-state rid)]
            (render-report st)
            (str "❓ Unknown orchestrator run: `" rid "`"))
          (let [runs (take 8 (list-runs))]
            (if (seq runs)
              (str "🎛️ Orchestrator runs:\n"
                   (str/join "\n"
                             (map (fn [r]
                                    (str "• `" (:run-id r) "` [" (name (or (:status r) :unknown)) "] — " (:goal r)))
                                  runs)))
              "No orchestrator runs yet — `/orchestrate <goal>` to launch one."))))

      (str/starts-with? arg "stop ")
      (let [rid (str/trim (subs arg 5))]
        (if (request-stop! rid)
          (str "🛑 Stop requested for orchestrator `" rid "` (will halt cleanly before next phase).")
          (str "❓ Unknown orchestrator run: `" rid "`")))

      (str/starts-with? arg "resume ")
      (let [rid (str/trim (subs arg 7))]
        (if (load-state rid)
          (do
            (future
              (try
                (resume! rid {:on-phase on-phase :on-complete on-complete})
                (catch Throwable e (recovered/report! :bb-agent.orchestrator/handle-command! e))))
            (str "▶️ Resuming orchestrator `" rid "` in the background."))
          (str "❓ Unknown orchestrator run: `" rid "`")))

      :else
      (let [release? (str/includes? arg "--release")
            goal (str/trim (str/replace arg #"--release" ""))
            {:keys [run-id]} (launch-async!
                              goal
                              (cond-> {:release? release?
                                       :on-phase on-phase
                                       :on-complete on-complete}
                                chat-id (assoc :notify {:chat-id chat-id :thread-id thread-id})))]
        (str "🚀 Orchestrator `" run-id "` launched detached"
             (when release? " (with release ceremony)")
             ": " goal
             "\nUse `/orchestrate status " run-id "` or `/orchestrate stop " run-id "`.")))))

(defn generate-workflow-script
  "Emit a ready-to-run Clojure script for Theseus's native `run_workflow` tool
   encoding Moe's exact 6-phase operator loop."
  ([goal] (generate-workflow-script goal {}))
  ([goal {:keys [max-stress-rounds release?]
          :or {max-stress-rounds 2 release? false}}]
   (str "(do\n"
        "  (def goal " (pr-str (str goal)) ")\n"
        "  (phase \"gap-analysis\")\n"
        "  (def gap (agent (str \"Perform a Rich Hickey Gap Analysis vs OpenCrabs for: \" goal\n"
        "                       \". Save tables to docs/ and return P0 recommendations.\")\n"
        "                  {:role \"architect\" :max-rounds 24}))\n"
        "  (phase \"implement\")\n"
        "  (def impl (agent (str \"Implement P0 recommendations with Red/Green TDD (Babashka, zero new deps):\\n\" gap)\n"
        "                   {:role \"implementer\" :max-rounds 36}))\n"
        "  (phase \"dogfood-stress\")\n"
        "  (def stress\n"
        "    (pipeline (range 1 " (inc (long max-stress-rounds)) ")\n"
        "      (fn [round]\n"
        "        (let [scout (agent (str \"Adversarial stress round \" round \" for: \" goal\n"
        "                                \". Probe live logs, races, timeouts. End with FINDINGS: N.\")\n"
        "                           {:role \"stress-scout\" :max-rounds 24})]\n"
        "          (agent (str \"Fix all concrete findings with Red/Green TDD:\\n\" scout)\n"
        "                 {:role \"stress-fixer\" :max-rounds 30})))))\n"
        "  (phase \"polish\")\n"
        "  (def polish (agent (str \"Second-pass fresh-eyes polish on git diff & adjacent seams for: \" goal)\n"
        "                     {:role \"polisher\" :max-rounds 24}))\n"
        "  (phase \"cleanup\")\n"
        "  (def cleanup (agent \"Clean up repo: absorb-after-verify parallel work (Rule 2), update ADR, verify bb lint & clean git status.\"\n"
        "                      {:role \"cleaner\" :max-rounds 24}))\n"
        (when release?
          (str "  (phase \"release\")\n"
               "  (def rel (agent \"Cut release per AGENTS.md Rule 12: bump version.clj + CHANGELOG.md, push, tag, gh release, rebuild binary, kickstart daemons.\"\n"
               "                  {:role \"releaser\" :max-rounds 30}))\n"))
        "  {:goal goal :gap gap :impl impl :stress stress :polish polish :cleanup cleanup"
        (when release? " :release rel") "})\n")))

(defn -main [& args]
  (let [[cmd & more] args]
    (case cmd
      "run"
      (let [release? (boolean (some #{"--release"} more))
            goal (->> more (remove #{"--release"}) (str/join " "))]
        (when (str/blank? goal)
          (println "Usage: bb orchestrate run \"<goal>\" [--release]")
          (System/exit 2))
        (let [res (run! goal {:release? release?})]
          (println (str "orchestrator " (:run-id res) " -> " (name (:status res))))
          (println (str "report: " (:report-path res)))
          (when-not (= :done (:status res)) (System/exit 1))))

      "resume"
      (let [rid (first more)]
        (when (str/blank? rid)
          (println "Usage: bb orchestrate resume <run-id>")
          (System/exit 2))
        (let [res (resume! rid {})]
          (println (str "orchestrator " (:run-id res) " -> " (name (:status res))))
          (println (str "report: " (:report-path res)))
          (when-not (= :done (:status res)) (System/exit 1))))

      "status"
      (let [rid (first more)]
        (if rid
          (println (pr-str (load-state rid)))
          (let [dir (orch-dir)]
            (if (fs/directory? dir)
              (doseq [f (sort (fs/glob dir "*.edn"))]
                (let [s (aio/read-edn-safe (str f) nil)]
                  (println (str (:run-id s) "  " (name (or (:status s) :unknown)) "  " (:goal s)))))
              (println "No orchestrator runs yet.")))))

      "script"
      (let [release? (boolean (some #{"--release"} more))
            goal (->> more (remove #{"--release"}) (str/join " "))]
        (println (generate-workflow-script (if (str/blank? goal) "Improve Theseus" goal)
                                           {:release? release?})))

      (do
        (println "Usage: bb orchestrate <run|resume|status|script> [args...]")
        (System/exit 2)))))
