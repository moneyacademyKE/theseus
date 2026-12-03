(ns bb-agent.telegram-cockpit
  "Telegram Cockpit Power-UX: unified /status mobile dashboard, inline keyboards
   with <=64B Bot-API-safe callback codec, /resume shortcut & burst coalescer (v1.18.0)."
  (:require [bb-agent.beads :as beads]
            [bb-agent.config :as config]
            [bb-agent.doctor :as doctor]
            [bb-agent.modes :as modes]
            [bb-agent.orchestrator :as orchestrator]
            [bb-agent.outbox :as outbox]
            [bb-agent.pending-turns :as pending-turns]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-rich :as tr]
            [clojure.string :as str]))

(def ^:private prefix "cockpit:")
(def ^:private max-callback-bytes 64)

(defn encode-callback
  "Encode {:op :arg} under `cockpit:<op>:<arg>` strictly capped <= 64 UTF-8 bytes."
  ([op] (encode-callback op ""))
  ([op arg]
   (let [base (str prefix (name op) ":")
         max-arg (max 0 (- max-callback-bytes (count (.getBytes base "UTF-8"))))
         raw-arg (str (or arg ""))
         clean-arg (str/replace raw-arg #"[\s:]+" "_")
         clipped (loop [s clean-arg]
                   (if (<= (count (.getBytes s "UTF-8")) max-arg)
                     s
                     (recur (subs s 0 (dec (count s))))))]
     (str base clipped))))

(defn decode-callback
  "Parse `cockpit:<op>:<arg>` callback data, or nil if foreign."
  [data]
  (when (and (string? data) (str/starts-with? data prefix))
    (let [rest-s (subs data (count prefix))
          [op arg] (str/split rest-s #":" 2)]
      (when (seq op)
        {:op (keyword op)
         :arg (or arg "")}))))

(defn status-dashboard
  "Unified Telegram mobile cockpit summary combining version, active mode,
   outbox queues, pending turns, orchestrator runs, and ready beads."
  [session-id]
  (let [h (doctor/runtime-health)
        mode (modes/get-session-mode session-id)
        runs (take 3 (orchestrator/list-runs))
        ready-b (take 3 (beads/ready-queue (config/home)))]
    (str "🎛️ **Theseus Cockpit** (" (:version h) ")\n"
         "• Mode: `" (name mode) "`\n"
         "• Outbox: " (get-in h [:outbox :pending]) " pending, "
         (get-in h [:outbox :dead]) " dead\n"
         "• Active turns: " (get-in h [:pending-turns :count]) "\n"
         "• Orchestrator: " (get-in h [:orchestrator :running]) " running / "
         (get-in h [:orchestrator :total]) " total"
         (when (seq runs)
           (str "\n" (str/join "\n" (map #(str "  └ `" (:run-id %) "` [" (name (:status %)) "]") runs))))
         "\n• Ready beads: " (count (beads/ready-queue (config/home)))
         (when (seq ready-b)
           (str "\n" (str/join "\n" (map #(str "  └ `" (:id %) "` " (:title %)) ready-b)))))))

(defn cockpit-keyboard
  "Inline keyboard for quick mobile cockpit controls."
  []
  {:inline_keyboard
   [[{:text "🔄 Refresh" :callback_data (encode-callback :refresh "")}
     {:text "🩺 Doctor" :callback_data (encode-callback :doctor "")}]
    [{:text "📬 Replay Outbox" :callback_data (encode-callback :replay "")}
     {:text "🪨 Beads Ready" :callback_data (encode-callback :beads "")}]
    [{:text "🎭 Switch Mode" :callback_data (encode-callback :modes "")}]]})

(defn mode-keyboard
  "Inline keyboard listing built-in persona modes."
  []
  {:inline_keyboard
   (->> (sort-by key modes/builtin-modes)
        (map (fn [[k {:keys [label]}]]
               {:text label :callback_data (encode-callback :mode (name k))}))
        (partition-all 3)
        (mapv vec))})

(defn orchestrator-keyboard [run-id]
  {:inline_keyboard
   [[{:text "📊 Status" :callback_data (encode-callback :orch-status run-id)}
     {:text "▶️ Resume" :callback_data (encode-callback :orch-resume run-id)}
     {:text "🛑 Stop" :callback_data (encode-callback :orch-stop run-id)}]]})

(defn- log-bg-error! [ctx ^Throwable t]
  (binding [*out* *err*]
    (println (str "[telegram-cockpit:" ctx "] " (.getMessage t)))))

(defn resume-shortcut!
  "Smart /resume action: resumes the latest interrupted orchestrator run or
   surfaces recoverable pending turns."
  []
  (if-let [r (first (orchestrator/recoverable-runs))]
    (do
      (future (try (orchestrator/resume! (:run-id r) {})
                   (catch Throwable t (log-bg-error! "resume-shortcut" t))))
      (str "▶️ Resuming interrupted orchestrator `" (:run-id r) "` in background."))
    (let [pts (pending-turns/recoverable :telegram)]
      (if (seq pts)
        (str "⏳ " (count pts) " pending Telegram turn(s) tracked for auto-resume.")
        "All caught up — no interrupted orchestrator runs or pending turns."))))

(defn handle-cockpit-callback!
  "Execute a `cockpit:*` inline button callback cleanly."
  [telegram-cfg query session-id]
  (let [{:keys [op arg]} (decode-callback (:data query))
        msg (:message query)
        chat-id (get-in msg [:chat :id])
        msg-id (:message_id msg)]
    (try
      (let [reply-text
            (case op
              :refresh (status-dashboard session-id)
              :doctor (doctor/format-runtime-health (doctor/runtime-health))
              :replay (let [{:keys [replayed]} (outbox/replay-dead! {})]
                        (str "📬 Replayed " replayed " dead-letter(s)."))
              :beads (beads/handle-command! "/beads ready" (config/home))
              :modes "🎭 Pick a persona mode:"
              :mode (let [spec (modes/set-session-mode! session-id (keyword arg))]
                      (str "🎭 Switched mode to `" (name (:id spec)) "` (" (:label spec) ")."))
              :orch-status (if-let [st (orchestrator/load-state arg)]
                             (orchestrator/render-report st)
                             (str "❓ Unknown run `" arg "`."))
              :orch-resume (do (future (try (orchestrator/resume! arg {})
                                            (catch Throwable t (log-bg-error! "orch-resume" t))))
                               (str "▶️ Resumed `" arg "`."))
              :orch-stop (if (orchestrator/request-stop! arg)
                           (str "🛑 Stop requested for `" arg "`.")
                           (str "❓ Unknown run `" arg "`."))
              "Unsupported cockpit action")
            kb (if (= op :modes) (mode-keyboard) (cockpit-keyboard))]
        (delivery/answer-callback-query! telegram-cfg (:id query) "OK")
        (when (and chat-id msg-id)
          (delivery/edit-message-text!
           telegram-cfg chat-id msg-id
           (first (tr/split-message-html-safe (tr/to-html reply-text)))
           {:parse-mode "HTML" :reply-markup kb})))
      (catch Exception e
        (delivery/answer-callback-query! telegram-cfg (:id query)
                                         (str "Err: " (.getMessage e)))))))

;; ── Burst Coalescer for Rapid Status Updates ─────────────────────────────────

(defn make-coalescer
  "Create a trailing-edge latest-wins coalescer with window `delay-ms`."
  [delay-ms flush-fn]
  {:delay-ms (long (max 5 delay-ms))
   :flush-fn flush-fn
   :state (atom {:latest nil :pending? false})})

(defn offer!
  "Offer `payload` to coalescer `c`; only the latest value within `delay-ms` fires."
  [{:keys [delay-ms flush-fn state]} payload]
  (let [spawn? (volatile! false)]
    (swap! state
           (fn [s]
             (if (:pending? s)
               (do (vreset! spawn? false) (assoc s :latest payload))
               (do (vreset! spawn? true) {:latest payload :pending? true}))))
    (when @spawn?
      (future
        (Thread/sleep delay-ms)
        (let [val (:latest (first (swap-vals! state (constantly {:latest nil :pending? false}))))]
          (when (some? val)
            (try (flush-fn val)
                 (catch Throwable t (log-bg-error! "coalescer" t)))))))))
