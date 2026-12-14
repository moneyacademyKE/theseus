(ns bb-agent.telegram-delight
  "Telegram Anti-Boredom Engine (ADRs 0145–0148):
   - Dedicated parallel delight executor (`run-parallel!`)
   - Narrative Beat + Archetype Badge + visual progress bar for live Flow Cards
   - 1-Tap Highest-Utility Next Action button (`chip:auto_next`, zero typing)
   - Context-aware Next-Move Completion Chips
   - Live deduplicated Reaction Choreography (👀 -> ⚡ -> 🧪 -> 🔥)
   - Native Telegram GIF (`sendAnimation`) delight catalog (no stickers/image-gen)
   - Morning Eileen Zine & rate-limited Curiosity Teasers"
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.beads :as beads]
            [bb-agent.config :as config]
            [bb-agent.plan :as plan]
            [bb-agent.rsi :as rsi]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-presence :as presence]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.util.concurrent Executors ThreadFactory]))

;; ── 0. Dedicated Parallel Delight Executor (ADR 0147) ───────────────────────

(defonce ^:private delight-executor
  (Executors/newFixedThreadPool
   2
   (reify ThreadFactory
     (newThread [_ r]
       (doto (Thread. r "theseus-delight")
         (.setDaemon true))))))

(defn run-parallel!
  "Run a delight side-effect strictly in parallel to the active session on a
   dedicated daemon pool. Fail-open: never throws or blocks the turn thread."
  [f]
  (when (fn? f)
    (try
      (.submit ^java.util.concurrent.ExecutorService delight-executor
               ^Runnable (fn []
                           (try (f) (catch Throwable _ nil))))
      (catch Throwable _ nil))))

;; ── 1. Narrative Beats & Visual Progress ────────────────────────────────────

(def ^:private archetype-icons
  {:hammock-architect "🪑"
   :repl-scientist "⚗️"
   :scientific-debugger "🔬"
   :component-architect "🧩"
   :spec-auditor "📐"
   :dependency-steward "📦"
   :dataflow-optimizer "🏎️"
   :first-principles-scout "🔭"
   :security-auditor "🛡️"})

(def ^:private read-tools
  #{"read_file" "list_files" "search" "web_search" "browser_read" "repo_map" "discover_tools"})

(def ^:private edit-tools
  #{"write_file" "edit_file" "clj_edit" "hashline_edit" "patch_file"})

(def ^:private run-tools
  #{"shell" "bb_eval" "repl_eval" "run_workflow"})

(defn- progress-bar [done total]
  (when (and (pos? total) (>= done 0))
    (let [slots 5
          filled (min slots (long (Math/round (* (double slots) (/ (double done) (double total))))))]
      (str (apply str (repeat filled "▰"))
           (apply str (repeat (- slots filled) "▱"))
           " " done "/" total))))

(defn- phase-line [entries]
  (let [last-e (peek (vec entries))
        nm (:name last-e)
        st (:status last-e)
        n (count entries)]
    (cond
      (nil? last-e) "Warming up…"
      (= :failed st) "Hit a snag — checking the trail…"
      (contains? read-tools nm) (str "Reading the crime scene (" n " step" (when (not= 1 n) "s") ")…")
      (contains? edit-tools nm) "Sharpening the knife — editing code…"
      (contains? run-tools nm) "Running live checks — watching the receipts…"
      (= "generate_image" nm) "Painting something fresh…"
      (= "plan" nm) "Updating the battle plan…"
      :else (str "Working on " nm "…"))))

(defn narrative-beat
  "Render a crisp 1-line Eileen narrative beat with optional archetype badge
   and visual plan progress bar (zero LLM calls)."
  [{:keys [archetype archetype-label entries plan]}]
  (let [badge (when (or archetype archetype-label)
                (str (get archetype-icons archetype "🎭") " "
                     (or archetype-label (name archetype))))
        steps (:steps plan)
        bar (when (seq steps)
              (let [done (count (filter #(contains? #{:done :skipped} (:status %)) steps))]
                (progress-bar done (count steps))))
        beat (phase-line entries)]
    (str/join " · " (remove str/blank? [badge bar beat]))))

;; ── 2. Mid-Turn Steering Queue & Inline Keyboard ────────────────────────────

(defonce ^:private steer-queues (atom {}))

(defn push-steer!
  "Enqueue a mid-turn steering note for `session-id` (consumed by core/run-turn!)."
  [session-id text]
  (when (and session-id (not (str/blank? (str text))))
    (swap! steer-queues update (str session-id)
           (fn [prev] (if (str/blank? (str prev)) (str text) (str prev "\n" text))))))

(defn drain-steer!
  "Atomically pop and return any pending steering note for `session-id`, or nil."
  [session-id]
  (when session-id
    (let [k (str session-id)
          taken (volatile! nil)]
      (swap! steer-queues (fn [m]
                            (vreset! taken (get m k))
                            (dissoc m k)))
      @taken)))

(defn highest-utility-next-action
  "Deterministically compute the single highest-utility next action right now
   so a 1-tap button eliminates typing (ADR 0148):
   1. Active/unfinished plan in this session -> continue & verify remaining steps
   2. Ready Bead in `.beads/tasks.edn` -> claim & execute top ready Bead
   3. Fallback -> verify repo gates (tests/lint/heal) & propose highest-leverage move."
  [session-id]
  (let [unfinished (when session-id
                     (try (plan/incomplete-steps session-id) (catch Exception _ nil)))
        top-bead (try (first (beads/ready-queue (beads/repo-root))) (catch Exception _ nil))]
    (cond
      (seq unfinished)
      {:label (str "⚡ Finish Step " (:index (first unfinished)))
       :action "auto_next"
       :prompt (str "Continue the active plan from step " (:index (first unfinished))
                    " (" (:title (first unfinished)) "), verify it with receipts, and complete remaining steps.")}

      top-bead
      {:label (str "⚡ Next: " (subs (str (:title top-bead)) 0 (min 22 (count (str (:title top-bead))))))
       :action "auto_next"
       :prompt (str "Claim and execute ready Bead `" (:id top-bead) "` (" (:title top-bead)
                    ") end-to-end with Red/Green TDD and verification receipts.")}

      :else
      {:label "⚡ Highest-Utility Next"
       :action "auto_next"
       :prompt "Inspect git status, open PRs/beads, and recent test/heal state, then immediately execute the single highest-utility next engineering action with full verification receipts."})))

(defn steering-keyboard
  "1-tap Highest-Utility Next Action button attached to the Flow Card so you
   never have to type the next move (ADR 0148). Hybrid CodeMode and Escalation
   run autonomously in core/run-turn!."
  [session-id]
  (let [{:keys [label]} (highest-utility-next-action session-id)]
    {:inline_keyboard
     [[{:text label :callback_data "chip:auto_next"}]]}))

;; ── 3. Next-Move Completion Chips (Telegram-native GIFs only) ───────────────

(def ^:private chip-prompts
  {"run_tests" "Run the relevant test suite and bb lint bare, and report the exact receipts."
   "audit_siblings" "Audit sibling files for the same class of defect (Rule 22) and report any hits."
   "ship_release" "Certify, stamp the next release, push tag + GitHub release, build the binary, and restart services."
   "fix_top" "Implement the top recommended action from that analysis with Red/Green TDD."
   "make_plan" "Turn those findings into a Plan Engine v2 checklist and start executing step 1."
   "next_bead" "Check the next ready Bead task via beads_task and start working on it."
   "send_gif" "Drop a fitting Telegram GIF via telegram_media to celebrate the mood."})

(defn chip-prompt
  "Map a chip action key to its concrete follow-up prompt string, or nil.
   `:auto_next` dynamically resolves the highest-utility next action for `session-id`."
  ([action-key] (chip-prompt action-key nil))
  ([action-key session-id]
   (if (= "auto_next" (str action-key))
     (:prompt (highest-utility-next-action session-id))
     (get chip-prompts (str action-key)))))

(defn next-move-chips
  "Deterministically pick 2–3 context-aware 1-tap follow-up chips from a
   completed turn map (zero LLM calls)."
  [turn]
  (let [tools (set (map :tool/name (:tool/results turn)))
        edited? (boolean (some edit-tools tools))
        final-len (count (str (:assistant/final turn)))
        has-ready-bead? (try (boolean (seq (beads/ready-queue (beads/repo-root))))
                             (catch Exception _ false))]
    (cond
      edited?
      (cond-> [{:label "🧪 Run tests" :action "run_tests"}
               {:label "🔍 Audit siblings" :action "audit_siblings"}]
        true (conj {:label "📦 Ship release" :action "ship_release"}))

      (> final-len 1400)
      (cond-> [{:label "⚡ Fix top items" :action "fix_top"}
               {:label "📋 Turn into Plan" :action "make_plan"}]
        has-ready-bead? (conj {:label "⏭️ Next Bead" :action "next_bead"}))

      :else
      (cond-> [{:label "🎞️ Mood GIF" :action "send_gif"}]
        has-ready-bead? (conj {:label "⏭️ Next Bead" :action "next_bead"})
        (not has-ready-bead?) (conj {:label "🧪 Run tests" :action "run_tests"})))))

(defn next-move-keyboard
  "Build Telegram inline_keyboard markup for 1-tap Next-Move Completion Chips."
  [turn]
  (let [chips (next-move-chips turn)]
    (when (seq chips)
      {:inline_keyboard
       [(mapv (fn [{:keys [label action]}]
                {:text label :callback_data (str "chip:" action)})
              (take 3 chips))]})))

;; ── 4. Live Reaction Choreography ───────────────────────────────────────────

(defn new-reaction-tracker []
  (atom {}))

(defn phase-emoji
  "Map a tool name + status to a subtle Telegram reaction emoji."
  [tool-name status]
  (cond
    (= :failed status) "💥"
    (= :settled-ok status) "🔥"
    (= :settled-fail status) "💥"
    (contains? read-tools tool-name) "👀"
    (contains? edit-tools tool-name) "⚡"
    (contains? run-tools tool-name) "🧪"
    (= "generate_image" tool-name) "🎨"
    :else nil))

(defn react-phase!
  "Fire-and-forget deduplicated reaction update: only calls Telegram when the
   emoji actually changes for [chat-id message-id]. Never throws."
  ([tracker telegram-cfg chat-id message-id emoji]
   (react-phase! tracker telegram-cfg chat-id message-id emoji {}))
  ([tracker telegram-cfg chat-id message-id emoji opts]
   (when (and tracker telegram-cfg chat-id message-id (not (str/blank? (str emoji))))
     (let [k [chat-id message-id]
           changed? (volatile! false)]
       (swap! tracker (fn [m]
                        (if (= emoji (get m k))
                          m
                          (do (vreset! changed? true)
                              (assoc m k emoji)))))
       (when @changed?
         (try
           (presence/reaction! telegram-cfg chat-id message-id (assoc opts :emoji emoji))
           (catch Exception _ nil)))))))

;; ── 5. Native Telegram GIF (sendAnimation) Delight ──────────────────────────

(defn- media-request [chat-id field value {:keys [caption thread-id]}]
  (let [local? (and (string? value) (fs/regular-file? value))]
    (if local?
      {:multipart (cond-> [{:name "chat_id" :content (str chat-id)}
                           {:name field :content (io/file value)}]
                    caption (conj {:name "caption" :content (str caption)})
                    thread-id (conj {:name "message_thread_id" :content (str thread-id)}))}
      {:headers {"content-type" "application/json"}
       :body (json/generate-string
              (cond-> {:chat_id chat-id (keyword field) (str value)}
                caption (assoc :caption (str caption))
                thread-id (assoc :message_thread_id thread-id)))})))

(defn send-animation!
  "Send a GIF/animation via Telegram Bot API `sendAnimation` (URL, file_id, or
   local file). Rides the bounded delivery ladder."
  ([telegram-cfg chat-id animation] (send-animation! telegram-cfg chat-id animation {}))
  ([telegram-cfg chat-id animation opts]
   (delivery/post-api
    telegram-cfg "sendAnimation"
    (media-request chat-id "animation" animation opts)
    {:chat-id chat-id :thread-id (:thread-id opts)}
    (merge delivery/default-runtime (select-keys opts [:transport :sleep-fn])))))

(def default-mood-gifs
  "Built-in Telegram-compatible GIF catalog for native `sendAnimation` delight
   (zero image-gen or sticker dependency, ADRs 0147–0148)."
  {:shipped      {:kind :gif :ref "https://media.giphy.com/media/13HgwGsXF0aiGY/giphy.gif" :caption "🚀 Shipped!"}
   :all-green    {:kind :gif :ref "https://media.giphy.com/media/111ebonMs90YLu/giphy.gif" :caption "✅ All green."}
   :bug-squashed {:kind :gif :ref "https://media.giphy.com/media/3o7abKhOpu0NwenH3O/giphy.gif" :caption "🐛 Squashed."}
   :hammock      {:kind :gif :ref "https://media.giphy.com/media/a5viI92PAF89q/giphy.gif" :caption "🪑 Hammock time."}
   :nope         {:kind :gif :ref "https://media.giphy.com/media/xiMUwBRn5RDLhzwO80/giphy.gif" :caption "🙅 Nope."}
   :spicy        {:kind :gif :ref "https://media.giphy.com/media/5VKbvrjxpVJCM/giphy.gif" :caption "🌶️ Spicy find."}})

(defn maybe-celebrate!
  "Optional parallel celebration via Telegram native GIF (`sendAnimation`).
   Priority: `(:mood-media telegram-cfg)` > `default-mood-gifs`."
  [telegram-cfg chat-id mood {:keys [thread-id parallel?] :as opts}]
  (let [catalog (merge default-mood-gifs (:mood-media telegram-cfg))
        fire! (fn []
                (when-let [{:keys [ref caption]} (get catalog mood)]
                  (try
                    (send-animation! telegram-cfg chat-id ref (assoc opts :thread-id thread-id :caption caption))
                    (catch Exception _ nil))))]
    (if parallel?
      (run-parallel! fire!)
      (fire!))))

;; ── 6. Morning "Eileen Zine" & Curiosity Pings ──────────────────────────────

(defn- curiosity-state-path []
  (fs/path (config/home) "state" "curiosity-ping.edn"))

(defn build-eileen-zine
  "Build a crisp 1-panel Morning Eileen Zine combining verified `win-ledger`
   leaders (`rsi/digest`) + top ready Bead (`beads/ready-queue`) + 1-tap chips."
  ([] (build-eileen-zine {}))
  ([{:keys [wins ready-beads repo-root]}]
   (let [w-map (or wins (try (:wins (rsi/digest)) (catch Exception _ {})))
         beads-q (or ready-beads (try (beads/ready-queue (or repo-root (beads/repo-root))) (catch Exception _ [])))
         top-win (first (sort-by (comp :wins val) > w-map))
         top-bead (first beads-q)
         lines (cond-> ["🗞️ *Eileen Zine* — quick pulse between ships"]
                 top-win
                 (conj (let [[[arch mode] {:keys [wins avg-tool-calls]}] top-win]
                         (str "🏆 Top winner: `" (name arch) "` × `" (name mode) "` — " wins " clean win(s)"
                              (when avg-tool-calls (format " (avg %.1f tools)" (double avg-tool-calls))))))
                 top-bead
                 (conj (str "🎯 Ready Bead `" (:id top-bead) "`: *" (:title top-bead) "*"))
                 (and (nil? top-win) (nil? top-bead))
                 (conj "Quiet deck — all caught up. Drop a spicy problem and let's roll."))]
     {:text (str/join "\n" lines)
      :reply-markup {:inline_keyboard
                     [(cond-> []
                        top-bead (conj {:text "⚡ Run top Bead" :callback_data "chip:next_bead"})
                        true (conj {:text "🎞️ Mood GIF" :callback_data "chip:send_gif"})
                        true (conj {:text "⏭️ Snooze 24h" :callback_data "steer:snooze:curiosity"}))]}})))

(defn build-curiosity-teaser
  "Build a 2-line Eileen teaser from ready Beads tasks when idle, or nil."
  [repo-root]
  (let [ready (try (beads/ready-queue repo-root) (catch Exception _ []))]
    (when (seq ready)
      (build-eileen-zine {:ready-beads ready :repo-root repo-root}))))

(defn maybe-curiosity-ping!
  "Rate-limited (once per 24h) opt-in curiosity ping when `:curiosity-pings? true`."
  [telegram-cfg chat-id repo-root]
  (when (and (:curiosity-pings? telegram-cfg) chat-id)
    (let [st (aio/read-edn-safe (curiosity-state-path) {})
          now (System/currentTimeMillis)
          last-at (long (or (:last-sent-at st) 0))]
      (when (> (- now last-at) 86400000)
        (when-let [{:keys [text reply-markup]} (build-curiosity-teaser repo-root)]
          (aio/write-private-file! (curiosity-state-path) (pr-str {:last-sent-at now}))
          (delivery/send-message! telegram-cfg chat-id text {:reply-markup reply-markup}))))))

(defn run-media-tool
  "Tool entrypoint for `telegram_media`: sends a native Telegram GIF (`gif`) or
   curated mood GIF directly to the active Telegram chat."
  [{:keys [kind ref caption mood]} cfg]
  (let [tcfg (:telegram cfg)
        {:keys [chat-id thread-id]} (:telegram/send-context cfg)]
    (cond
      (or (nil? tcfg) (nil? chat-id))
      {:tool/name "telegram_media"
       :status :error
       :executed? false
       :error/message "telegram_media requires an active Telegram chat context."}

      mood
      (if-let [r (maybe-celebrate! tcfg chat-id (keyword mood) {:thread-id thread-id})]
        {:tool/name "telegram_media" :status :ok :executed? true :message-id (:message-id r)
         :output (str "Sent mood GIF (" mood ") to Telegram.")}
        {:tool/name "telegram_media" :status :error :executed? false
         :error/message (str "Unknown mood GIF :" mood)})

      (= "gif" (str/lower-case (str (or kind ""))))
      (let [r (send-animation! tcfg chat-id ref (cond-> {:thread-id thread-id}
                                                  caption (assoc :caption caption)))]
        {:tool/name "telegram_media" :status :ok :executed? true :message-id (:message-id r)
         :output "Sent GIF animation to Telegram."})

      :else
      {:tool/name "telegram_media"
       :status :error
       :executed? false
       :error/message "telegram_media requires :kind \"gif\" with :ref, or :mood (shipped|all-green|bug-squashed|hammock|nope|spicy)."})))
