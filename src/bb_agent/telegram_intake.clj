(ns bb-agent.telegram-intake
  "Update consumption: everything that turns a Telegram update into
   actions — commands, media/albums, edits, reactions, approval replies,
   and the LLM turn spine. Extracted from telegram.clj (bk-bf8b, LOC
   ceiling); no behavior change. Lifecycle (polling) lives in
   bb-agent.telegram-lifecycle and calls the four public entry points."
  (:require [bb-agent.recovered-failure :as recovered]
            [bb-agent.anti-slop :as anti-slop]
            [bb-agent.approval :as approval]
            [bb-agent.archetypes :as archetypes]
            [bb-agent.autonomy :as autonomy]
            [bb-agent.beads :as beads]
            [bb-agent.blackboard :as blackboard]
            [bb-agent.blood-chat :as blood-chat]
            [bb-agent.bot-commands :as bot-commands]
            [bb-agent.config :as config]
            [bb-agent.context-budget :as cb]
            [bb-agent.core :as core]
            [bb-agent.cost-guard :as cost-guard]
            [bb-agent.doctor :as doctor]
            [bb-agent.what-changed :as what-changed]
            [bb-agent.episodic :as episodic]
            [bb-agent.hooks :as hooks]
            [bb-agent.model-commands :as model-commands]
            [bb-agent.model-picker :as picker]
            [bb-agent.modes :as modes]
            [bb-agent.orchestrator :as orchestrator]
            [bb-agent.outbox :as outbox]
            [bb-agent.pending-turns :as pending-turns]
            [bb-agent.plan :as plan]
            [bb-agent.policy :as policy]
            [bb-agent.recipes :as recipes]
            [bb-agent.review-queue :as rq]
            [bb-agent.rules :as rules]
            [bb-agent.self-heal :as self-heal]
            [bb-agent.session :as session]
            [bb-agent.session-journal :as journal]
            [bb-agent.session-ops :as session-ops]
            [bb-agent.session-lane :as session-lane]
            [bb-agent.skill :as skill]
            [bb-agent.stop-intent :as stop-intent]
            [bb-agent.tool-breaker :as tool-breaker]
            [bb-agent.telegram-approval-ui :as approval-ui]
            [bb-agent.telegram-attachment :as attachment]
            [bb-agent.telegram-cockpit :as cockpit]
            [bb-agent.telegram-delight :as delight]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-extract :as extract]
            [bb-agent.telegram-flow :as flow]
            [bb-agent.telegram-group-context :as gctx]
            [bb-agent.telegram-group :as group]
            [bb-agent.telegram-guard :as guard]
            [bb-agent.telegram-media :as media]
            [bb-agent.telegram-notes :as notes]
            [bb-agent.telegram-presence :as presence]
            [bb-agent.telegram-rich :as tr]
            [bb-agent.telegram-state :as state]
            [bb-agent.telegram-upload :as upload]
            [bb-agent.telegram-voice :as voice]
            [bb-agent.time-travel :as time-travel]
            [bb-agent.turn-diagnostics :as turn-diag]
            [bb-agent.usage :as usage]
            [clojure.string :as str]))

(def ^:private default-max-turn-images 6)

(def ^:private image-mime-by-extension
  {"jpg" "image/jpeg" "jpeg" "image/jpeg" "png" "image/png" "webp" "image/webp"
   "gif" "image/gif" "heic" "image/heic" "heif" "image/heif" "bmp" "image/bmp"})

(defn- photo-mime
  "The mime to send for one persisted attachment, or nil when it is not an image.

   Telegram reports some photos as application/octet-stream, and older persisted
   records carry no mime at all; filtering on `image/*` alone silently dropped
   those out of the vision lane (2026-12-09). Evidence order: a declared image
   mime, then the file extension, then the descriptor's :photo kind."
  [saved]
  (let [declared (some-> (:mime-type saved) str/lower-case)
        ext (some-> (:path saved) (str/split #"\.") last str/lower-case)]
    (or (when (str/starts-with? (or declared "") "image/")
          declared)
        (get image-mime-by-extension ext)
        (when (= :photo (:kind saved)) "image/jpeg"))))

(defn attachment-context
  "One persisted attachment rendered as bounded turn-input context. Public:
  the web lane persists its own uploads as the same descriptor shape
  ({:kind :path :mime-type :bytes}) and reuses this renderer verbatim —
  one attachment contract, two channels."
  [telegram-cfg saved]
  (when saved
    (let [voice-kind? (contains? #{:voice} (:kind saved))
          ;; One predicate decides "is this an image", shared with the vision
          ;; lane. When the renderer used a narrower test than the descriptor
          ;; builder, a photo with a generic mime got "extraction unavailable"
          ;; in the prompt while its bytes rode the vision lane — and the model
          ;; dutifully reported it could not read the image (2026-12-09).
          image? (some? (photo-mime saved))
          body (cond
                 voice-kind?
                 (voice/annotation telegram-cfg saved)

                 image?
                 ;; Never name the failure mode in the prompt. This note used
                 ;; to read "...; text extraction does not apply to images" —
                 ;; the bytes rode the vision lane and were perfectly
                 ;; readable, but the model read the words "text extraction"
                 ;; and answered "I can't extract text from the attached
                 ;; photo" (2026-12-09, four times). Say what to DO with the
                 ;; image, not what cannot be done to it.
                 "[image attached — read the image itself and describe what it shows]"

                 :else
                 (or (extract/extract-text
                      saved
                      {:max-chars (or (:attachment-text-max-chars telegram-cfg)
                                      20000)})
                     "[text extraction unavailable; the persisted bytes remain available at the path above]"))]
      (str "\n[Telegram attachment: " (:path saved)
           "; kind=" (name (:kind saved))
           (when-let [mime-type (:mime-type saved)]
             (str "; mime=" mime-type))
           "; bytes=" (:bytes saved) "]"
           "\n[Attachment content begin]\n"
           body
           "\n[Attachment content end]"))))

(defn- image-descriptors
  "Provider-ready image descriptors for persisted attachments, bounded to
   :vision/max-images (default 6). Returns [descriptors skipped-count]:
   albums persist every member, but one turn must not ship twenty base64
   images to the provider."
  [telegram-cfg saved-coll]
  (let [limit (max 1 (long (or (:vision/max-images telegram-cfg)
                               default-max-turn-images)))
        imgs (->> saved-coll
                  (keep (fn [s]
                          (when-let [mime (photo-mime s)]
                            {:path (:path s) :mime-type mime})))
                  vec)]
    [(vec (take limit imgs)) (max 0 (- (count imgs) limit))]))

(defn handle-reaction!
  "Record a bounded reaction note (👍 on message #N) as session context —
   a reaction is signal, never a turn."
  [cfg reaction]
  (when (and reaction (:reactions-context (:telegram cfg) true))
    (let [msg {:chat (:chat reaction)
               :message_thread_id (:message_thread_id reaction)
               :from (:user reaction)}
          sender (or (get-in reaction [:user :username])
                     (get-in reaction [:user :first_name])
                     "unknown")
          emojis (->> (:new_reaction reaction)
                      (keep :emoji)
                      (str/join " "))]
      (when (and (seq emojis)
                 (guard/message-allowed? cfg msg))
        (notes/add-raw! (config/home) (group/session-id msg)
                        (str "[Telegram reaction from " sender ": " emojis
                             " on message #" (:message_id reaction) "]"))))))

(defn- session-context-notes
  "Everything recorded since the last reply that the next turn should see,
   consumed exactly once: edit notes AND reaction notes. Both live in the
   same per-session note file; dropping the reaction lines here made a 👍
   invisible to the following turn."
  [session-id]
  (let [taken (notes/take! (config/home) session-id)
        edits (remove #(str/starts-with? % "[Telegram reaction") taken)
        reactions (filter #(str/starts-with? % "[Telegram reaction") taken)]
    (str (when (seq edits)
           (str "\n[Context: the sender edited earlier messages since your last reply]\n"
                (str/join "\n" (->> edits reverse (take 3) reverse))))
         (when (seq reactions)
           (str "\n" (str/join "\n" reactions) "\n")))))

(defn goal-command->plan-prompt
  "Rewrite `/goal <task>` into a normal turn prompt with Plan Engine v2
   guidance (ADR 0138). Returns nil for bare `/goal` or non-goal prompts."
  [text]
  (when (string? text)
    (let [t (str/trim text)]
      (when (str/starts-with? t "/goal ")
        (let [spec (str/trim (subs t (count "/goal ")))]
          (when-not (str/blank? spec)
            (str "[Plan Mode — Goal Runner retired (ADR 0138)] Use the `plan` tool (with verify_cmd / verify_all_cmd) to create a step checklist and execute this end-to-end:\n\n"
                 spec)))))))

(defn plan-action
  "Classify the arguments to a routed Plan Engine chat command."
  [text]
  (case (some-> (second (str/split (str/trim (or text "")) #"\s+" 2))
                str/lower-case)
    nil :status
    "clear" :clear
    "archive" :archive
    :unknown))

(defn chat-command
  "Session-level commands answered without an LLM turn. Public: the web
   turn lane (bb-agent.web-turn) routes its compose box through the same
   dispatch so both channels agree on what a command is."
  [text]
  (cond
    (and text (= "/goal" (str/trim text)))
    :goal-retired

    (and text (let [t (str/trim text)]
                (or (= "/plan" t)
                    (str/starts-with? t "/plan "))))
    :plan

    (and text (let [t (str/trim text)]
                (or (= "/codemode" t)
                    (str/starts-with? t "/codemode "))))
    :codemode

    (and text (let [t (str/trim text)]
                (or (= "/archetype" t)
                    (str/starts-with? t "/archetype "))))
    :archetype

    (and text (let [t (str/trim text)]
                (or (= "/zine" t)
                    (str/starts-with? t "/zine "))))
    :zine

    (and text (let [t (str/trim text)]
                (or (= "/orchestrate" t)
                    (str/starts-with? t "/orchestrate "))))
    :orchestrate

    (and text (let [t (str/trim text)]
                (or (= "/outbox" t)
                    (str/starts-with? t "/outbox "))))
    :outbox

    (and text (let [t (str/trim text)]
                (or (= "/doctor" t) (= "/health" t))))
    :doctor

    (and text (let [t (str/trim text)]
                (or (= "/deck" t) (= "/webdeck" t))))
    :deck

    (and text (let [t (str/trim text)]
                (or (= "/what_changed" t) (= "/what-changed" t)
                    (str/starts-with? t "/what_changed ")
                    (str/starts-with? t "/what-changed "))))
    :what-changed

    (and text (let [t (str/trim text)]
                (or (= "/antislop" t)
                    (str/starts-with? t "/antislop "))))
    :anti-slop

    (and text (let [t (str/trim text)]
                (or (= "/beads" t)
                    (str/starts-with? t "/beads "))))
    :beads

    ;; /blood is routed by the chat parser itself, so the router and the
    ;; handler accept exactly the same lines - one seam, no drift.
    (and text
         (not= :not-blood (:command (blood-chat/parse-command text))))
    :blood

    (and text (let [t (str/trim text)]
                (= "/modes" t)))
    :modes

    (and text (let [t (str/trim text)]
                (or (= "/mode" t)
                    (str/starts-with? t "/mode "))))
    :mode

    (and text (let [t (str/trim text)]
                (or (= "/checkpoints" t) (= "/checkpoints " t))))
    :checkpoints

    (and text (let [t (str/trim text)]
                (or (= "/diff" t)
                    (str/starts-with? t "/diff "))))
    :diff

    (and text (let [t (str/trim text)]
                (or (= "/undo" t)
                    (str/starts-with? t "/undo "))))
    :undo

    (and text (let [t (str/trim text)]
                (or (= "/remember" t)
                    (str/starts-with? t "/remember "))))
    :remember

    (and text (let [t (str/trim text)]
                (or (= "/recall" t)
                    (str/starts-with? t "/recall "))))
    :recall

    (and text (let [t (str/trim text)]
                (or (= "/forget" t)
                    (str/starts-with? t "/forget "))))
    :forget

    (and text (= "/status" (str/trim text)))
    :status

    (and text (= "/resume" (str/trim text)))
    :resume

    (and text (let [t (str/trim text)]
                (or (= "/hooks" t)
                    (str/starts-with? t "/hooks "))))
    :hooks

    (and text (let [t (str/trim text)]
                (or (= "/policy" t)
                    (str/starts-with? t "/policy "))))
    :policy

    (and text (let [t (str/trim text)]
                (or (= "/rules" t)
                    (str/starts-with? t "/rules "))))
    :rules

    (and text (let [t (str/trim text)]
                (or (= "/budget" t)
                    (str/starts-with? t "/budget "))))
    :budget

    (and text (let [t (str/trim text)]
                (or (= "/review" t)
                    (str/starts-with? t "/review "))))
    :review

    (and text (let [t (str/trim text)]
                (or (= "/recipe" t)
                    (str/starts-with? t "/recipe ")
                    (= "/recipes" t))))
    :recipe

    (and text (let [t (str/trim text)]
                (or (= "/swarm-status" t)
                    (= "/blackboard" t))))
    :swarm-status

    (and text (let [t (str/trim text)]
                (or (= "/heal" t)
                    (str/starts-with? t "/heal "))))
    :heal

    (and text (let [t (str/trim text)]
                (or (= "/cost" t) (= "/cost-guard" t))))
    :cost-guard

    (and text (let [t (str/trim text)]
                (or (= "/breakers" t) (str/starts-with? t "/breakers "))))
    :breakers

    (and text (let [t (str/trim text)]
                (or (= "/models" t)
                    (str/starts-with? t "/models "))))
    :models

    (and text (let [t (str/trim text)]
                (or (str/starts-with? t "/model ") (= "/model" t))))
    :model

    (and text (let [t (str/trim text)]
                (or (= "/session" t) (str/starts-with? t "/session "))))
    :session

    (and text (= "/compact" (str/trim text)))
    :compact

    (and text (let [t (str/trim text)]
                (or (= "/rewind" t) (str/starts-with? t "/rewind "))))
    :rewind

    (and text (let [t (str/trim text)]
                (or (= "/fork" t) (str/starts-with? t "/fork "))))
    :fork

    :else
    (or (case text
    ("/new" "/reset") :new
    ("/usage" "/stats") :usage
    ("/autonomy") :autonomy
    ("/plans" "/goals") :plan
    ("/skills" "/help") :skills
    nil)
      (when (stop-intent/stop-intent? text) :stop))))

(defn skill-command
  "If text starts with /<skill-name>, returns composed prompt with skill
  body or nil. Public: the web compose box resolves skills through the
  same matcher. Underscore spellings (the only form the Telegram menu can
  show for hyphenated skills) resolve via bot-commands/resolve-skill."
  [text]
  (when (and text (str/starts-with? (str/trim text) "/"))
    (let [trimmed (str/trim text)
          parts (str/split trimmed #"\s+" 2)
          cmd-name (subs (first parts) 1)
          input (or (second parts) "")
          skills (skill/discover-all-skills)]
      (when-let [matched (bot-commands/resolve-skill skills cmd-name)]
        (skill/compose-prompt matched input)))))

(defonce ^:private active-turn-cancels (atom {}))

(defn register-turn-cancel!
  "Register a cancel atom for an in-flight session turn."
  [session-id cancel-atom]
  (when (and session-id cancel-atom)
    (swap! active-turn-cancels assoc session-id cancel-atom))
  cancel-atom)

(defn unregister-turn-cancel!
  [session-id]
  (when session-id
    (swap! active-turn-cancels dissoc session-id))
  nil)

(defn request-stop!
  "Signal any in-flight turn for `session-id` to stop cleanly. Returns true if a turn was active."
  [session-id]
  (if-let [a (get @active-turn-cancels session-id)]
    (do (reset! a true) true)
    false))

(def ^:private read-only-chat-commands
  "Commands safe for non-operator group participants. All other commands
   (including /model, /mode, /policy, /undo, /orchestrate, /heal, /breakers,
   /outbox, /new, /remember, /forget) require `:operator? true`. `:beads` and
   `:blood` enforce `:operator?` internally for mutating subcommands."
  #{:doctor :deck :what-changed :anti-slop :modes :checkpoints :diff
    :budget :stats :usage :plan :goal-retired :codemode :zine :skills :autonomy :help
    :beads :blood})

;; One Blood REPL atom per chat session, so `/blood repl` keeps its
;; definitions between messages.
(defonce ^:private blood-repl-sessions (atom {}))

(def ^:private blood-mutating-subcommands
  "Blood subcommands that run code or write to a store. Everything else —
   help, doctor, scan, brain, and a bare latency watch — is a read."
  #{:bankai :unison :repl :sync})

(defn blood-operator-only?
  "True when one parsed `/blood` line mutates state, and therefore needs
   `:operator? true`.

   Pure and total, because it is the single seam the intake gate reads: the
   subcommand set above plus the one flag that turns a read into a write
   (`watch --save` rewrites the saved latency baseline). A bare `watch`,
   `scan`, `brain`, `doctor` and `help` stay open to every participant; the
   dry-run/`--apply` split inside `sync` does not widen the gate, because
   the whole subcommand is operator work."
  [parsed]
  (or (contains? blood-mutating-subcommands (:command parsed))
      (and (= :watch (:command parsed)) (true? (:save? parsed)))))

(defn- blood-repl-session
  "The Blood REPL session atom for one chat session, or nil when the
   session has no id to key it by."
  [session-id]
  (when (and (string? session-id) (not (str/blank? session-id)))
    (or (get @blood-repl-sessions session-id)
        (get (swap! blood-repl-sessions
                    (fn [m]
                      (if (contains? m session-id)
                        m
                        (assoc m session-id (atom nil)))))
             session-id))))

(defn handle-chat-command
  "Answer a chat command without an LLM turn. Public: shared verbatim
  with the web turn lane (bb-agent.web-turn) — one implementation of
  /new /usage /model /models /goals /skills /stop, two channels."
  ([cmd session-id text chat-id thread-id]
   (handle-chat-command cmd session-id text chat-id thread-id nil))
  ([cmd session-id text chat-id thread-id opts]
   (if (and (false? (:operator? opts))
            (not (contains? read-only-chat-commands cmd)))
     "🔒 Operator only: this command modifies state or configuration."
     (case cmd
    ;; :goal-request/:build-goal are intercepted in the dispatch before this
    ;; runs (V1a: detached authoring, no flow wrapper needed) — deliberately
    ;; NOT cased here so an un-intercepted goal request can never silently
    ;; take the generic-command path.
    :orchestrate
    (let [tcfg (when chat-id (:telegram (config/load-config)))
          notify-opts (when (and chat-id tcfg)
                        {:chat-id chat-id
                         :thread-id thread-id
                         :on-complete
                         (fn [res]
                           (delivery/send-message!
                            tcfg chat-id
                            (str "🎛️ Orchestrator `" (:run-id res) "` finished: "
                                 (name (or (:status res) :unknown))
                                 "\nReport: " (:report-path res))
                            {:thread-id thread-id}))})]
      (orchestrator/handle-command! text (or notify-opts {})))
    :doctor (doctor/format-runtime-health (doctor/runtime-health))
    :deck "Web Deck is retired (ADR 0150). Use Telegram or the CLI directly."
      :what-changed (what-changed/current)
    :anti-slop (let [arg (str/trim (str/replace (str (or text "")) #"^/antislop(?:@\S+)?\s*" ""))
                     targets (if (str/blank? arg) ["src" "test"] (str/split arg #"\s+"))]
                 (anti-slop/format-report (anti-slop/scan-paths targets)))
    :beads (beads/handle-command! text (beads/repo-root) opts)
    :blood (let [parsed (blood-chat/parse-command text)
                 ;; Same gate as /beads: a mutating blood subcommand needs
                 ;; :operator? true, and a missing operator flag is no
                 ;; operator (fail closed).
                 operator? (boolean (:operator? opts))]
             (if (and (not operator?) (blood-operator-only? parsed))
               "🔒 Operator only: this command modifies state or configuration."
               (blood-chat/handle-command! text
                                          {:operator? operator?
                                           :repl-session (blood-repl-session session-id)})))
    :modes (modes/format-modes-list session-id)
    :mode (let [arg (str/trim (str/replace (str (or text "")) #"^/mode(?:@\S+)?\s*" ""))]
            (if (str/blank? arg)
              (modes/format-modes-list session-id)
              (let [k (keyword (str/lower-case arg))]
                (if (contains? (modes/all-modes) k)
                  (let [spec (modes/set-session-mode! session-id k)]
                    (str "🎭 Mode switched to `" (name (:id spec)) "` — " (:label spec)
                         (when (:read-only? spec) " [read-only]")))
                  (str "❓ Unknown mode `" arg "`. Use `/modes` to list.")))))
    :checkpoints (time-travel/format-checkpoints session-id)
    :diff (let [arg (str/trim (str/replace (str (or text "")) #"^/diff(?:@\S+)?\s*" ""))
                ws (or (:cwd (config/load-config)) (System/getProperty "user.dir"))
                res (time-travel/cumulative-diff session-id ws (when-not (str/blank? arg) arg))]
            (if (:ok? res)
              (str "📐 Diff since `" (:step-id res) "` ("
                   (get-in res [:stats :files-changed]) " file(s), risk="
                   (name (get-in res [:risk :level])) ")\n" (:diff res))
              "No checkpoint found for diff."))
    :undo (let [arg (str/trim (str/replace (str (or text "")) #"^/undo(?:@\S+)?\s*" ""))
                ws (or (:cwd (config/load-config)) (System/getProperty "user.dir"))
                res (time-travel/restore-step! session-id ws (when-not (str/blank? arg) arg))]
            (if (:ok? res)
              (str "⏪ Restored to `" (:step-id res) "` (safety snapshot: `" (:safety-step-id res) "`).")
              (str "⚠️ Restore failed: " (or (:error res) (:reason res) "unknown"))))
    :remember (let [arg (str/trim (str/replace (str (or text "")) #"^/remember(?:@\S+)?\s*" ""))]
                (if (str/blank? arg)
                  "Usage: `/remember <fact>`"
                  (let [m (episodic/remember! arg {:session-id session-id :source :chat})]
                    (str "🧠 Remembered `" (:id m) "` [" (name (:tier m)) "]: " (:text m)))))
    :recall (let [arg (str/trim (str/replace (str (or text "")) #"^/recall(?:@\S+)?\s*" ""))
                  hits (episodic/recall arg {:limit 8})]
              (if (seq hits)
                (str "🧠 Recalled (" (count hits) "):\n"
                     (str/join "\n" (map #(str "• `" (:id %) "` [" (name (:tier %)) "] " (:text %)) hits)))
                "No matching episodic memories."))
    :forget (let [arg (str/trim (str/replace (str (or text "")) #"^/forget(?:@\S+)?\s*" ""))
                  {:keys [deleted? id]} (episodic/forget! arg {})]
              (if deleted?
                (str "🗑️ Forgot `" id "`.")
                (str "🔒 Could not delete `" id "` (not found or pinned).")))
    :status (cockpit/status-dashboard session-id)
    :resume (cockpit/resume-shortcut!)
    :hooks (hooks/format-hooks-report {})
    :policy (let [arg (str/trim (str/replace (str (or text "")) #"^/policy(?:@\S+)?\s*" ""))]
              (if (str/blank? arg)
                (policy/format-policy-report session-id)
                (let [k (keyword (str/lower-case arg))]
                  (if (contains? policy/sandbox-profiles k)
                    (do (policy/set-profile! session-id k)
                        (str "🛡️ Policy profile switched to `" (name k) "`."))
                    (str "❓ Unknown profile `" arg "`. Options: "
                         (str/join ", " (map name (keys policy/sandbox-profiles))))))))
    :rules (let [arg (str/trim (str/replace (str (or text "")) #"^/rules(?:@\S+)?\s*" ""))
                 ws (or (:cwd (config/load-config)) (System/getProperty "user.dir"))
                 files (if (str/blank? arg) [] (str/split arg #"\s+"))]
             (rules/format-rules-report ws files))
    :budget (let [ws (or (:cwd (config/load-config)) (System/getProperty "user.dir"))
                  compiled-rules (rules/compile-rules-for-files ws [] {:max-tokens 2000})
                  mem-hits (episodic/recall "" {:limit 8 :touch? false})]
              (cb/format-budget-report {:system "Theseus autonomous coding runtime"
                                        :rules (:text compiled-rules)
                                        :tools "core + aci + repo_map + beads"
                                        :repo-map (str "rules=" (count (:included compiled-rules)))
                                        :memory (str/join "\n" (map :text mem-hits))
                                        :history ""
                                        :scratchpad ""}))
    :review (rq/format-queue-report)
    :recipe (let [ws (or (:cwd (config/load-config)) (System/getProperty "user.dir"))]
              (recipes/format-recipes-report ws (str (config/home))))
    :swarm-status (blackboard/format-blackboard-status)
    :heal (let [arg (str/trim (str/replace (str (or text "")) #"^/heal(?:@\S+)?\s*" ""))
                apply? (= "apply" (str/lower-case arg))]
            (self-heal/format-heal-report (self-heal/heal! {:apply? apply?})))
    :cost-guard (cost-guard/format-report
                 (cost-guard/evaluate (assoc (config/load-config) :session/id session-id)))
    :breakers (let [arg (str/trim (str/replace (str (or text "")) #"^/breakers(?:@\S+)?\s*" ""))]
                (if (= "reset" (str/lower-case arg))
                  (do (tool-breaker/reset!)
                      "🔌 Tool breakers reset — all circuits closed.")
                  (tool-breaker/format-report)))
    :outbox (let [arg (str/trim (str/replace (str (or text "")) #"^/outbox(?:@\S+)?\s*" ""))
                  sub (str/lower-case arg)]
              (cond
                (= "replay" sub)
                (let [{:keys [replayed skipped-poison]} (outbox/replay-dead! {})]
                  (str "📬 Outbox replay: " replayed " dead-letter(s) re-queued"
                       (when (pos? (long skipped-poison))
                         (str ", " skipped-poison " poison file(s) skipped"))
                       "."))
                (= "prune" sub)
                (let [{:keys [pruned remaining]} (outbox/prune-dead! {} {:apply? true})]
                  (str "🧹 Outbox prune: removed " pruned " expired dead-letter(s), " remaining " remaining."))
                :else
                (str "📬 Outbox: " (outbox/pending-count {}) " pending, "
                     (outbox/dead-count {}) " dead-letter(s)."
                     (when (pos? (outbox/dead-count {}))
                       " Send `/outbox replay` to retry or `/outbox prune` to expire old dead letters."))))
    :stop (if (request-stop! session-id)
            "🛑 Stopping the active turn."
            "🛑 Nothing running right now.")
    :goal-retired
    "🎯 Goal runner is retired (ADR 0138). Normal prompts now have full Plan Engine v2 parity (live checklist, verification, auto-rollback, escalation & auto-resume). Use /plan [archive|clear] to inspect plans, or /goal <task> as a shortcut for a planned turn."
    :codemode
    (let [cfg (config/load-config)
          arg (str/lower-case (str/trim (str (or (second (str/split (str/trim (or text "")) #"\s+" 2)) ""))))
          new-mode (case arg
                     ("on" "codemode" "pure") :codemode
                     "hybrid" :hybrid
                     ("off" "classic") :classic
                     nil)]
      (when new-mode
        (config/write-config! (assoc cfg :tools/mode new-mode)))
      (let [active-mode (or new-mode (:tools/mode cfg) :classic)
            defs ((requiring-resolve 'bb-agent.tools/active-definitions) (assoc cfg :tools/mode active-mode))
            approx-tok (quot (count (pr-str defs)) 4)]
        (str "⚡ Tool mode: `" (name active-mode) "` (" (count defs) " advertised tool(s), ~" approx-tok " schema tok/round).\n"
             "Usage: `/codemode on` (3 tools: run_workflow + discover_tools + plan), `/codemode hybrid` (7 core tools), `/codemode off` (classic 32 tools).")))
    :archetype
    (let [cfg (config/load-config)
          sess-meta (or (session/load-metadata session-id) {})
          raw-arg (str/trim (str (or (second (str/split (str/trim (or text "")) #"\s+" 2)) "")))
          tokens (str/split (str/lower-case raw-arg) #"\s+")
          global? (= "global" (first tokens))
          arg (if global? (or (second tokens) "") (str/lower-case raw-arg))
          set-mode! (fn [m]
                      (if global?
                        (config/write-config! (assoc cfg :archetype/mode m))
                        (session/save-metadata! session-id (assoc sess-meta :archetype/mode m))))
          scope-lbl (if global? "global default" "this session")]
      (cond
        (or (str/blank? arg) (= "list" arg))
        (let [cur (or (:archetype/mode sess-meta) (:archetype/mode cfg) :auto)
              src (if (:archetype/mode sess-meta) "session" "global")]
          (str "🎭 Archetype mode: `" (if (keyword? cur) (name cur) (str cur)) "` (" src ")\n"
               (str/join "\n" (archetypes/summary-lines))
               "\nUsage: `/archetype auto` (default), `/archetype off`, `/archetype <name>` (session-scoped; prefix `global` for bot-wide)."))

        (= "auto" arg)
        (do (set-mode! :auto)
            (str "🎭 Archetype mode set to `auto` (" scope-lbl ") — routes only on your current message; owner instructions always have full veto."))

        (contains? #{"off" "none" "disabled"} arg)
        (do (set-mode! :off)
            (str "🎭 Archetype mode set to `off` (" scope-lbl ") — no archetype directives injected."))

        :else
        (if-let [spec (archetypes/resolve-archetype arg)]
          (do (set-mode! (:id spec))
              (str "🎭 Archetype pinned to `" (name (:id spec)) "` (" (:label spec) ", " scope-lbl "). Send `/archetype auto` to resume auto-routing."))
          (str "❓ Unknown archetype `" arg "`. Send `/archetype list` to see available archetypes."))))
    :zine
    (:text (delight/build-eileen-zine))
    :plan
    (case (plan-action text)
        :clear
        (if (plan/load-plan session-id)
          (do (plan/clear-plan! session-id)
              "🧹 Plan cleared for this session.")
          "📋 No active plan in this session to clear.")

        :archive
        (let [archived (take 10 (plan/list-archived-plans))]
          (if (seq archived)
            (str "📦 Archived Plans (latest " (count archived) "):\n"
                 (str/join "\n"
                           (map (fn [p]
                                  (str "• ✅ " (or (:title p) "Untitled")
                                       " (" (count (:steps p)) " steps) — "
                                       (or (:session/id p) (:session-id p) "?")))
                                archived)))
            "📦 No archived plans yet."))

        (if-let [p (plan/load-plan session-id)]
          (let [steps (or (:steps p) [])
                lines (map (fn [{:keys [status title]}]
                             (str (case status
                                    :done "☑️ "
                                    :in-progress "⏳ "
                                    :skipped "⏭️ "
                                    "⬜ ")
                                  title))
                           steps)]
            (str "📋 " (or (:title p) "Active Plan") "\n"
                 (str/join "\n" lines)))
          (let [resumable (plan/resumable-plans)]
            (if (seq resumable)
              (str "📋 Active Plans (" (count resumable) "):\n"
                   (str/join "\n"
                             (map (fn [p]
                                    (str "• " (or (:title p) "Untitled")
                                         " [" (or (:session/id p) (:session-id p) "?") "]"))
                                  resumable)))
              "📋 No active plan in this session. Use /plan archive to view completed plans."))))
    :models (:reply (model-commands/apply! (config/load-config)
                                           (model-commands/parse text)))
    :new (do (session/reset! session-id)
             "🧹 Session reset — fresh context from here.")
    :session (let [rest-arg (some-> (second (str/split (str/trim (or text "")) #"\s+" 2)) str/trim not-empty)
                   [sub val-s] (when rest-arg (str/split rest-arg #"\s+" 2))]
               (case (some-> sub str/lower-case)
                 "title" (if (str/blank? val-s)
                           "Usage: /session title <new title>"
                           (do (journal/annotate-session! session-id {:title (str/trim val-s)})
                               (str "🏷️ Session title set: " (str/trim val-s))))
                 "tag" (if (str/blank? val-s)
                         "Usage: /session tag <label>"
                         (let [cur (get-in (session/load-metadata session-id) [:annotations :tags] [])
                               next-tags (vec (distinct (conj (vec cur) (str/trim val-s))))]
                           (journal/annotate-session! session-id {:tags next-tags})
                           (str "🏷️ Tags: " (str/join ", " next-tags))))
                 "pin" (let [cur (boolean (get-in (session/load-metadata session-id) [:annotations :pinned?]))
                             nxt (not cur)]
                         (journal/annotate-session! session-id {:pinned? nxt})
                         (if nxt "📌 Session pinned." "📌 Session unpinned."))
                 (session-ops/format-session-summary (session-ops/session-summary session-id))))
    :compact (let [res (session/compact-session-file! session-id {:keep-full 5})]
               (if (:compacted? res)
                 (format "🗜️ Compacted %d turn(s): %.1f KB → %.1f KB."
                         (long (or (:archived-turns res) 0))
                         (/ (double (or (:before-bytes res) 0)) 1024.0)
                         (/ (double (or (:after-bytes res) 0)) 1024.0))
                 (format "🗜️ Session already compact (%.1f KB)."
                         (/ (double (or (:before-bytes res) 0)) 1024.0))))
    :rewind (let [arg (second (str/split (str/trim (or text "")) #"\s+" 2))
                  n (try (if (str/blank? arg) 1 (Long/parseLong (str/trim arg)))
                         (catch Exception _ 1))
                  res (session-ops/rewind-session! session-id n)]
              (if (:ok? res)
                (str "⏪ Rewound " (:dropped res) " turn(s) — " (:remaining res) " remaining."
                     (when (:checkpoint-cleared? res) " (compaction checkpoint rebased)"))
                (str "🚫 Rewind failed: " (:error res))))
    :fork (let [arg (second (str/split (str/trim (or text "")) #"\s+" 2))
                dst (some-> arg str/trim not-empty)]
            (if-not dst
              "Usage: /fork <new-session-name>"
              (let [res (session-ops/fork-session! session-id dst)]
                (if (:ok? res)
                  (str "🌿 Forked " (:turns res) " turn(s) → `" (:dst-id res) "`")
                  (str "🚫 Fork failed: " (:error res))))))
    :usage (let [r (usage/report)
                 by-provider (->> (:by-provider r)
                                  (map (fn [[p v]] (str (some-> p name) ": "
                                                        (:tokens/total v) " tok")))
                                  (str/join ", "))]
             (str "📊 Usage: " (:usage/events r) " events, "
                  (:tokens/total r) " tokens"
                  (format ", ~$%.4f" (double (or (:cost/estimate-usd r) 0)))
                  (when (seq by-provider) (str " (" by-provider ")"))))
    :autonomy (autonomy/report (autonomy/granted-tier)
                               (autonomy/load-ledger))
    :model (let [cfg (config/load-config)
                 meta* (when (and (string? session-id) (not (str/blank? session-id)))
                         (session/load-metadata session-id))
                 sess-m (some-> (:model meta*) str str/trim not-empty)
                 eff-m (or sess-m (:model cfg))
                 arg (second (str/split (str/trim (or text "")) #"\s+" 2))]
             (if (str/blank? arg)
               (let [fallbacks (map :model (:provider/fallbacks cfg))
                     catalog (distinct (concat [eff-m (:model cfg)] fallbacks (:models cfg)))]
                 (str "🤖 Model: " eff-m
                      (when (and sess-m (not= sess-m (:model cfg)))
                        (str " (topic override; global: " (:model cfg) ")"))
                      (when (:vision-model cfg) (str "\n👁 Vision: " (:vision-model cfg)))
                      "\n\nPicker:\n"
                      (str/join "\n"
                                (map (fn [m] (str "• " m
                                                  (when (= m eff-m) " ← current")
                                                  (when (some #{m} fallbacks) " (fallback)")))
                                     catalog))
                      "\n\n/model <provider/name> to switch — persists, next message uses it."
                      (when-not (seq (:models cfg))
                        "\nAdd :models [\"provider/name\" …] to config.edn to grow this list.")))
               (let [clean-arg (-> (str/trim arg) (str/replace #"\s*/\s*" "/"))]
                 (if-not (str/includes? clean-arg "/")
                   (str "🚫 Model names look like provider/name — got: " arg ". No change.")
                   (let [[prefix rest-m] (str/split clean-arg #"/" 2)
                         prov-kw (keyword prefix)
                         known-prov? (contains? (:providers cfg) prov-kw)
                         new-prov (if known-prov? prov-kw (:provider cfg))
                         new-model (if known-prov? rest-m clean-arg)
                         cfg* (assoc cfg :provider new-prov :model new-model)]
                     (config/write-config! cfg*)
                     (when (and meta* (or (:model meta*) (:provider meta*)))
                       (session/save-metadata! session-id (assoc meta* :provider new-prov :model new-model)))
                     (str "🤖 Model switched: " (name (or (:provider cfg) :default)) "/" eff-m
                          " → " (name (or new-prov :default)) "/" new-model
                          "\nPersisted to config — the next message runs on it."))))))
    :skills (let [skills (skill/discover-all-skills)
                  native "⌨️ Commands: /new /reset /session /compact /rewind /fork /usage /autonomy /plan /model /models /skills"
                  lines (map (fn [{:keys [name description]}]
                               (str "• /" name " — "
                                    (let [d (str/replace (or description "") #"\s+" " ")]
                                      (if (> (count d) 60) (str (subs d 0 60) "…") d))))
                             skills)]
              (if (seq lines)
                (str native "\n🧩 Skills (" (count skills) ") — /<name> <input> runs one:\n"
                     (str/join "\n" lines))
                (str native "\nNo skills found.")))))))

(defn- format-turn-failure [e]
  (let [m (or (.getMessage e) (str (type e)))
        tried (:fallback/tried (ex-data e))
        detail (when (seq tried)
                 (->> tried
                      (map (fn [{:fallback/keys [provider reason]}]
                             (str (some-> provider name) ": " reason)))
                      (str/join " | ")))
        full (if (seq detail) (str m " (" detail ")") m)]
    (if (> (count full) 450)
      (str (subs full 0 450) "…")
      full)))

(defn- notify-turn-failure!
  "A dead turn must never be silent: swap the ack reaction to a failure
   signal and send one bounded error reply. The notice itself failing
   degrades to a log line, never a poll crash."
  [telegram-cfg chat-id thread-id message-id e]
  (binding [*out* *err*]
    (println (session/redact-secrets
              (str "telegram turn failed: "
                   (turn-diag/format-compact (turn-diag/assess-failure {:exception e}))
                   (when-let [d (ex-data e)]
                     (str " data=" (pr-str d)))))))
  (let [summary (session/redact-secrets (format-turn-failure e))
        notice-text (str "⚠️ Turn failed: " summary)]
    ;; Durability FIRST. The emoji ack rides a future on the shared pool, and
    ;; during the 06:47:56Z shutdown that pool was Terminated: reaction-async!
    ;; threw RejectedExecutionException out of the try, the catch only printed,
    ;; and the operator got silence for a message that was already acked. The
    ;; outbox write is synchronous file I/O and must never sit behind it.
    (try
      (delivery/send-or-enqueue! telegram-cfg chat-id
                                 notice-text
                                 {:thread-id thread-id
                                  :reply-to-message-id message-id})
      (catch Exception notice-failure
        (binding [*out* *err*]
          (println (str "telegram failure notice failed: "
                        (ex-message notice-failure))))))
    (try
      (when (:react-ack telegram-cfg true)
        (presence/reaction-async! telegram-cfg chat-id message-id {:emoji "🤯"}))
      (catch Throwable _ nil))))

(defn- approval-ask
  "The approval gate wired for one Telegram chat/topic."
  [telegram-cfg session-id chat-id thread-id]
  (approval/waiting-approver
   {:session-id session-id
    :channel :telegram
    ;; Groups breathe slower than DMs: a human sees the keyboard, finishes
    ;; their coffee, types "you have my approval" — 30s was a denial machine
    ;; (2026-09-08 approval-deadlock). 10 minutes by default in groups.
    :timeout-ms (or (:approval-timeout-ms telegram-cfg)
                    (if (or thread-id (neg? (long chat-id))) 600000 30000))
    :notify #(approval-ui/send-approval-request! telegram-cfg chat-id thread-id %)
    :on-expire (fn [pending sent]
                 (when-let [mid (:message-id sent)]
                   (approval-ui/expire-keyboard! telegram-cfg chat-id mid
                                                 (:approval/id pending))))}))

(defn- approver-for-turn
  "Fully autonomous when the owner is giving instructions (`:owner/veto? true`)
   or when :approval/mode is :auto-all and :security/taint-gate? is false;
   otherwise wire the interactive Telegram approval keyboard."
  [cfg telegram-cfg session-id chat-id thread-id]
  (if (or (:owner/veto? cfg)
          (and (= :auto-all (:approval/mode cfg))
               (false? (:security/taint-gate? cfg))))
    (constantly :approved)
    (approval-ask telegram-cfg session-id chat-id thread-id)))

(defn- drop-superseded-turn!
  "Edit-retry seam (`session/drop-last-turn!`): pop the answered turn before the
  re-run appends its replacement, so history shows exactly one turn per edit.
  Guard: drops only when the newest turn's recorded input still carries the
  pre-edit text; a newer turn (topic moved on) is never touched — a rare stale
  duplicate beats a wrong deletion. Blank text never drops (nothing to match)."
  [session-id stale-text]
  (let [stale (str/trim (str stale-text))]
    (when (pos? (count stale))
      (when-let [latest (last (session/load-turns session-id))]
        (when (str/includes? (str (:user/input latest)) stale)
          (session/drop-last-turn! session-id))))))

(defn- rerun-edited-reply!
  "An edit to a message we already answered re-runs the turn and replaces
   the prior reply in place — a stale answer next to an edited question
   is a lie. Failure surfaces through the same notice path as any turn."
  [cfg bot edited prior-reply-id]
  (let [telegram-cfg (:telegram cfg)
        chat-id (get-in edited [:chat :id])
        thread-id (group/topic-id edited)
        session-id (group/session-id edited)
        turn-flow (flow/make-flow {:async? true})
        cancel-atom (register-turn-cancel! session-id (atom false))]
    (try
      (let [pre-edit-text (or (:text edited) (:caption edited) "")
          text (group/normalize-command
                  (or (:text edited) (:caption edited) "") bot)
            owner? (and (not (true? (get-in edited [:from :is_bot])))
                        (guard/operator? cfg (get-in edited [:from :id])))
            turn-cfg (assoc cfg
                            :session/id session-id
                            :session/shared? (group/group-chat? edited)
                            :owner/veto? owner?
                            :archetype/route-text text
                            :turn/cancel? cancel-atom
                            :status/emit (flow/flow-emit
                                          turn-flow telegram-cfg chat-id thread-id))
            _ (drop-superseded-turn! session-id pre-edit-text)
            turn (presence/with-typing-heartbeat
                  telegram-cfg chat-id {:thread-id thread-id}
                  (fn []
                    (core/run-turn!
                     (assoc turn-cfg
                            :approval/ask (approver-for-turn turn-cfg telegram-cfg session-id chat-id thread-id))
                     (group/agent-input bot (assoc edited :text text)))))]
        (flow/settle! turn-flow telegram-cfg chat-id (not (false? (:turn/ok turn))))
        (delivery/edit-html-splitting! telegram-cfg chat-id prior-reply-id
                                       (tr/to-html (:assistant/final turn))))
      (catch Exception e
        (flow/settle! turn-flow telegram-cfg chat-id false)
        (notify-turn-failure! telegram-cfg chat-id thread-id (:message_id edited) e))
      (finally
        (unregister-turn-cancel! session-id)))))

(defn handle-edited!
  "Route an edit: a message with a recorded prior reply re-runs its turn
   and updates that reply in place; anything else stays a bounded context
   note for a future turn."
  [cfg bot edited]
  (when (and edited (guard/message-allowed? cfg edited))
    (let [chat-id (get-in edited [:chat :id])
          prior-reply (state/lookup-reply chat-id (:message_id edited))]
      (if (and prior-reply
               (seq (str/trim (str (or (:text edited) (:caption edited) "")))))
        (rerun-edited-reply! cfg bot edited prior-reply)
        (notes/add! (config/home) (group/session-id edited) edited)))))

(defn- wrap-turn-emit
  "Compose Telegram flow emit with pending-turns tool breadcrumb recording
   so a crash/restart mid-turn preserves which tools already completed."
  [session-id flow-emit-fn]
  (fn [{:keys [status tool args] :as ev}]
    (when (= :tool/done status)
      (try
        (pending-turns/record-tool!
         session-id
         {:tool tool
          :context (flow/tool-context tool args)
          :ok? (boolean (:ok? args))})
        (catch Exception e (recovered/report! :bb-agent.telegram-intake/wrap-turn-emit e))))
    (flow-emit-fn ev)))

(defn- run-telegram-turn!
  "Shared spine of message and album turns: typing heartbeat → run-turn! →
   settle(true) → HTML delivery → reply recording. Input text and :user/images
   travel on input-message; reply-to-id is the message being answered."
  [cfg bot telegram-cfg turn-flow input-message reply-to-id]
  (let [chat-id (get-in input-message [:chat :id])
        thread-id (group/topic-id input-message)
        session-id (group/session-id input-message)
        prompt-str (if (:theseus/auto-resume? input-message)
                     (or (:text input-message) "")
                     (group/agent-input bot input-message))
        cancel-atom (register-turn-cancel! session-id (atom false))
        _ (when-not (:theseus/auto-resume? input-message)
            (try
              (pending-turns/record-start!
               {:session/id session-id
                :channel :telegram
                :chat-id chat-id
                :thread-id thread-id
                :message-id reply-to-id
                :group? (group/group-chat? input-message)
                :update-ids (:theseus/update-ids input-message)
                :prompt prompt-str
                :images (:user/images input-message)})
              (catch Exception e (recovered/report! :bb-agent.telegram-intake/prepare-runner-reference e))))
        owner? (and (not (true? (get-in input-message [:from :is_bot])))
                    (guard/operator? cfg (get-in input-message [:from :id])))
        turn-cfg (assoc cfg
                        :session/id session-id
                        :session/shared? (group/group-chat? input-message)
                        :owner/veto? owner?
                        :archetype/route-text (or (:archetype/route-text input-message)
                                                  (:text input-message))
                        :graceful-max-rounds? true
                        :stream/enabled? (not (false? (:stream/enabled? cfg)))
                        :turn/cancel? cancel-atom
                        :turn/drain-steer #(delight/drain-steer! session-id)
                        :status/emit (wrap-turn-emit
                                      session-id
                                      (flow/flow-emit turn-flow telegram-cfg chat-id thread-id))
                        :telegram/send-context {:chat-id chat-id
                                                :thread-id thread-id}
                        :user/images (:user/images input-message))
        shutting-down? (volatile! false)
        turn (try
               (presence/with-typing-heartbeat
                telegram-cfg chat-id {:thread-id thread-id}
                (fn []
                  (core/run-turn!
                   (assoc turn-cfg
                          :approval/ask (approver-for-turn turn-cfg telegram-cfg session-id chat-id thread-id))
                   prompt-str)))
               (catch Throwable ex
                 ;; Pool gone mid-turn = a SHUTDOWN, not a finished turn.
                 ;; Rethrow so the caller defers the update, and let the
                 ;; finally KEEP the pending-turns checkpoint for boot replay.
                 (when (session-lane/rejection? ex)
                   (vreset! shutting-down? true))
                 (throw ex))
               (finally
                 (unregister-turn-cancel! session-id)
                 (when-not @shutting-down?
                   (try (pending-turns/complete! session-id {:channel :telegram})
                        (catch Exception e
                          (recovered/report! :bb-agent.telegram-intake/clear-turn-state e))))))]
    (flow/settle! turn-flow telegram-cfg chat-id (not (false? (:turn/ok turn))))
    (let [delivered (upload/deliver-turn-reply!
                     telegram-cfg chat-id
                     (:assistant/final turn)
                     {:thread-id thread-id
                      :reply-to-message-id reply-to-id})]
      (when (= 1 (count delivered))
        (state/record-reply! chat-id reply-to-id
                             (:message-id (first delivered))))
      ;; 2026-09-08 amnesia fix: Telegram never echoes a bot's own messages
      ;; back via getUpdates — record the answer in the topic buffer or the
      ;; agent forgets everything it itself said.
      (when (and (group/group-chat? input-message)
                 (seq (str (:assistant/final turn))))
        (gctx/record! chat-id
                      {:message-id (or (:message-id (first delivered)) 0)
                       :from "assistant"
                       :text (:assistant/final turn)}
                      :thread-id thread-id))
      delivered)))

(defn replay-message
  "Construct a Telegram replay message only if its route agrees with the saved session."
  [{:keys [session/id chat-id thread-id message-id group?]}]
  (when (integer? chat-id)
    (let [message (cond-> {:chat {:id chat-id
                                  :type (if (or group? thread-id (neg? chat-id))
                                          "supergroup" "private")}
                           :message_id (or message-id 0)
                           :theseus/auto-resume? true}
                    thread-id (assoc :message_thread_id thread-id :is_topic_message true))]
      (when (= id (group/session-id message)) message))))

(defn resume-pending-turn!
  "Replay an interrupted turn only on its original Telegram session and topic."
  [cfg bot {:keys [session/id chat-id thread-id message-id] :as entry}]
  (let [telegram-cfg (:telegram cfg)
        expected {:channel :telegram :chat-id chat-id :thread-id thread-id
                  :message-id message-id :started/at-ms (:started/at-ms entry)
                  :resume-count (:resume-count entry)}]
    (when-let [synthetic (replay-message entry)]
      (when-let [bumped (pending-turns/bump-resume! id expected)]
        (when-let [prompt (pending-turns/continuation-prompt bumped)]
          (let [turn-flow (flow/make-flow {:async? true})
                input (assoc synthetic :text prompt
                             :user/images (not-empty (pending-turns/surviving-images (:user/images bumped))))]
            ((flow/flow-emit turn-flow telegram-cfg chat-id thread-id)
             {:status :turn/self-heal
              :attempt (:resume-count bumped)
              :max-attempts pending-turns/max-resumes
              :reason "auto-resume after restart"})
            (try
              (run-telegram-turn! cfg bot telegram-cfg turn-flow input message-id)
              (catch Exception e
                (flow/settle! turn-flow telegram-cfg chat-id false)
                (notify-turn-failure! telegram-cfg chat-id thread-id message-id e)))))))))

(defn process-message!
  [cfg bot message]
  (let [chat-id (get-in message [:chat :id])
        thread-id (group/topic-id message)
        session-id (group/session-id message)
        text (group/normalize-command (or (:text message) (:caption message)) bot)
        telegram-cfg (:telegram cfg)
        authorized? (guard/message-allowed? cfg message)
        ;; Authorized media persists even without text — voice notes and bare
        ;; photos are real inputs, not noise (and voice gets transcribed by
        ;; attachment-context via stt-bin).
        saved (when (and authorized? (attachment/persistable? message))
                (attachment/persist! (config/home) telegram-cfg message))
        turn-flow (flow/make-flow {:async? true
                                   :session-id session-id
                                   :reply-to-id (:message_id message)})]
    (try
      (when (and authorized?
               (or (seq text) saved)
               (or (approval/telegram-approval-reply text)
                   (group/should-respond?
                    cfg bot (assoc message :text (or (not-empty text) "[media]")))))
      (when (:react-ack telegram-cfg true)
          (presence/reaction-async! telegram-cfg chat-id (:message_id message)))
        (let [is-op? (guard/operator? cfg (get-in message [:from :id]))]
          (if-let [decision (approval/telegram-approval-reply text)]
            (delivery/send-message!
             telegram-cfg chat-id
             (if is-op?
               (approval/approval-reply-text
                (approval/resolve! session-id decision)
                decision)
               "🔒 Operator only: tool approvals require an operator.")
             {:thread-id thread-id})
            (if-let [cmd (chat-command text)]
              (let [menu (when (and is-op? (contains? #{:models :model} cmd))
                           (picker/command-menu cfg session-id text))
                    reply-text (or (:text menu)
                                   (handle-chat-command
                                    cmd session-id text chat-id thread-id
                                    {:operator? is-op?}))
                  sent-all (delivery/send-html!
                            telegram-cfg chat-id (tr/to-html (str (or reply-text "")))
                            (cond-> {:thread-id thread-id
                                     :reply-to-message-id (:message_id message)}
                              (:keyboard menu) (assoc :reply-markup (:keyboard menu))))
                  sent (first sent-all)]
              ;; B2: command replies (goals/goal/usage/autonomy…) rode a
              ;; different send path and never reached the replies ledger,
              ;; so "did Eileen answer?" was unauditable for exactly the
              ;; messages that matter most.
              (when (and (map? sent) (:message-id sent))
                (state/record-reply! chat-id (:message_id message) (:message-id sent))
                ;; 2026-09-08 amnesia fix: a command reply must be memory,
                ;; not just an audit id — record it in the topic buffer and
                ;; as a durable session turn (goal launches included), or
                ;; follow-ups find nothing.
                (when (group/group-chat? message)
                  (gctx/record! chat-id
                                {:message-id (:message-id sent)
                                 :from "assistant"
                                 :text (str reply-text)}
                                :thread-id thread-id))
                (when-not (= :new cmd)
                  (session/append-turn!
                   session-id {:session/id session-id
                               :user/input text
                               :assistant/final (str reply-text)
                               :source :command
                               :created/at (str (java.time.Instant/now))})))
              sent)
          (let [composed-text (or (goal-command->plan-prompt text)
                                  (skill-command text)
                                  text)
                edit-context (or (session-context-notes session-id) "")
                history-context (if (and (:group-context telegram-cfg true)
                                         (group/group-chat? message))
                                  (or (gctx/history-block chat-id (:message_id message)
                                                          :size (or (:group-context-size telegram-cfg) 30)
                                                          :thread-id thread-id)
                                      "")
                                  "")
                input-message (assoc message
                                     :archetype/route-text composed-text
                                     :text
                                     (str history-context
                                          edit-context
                                          composed-text
                                          (attachment-context telegram-cfg saved)))

                input-message (let [[imgs _] (image-descriptors telegram-cfg
                                                                 (when saved [saved]))]
                                (cond-> input-message
                                  (seq imgs) (assoc :user/images imgs)))]
            (run-telegram-turn! cfg bot telegram-cfg turn-flow
                                input-message (:message_id message)))))))

      (catch Exception e
        (flow/settle! turn-flow telegram-cfg chat-id false)
        (notify-turn-failure! telegram-cfg chat-id thread-id (:message_id message) e)))))


(defn handle-delight-callback!
  "Handle `steer:*` (mid-turn steering) and `chip:*` (1-tap Next-Move Chip)
   Telegram callback queries (ADR 0145). Returns true when handled, nil if not
   a delight callback (so approval-ui handles everything else)."
  [cfg bot update]
  (when-let [cq (:callback_query update)]
    (let [data (str (or (:data cq) ""))
          tcfg (:telegram cfg)
          cq-id (:id cq)
          msg (:message cq)
          chat-id (get-in msg [:chat :id])
          thread-id (group/topic-id msg)
          session-id (when msg (group/session-id msg))]
      (cond
        (str/starts-with? data "steer:")
        (let [[_ action _sid] (str/split data #":" 3)
              toast (case action
                      "stop" (if (request-stop! session-id) "🛑 Stopping turn…" "Nothing running.")
                      "codemode" (do (delight/push-steer! session-id "Switch to run_workflow Code Mode (t/*) for remaining steps.")
                                     "⚡ Steered → Code Mode")
                      "escalate" (do (delight/push-steer! session-id "Pause and re-examine from first principles; escalate approach if stuck.")
                                     "🧠 Steered → Escalate")
                      "snooze" "⏭️ Snoozed for 24h"
                      "👌 Noted")]
          (try (delivery/answer-callback-query! tcfg cq-id toast) (catch Exception e (recovered/report! :bb-agent.telegram-intake/handle-delight-error e)))
          true)

        (str/starts-with? data "chip:")
        (let [[_ action] (str/split data #":" 2)
              prompt (delight/chip-prompt action session-id)]
          (try (delivery/answer-callback-query! tcfg cq-id (if prompt "⚡ Running…" "Unknown chip"))
               (catch Exception e (recovered/report! :bb-agent.telegram-intake/ack-delight-callback e)))
          (when (and prompt chat-id (guard/callback-allowed? cfg update))
            (let [synth-msg (cond-> {:chat (:chat msg)
                                     :from (:from cq)
                                     :message_id (:message_id msg)
                                     :text prompt}
                              thread-id (assoc :message_thread_id thread-id :is_topic_message true))
                  turn-flow (flow/make-flow {:async? true :session-id session-id :reply-to-id (:message_id msg)})]
              (future
                (try
                  (run-telegram-turn! cfg bot tcfg turn-flow synth-msg (:message_id msg))
                  (catch Exception e
                    (flow/settle! turn-flow tcfg chat-id false)
                    (notify-turn-failure! tcfg chat-id thread-id (:message_id msg) e))))))
          true)

        :else nil))))

(defn process-album!
  "Run one turn for a media-group batch. The captioned member activates the
   turn; every member persists, including captionless ones."
  [cfg bot batch]
  (let [telegram-cfg (:telegram cfg)
        messages (:messages batch)
        primary (or (first (filter #(seq (str/trim (str (or (:text %) (:caption %) ""))))
                                   messages))
                    (first messages))
        text (group/normalize-command (or (media/activation-text messages) "") bot)
        turn-flow (flow/make-flow {:async? true
                                   :session-id (when primary (group/session-id primary))
                                   :reply-to-id (:message_id primary)})]
    (try
      (when (and primary
               (guard/message-allowed? cfg primary)
               (group/should-respond? cfg bot (assoc primary :text text)))
      (let [chat-id (get-in primary [:chat :id])
            session-id (group/session-id primary)
            edit-context (or (session-context-notes session-id) "")
            history-context (if (:group-context telegram-cfg true)
                              (or (gctx/history-block chat-id (:message_id primary)
                                                      :size (or (:group-context-size telegram-cfg) 30)
                                                      :thread-id (group/topic-id primary))
                                  "")
                              "")
            _ (when (:react-ack telegram-cfg true)
                (presence/reaction-async! telegram-cfg chat-id (:message_id primary)))
            {:keys [persisted skipped]} (attachment/persist-batch! (config/home) telegram-cfg messages)
            contexts (str (apply str (map #(attachment-context telegram-cfg %) persisted))
                          (when (pos? skipped)
                            (str "\n[" skipped " attachment(s) skipped: cumulative turn media limit exceeded]")))
            [images images-skipped] (image-descriptors telegram-cfg persisted)
            image-note (when (pos? images-skipped)
                         (str "\n[" images-skipped " image(s) not attached: per-turn image limit "
                              "(vision/max-images)]"))
            input-message (cond-> (assoc primary :text
                                         (str history-context edit-context text contexts image-note))
                            (seq images) (assoc :user/images images))]
        (run-telegram-turn! cfg bot telegram-cfg turn-flow
                            input-message (:message_id primary))))

      (catch Exception e
        (flow/settle! turn-flow telegram-cfg (get-in primary [:chat :id]) false)
        (notify-turn-failure! telegram-cfg (get-in primary [:chat :id])
                              (group/topic-id primary) (:message_id primary) e)))))
