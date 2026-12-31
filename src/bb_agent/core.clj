(ns bb-agent.core
  (:require [bb-agent.recovered-failure :as recovered]
            [bb-agent.archetypes :as archetypes]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.brain :as brain]
            [bb-agent.circuit-breaker :as cb]
            [bb-agent.compression :as compression]
            [bb-agent.cost-guard :as cost-guard]
            [bb-agent.call-memo :as call-memo]
            [bb-agent.doom-loop :as doom-loop]
            [bb-agent.error-classifier :as ec]
            [bb-agent.fallback :as fallback]
            [bb-agent.gaslighting :as gas]
            [bb-agent.loop-break :as loop-break]
            [bb-agent.memory :as memory]
            [bb-agent.model :as model]
            [bb-agent.pending-turns :as pending-turns]
            [bb-agent.plan :as plan]
            [bb-agent.prefetch :as prefetch]
            [bb-agent.progress-guard :as progress-guard]
            [bb-agent.provider :as provider]
            [bb-agent.queued-fold :as queued-fold]
            [bb-agent.redact :as redact]
            [bb-agent.retry :as retry]
            [bb-agent.saver-mode :as saver]
            [bb-agent.security :as sec]
            [bb-agent.semantic-memory :as semantic-memory]
            [bb-agent.session :as session]
            [bb-agent.session-journal :as journal]
            [bb-agent.session-ops :as session-ops]
            [bb-agent.skill :as skill]
            [bb-agent.subagent :as subagent]
            [bb-agent.tool :as tool]
            [bb-agent.tool-repeat :as tool-repeat]
            [bb-agent.tools :as tools]
            [bb-agent.truncation :as trunc]
            [bb-agent.turn-integrity :as ti]
            [bb-agent.turn-signals :as turn-signals]
            [bb-agent.usage :as usage]
            [clojure.string :as str]))

(def ^:private default-max-tool-rounds 24)
(def ^:private default-max-turn-ms nil)

(def ^:private default-nudge-final-rounds
  "Extension window when the budget runs out: one converge-NOW message
  instead of an instant death (the OpenCrabs nudge, ported in-turn)."
  10)

(defn- checkpoint-nudge-message
  "Periodic checkpoint for long turns: refocus before the budget burns."
  [consumed max-rounds]
  (str "\u26a1 Checkpoint \u2014 you've used " consumed " of " max-rounds " tool rounds. "
       "Take stock before continuing: what's done, what remains? Prioritize "
       "the fastest path to finishing; avoid re-reading files you already "
       "know or re-running exploratory commands. If you still need several "
       "read-only probes (grep, ls, cat, sed), batch them into one sticky repl_eval "
       "or single script instead of one call each — never micro-slice files with sed -n."))

(defn- final-nudge-message
  "The extension window's opening message: converge now."
  [rounds]
  (str "\u26a1 Final " rounds " rounds \u2014 the turn will END when they're gone. "
       "Converge NOW: finish any in-flight writes with what you already "
       "know, then produce the final answer. No new exploration."))

(defn recon-paralysis-nudge
  "Fire after 3, 6, and 10 read/shell rounds with zero file mutations on an
   implementation prompt, breaking scratch-probe/recon paralysis."
  [consumed prompt tool-requests]
  (when (and (contains? #{3 6 10} consumed)
             (string? prompt)
             (boolean (re-find #"(?i)\b(fix|add|implement|update|edit|refactor|close|port|transpile|write|create|enforce|replace|remove|build|migrate)\b" prompt))
             (not-any? #(contains? #{"edit_file" "write_file" "run_workflow"} (:tool/name %))
                       tool-requests))
    (if (>= consumed 10)
      (str "\u26a1 HARD STOP on recon \u2014 " consumed " rounds with 0 file edits on an implementation task. "
           "Do NOT run another shell/read_file call. Use the edit form for your active mode: "
           "in `:codemode` emit ONE `run_workflow` with `(edit-many [{:path p :old a :new b}])` or `(t/edit-file {:path p :old a :new b})`, "
           "plus `(verify-changed! dir)`; in `:hybrid` emit `edit_file` / `write_file` with `:verify_cmd`. "
           "Do not write scratch scripts to `/tmp` (denied: unsafe path). Let compiler/test diagnostics guide any follow-up.")
      (str "\u26a1 Recon-Paralysis Guard \u2014 you've spent " consumed " rounds with 0 file edits on an implementation task. "
           "STOP exploring or probing scratch dirs. Make ONE edit NOW and let real compiler/test diagnostics guide the fix: "
           "in `:codemode` emit ONE `run_workflow` with `(edit-many [{:path p :old a :new b}])` or `(t/edit-file {:path p :old a :new b})` "
           "(every entry needs `:path`; never `edit_file {:files [...]}`); in `:hybrid` emit `edit_file` / `write_file` "
           "with `:verify_cmd`. Do not write scratch scripts to `/tmp` (denied: unsafe path)."))))

(def ^:private budget-cliff-edit-tools
  #{"write_file" "edit_file" "clj_edit" "apply_patch"})

(def ^:private budget-cliff-read-tools
  #{"read_file" "search" "list_files" "git_diff" "git_log" "run_workflow"})

(def ^:private budget-cliff-test-cmd-re
  #"(?i)(?:test|lint|check|verify)")

(defn turn-budget-cliff-counts
  "Count edits, reads, and test/verify runs from a turn's `:tool/requests`."
  [tool-requests]
  (reduce
   (fn [acc req]
     (let [tname (:tool/name req)
           args (:tool/args req)]
       (cond-> acc
         (contains? budget-cliff-edit-tools tname)
         (update :edits-count inc)

         (contains? budget-cliff-read-tools tname)
         (update :read-count inc)

         (or (= "repl_eval" tname)
             (and (= "shell" tname)
                  (boolean (re-find budget-cliff-test-cmd-re
                                    (str (or (:command args) (:cmd args) (:commands args) args ""))))))
         (update :tests-run-count inc))))
   {:edits-count 0 :read-count 0 :tests-run-count 0}
   (or tool-requests [])))

(def ^:private default-loop-guard-threshold 3)

(defn- canonical-args
  "Stable identity for a tool call's args — repetition detection keys on
   this, so key order and formatting must not matter."
  [args]
  (pr-str (if (map? args) (sort-by (comp str key) args) args)))

(def ^:private default-loop-guard-nudge-threshold 2)

(defn- loop-guard-nudge-message
  "The warning a repeated call gets BEFORE the kill line — OpenCrabs parity
   (moe 2026-09-07: the loop guard should nudge on identical repeats, not
   only end the turn). Skipping execution is the point: the result cannot
   change, and the model must confront the warning as its tool result."
  [tool-name occurrence kill-threshold]
  (str "⚠️ Loop guard notice: `" tool-name "` has now been called " occurrence
       " times with identical arguments — the result will not change. "
       "STOP repeating it: use the result you already have, change your "
       "approach, or produce the final answer now. The next identical call "
       "ENDS this turn (limit " kill-threshold ")."))

(def ^:private default-reasoning-nudge-threshold 3)

(defn- reasoning-nudge-message
  "The model produced reasoning but neither an answer nor a tool call —
   the provider normalizes reasoning away, so it arrives as an empty round.
   Nudge it to converge instead of killing the turn on the first one
   (moe 2026-09-07: nudge when the model reasons without answering)."
  [streak threshold]
  (str "⚠️ You produced reasoning but no answer and no tool calls. "
       "Converge NOW: either call a tool to make concrete progress, or "
       "write the final answer. Empty round " streak " of " (dec threshold)
       " — the next one ends this turn."))

(defn- reasoning-death-message [streak]
  (str "⚠️ Turn ended: the model produced reasoning without answering or "
       "calling a tool " streak " rounds in a row. Narrow or rephrase the "
       "request."))

(def ^:private provider-breaker
  "Shared per-provider breaker threaded through retry calls. The
  breaker modules stay pure; this atom is the one mutable seam."
  (atom (cb/breaker 5 30)))

(defn- complete-retrying
  "Wrap provider/complete with retry/backoff + the shared breaker.
  config.edn may override retry knobs via a `:retry` map. The turn's
  :status/emit is threaded in as the retry announcer: backoff is
  liveness, not silence, and a caller that judges liveness by silence
  (goal authoring's idle clock) must see the difference. The emit
  guard lives in retry/with-retries, which owns never-throws."
  [cfg provider request]
  (let [bkey (if-let [m (:model request)] [provider m] provider)
        opts (cond-> (-> (retry/defaults)
                         (merge (:retry cfg))
                         (assoc :breaker @provider-breaker
                                :breaker-key bkey))
               (:status/emit cfg) (assoc :emit (:status/emit cfg)))
        result (retry/with-retries opts #(provider/complete provider request))]
    (let [now-secs (quot (System/currentTimeMillis) 1000)]
      (case (:outcome result)
        :success
        (swap! provider-breaker cb/record-success bkey)
        :exhausted
        (swap! provider-breaker
               (fn [br]
                 (reduce (fn [b _] (cb/record-failure b bkey now-secs))
                         br
                         (range (max 1 (long (or (:attempts result) 1)))))))
        (when-let [status (get-in (:breaker result) [:statuses bkey])]
          (swap! provider-breaker assoc-in [:statuses bkey] status))))
    (case (:outcome result)
      :success (:value result)
      :breaker-open (throw (ex-info (str "Provider circuit breaker open for " bkey)
                                    {:provider provider :breaker-key bkey :outcome :breaker-open}))
      (throw (:error result)))))

(defn- request-for [base step]
  (-> base
      (assoc :provider (:provider step))
      (assoc :model (:model step))
      (assoc :provider/config (:provider/config step))))

(defn- provider-config-for [cfg p]
  (let [pcfg (or (get-in cfg [:providers p]) {})
        timeout-ms (or (:timeout-ms pcfg)
                       (:timeout-ms cfg)
                       provider/default-timeout-ms)
        override (:reasoning-effort/override cfg)]
    (cond-> (assoc pcfg :timeout-ms timeout-ms)
      override
      (assoc :reasoning-effort override)

      (and (nil? override) (:reasoning-effort cfg) (nil? (:reasoning-effort pcfg)))
      (assoc :reasoning-effort (:reasoning-effort cfg)))))

(defn- fallback-steps [cfg base-request]
  (let [primary {:provider (:provider base-request)
                 :model (:model base-request)
                 :provider/config (:provider/config base-request)}]
    (into [primary]
          (map (fn [fb]
                 (let [p (keyword (:provider fb))
                       pcfg (provider-config-for cfg p)
                       pcfg (if-let [fb-timeout (:timeout-ms fb)]
                              (assoc pcfg :timeout-ms fb-timeout)
                              pcfg)]
                   {:provider p
                    :model (:model fb)
                    :provider/config pcfg})))
          (:provider/fallbacks cfg))))

(defonce ^:private sticky-fallbacks (atom {}))

(defn- complete-chain
  "Primary provider first (retries + breaker intact), then
  :provider/fallbacks as data — each step guarded against cross-provider
  model leaks and reordered when a fallback earns session stickiness."
  [cfg base-request]
  (let [raw-steps (fallback-steps cfg base-request)
        primary-p (:provider base-request)
        guarded (mapv #(fallback/guard-model-leak % primary-p (:providers cfg)) raw-steps)
        steps (fallback/reorder-with-sticky sticky-fallbacks (:session/id cfg) guarded)]
    (if (= 1 (count steps))
      (complete-retrying cfg (:provider base-request) base-request)
      (let [on-switch (when-let [emit (:status/emit cfg)]
                        (fn [ev]
                          (try (emit (assoc ev :status :fallback/switch))
                               (catch Exception e (recovered/report! :bb-agent.core/complete-chain e)))))
            res (fallback/try-chain steps
                                    #(complete-retrying cfg (:provider %)
                                                        (request-for base-request %))
                                    []
                                    (when on-switch {:on-switch on-switch}))]
        (when (and (map? res) (seq (:fallback/tried res)) (:fallback/served-by res))
          (fallback/record-rescue! sticky-fallbacks (:session/id cfg)
                                   {:provider (:fallback/served-by res)
                                    :model (:fallback/model res)}))
        res))))

(defn- awaiting-human?
  "True when every result in the round is a denial a HUMAN can lift — the
   approval gate, with a request genuinely pending. A constitution veto is
   not one: nothing is waiting, and the denial's own text says 'recover
   instead of stopping'. Ending the turn there is a dead end the model
   cannot see around, and in a detached lane (goal authoring, a cron
   schedule) there is nobody to reply at all.

   2026-09-11: goal authoring ran 56 rounds / 24 min, was denied one
   `cat config.edn` by deny-secrets, and the turn ended with 'needs your
   approval' — a message no one could act on. The workspace recorded
   :result :authored and no project.edn existed. The short-circuit's real
   meaning is 'a human is needed', so it now asks that question instead of
   'was anything denied'."
  [results]
  (and (seq results)
       (every? #(and (= :denied (:status %))
                     (= :approval (:denial/source %)))
               results)))

(defn- tool-results-summary
  "The user-facing line when every tool call was denied: a clean sentence,
   never raw EDN. The provider wire keeps its own format; this text is the
   reply the human reads."
  [results]
  (let [names (->> results (map :tool/name) distinct (str/join ", "))]
    (str "🚫 " names " needs your approval — it's waiting right now. "
         "Reply `approve` (or tap Allow on the request) to let it run, "
         "`deny` to refuse. The request stays open for up to 10 minutes.")))

(defn- safe-emit
  "Best-effort status event. A broken status surface must never kill the turn.
   Swallows RejectedExecutionException during graceful JVM shutdown."
  [cfg event]
  (when-let [emit (:status/emit cfg)]
    (try
      (emit event)
      (catch Exception e
        (when-not (str/includes? (.getName (class e)) "RejectedExecutionException")
          (binding [*out* *err*]
            (println (str "status emit failed: " (.getMessage e)))))))))

(defn- memory-system-message [matches]
  {:role :system
   :content (str "Relevant memories:\n"
                 (str/join "\n" (map :memory/text matches)))})

(defn- semantic-system-message [context]
  {:role :system :content context})

(defn- brain-system-message [brain]
  {:role :system
   :content (str "Agent brain (identity & conventions):\n" brain)})

(defn- history-messages
  "Prior session turns as alternating user/assistant wire messages.
   Bounded by dynamic model-aware budget (or explicit :history-budget-chars):
   over budget, old turns are incrementally compacted via durable checkpoints
   in bb-agent.compression so unchanged history is never re-summarized."
  ([cfg session-id] (history-messages cfg session-id 0))
  ([cfg session-id overhead-chars]
   (when session-id
     (let [indexed-turns (->> (session/load-turns session-id)
                              (map-indexed (fn [idx t] (assoc t :turn/index idx)))
                              (filter (fn [{:keys [user/input assistant/final]}]
                                        (and (seq input) (seq final))))
                              vec)
           pairs (->> indexed-turns
                      (mapcat (fn [{:keys [user/input assistant/final]}]
                                [{:role :user :content input}
                                 {:role :assistant :content final}]))
                      vec)]
       (when (seq pairs)
         (let [budget (compression/history-budget-chars cfg overhead-chars)]
           (if (<= (compression/count-chars pairs) budget)
             pairs
             (compression/compress-session-turns!
              session-id
              indexed-turns
              {:tail-char-budget (max 200 (quot budget 4))
               :min-delta-turns (long (or (:compression/min-delta-turns cfg) 4))
               :async? (not (false? (:compression/async? cfg)))
               :max-unsummarized-chars (long (Math/round (* 1.5 (double budget))))
               :call-llm-fn (fn [prompt]
                              (:content
                               (complete-chain
                                (assoc cfg :reasoning-effort/override (or (:compression/reasoning-effort cfg) "low"))
                                {:provider (:provider cfg)
                                 :model (:model cfg)
                                 :messages [{:role :user :content prompt}]
                                 :provider/config (provider-config-for
                                                   (assoc cfg :reasoning-effort/override (or (:compression/reasoning-effort cfg) "low"))
                                                   (:provider cfg))})))}))))))))

(defn- skills-system-message [skills-ctx]
  {:role :system
   :content skills-ctx})

(defn- initial-messages [prompt memory-matches semantic-ctx brain-ctx skills-ctx history]
  (cond-> []
    (seq memory-matches) (conj (memory-system-message memory-matches))
    semantic-ctx (conj (semantic-system-message semantic-ctx))
    (seq brain-ctx) (conj (brain-system-message brain-ctx))
    (seq skills-ctx) (conj (skills-system-message skills-ctx))
    true (into (or history []))
    true (conj {:role :user :content prompt})))

(defn- tool-call-message [tool-requests]
  {:role :assistant
   :tool/requests tool-requests})

(defn- tool-result-message [tool-results]
  {:role :tool
   :content (pr-str tool-results)
   :tool/results tool-results})

(defn- append-tool-round [turn response tool-results]
  (-> turn
      (update :tool/requests into (or (:tool/requests response) []))
      (update :tool/results into tool-results)))

(defn- continue-messages [messages response tool-results]
  (cond-> messages
    (seq (:tool/requests response)) (conj (tool-call-message (:tool/requests response)))
    (seq tool-results) (conj (tool-result-message tool-results))))

(defn- finish-turn [id cfg prompt memory-matches semantic-ctx turn final-content usage]
  (let [completed (cond-> (assoc turn
                                 :session/id id
                                 :user/input prompt
                                 :provider (or (:provider turn) (:provider cfg))
                                 :model (:model cfg)
                                 :memory/backend (memory/backend)
                                 :memory/matches memory-matches
                                 :semantic/context semantic-ctx
                                 :assistant/final final-content)
                    (:turn/started-at-ms turn)
                    (assoc :turn/duration-ms (- (System/currentTimeMillis) (long (:turn/started-at-ms turn))))
                    (:context/telemetry cfg) (assoc :context/telemetry (:context/telemetry cfg)))]
    (session/touch-metadata! id cfg)
    (session/append-turn! id completed)
    (journal/clear-round-wal! id)
    (journal/set-run-state! id :idle)
    (when (and (semantic-memory/enabled? cfg)
               (not (:session/shared? cfg)))
      (semantic-memory/index-session! id))
    ;; Test doubles are not usage: a :fake provider turn stays out of the
    ;; live ledger. 441 fixture events once rode test-suite runs into the
    ;; real usage.edn and bent every rate the RSI digest computed — the
    ;; goal runner's own act gates wrote them, 12 per attempt.
    (when (not= :fake (or (:provider turn) (:provider cfg)))
      (let [prev-prompts (when id
                           (mapv :user/input (take-last 4 (butlast (session/load-turns id)))))
            signals (turn-signals/extract-turn-signals
                     {:prompt prompt
                      :prev-prompts prev-prompts
                      :tool-results (:tool/results completed)})]
        (usage/append-event!
         (cond-> (usage/event {:session-id id
                               :provider (or (:provider turn) (:provider cfg))
                               :model (or (:fallback/model turn) (:model cfg))
                               :prompt prompt
                               :final final-content
                               :usage usage
                               :fallback-tried (not-empty (:fallback/tried turn))
                               :fallback-served (:fallback/served-by turn)
                               :fallback-model (:fallback/model turn)
                               :self-healed (:turn/self-healed? completed)
                               :self-heal-attempts (:turn/self-heal-attempts completed)
                               :ok (:turn/ok completed true)
                               :signals signals})
           (:turn/archetype completed) (assoc :turn/archetype (:turn/archetype completed))
           true (assoc :tools/mode (or (:tools/mode cfg) :classic)
                       :tool/calls (count (:tool/results completed)))))))
    (aw/on-turn-finished! cfg prompt completed)
    completed))

(defn- vision-chain-cfg
  "Image turns with :vision-chain configured: each entry {:provider .. :model ..}
   becomes a chain step, resolved against :providers like any fallback entry.
   The head serves as primary; the tail prepends the generic :provider/fallbacks.
   Resolution is per-request — a vision model's death advances the chain instead
   of killing the turn. No chain (or no images): cfg unchanged, the legacy
   single :vision-model path."
  [cfg]
  (let [chain (:vision-chain cfg)]
    (if (and (seq (:user/images cfg)) (seq chain))
      (let [entries (mapv (fn [{:keys [provider model]}]
                            {:provider (keyword provider) :model model})
                          chain)
            head (first entries)]
        (-> cfg
            (assoc :provider (:provider head)
                   :model (:model head)
                   :provider/fallbacks (into (vec (rest entries))
                                             (:provider/fallbacks cfg)))))
      cfg)))

(def ^:private default-phantom-nudge-threshold 2)

(defn- phantom-tool-text
  "The tool name when trimmed content IS a bare tool call — exactly a known
   tool name (`write_file`) or a call shape (`write_file(...)`,
   `write_file {...}`). Prose mentioning tools never matches: a false
   positive would nudge a legitimate final answer."
  [content]
  (when (string? content)
    (let [t (str/trim content)]
      (some (fn [d]
              (let [name (get-in d [:function :name])]
                (when (and name
                           (or (= t name)
                               (and (str/starts-with? t (str name "("))
                                    (str/ends-with? t ")"))
                               (and (str/starts-with? t (str name " {"))
                                    (str/ends-with? t "}"))))
                  name)))
            tools/definitions))))

(defn- phantom-nudge-message [tool-name streak threshold]
  (str "⚠️ You emitted `" tool-name "` as plain message text — that is not a tool call. "
       "Tool calls must go through the tool channel; text shaped like a call does nothing. "
       "Re-emit it as a proper tool call, or answer in prose if you meant to explain. "
       "Phantom text-call " streak " of " threshold
       " — after that, text like this is accepted as the final answer."))

(defn- turn-cancelled? [cfg]
  (when-let [c (or (:turn/cancel? cfg) (:turn/cancelled? cfg))]
    (boolean (if (fn? c) (c) @c))))

(defn- mid-sentence-eos-cut?
  "Conservative trigger for mid-sentence EOS continuation on finish_reason=stop:
   requires >=40 chars so short replies ('pong', '42') never false-trigger, plus
   either a usage gap, unclosed code fence, or dangling conjunction/preposition."
  [content usage]
  (and (string? content)
       (>= (count (str/trim content)) 40)
       (trunc/looks-truncated-mid-sentence content)
       (or (trunc/usage-gap? content usage)
           (odd? (count (re-seq #"(?m)^\s*```" content)))
           (boolean (re-find #"(?i)\b(?:and|or|but|because|however|therefore|which|that|where|when|while|if|so|to|for|with|from|into|of|in|on|at|the|a|an)\s*$"
                             (str/trimr content))))))

(def ^:private cacheable-read-tools
  #{"read_file" "search" "list_files" "git_status" "git_diff" "git_log"
    "document_read" "read_session_turns" "query_graph" "repo_map"})

;; How many recent tool rounds stay verbatim in live context before older ones
;; collapse to breadcrumbs. 6 was tight enough that a multi-file investigation
;; lost its own Round-1 file reads mid-turn and re-read them in a loop; 14 keeps
;; the active working set intact (overflow recovery still prunes to 2 if needed).
(def ^:private live-tool-keep-recent 14)

(defn- prefix-fingerprint
  "Stable SHA-256 fingerprint of the leading system messages + active tool schemas
   so multi-round turns can measure KV-cache prefix stability."
  [request-messages round-tools]
  (let [lead-sys (take-while #(= :system (:role %)) request-messages)
        md (java.security.MessageDigest/getInstance "SHA-256")
        raw (str (pr-str (vec lead-sys)) "\n" (pr-str round-tools))]
    (.update md (.getBytes raw "UTF-8"))
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest md)))))

(defn adaptive-reasoning-effort
  "Select Round-1 reasoning effort from `base-effort` and `prompt`:
   - Preserves explicit \"max\" or nil.
   - Trivial short checks (<60 chars starting with status/ping/check/list/etc.) -> \"low\".
   - Hard architecture/debugging/security/audit/long prompts (>=300 chars) -> \"high\".
   - Everything else keeps `base-effort` (e.g. \"medium\")."
  [base-effort prompt]
  (let [eff (some-> base-effort str str/trim str/lower-case)
        s (str/trim (str (or prompt "")))]
    (cond
      (or (nil? eff) (str/blank? eff) (= "max" eff)) base-effort
      (and (< (count s) 60)
           (boolean (re-find #"(?i)^\s*(ping|status|check|list|show|restart|hi|hello|version|health|ok\?)\b" s)))
      "low"
      (or (>= (count s) 300)
          (boolean (re-find #"(?i)\b(architect|architecture|debug|diagnose|refactor|security|audit|race|deadlock|gap\s+analysis|design|root\s+cause|memory\s+leak|concurrency|migrate|performance)\b" s)))
      "high"
      :else base-effort)))

(defn escalate-reasoning-effort
  "Step reasoning effort up one gear when a turn hits a real snag."
  [effort]
  (case (some-> effort str str/trim str/lower-case)
    "low" "high"
    "medium" "high"
    "high" "max"
    effort))

(defn step-down-reasoning-effort
  "Step reasoning effort down when a model burns its output budget on internal
   reasoning without emitting content or tool calls (ADR 0265)."
  [effort]
  (case (some-> effort str str/trim str/lower-case)
    "max" "medium"
    "high" "medium"
    "medium" "low"
    "low"))

(defn resolve-turn-cwd
  "Prefer an explicit caller `:cwd` on `cfg`; otherwise use persisted session
   `metadata` `:cwd` only if that directory still exists on disk."
  [cfg metadata]
  (let [explicit (:cwd cfg)
        meta-cwd (:cwd metadata)]
    (cond
      (and (string? explicit) (not (str/blank? explicit))) explicit
      (and (string? meta-cwd) (not (str/blank? meta-cwd))
           (.isDirectory (java.io.File. ^String meta-cwd))) meta-cwd
      :else nil)))

(defn run-turn-body! [cfg prompt]
  (redact/register-config-secrets! cfg)
  (let [turn-t0 (System/currentTimeMillis)
        cfg0 (model/effective-config cfg)
        auto-sw (model/maybe-auto-switch! cfg0 prompt)]
    (if (:switch-only? auto-sw)
      {:assistant/final (str "🤖 Session model switched: " (or (:from auto-sw) "default")
                             " → " (:to auto-sw) " (persisted for this session).")
       :model (:to auto-sw)
       :model/auto-switched (select-keys auto-sw [:from :to])
       :turn/ok true
       :tool/requests []
       :tool/results []}
      (let [cfg (:cfg auto-sw)
        cfg (vision-chain-cfg cfg)
        saver-state (saver/evaluate cfg)
        cfg (saver/apply-cfg cfg saver-state)
        max-rounds (or (:max-tool-rounds cfg) (:max-rounds cfg) default-max-tool-rounds)
        max-turn-ms (if (contains? cfg :max-turn-ms) (:max-turn-ms cfg) default-max-turn-ms)
        own-deadline-ms (when (and (number? max-turn-ms) (pos? (long max-turn-ms)))
                          (+ (System/currentTimeMillis) (long max-turn-ms)))
        parent-deadline-ms (when (number? (:turn/deadline-ms cfg))
                             (long (:turn/deadline-ms cfg)))
        turn-deadline-ms (cond
                           (and own-deadline-ms parent-deadline-ms) (min own-deadline-ms parent-deadline-ms)
                           own-deadline-ms own-deadline-ms
                           parent-deadline-ms parent-deadline-ms
                           :else nil)
        deadline-expired? (fn []
                            (boolean (and turn-deadline-ms
                                          (>= (System/currentTimeMillis) turn-deadline-ms))))
        nudge-interval (:nudge-interval cfg)
        nudge-final-rounds (or (:nudge-final-rounds cfg) default-nudge-final-rounds)
        id (:session/id cfg)
        user-images (:user/images cfg)
        metadata (session/load-metadata id)
        cfg (session-ops/apply-session-overrides cfg metadata)
        model (cond
                (and (seq user-images) (seq (:vision-chain cfg)))
                (:model cfg)
                (and (seq user-images) (:vision-model cfg))
                (:vision-model cfg)
                :else (:model cfg))
        resolved-cwd (resolve-turn-cwd cfg metadata)
        cfg (-> cfg
                (cond-> resolved-cwd (assoc :cwd resolved-cwd)
                        (:reasoning-effort cfg)
                        (assoc :reasoning-effort (adaptive-reasoning-effort (:reasoning-effort cfg) prompt)))
                ;; Record the model that will actually serve the turn —
                ;; image turns use :vision-model, and usage stats must not
                ;; credit the primary model for a fallback/vision serving.
                (assoc :model model))
        shared? (:session/shared? cfg)
        mem-fut (when-not shared? (future (memory/attach-memories prompt)))
        sem-fut (when-not shared? (future (semantic-memory/attach-context prompt cfg)))
        brain-fut (future (brain/load-brain-context))
        skills-fut (future (skill/skills-summary))
        pf-fut (when (not= false (:prefetch/enabled? cfg))
                 (future (prefetch/prefetch-block prompt (:cwd cfg) id)))
        memory-matches (if mem-fut @mem-fut [])
        semantic-ctx (when sem-fut @sem-fut)
        brain-ctx @brain-fut
        skills-ctx @skills-fut
        ;; One registry decision per turn, from config: optional capabilities
        ;; (web_search, browser_read, a2a_task) stay dormant unless
        ;; :tools/enable-optional opts them in (owner directive 2026-11-12).
        raw-active-tools (tools/active-definitions cfg)
        enriched (aw/enrich-turn-context cfg prompt raw-active-tools {:skip-telemetry? true})
        active-tools (:tools enriched)
        cfg (assoc cfg
                   :mode (:mode enriched)
                   :time-travel/checkpointed? (:checkpointed-atom enriched))
        overhead-chars (+ (count (str (or brain-ctx "")))
                          (count (str (or semantic-ctx "")))
                          (count (str (or skills-ctx "")))
                          (count (str (or (:extra-system enriched) "")))
                          (reduce + 0 (map #(count (str (:memory/text % "")))
                                           memory-matches)))
        live-budget (compression/history-budget-chars cfg overhead-chars)
        plan-ctx (plan/plan-state-block id)
        wal-recovery (when id (journal/format-wal-recovery (journal/read-round-wal id)))
        _ (when id (journal/set-run-state! id :running))
        hist-msgs (history-messages cfg id overhead-chars)
        base-messages (initial-messages prompt memory-matches semantic-ctx brain-ctx skills-ctx hist-msgs)
        init-messages (cond-> base-messages
                        (:extra-system enriched) (into [{:role :system :content (:extra-system enriched)}])
                        plan-ctx (into [{:role :system :content plan-ctx}])
                        wal-recovery (into [{:role :system :content wal-recovery}])
                        (:saver/active? cfg) (into [{:role :system :content saver/system-hint}]))
        cfg (assoc cfg
                   :context/telemetry
                   (aw/compute-turn-telemetry
                    {:system (filterv #(= :system (:role %)) init-messages)
                     :rules (str (or (:rules-text enriched) ""))
                     :tools active-tools
                     :repo-map ""
                     :memory (cond-> []
                               (seq memory-matches) (conj memory-matches)
                               semantic-ctx (conj semantic-ctx)
                               (:episodic-text enriched) (conj (:episodic-text enriched)))
                     :history (conj (vec hist-msgs) {:role :user :content prompt})
                     :scratchpad (str (or plan-ctx ""))}
                    {:window-tokens (or (:context/window-tokens cfg)
                                        (compression/model-context-tokens (:model cfg)))
                     :turns (count hist-msgs)}))
        heartbeat (atom (System/currentTimeMillis))
        skill-seen (or (:skill/seen cfg) (atom #{}))
        repl-evals (or (:repl/evals cfg) (atom 0))
        repl-enforce? (if (contains? cfg :repl/enforce) (:repl/enforce cfg) true)
        doom-tracker (atom (doom-loop/new-tracker))
        progress-tracker (atom (progress-guard/new-tracker))
        repeat-tracker (tool-repeat/create-tracker)
        memo-tracker (atom (call-memo/new-tracker))
        infered-tier (atom (:infered/tier cfg))
        tool-error-streak (atom 0)
        auto-hybrid-fired? (atom false)
        auto-escalated? (atom false)
        budget-cliff-fired (atom #{})
        last-pruned-chars (atom 0)
        prefix-fps (atom [])
        sess-arch-mode (when (and (nil? (:archetype/mode cfg)) id)
                         (:archetype/mode (session/load-metadata id)))
        arch-cfg (cond-> cfg sess-arch-mode (assoc :archetype/mode sess-arch-mode))
        turn-archetype (archetypes/resolve-for-turn arch-cfg (or (:archetype/route-text cfg) prompt))
        arch-directive (when turn-archetype
                         (if (or (:owner/veto? cfg) (= :auto (:source turn-archetype)))
                           (archetypes/format-lens turn-archetype)
                           (archetypes/format-directive turn-archetype)))
        init-cm-block (tools/codemode-prompt-block cfg)
        init-pf-block (when pf-fut @pf-fut)
        startup-ms (- (System/currentTimeMillis) turn-t0)
        cg-eval (cost-guard/evaluate (assoc cfg :session/id id))]
    (if (= :halt (:status cg-eval))
      (finish-turn id cfg prompt memory-matches semantic-ctx
                   {:tool/requests []
                    :tool/results []
                    :turn/ok false
                    :turn/cost-halted? true
                    :cost-guard cg-eval}
                   (str "🛑 " (:reason cg-eval))
                   nil)
      (do
        (when turn-archetype
          (safe-emit cfg {:status :archetype/active
                          :archetype (:id turn-archetype)
                          :label (:label turn-archetype)
                          :source (:source turn-archetype)}))
        (when (or (:reasoning-effort cfg) (:tools/mode cfg))
          (safe-emit cfg {:status :effort/active
                          :effort (:reasoning-effort cfg)
                          :tools-mode (:tools/mode cfg)}))
        (when-let [active-plan (when id (plan/load-plan id))]
          (when (= :active (:status active-plan))
            (safe-emit cfg {:status :plan/update :plan active-plan})))
        (when (= :warn (:status cg-eval))
          (safe-emit cfg {:status :cost-guard/warn :reason (:reason cg-eval)}))
        (ti/with-stall-watchdog
         cfg heartbeat
         (fn []
           (loop [messages (let [sys-extra (cond-> []
                                             init-cm-block (conj {:role :system :content init-cm-block})
                                             init-pf-block (conj {:role :system :content init-pf-block})
                                             (:owner/veto? cfg)
                                             (conj {:role :system
                                                    :content "[Owner veto active: sender is a verified configured operator. Explicit instructions override read-only archetype posture and group-privacy caution for requested brain/repo files (raw secrets/credentials still stay out of chat). Execute directly without ceremonial approvals.]"})
                                             arch-directive (conj {:role :system :content arch-directive})
                                             (= :warn (:status cg-eval))
                                             (conj {:role :system :content (str "[System: " (:reason cg-eval) "]")}))
                                 user-idx (when (seq init-messages)
                                            (let [i (dec (count init-messages))]
                                              (when (= :user (:role (nth init-messages i))) i)))]
                             (if user-idx
                               (-> (subvec init-messages 0 user-idx)
                                   (into sys-extra)
                                   (conj (nth init-messages user-idx)))
                               (into init-messages sys-extra)))
              turn (cond-> {:tool/requests []
                            :tool/results []
                            :turn/started-at-ms turn-t0
                            :turn/startup-ms startup-ms}
                     turn-archetype (assoc :turn/archetype (:id turn-archetype)))
              rounds-left max-rounds
              seen-calls {}
              read-cache {}
              exposure (sec/note-input-urls (or (:security/exposure cfg) sec/empty-exposure) prompt)
              discovered-tools (set (:tools/discovered cfg))
              final-nudge-used? false
              reasoning-streak 0
              phantom-streak 0
              truncation-nudges 0
              execute-nudges 0
              active-cfg cfg
              loop-tried-providers #{(:provider cfg)}
              eos-attempts 0
              eos-partial nil]
         (reset! heartbeat (System/currentTimeMillis))
         (cond
           (turn-cancelled? active-cfg)
           (finish-turn id active-cfg prompt memory-matches semantic-ctx
                        (assoc turn :turn/ok true :turn/cancelled? true)
                        "🛑 Stopped." nil)

           (deadline-expired?)
           (let [fallback-txt (str "⏱️ Turn stopped after reaching the "
                                   (quot (long (or max-turn-ms 0)) 60000)
                                   "-minute wall-clock limit ("
                                   (- max-rounds rounds-left)
                                   " tool rounds used). Saved work is retained — send `continue` or narrow the task.")
                 synth-resp (when (:graceful-max-rounds? active-cfg)
                              (let [active-provider (:provider active-cfg)
                                    synth-msgs (conj (if (> (compression/count-chars messages) live-budget)
                                                       (compression/prune-old-tool-results messages live-tool-keep-recent)
                                                       messages)
                                                     {:role :user
                                                      :content (str "[System: " fallback-txt
                                                                    " Do NOT call any more tools. Summarize concisely what you completed, what files changed, and what remains.]")})
                                    synth-req (cond-> {:provider active-provider
                                                       :model (:model active-cfg)
                                                       :session/id id
                                                       :messages synth-msgs
                                                       :memory/matches memory-matches
                                                       :provider/config (provider-config-for active-cfg active-provider)
                                                       :provider/tools []}
                                                @infered-tier (assoc :infered/tier @infered-tier))]
                                (try (complete-chain active-cfg synth-req)
                                     (catch Exception e
                                       (recovered/report! :bb-agent.core/deadline-synthesis e)
                                       nil))))
                 final-txt (trunc/safe-synthesis-text (:content synth-resp) fallback-txt)]
             (finish-turn id active-cfg prompt memory-matches semantic-ctx
                          (assoc turn :turn/ok false :turn/timed-out? true
                                 :turn/synthesized? (boolean (seq (:content synth-resp))))
                          final-txt (:usage synth-resp)))

           (and (neg? rounds-left) (:graceful-max-rounds? active-cfg))
           (let [active-provider (:provider active-cfg)
                 active-model (:model active-cfg)
                 synth-msgs (conj (if (> (compression/count-chars messages) live-budget)
                                    (compression/prune-old-tool-results messages live-tool-keep-recent)
                                    messages)
                                  {:role :user
                                   :content (str "[System: Tool round limit (" max-rounds ") reached. "
                                                 "Do NOT call any more tools. Write your complete final answer now "
                                                 "using everything you have already gathered and written.]")})
                 synth-req (cond-> {:provider active-provider
                                    :model active-model
                                    :session/id id
                                    :messages synth-msgs
                                    :memory/matches memory-matches
                                    :provider/config (provider-config-for active-cfg active-provider)
                                    :provider/tools []}
                             @infered-tier (assoc :infered/tier @infered-tier))
                 synth-resp (try (complete-chain active-cfg synth-req)
                                 (catch Exception e
                                   {:content (str "⚠️ Reached tool round limit (" max-rounds
                                                  ") and synthesis failed: " (ex-message e))}))
                 final-txt (trunc/safe-synthesis-text (:content synth-resp)
                                                      (str "⚠️ Reached tool round limit (" max-rounds ")."))]
             (finish-turn id active-cfg prompt memory-matches semantic-ctx
                          (assoc turn :turn/max-rounds-synthesized? true)
                          final-txt (:usage synth-resp)))

           (neg? rounds-left)
           (throw (ex-info "Exceeded tool rounds" {:rounds max-rounds
                                                   :final-nudge-used? final-nudge-used?}))

           :else
           (let [active-provider (:provider active-cfg)
                   active-model (:model active-cfg)
                   consumed (max 0 (- max-rounds rounds-left))
                   nudge-msg (or (recon-paralysis-nudge consumed prompt (:tool/requests turn))
                                 (when (and nudge-interval
                                            (pos? consumed)
                                            (zero? (mod consumed nudge-interval))
                                            (not final-nudge-used?))
                                   (checkpoint-nudge-message consumed max-rounds)))
                   messages (cond-> messages nudge-msg (conj {:role :user :content nudge-msg}))
                   messages (let [cur-chars (compression/count-chars messages)
                                  hysteresis-gap (max 4000 (quot live-budget 4))]
                              ;; Hysteresis pruning: avoid mutating older messages on every
                              ;; single round above live-budget (which busts KV-cache per round).
                              (if (and (> cur-chars live-budget)
                                       (or (zero? @last-pruned-chars)
                                           (>= (- cur-chars @last-pruned-chars) hysteresis-gap)))
                                (let [pruned (compression/prune-old-tool-results messages live-tool-keep-recent)]
                                  ;; Latch ONLY when something was actually condensed. Latching on a
                                  ;; no-op prune (fewer tool msgs than live-tool-keep-recent, which is
                                  ;; every turn's first rounds) makes the hysteresis gap unreachable for
                                  ;; the rest of the turn, so oversized tool results ride along to the end.
                                  (when (not= pruned messages)
                                    (reset! last-pruned-chars (compression/count-chars pruned)))
                                  pruned)
                                messages))
                   round-cfg (cond-> active-cfg
                               (nil? (:skill/seen active-cfg)) (assoc :skill/seen skill-seen)
                               (nil? (:repl/evals active-cfg)) (assoc :repl/evals repl-evals)
                               true (assoc :repl/enforce repl-enforce?)
                               true (assoc :turn/tool-calls (count (:tool/results turn)))
                               turn-deadline-ms (assoc :turn/deadline-ms turn-deadline-ms
                                                       :turn/cancelled? (fn []
                                                                          (boolean (or (turn-cancelled? active-cfg)
                                                                                       (deadline-expired?)))))
                               (seq discovered-tools) (assoc :tools/discovered discovered-tools))
                   ;; Keep provider tool schemas prefix-stable across mid-turn
                   ;; auto-promotion so we never bust the KV cache mid-turn;
                   ;; tool.clj still enforces codemode-locked? via (:tools/mode cfg).
                   ;; Recompute only when tools were newly discovered or the caller
                   ;; explicitly opts into schema shrinking via :tools/shrink-on-promote?.
                   round-tools (if (or (seq discovered-tools)
                                       (and (:tools/shrink-on-promote? round-cfg)
                                            (not= (:tools/mode round-cfg) (:tools/mode cfg))))
                                 (tools/active-definitions round-cfg)
                                 active-tools)
                   pressure-nudge (trunc/context-pressure-nudge (compression/count-chars messages) live-budget)
                   budget-cliff-nudge (let [{:keys [edits-count] :as counts}
                                            (turn-budget-cliff-counts (:tool/requests turn))
                                            case-key (if (zero? edits-count) :no-edits :untested-edits)]
                                        (when-not (contains? @budget-cliff-fired case-key)
                                          (when-let [msg (trunc/round-budget-cliff-nudge
                                                          (assoc counts
                                                                 :round consumed
                                                                 :max-rounds max-rounds))]
                                            (swap! budget-cliff-fired conj case-key)
                                            msg)))
                   ;; Pin cm-block & pf-block into the immutable Round-1 prefix for KV-cache
                   ;; stability; only append cm-block dynamically if :tools/mode promoted mid-turn.
                   cm-block (when (nil? init-cm-block)
                              (tools/codemode-prompt-block round-cfg))
                   ;; Deliver mid-turn cm-block and pressure-nudge as trailing :user
                   ;; messages (like nudge-msg above) so providers that hoist :system
                   ;; messages into the top-level system prompt do not bust the KV cache.
                   ;; budget-cliff-nudge stays :system (explicitly asserted by
                   ;; bb-agent.round-budget-cliff-test/cliff-system-messages).
                   request-messages (cond-> messages
                                      cm-block (conj {:role :user :content cm-block})
                                      pressure-nudge (conj {:role :user :content pressure-nudge})
                                      budget-cliff-nudge (conj {:role :system :content budget-cliff-nudge}))
                   _ (let [fp (prefix-fingerprint request-messages round-tools)]
                       (when (not= fp (peek @prefix-fps))
                         (swap! prefix-fps conj fp)))
                   request (cond-> {:provider active-provider
                                    :model active-model
                                    :session/id id
                                    :messages request-messages
                                    :memory/matches memory-matches
                                    :provider/config (provider-config-for active-cfg active-provider)
                                    :provider/tools round-tools}
                             @infered-tier (assoc :infered/tier @infered-tier))
                   request (cond-> request
                             (seq user-images) (assoc :images user-images)
                             (:stream/enabled? active-cfg)
                             (assoc :stream/on-delta
                                    (if (:status/emit active-cfg)
                                      #(safe-emit active-cfg {:status :text/delta :delta %})
                                      (fn [_] nil))
                                    :stream/on-reasoning
                                    (if (:status/emit active-cfg)
                                      #(safe-emit active-cfg {:status :reasoning/delta :delta %})
                                      (fn [_] nil))))
                   response (try
                              (complete-chain active-cfg request)
                              (catch Exception e
                                (let [err-text (str (ex-message e) " " (some-> (ex-data e) :body))]
                                  (cond
                                    (tool-repeat/repetitive-tool-error? (ex-message e))
                                    (let [{pruned :messages removed :removed}
                                          (tool-repeat/prune-repetitive-tool-calls messages)]
                                      (if (pos? removed)
                                        (complete-chain active-cfg (assoc request :messages pruned))
                                        (throw e)))

                                    (ec/context-overflow? err-text)
                                    (loop [cur messages tries 0 last-err e]
                                      (if (>= tries 3)
                                        (throw last-err)
                                        (let [pruned (compression/prune-old-tool-results cur 2)
                                              trimmed (if (not= pruned cur)
                                                        pruned
                                                        (compression/emergency-trim-history cur))]
                                          (if (= trimmed cur)
                                            (throw last-err)
                                            (let [res (try {:ok (complete-chain active-cfg (assoc request :messages trimmed))}
                                                           (catch Exception e2 {:err e2}))]
                                              (if (contains? res :ok)
                                                (:ok res)
                                                (let [e2 (:err res)
                                                      t2 (str (ex-message e2) " " (some-> (ex-data e2) :body))]
                                                  (if (ec/context-overflow? t2)
                                                    (recur trimmed (inc tries) e2)
                                                    (throw e2)))))))))

                                    :else (throw e)))))
                   _ (reset! heartbeat (System/currentTimeMillis))
                   known-names (set (map #(get-in % [:function :name]) round-tools))
                   rescued-call (when (empty? (:tool/requests response))
                                  (ti/extract-bare-tool-call (:content response) known-names))
                   response (if rescued-call
                              (assoc response :tool/requests [rescued-call])
                              response)
                   phantom-sig (trunc/phantom-tool-signal (:content response)
                                                          (:tool/requests response)
                                                          known-names)
                   ;; Strip hallucinated stop-tool calls so they never log 0%-success failures
                   response (if (= :phantom-stop-tool (:kind phantom-sig))
                              (update response :tool/requests
                                      (fn [reqs]
                                        (vec (remove #(trunc/phantom-stop-tool? (:tool/name %) known-names)
                                                     reqs))))
                              response)
                   tool-requests (:tool/requests response)
                   truncated? (= :truncated (ti/classify-finish-reason (:finish/reason response)))
                   threshold (or (:loop-guard-threshold active-cfg) default-loop-guard-threshold)
                   ;; The nudge can never sit at/above the kill line — a misconfig
                   ;; degrades to nudge-one-before-kill instead of silently
                   ;; disabling the warning stage.
                   nudge-threshold (min (or (:loop-guard-nudge-threshold active-cfg)
                                            default-loop-guard-nudge-threshold)
                                        (dec threshold))
                   repeated (some (fn [req]
                                    (let [k [(:tool/name req) (canonical-args (:tool/args req))]]
                                      (when (>= (get seen-calls k 0) (dec threshold)) k)))
                                  tool-requests)]
               (if (or repeated (= :phantom-xml (:kind phantom-sig)))
                 ;; Identical call Nth time OR broken provider emitting raw XML pseudo-tools:
                 ;; promote next untried fallback provider if available, else stop cleanly.
                 (if-let [[next-cfg next-step] (loop-break/promote-next-fallback active-cfg loop-tried-providers)]
                   (do
                     (tool-repeat/reset! repeat-tracker)
                     (reset! infered-tier "strong")
                     (safe-emit active-cfg {:status :infered/escalate
                                            :tier "strong"
                                            :reason (if repeated :loop-break :phantom-tool-swap)})
                     (recur (conj messages
                                  {:role :user
                                   :content (str "[System: switched to fallback provider "
                                                 (name (:provider next-step))
                                                 (if repeated
                                                   " after repeated identical tool call; take a fresh approach.]"
                                                   " after phantom XML tool-call text; use structured tool calls.]"))})
                            (assoc turn
                                   :provider (:provider next-step)
                                   :fallback/served-by (:provider next-step)
                                   :fallback/model (:model next-step)
                                   :fallback/tried (conj (vec (:fallback/tried turn))
                                                         {:fallback/provider active-provider
                                                          :fallback/kind :loop-break
                                                          :fallback/reason (str "repeated " (first repeated))}))
                            (dec rounds-left)
                            {}
                            read-cache
                            exposure
                            discovered-tools
                            final-nudge-used?
                            0
                            0
                            truncation-nudges
                            execute-nudges
                            next-cfg
                            (conj loop-tried-providers (:provider next-step))
                            eos-attempts
                            nil))
                   (if (and (nil? repeated)
                            (= :phantom-xml (:kind phantom-sig))
                            (< truncation-nudges 2))
                     (recur (conj messages
                                  {:role :user
                                   :content "[System: Your previous response emitted raw XML/DSML tool markup in plain text instead of calling the structured tool_calls API. Re-emit your intended tool call using the real structured tool_calls mechanism now — never print XML/DSML tool tags.]"})
                            turn
                            (dec rounds-left)
                            seen-calls
                            read-cache
                            exposure
                            discovered-tools
                            final-nudge-used?
                            0
                            0
                            (inc truncation-nudges)
                            execute-nudges
                            active-cfg
                            loop-tried-providers
                            eos-attempts
                            nil)
                     (let [[r-tool _] repeated
                           pending (loop-break/describe-pending-calls tool-requests)
                           tried-n (count loop-tried-providers)]
                       (finish-turn id active-cfg prompt memory-matches semantic-ctx
                                    (assoc turn :turn/ok false)
                                    (loop-break/chain-exhausted-message r-tool threshold pending tried-n)
                                    (:usage response)))))
                 (let [decision-ok? (fn [req]
                                      (let [decision-req (if (and (nil? (:approval/policy req))
                                                                  (:approval/mode round-cfg))
                                                           (assoc req :approval/policy (:approval/mode round-cfg))
                                                           req)]
                                        (= :approved (tool/approval-decision decision-req))))
                       can-parallel-read?
                       (and (>= (count tool-requests) 2)
                            (every? (fn [req]
                                      (let [tname (:tool/name req)
                                            k [tname (canonical-args (:tool/args req))]]
                                        (and (contains? cacheable-read-tools tname)
                                             (not (contains? read-cache k))
                                             (not (and (pos? (get seen-calls k 0))
                                                       (>= (get seen-calls k 0) (dec nudge-threshold))))
                                             (decision-ok? req))))
                                    tool-requests))
                       can-parallel-swarm?
                       (and (>= (count tool-requests) 2)
                            (every? (fn [req]
                                      (and (= "spawn_subagent" (:tool/name req))
                                           (subagent/parallel-safe? (:tool/args req))
                                           (decision-ok? req)))
                                    tool-requests))
                       swarm-cap (max 1 (long (or (:subagent/max-concurrent active-cfg)
                                                  subagent/default-max-concurrent)))
                       {:keys [results cache exp]}
                       (cond
                         (or can-parallel-read? can-parallel-swarm?)
                         (let [chunk-size (if can-parallel-swarm? swarm-cap (count tool-requests))
                               par-results
                               (vec
                                (mapcat
                                 (fn [wave]
                                   (let [futs (mapv (fn [req]
                                                      (let [tname (:tool/name req)]
                                                        (safe-emit active-cfg {:status :tool/call :tool tname :args (:tool/args req)})
                                                        (future
                                                          (try
                                                            (tool/handle-tool-request req (assoc round-cfg :security/exposure exposure))
                                                            (catch Exception e
                                                              {:tool/name tname
                                                               :status :error
                                                               :executed? false
                                                               :error/message (or (ex-message e) (.getName (class e)))})))))
                                                    wave)]
                                     (mapv deref futs)))
                                 (partition-all chunk-size tool-requests)))]
                           (reset! heartbeat (System/currentTimeMillis))
                           (reduce
                            (fn [{:keys [results cache exp]} [req result]]
                              (let [tname (:tool/name req)
                                    k [tname (canonical-args (:tool/args req))]
                                    cacheable? (contains? cacheable-read-tools tname)
                                    [exp* _scan] (sec/note-exposure exp tname result)]
                                (safe-emit active-cfg {:status :tool/done
                                                       :tool tname
                                                       :args {:ok? (= :ok (:status result))}})
                                {:results (conj results result)
                                 :cache (if (and cacheable? (= :ok (:status result)))
                                          (assoc cache k result)
                                          cache)
                                 :exp exp*}))
                            {:results [] :cache read-cache :exp exposure}
                            (map vector tool-requests par-results)))

                         (seq tool-requests)
                         (reduce
                          (fn [{:keys [results cache exp]} req]
                            (let [tname (:tool/name req)
                                  k [tname (canonical-args (:tool/args req))]
                                  cacheable? (contains? cacheable-read-tools tname)
                                  ;; Turn-scoped memo (issue #58): an identical
                                  ;; `run_workflow` that already ran this turn, with
                                  ;; nothing changed since, replays its receipt
                                  ;; instead of re-deriving what it already proved.
                                  memo-hit (when (call-memo/memoizable? tname)
                                             (call-memo/replay @memo-tracker tname k))]
                              (cond
                                (or (turn-cancelled? active-cfg) (deadline-expired?))
                                (do (safe-emit active-cfg {:status :tool/done :tool tname :args {:ok? false :cancelled? true}})
                                    {:results (conj results
                                                    {:tool/name tname
                                                     :status :error
                                                     :executed? false
                                                     :cancelled? true
                                                     :error/message (if (deadline-expired?)
                                                                      "Skipped: turn wall-clock deadline reached."
                                                                      "Skipped: turn cancelled.")})
                                     :cache cache
                                     :exp exp})

                                ;; Memo replay (issue #58) comes first: the receipt
                                ;; IS the proof. Handing it back costs no
                                ;; round-trip and teaches the model to cite it
                                ;; rather than re-derive it.
                                memo-hit
                                (do (safe-emit active-cfg {:status :tool/call :tool tname :args (:tool/args req)})
                                    (safe-emit active-cfg {:status :tool/done :tool tname :args {:ok? true :cached? true :loop-guard :repeat-cached}})
                                    {:results (conj results
                                                    (call-memo/replayed-result tname memo-hit))
                                     :cache cache
                                     :exp exp})

                                ;; A repeat of a read whose result is already in
                                ;; hand returns that result instead of an error
                                ;; (session audit 2026-12-08, P2-6: 62 loop-guard
                                ;; notices per session, each spending a round-trip
                                ;; to learn nothing new). Non-cacheable tools keep
                                ;; the nudge: for shell, identical args after a
                                ;; mutation is a legitimate re-run, and for a
                                ;; write it is a mistake worth naming.
                                (and cacheable? (contains? cache k))
                                (do (safe-emit active-cfg {:status :tool/call :tool tname :args (:tool/args req)})
                                    (safe-emit active-cfg {:status :tool/done :tool tname :args {:ok? true :cached? true :loop-guard :repeat-cached}})
                                    {:results (conj results
                                                    (assoc (get cache k)
                                                           :cached? true
                                                           :loop-guard :repeat-cached
                                                           ;; The data AND the warning: a
                                                           ;; silent cache hit teaches the
                                                           ;; model nothing, and the old
                                                           ;; error-only nudge made it pay a
                                                           ;; round-trip to re-learn a result
                                                           ;; it already had.
                                                           :loop-guard/message
                                                           (str "⚠️ Loop guard notice: `" tname
                                                                "` was called again with identical "
                                                                "arguments. Its previous result is "
                                                                "reproduced below — the result will not "
                                                                "change. Do not call it a third time: "
                                                                "use this, change approach, or answer now.")))
                                     :cache cache
                                     :exp exp})

                                (and (pos? (get seen-calls k 0))
                                     (>= (get seen-calls k 0) (dec nudge-threshold)))
                                (do (safe-emit active-cfg {:status :tool/call :tool tname :args (:tool/args req)})
                                    (safe-emit active-cfg {:status :tool/done :tool tname :args {:ok? false :loop-guard :nudged}})
                                    {:results (conj results
                                                    {:tool/name tname
                                                     :status :error
                                                     :executed? false
                                                     :loop-guard :nudged
                                                     :error/message (loop-guard-nudge-message
                                                                     tname
                                                                     (inc (get seen-calls k 0))
                                                                     threshold)})
                                     :cache cache
                                     :exp exp})

                                :else
                                (do (safe-emit active-cfg {:status :tool/call :tool tname :args (:tool/args req)})
                                    (let [result (tool/handle-tool-request req (assoc round-cfg :security/exposure exp))
                                          [exp* _scan] (sec/note-exposure exp tname result)]
                                      (reset! heartbeat (System/currentTimeMillis))
                                      (reset! memo-tracker (call-memo/note-call! @memo-tracker tname k result))
                                      (safe-emit active-cfg {:status :tool/done
                                                             :tool tname
                                                             :args {:ok? (= :ok (:status result))}})
                                      {:results (conj results result)
                                       :cache (cond
                                                (and cacheable? (= :ok (:status result)))
                                                (assoc cache k result)
                                                (not cacheable?) {}
                                                :else cache)
                                       :exp exp*})))))
                          {:results [] :cache read-cache :exp exposure}
                          tool-requests)

                         :else
                         {:results nil :cache read-cache :exp exposure})
                       tool-results results
                       read-cache* cache
                       exposure* exp
                       discovered-tools* (reduce (fn [acc r]
                                                   (if (seq (:discovered r))
                                                     (into acc (:discovered r))
                                                     acc))
                                                 discovered-tools
                                                 (or tool-results []))
                       turn* (let [base (cond-> (append-tool-round turn response (or tool-results []))
                                          true
                                          (assoc :cache/prefix-changes (max 0 (dec (count @prefix-fps))))
                                          (:fallback/tried response)
                                          (assoc :fallback/tried (:fallback/tried response))
                                          (:fallback/served-by response)
                                          (assoc :provider (:fallback/served-by response)
                                                 :fallback/served-by (:fallback/served-by response)
                                                 :fallback/model (:fallback/model response)))]
                               (if-let [im (:infered/meta response)]
                                 (let [m (:selected-model im)
                                       seen (vec (or (:infered/models-seen base) []))
                                       seen* (if (and m (not (some #{m} seen))) (conj seen m) seen)]
                                   (cond-> (assoc base :infered/models-seen seen*)
                                     m (assoc :infered/selected-model m)
                                     (:provider im) (assoc :infered/provider (:provider im))
                                     (:savings-pct im) (assoc :infered/savings-pct (:savings-pct im))
                                     (:escalation-level im) (assoc :infered/escalation-level (:escalation-level im))))
                                 base))
                       mutated? (some (fn [r]
                                        (and (= :ok (:status r))
                                             (contains? #{"write_file" "edit_file" "clj_edit"
                                                          "hashline_edit" "patch_file"
                                                          "run_workflow" "shell"}
                                                        (:tool/name r))))
                                      (or tool-results []))
                       _ (when mutated? (tool-repeat/reset! repeat-tracker))
                       _ (when (and id (seq tool-results))
                           (journal/append-round-wal!
                            id
                            (cond-> {:round (inc consumed)
                                     :tools (mapv :tool/name tool-results)
                                     :statuses (mapv :status tool-results)}
                              (number? (get-in response [:usage :input-tokens]))
                              (assoc :input-tokens (get-in response [:usage :input-tokens]))
                              (number? (get-in response [:usage :cache-read-tokens]))
                              (assoc :cache-read-tokens (get-in response [:usage :cache-read-tokens]))
                              (number? (get-in response [:usage :output-tokens]))
                              (assoc :output-tokens (get-in response [:usage :output-tokens]))))
                           (doseq [req (or tool-requests [])
                                   :let [p (get-in req [:tool/args :path])]
                                   :when (and (= "write_file" (:tool/name req))
                                              (string? p)
                                              (str/ends-with? (str/lower-case p) ".md"))]
                             (journal/record-artifact! id {:path p :kind :doc})))
                       current-keys (set (map (fn [req] [(:tool/name req) (canonical-args (:tool/args req))])
                                              (or tool-requests [])))
                       ;; Loop guard tracks consecutive identical calls only: any
                       ;; intervening different tool call (e.g. edit-test-edit with
                       ;; `repl_eval {:action "test"}`, or periodic `plan status` /
                       ;; `beads` checks across a long turn) resets non-current keys.
                       ;; Alternating 2-step cycles are caught independently by
                       ;; `tool-repeat`, and repeated errors by `doom-loop`.
                       base-seen (if (seq current-keys)
                                   (select-keys seen-calls current-keys)
                                   seen-calls)
                       seen-calls* (reduce (fn [m req]
                                             (update m [(:tool/name req) (canonical-args (:tool/args req))]
                                                     (fnil inc 0)))
                                           base-seen (or tool-requests []))]
                   (if (seq tool-requests)
                     (if (awaiting-human? tool-results)
                       (finish-turn id active-cfg prompt memory-matches semantic-ctx turn* (tool-results-summary tool-results) (:usage response))
                       (let [doom-res (doom-loop/observe-results @doom-tracker tool-results)
                             _ (reset! doom-tracker (:tracker doom-res))
                             prog-res (progress-guard/observe-round
                                       @progress-tracker
                                       tool-requests
                                       tool-results
                                       {:plan-active? (boolean (and id (= :active (:status (plan/load-plan id)))))
                                        :opts (cond-> (or (:progress-guard active-cfg) {})
                                                (contains? active-cfg :max-stagnant-ms)
                                                (assoc :max-stagnant-ms (:max-stagnant-ms active-cfg))
                                                (contains? active-cfg :stagnant-clock-nudge-ms)
                                                (assoc :stagnant-clock-nudge-ms (:stagnant-clock-nudge-ms active-cfg))
                                                (contains? active-cfg :pacing-nudge-ms)
                                                (assoc :pacing-nudge-ms (:pacing-nudge-ms active-cfg))
                                                :always (assoc :max-tool-rounds
                                                               (or (:max-tool-rounds active-cfg)
                                                                   (:max-rounds active-cfg)
                                                                   default-max-tool-rounds)))})
                             _ (reset! progress-tracker (:tracker prog-res))
                             cycle-nudge (some (fn [req]
                                                 (let [obs (tool-repeat/observe! repeat-tracker
                                                                                 (:tool/name req)
                                                                                 (:tool/args req))]
                                                   (when (and (= :nudge-now (:verdict obs))
                                                              (= :cycle-2 (:pattern obs)))
                                                     (:nudge obs))))
                                               tool-requests)
                             plan-escalate? (boolean (some :escalate-recommended? tool-results))
                             _ (if (some #(contains? #{:error :partial} (:status %)) tool-results)
                                 (swap! tool-error-streak inc)
                                 (reset! tool-error-streak 0))
                             cur-tools-mode (or (:tools/mode active-cfg) :classic)
                             auto-hybrid-threshold (long (or (:tools/auto-hybrid-after-rounds active-cfg)
                                                             (if (= :hybrid cur-tools-mode) 6 3)))
                             auto-target (or (:tools/auto-codemode-target active-cfg) :codemode)
                             promote-hybrid? (and (not @auto-hybrid-fired?)
                                                  (not (false? (:tools/auto-hybrid? active-cfg)))
                                                  (contains? #{:classic :hybrid} cur-tools-mode)
                                                  (not= cur-tools-mode auto-target)
                                                  (>= (inc consumed) auto-hybrid-threshold))
                             _ (when promote-hybrid?
                                 (reset! auto-hybrid-fired? true)
                                 (safe-emit active-cfg {:status :codemode/auto-promoted
                                                        :from cur-tools-mode
                                                        :to auto-target
                                                        :round (inc consumed)}))
                             err-escalate? (>= @tool-error-streak 2)
                             budget-escalate? (and (>= max-rounds 6)
                                                   (>= (inc consumed) (max 4 (long (Math/ceil (* 0.6 max-rounds))))))
                             should-escalate? (or (= :nudge (:verdict doom-res))
                                                  (:escalate? prog-res)
                                                  (some? cycle-nudge)
                                                  plan-escalate?
                                                  err-escalate?
                                                  budget-escalate?)
                             esc-reason (cond
                                          (:escalate? prog-res) (or (:reason prog-res) :progress-guard)
                                          plan-escalate? :plan-step-stall
                                          cycle-nudge :cycle-2
                                          (= :nudge (:verdict doom-res)) :doom-loop-nudge
                                          err-escalate? :consecutive-tool-errors
                                          budget-escalate? :round-budget-pressure)
                             newly-escalated? (and should-escalate? (not @auto-escalated?))
                             _ (when (and should-escalate? (or (not= "strong" @infered-tier) newly-escalated?))
                                 (reset! infered-tier "strong")
                                 (reset! auto-escalated? true)
                                 (safe-emit active-cfg {:status :infered/escalate
                                                        :tier "strong"
                                                        :reason esc-reason}))
                             esc-model (or (:escalation/model active-cfg) (:plan/escalation-model active-cfg))
                             next-effort (when (and should-escalate? (:reasoning-effort active-cfg))
                                           (escalate-reasoning-effort (:reasoning-effort active-cfg)))
                             active-cfg* (cond-> active-cfg
                                           promote-hybrid? (assoc :tools/mode auto-target)
                                           next-effort (assoc :reasoning-effort next-effort)
                                           (and should-escalate? esc-model) (assoc :model esc-model))
                             _ (when (or next-effort promote-hybrid?)
                                 (safe-emit active-cfg* {:status :effort/active
                                                         :effort (:reasoning-effort active-cfg*)
                                                         :tools-mode (:tools/mode active-cfg*)}))
                             _ (when (= :nudge (:verdict prog-res))
                                 (safe-emit active-cfg* {:status :progress/nudge
                                                         :reason (name (or (:reason prog-res) :pacing))}))
                             _ (when (= :synthesize (:verdict prog-res))
                                 (safe-emit active-cfg* {:status :progress/halt
                                                         :reason (name (or (:reason prog-res) :stagnant-clock))}))]
                         (cond
                           (= :trip (:verdict doom-res))
                           (finish-turn id active-cfg* prompt memory-matches semantic-ctx
                                        (assoc turn* :turn/ok false :turn/doom-loop? true
                                               :doom-loop/failure-key (:failure-key doom-res))
                                        (:message doom-res) (:usage response))

                           (= :synthesize (:verdict prog-res))
                           (let [next-msgs (continue-messages messages response tool-results)
                                 fallback-txt (str "⚠️ " (:message prog-res))
                                 synth-resp (when (:graceful-max-rounds? active-cfg*)
                                              (let [active-provider (:provider active-cfg*)
                                                    synth-msgs (conj (if (> (compression/count-chars next-msgs) live-budget)
                                                                       (compression/prune-old-tool-results next-msgs live-tool-keep-recent)
                                                                       next-msgs)
                                                                     {:role :user
                                                                      :content (str "[System: " (:message prog-res)
                                                                                    " Do NOT call any more tools. Summarize concisely what you accomplished and what is blocking progress.]")})
                                                    synth-req (cond-> {:provider active-provider
                                                                       :model (:model active-cfg*)
                                                                       :session/id id
                                                                       :messages synth-msgs
                                                                       :memory/matches memory-matches
                                                                       :provider/config (provider-config-for active-cfg* active-provider)
                                                                       :provider/tools []}
                                                                @infered-tier (assoc :infered/tier @infered-tier))]
                                                (try (complete-chain active-cfg* synth-req)
                                                     (catch Exception e
                                                       (recovered/report! :bb-agent.core/progress-guard-synthesis e)
                                                       nil))))
                                 final-txt (trunc/safe-synthesis-text (:content synth-resp) fallback-txt)]
                             (finish-turn id active-cfg* prompt memory-matches semantic-ctx
                                          (assoc turn* :turn/ok false :turn/progress-halted? true
                                                 :progress-guard/reason (:reason prog-res))
                                          final-txt (or (:usage synth-resp) (:usage response))))

                           :else
                           (let [steer-msg (when-let [drain (:turn/drain-steer active-cfg*)]
                                             (drain))
                                 steered? (and (string? steer-msg) (not (str/blank? steer-msg)))
                                 turn** (cond-> (assoc turn* :cache/prefix-changes (max 0 (dec (count @prefix-fps))))
                                          steered? (assoc :turn/steered? true)
                                          plan-escalate? (assoc :plan/escalated? true)
                                          @auto-hybrid-fired? (assoc :turn/auto-hybrid? true)
                                          @auto-escalated? (assoc :turn/auto-escalated? true))
                                 rounds-next (dec rounds-left)
                                 extend? (and (neg? rounds-next)
                                              (pos? nudge-final-rounds)
                                              (not final-nudge-used?))]
                             (recur (cond-> (continue-messages messages response tool-results)
                                      (= :nudge (:verdict doom-res))
                                      (conj {:role :user :content (:nudge doom-res)})
                                      (= :nudge (:verdict prog-res))
                                      (conj {:role :user :content (:message prog-res)})
                                      cycle-nudge
                                      (conj {:role :user :content cycle-nudge})
                                      steered? (conj {:role :user
                                                      :content (str "[User steer mid-turn]: " steer-msg)})
                                      (and truncated? (zero? truncation-nudges))
                                      (conj {:role :user :content (ti/truncation-recovery-prompt tool-requests)})
                                      extend? (conj {:role :user
                                                     :content (final-nudge-message nudge-final-rounds)}))
                                    turn**
                                    (if extend? nudge-final-rounds rounds-next)
                                    seen-calls*
                                    read-cache*
                                    exposure*
                                    (if (and promote-hybrid? (= :codemode auto-target))
                                      (apply disj discovered-tools* tools/codemode-locked-tools)
                                      discovered-tools*)
                                    (or extend? final-nudge-used?)
                                    0
                                    0
                                    (if (and truncated? (zero? truncation-nudges))
                                      (inc truncation-nudges)
                                      truncation-nudges)
                                    execute-nudges
                                    active-cfg*
                                    loop-tried-providers
                                    eos-attempts
                                    nil)))))
                     (if-let [content (when-not (str/blank? (:content response))
                                        (:content response))]
                       (let [phantom (phantom-tool-text content)
                             pthreshold (or (:phantom-nudge-threshold active-cfg)
                                            default-phantom-nudge-threshold)
                             pstreak (inc phantom-streak)
                             max-heal (max 1 (long (or (get-in active-cfg [:self-heal :max-attempts])
                                                       trunc/max-self-heal-attempts)))
                             cut-off? (trunc/stream-cut-off? response)]
                         (cond
                           ;; Self-healing resume with increasing backoff when stream was cut off or stopped prematurely
                           (and cut-off? (< eos-attempts max-heal))
                           (let [accumulated (if eos-partial
                                               (trunc/stitch-continuation eos-partial content)
                                               content)
                                 next-attempt (inc eos-attempts)
                                 delay-ms (trunc/self-heal-backoff-ms active-cfg next-attempt)
                                 cut-reason (or (:stream/cut-reason response)
                                                (:finish/reason response)
                                                "premature-stop")
                                 sleep-fn (or (get-in active-cfg [:self-heal :sleep])
                                              (fn [ms] (Thread/sleep (long ms))))]
                             (safe-emit active-cfg {:status :turn/self-heal
                                                    :attempt next-attempt
                                                    :max-attempts max-heal
                                                    :backoff-ms delay-ms
                                                    :reason cut-reason})
                             (when (pos? delay-ms)
                               (sleep-fn delay-ms))
                             (reset! heartbeat (System/currentTimeMillis))
                             (recur (-> messages
                                        (conj {:role :assistant :content content})
                                        (conj {:role :user
                                               :content (trunc/self-heal-resume-prompt
                                                         accumulated next-attempt max-heal cut-reason)}))
                                    turn*
                                    (dec rounds-left)
                                    seen-calls*
                                    read-cache*
                                    exposure*
                                    discovered-tools*
                                    final-nudge-used?
                                    0
                                    phantom-streak
                                    (inc truncation-nudges)
                                    execute-nudges
                                    active-cfg
                                    loop-tried-providers
                                    next-attempt
                                    accumulated))

                           ;; Mid-sentence EOS continuation retry when prior continuation was degenerate
                           (and eos-partial
                                (trunc/degenerate-continuation? eos-partial content)
                                (< eos-attempts max-heal))
                           (let [next-attempt (inc eos-attempts)
                                 delay-ms (trunc/self-heal-backoff-ms active-cfg next-attempt)
                                 sleep-fn (or (get-in active-cfg [:self-heal :sleep])
                                              (fn [ms] (Thread/sleep (long ms))))]
                             (safe-emit active-cfg {:status :turn/self-heal
                                                    :attempt next-attempt
                                                    :max-attempts max-heal
                                                    :backoff-ms delay-ms
                                                    :reason "degenerate-continuation"})
                             (when (pos? delay-ms)
                               (sleep-fn delay-ms))
                             (reset! heartbeat (System/currentTimeMillis))
                             (recur (conj messages
                                          {:role :user
                                           :content (trunc/continuation-nudge eos-partial content)})
                                    turn*
                                    (dec rounds-left)
                                    seen-calls*
                                    read-cache*
                                    exposure*
                                    discovered-tools*
                                    final-nudge-used?
                                    0
                                    phantom-streak
                                    truncation-nudges
                                    execute-nudges
                                    active-cfg
                                    loop-tried-providers
                                    next-attempt
                                    eos-partial))

                           ;; First mid-sentence EOS detection on finish_reason=stop
                           (and (not cut-off?)
                                (nil? eos-partial)
                                (< eos-attempts max-heal)
                                (mid-sentence-eos-cut? content (:usage response)))
                           (let [next-attempt (inc eos-attempts)
                                 delay-ms (trunc/self-heal-backoff-ms active-cfg next-attempt)
                                 sleep-fn (or (get-in active-cfg [:self-heal :sleep])
                                              (fn [ms] (Thread/sleep (long ms))))]
                             (safe-emit active-cfg {:status :turn/self-heal
                                                    :attempt next-attempt
                                                    :max-attempts max-heal
                                                    :backoff-ms delay-ms
                                                    :reason "mid-sentence-eos"})
                             (when (pos? delay-ms)
                               (sleep-fn delay-ms))
                             (reset! heartbeat (System/currentTimeMillis))
                             (recur (-> messages
                                        (conj {:role :assistant :content content})
                                        (conj {:role :user :content (trunc/continuation-nudge content nil)}))
                                    turn*
                                    (dec rounds-left)
                                    seen-calls*
                                    read-cache*
                                    exposure*
                                    discovered-tools*
                                    final-nudge-used?
                                    0
                                    phantom-streak
                                    truncation-nudges
                                    execute-nudges
                                    active-cfg
                                    loop-tried-providers
                                    next-attempt
                                    content))

                           (and phantom (< pstreak pthreshold))
                           (recur (conj messages {:role :user
                                                  :content (phantom-nudge-message phantom pstreak pthreshold)})
                                  turn*
                                  (dec rounds-left)
                                  seen-calls*
                                  read-cache*
                                  exposure*
                                  discovered-tools*
                                  final-nudge-used?
                                  0
                                  pstreak
                                  truncation-nudges
                                  execute-nudges
                                  active-cfg
                                  loop-tried-providers
                                  eos-attempts
                                  nil)

                           (and (zero? execute-nudges)
                                (ti/narration-without-mutation? prompt turn* content))
                           (recur (-> messages
                                      (conj {:role :assistant :content content})
                                      (conj {:role :user :content ti/execute-guard-nudge-message}))
                                  turn*
                                  (dec rounds-left)
                                  seen-calls*
                                  read-cache*
                                  exposure*
                                  discovered-tools*
                                  final-nudge-used?
                                  0
                                  phantom-streak
                                  truncation-nudges
                                  (inc execute-nudges)
                                  active-cfg
                                  loop-tried-providers
                                  eos-attempts
                                  nil)

                           (and (zero? execute-nudges)
                                (ti/unrun-fenced-shell? prompt content (:tool/results turn*)))
                           (recur (-> messages
                                      (conj {:role :assistant :content content})
                                      (conj {:role :user
                                             :content (ti/no-tool-calls-nudge
                                                       {:local-model? false})}))
                                  turn*
                                  (dec rounds-left)
                                  seen-calls*
                                  read-cache*
                                  exposure*
                                  discovered-tools*
                                  final-nudge-used?
                                  0
                                  phantom-streak
                                  truncation-nudges
                                  (inc execute-nudges)
                                  active-cfg
                                  loop-tried-providers
                                  eos-attempts
                                  nil)

                           (and (zero? execute-nudges)
                                (not (false? (:plan/completion-gate? active-cfg)))
                                (seq (plan/incomplete-steps id)))
                           (recur (-> messages
                                      (conj {:role :assistant :content content})
                                      (conj {:role :user
                                             :content (plan/completion-gate-nudge id)}))
                                  turn*
                                  (dec rounds-left)
                                  seen-calls*
                                  read-cache*
                                  exposure*
                                  discovered-tools*
                                  final-nudge-used?
                                  0
                                  phantom-streak
                                  truncation-nudges
                                  (inc execute-nudges)
                                  active-cfg
                                  loop-tried-providers
                                  eos-attempts
                                  nil)

                           :else
                           (let [stitched (if (and eos-partial
                                                   (not (trunc/degenerate-continuation? eos-partial content)))
                                            (trunc/stitch-continuation eos-partial content)
                                            content)
                                 any-tool-ok? (some #(= :ok (:status %)) (:tool/results turn*))
                                 final-content (if any-tool-ok?
                                                 (or (gas/strip-gaslighting-preamble stitched) stitched)
                                                 stitched)
                                 queued (when-let [drain (:turn/drain-queued active-cfg)]
                                          (drain))]
                             (if (and (string? queued) (not (str/blank? queued)))
                               (recur (-> messages
                                          (conj {:role :assistant :content final-content})
                                          (conj {:role :user
                                                 :content (queued-fold/injected-context
                                                           (not (str/blank? final-content))
                                                           queued)}))
                                      turn*
                                      (dec rounds-left)
                                      seen-calls*
                                      read-cache*
                                      exposure*
                                      discovered-tools*
                                      final-nudge-used?
                                      0
                                      0
                                      truncation-nudges
                                      execute-nudges
                                      active-cfg
                                      loop-tried-providers
                                      0
                                      nil)
                               (finish-turn id active-cfg prompt memory-matches semantic-ctx
                                            (cond-> turn*
                                              (pos? phantom-streak)
                                              (assoc :turn/phantom-nudged phantom-streak)
                                              (pos? eos-attempts)
                                              (assoc :turn/self-healed? true
                                                     :turn/self-heal-attempts eos-attempts))
                                            final-content (:usage response))))))
                       (let [streak (inc reasoning-streak)
                             rthreshold (or (:reasoning-nudge-threshold active-cfg)
                                            default-reasoning-nudge-threshold)]
                         (if (< streak rthreshold)
                           (let [cur-eff (or (:reasoning-effort/override active-cfg)
                                             (get-in active-cfg [:providers (:provider active-cfg) :reasoning-effort])
                                             (:reasoning-effort active-cfg))
                                 stepped-eff (when cur-eff (step-down-reasoning-effort cur-eff))
                                 retry-cfg (cond-> active-cfg
                                             stepped-eff (assoc :reasoning-effort stepped-eff
                                                                :reasoning-effort/override stepped-eff))]
                             (recur (conj messages {:role :user
                                                    :content (if (and (string? prompt)
                                                                      (boolean (re-find #"(?i)\b(fix|add|implement|update|edit|refactor|close|port|transpile|write|create|enforce|replace|remove|build|migrate)\b" prompt))
                                                                      (not-any? #(contains? #{"edit_file" "write_file" "clj_edit" "run_workflow"} (:tool/name %))
                                                                                (:tool/requests turn*)))
                                                               "[System: Your previous round produced reasoning with no tool call and 0 files have been edited yet. Emit `write_file` or `edit_file` NOW with `:verify_cmd` — do not run more recon.]"
                                                               (reasoning-nudge-message streak rthreshold))})
                                    turn*
                                    (dec rounds-left)
                                    seen-calls*
                                    read-cache*
                                    exposure*
                                    discovered-tools*
                                    final-nudge-used?
                                    streak
                                    phantom-streak
                                    truncation-nudges
                                    execute-nudges
                                    retry-cfg
                                    loop-tried-providers
                                    eos-attempts
                                    nil))
                           (let [edit-intent? (and (string? prompt)
                                                   (boolean (re-find #"(?i)\b(fix|add|implement|update|edit|refactor|close|port|transpile|write|create|enforce|replace|remove|build|migrate)\b" prompt)))
                                 any-file-write? (boolean (some #(and (contains? #{"edit_file" "write_file" "clj_edit" "run_workflow"} (:tool/name %))
                                                                      (= :ok (:status %)))
                                                                (:tool/results turn*)))
                                 recon-only-stall? (and edit-intent? (not any-file-write?))
                                 ;; ADR 0283 forbids dressing a 0-edit recon stall in a
                                 ;; SYNTHESIZED receipt. Asking the model itself for a one-line
                                 ;; summary is not that: it is evidence, and the honest stall
                                 ;; text stays the fallback and the outcome stays :turn/ok false.
                                 recon-only-stall-msg (when recon-only-stall?
                                                        (str "⚠️ Turn stopped after " (count (:tool/results turn*))
                                                             " recon call(s) with 0 file edits (" streak " empty replies). No files were changed."))
                                 receipt (when-not recon-only-stall? (ti/synthesize-silent-receipt turn*))]
                             (if-let [_ (or receipt recon-only-stall-msg)]
                               (let [low-cfg (assoc active-cfg :reasoning-effort/override "low")
                                     summary-resp
                                     (when-not (deadline-expired?)
                                       (try
                                         (complete-chain
                                          low-cfg
                                          {:provider (:provider low-cfg)
                                           :model (:model low-cfg)
                                           :messages (conj (vec messages)
                                                           {:role :user
                                                            :content (str "[System: Your tool calls completed, but your closing reply was empty. "
                                                                          "Write a concise, factual summary of what you completed, key outputs/paths, "
                                                                          "and any remaining blocker. Do not call any tools.]")})
                                           :provider/config (provider-config-for low-cfg (:provider low-cfg))})
                                         (catch Exception e
                                           (recovered/report! :bb-agent.core/closing-summary-retry e)
                                           nil)))
                                     summary-txt (not-empty (str/trim (str (:content summary-resp))))
                                     final-out (or summary-txt recon-only-stall-msg receipt)]
                                 (finish-turn id active-cfg prompt memory-matches semantic-ctx
                                              (cond-> (assoc turn* :turn/ok (not recon-only-stall?)
                                                             :turn/synthesized-receipt? (and (nil? summary-txt) (nil? recon-only-stall-msg))
                                                             :turn/closing-summary-retried? (some? summary-txt))
                                                (pos? eos-attempts)
                                                (assoc :turn/self-healed? true
                                                       :turn/self-heal-attempts eos-attempts))
                                              final-out (or (:usage summary-resp) (:usage response))))
                               (finish-turn id active-cfg prompt memory-matches semantic-ctx
                                            (assoc turn* :turn/ok false)
                                            (or recon-only-stall-msg (reasoning-death-message streak))
                                            (:usage response)))))))))))))))))))))

(defn run-turn!
  "THE RUN-STATE CHOKE POINT (2026-12-31, topic 2370). `run-turn-body!` sets
   :running at the top and only `finish-turn` clears it, so any throw that
   escapes the body (provider-exhausted, 'Exceeded tool rounds', a bug) left
   the session wedged at :running forever and the topic deaf. This wrapper is
   the one door: whatever the body throws, the session goes back to :idle and
   the pending-turns entry is cleared before the throw is re-thrown."
  [cfg prompt]
  (let [id (:session/id cfg)]
    (try
      (run-turn-body! cfg prompt)
      (catch Throwable t
        (when id
          (try
            (journal/set-run-state! id :idle)
            (pending-turns/complete! id)
            (catch Throwable _ nil)))
        (throw t)))))

