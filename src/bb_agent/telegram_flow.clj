(ns bb-agent.telegram-flow
  "The turn's process rendered as ONE growing Telegram message — an HTML
   <blockquote expandable> edited in place — instead of one message per
   tool call. Port of the OpenCrabs flow semantics (channels/telegram/
   flow.rs), reduced to Theseus's single-threaded poll model:

   - per-tool line: <b>{⚙️|✅|❌} {name}</b> <code>{context}</code>;
     the icon flips when the tool's outcome lands;
   - two or more entries wrap in the expandable blockquote with a live
     footer (⚙️ Working • N tool calls • 45s); a lone line stays a plain
     one-liner;
   - long turns compress rather than drop: consecutive completed calls to
     the same tool collapse into one counted line (✅ read_file ×12) —
     sequence and totals are preserved, only per-call contexts fold;
   - settle rewrites the footer to ✅ Finished / ❌ Failed with the
     wall-clock duration from turn start;
   - the model's final answer is never part of the flow — it stays the
     clean message at the bottom;
   - contexts are redacted and middle-truncated; a flow failure never
     blocks the turn (try/catch at every Telegram call)."
  (:require [bb-agent.plan :as plan]
            [bb-agent.session :as session]
            [bb-agent.telegram-delight :as delight]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-presence :as presence]
            [bb-agent.telegram-rich :as tr]
            [clojure.string :as str]))

(def ^:private context-cap 64)

(def ^:private render-cap 3900)
;; Telegram kills message text past 4096 chars — and a flow message grows
;; one line per tool call, so long turns hit the wall exactly when
;; visibility matters most. The render adapts instead of dropping
;; information: full detail while it fits; past the budget, run-length
;; compression folds consecutive completed calls to the same tool into one
;; counted line (sequence and totals survive — only per-call contexts
;; fold); the head+tail net with a true-count marker fires only when even
;; the compressed form overflows. The footer — the live status — is never
;; truncated.

(defn- dedup-exact-entries
  "Pure: entry maps → exact-duplicate groups. Always collapses consecutive :ok
   calls with the exact same :name AND :context into {:count N}, keeping every
   distinct context, every :running call, and every :failed call individual."
  [entries]
  (reduce (fn [groups e]
            (let [top (peek groups)]
              (if (and (= :ok (:status e))
                       (= :ok (:status top))
                       (= (:name e) (:name top))
                       (= (:context e) (:context top)))
                (update groups (dec (count groups)) update :count inc)
                (conj groups (assoc e :count 1)))))
          []
          entries))

(defn- compress-entries
  "Pure: entry maps → run-length groups. Consecutive :ok calls to the same
   tool collapse into one {:count N} group; :running and :failed entries
   always stay individual — the live call and every failure keep their
   own line and context."
  [entries]
  (reduce (fn [groups e]
            (let [top (peek groups)]
              (if (and (= :ok (:status e))
                       (= :ok (:status top))
                       (= (:name e) (:name top)))
                (update groups (dec (count groups)) update :count inc)
                (conj groups (assoc e :count 1)))))
          []
          entries))

(defn- esc [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")))

(defn- middle-truncate [s n]
  (let [s (str s)]
    (if (<= (count s) n)
      s
      (let [head (quot n 2)
            tail (- n head 1)]
        (str (subs s 0 head) "…" (subs s (- (count s) tail)))))))

(defn tool-context
  "The one-line hint for a tool call: the command for shell, the path for
   file tools, concise action/query hints for modern Theseus tools, and a
   bounded pr-str fallback. Always redacted — args can carry secrets."
  [tool-name args]
  (let [raw (case tool-name
              "shell" (or (:cmd args) (:command args))
              ("file-write" "file-read" "file-edit"
               "read_file" "write_file" "edit_file"
               "clj_edit" "hashline_edit" "patch_file") (:path args)
              "search" (or (:query args) (:pattern args) (:path args))
              "list_files" (or (:path args) (:dir args) ".")
              "repl_eval" (str (or (:action args) "eval")
                               (when-let [t (or (:ns args) (:file args) (:symbol args))]
                                 (str " " t)))
              "bb_eval" (or (:code args) (:expr args))
              "plan" (str (or (:action args) "update")
                          (when-let [t (:title args)] (str " " t)))
              "web_search" (:query args)
              "browser_read" (:url args)
              "subagent" (or (:role args) (:task args))
              "taste_profile" (or (:action args) "list")
              (pr-str args))]
    (middle-truncate (session/redact-secrets (str raw)) context-cap)))

(defn- status-icon [status]
  (case status
    :running "⚙️"
    :ok "✅"
    :failed "❌"))

(defn- line-html [{:keys [name context status]}]
  (let [label (str (status-icon status) " " (esc name))]
    (if (str/blank? context)
      (str "<b>" label "</b>")
      (str "<b>" label "</b> <code>" (esc context) "</code>"))))

(defn- exact-group-line-html
  "Render one exact-deduped group: keeps context when present and appends ×N
   when consecutive identical calls collapsed."
  [{:keys [name context status count]}]
  (if (> count 1)
    (let [label (str (status-icon status) " " (esc name) " ×" count)]
      (if (str/blank? context)
        (str "<b>" label "</b>")
        (str "<b>" label "</b> <code>" (esc context) "</code>")))
    (line-html {:name name :context context :status status})))

(defn- group-line-html
  "One rendered line per group: a compressed run shows icon, name, and its
   true count; a singleton renders exactly as an individual entry."
  [{:keys [name context status count]}]
  (if (> count 1)
    (str "<b>" (status-icon status) " " (esc name) " ×" count "</b>")
    (line-html {:name name :context context :status status})))

(defn- fit-groups
  "Pure: compressed groups → a single string under budget chars, keeping
   the head line and the longest tail that fits. The marker accounts for
   the dropped middle in true CALLS (group counts summed), never lines."
  [groups budget]
  (let [head (group-line-html (first groups))
        tail (vec (rest groups))
        marker-for (fn [dropped] (str "… " (reduce + (map :count dropped)) " earlier calls"))
        render (fn [k]
                 (str/join "\n"
                           (concat [head]
                                   (when (< k (count tail))
                                     [(marker-for (subvec tail 0 (- (count tail) k)))])
                                   (map group-line-html (subvec tail (- (count tail) k))))))]
    (loop [k (count tail)]
      (if (or (zero? k) (<= (count (render k)) budget))
        (render k)
        (recur (dec k))))))

(defn- humanize-duration [ms]
  (let [secs (max 0 (quot ms 1000))]
    (if (< secs 60)
      (str secs "s")
      (str (quot secs 60) " min " (mod secs 60) "s"))))

(def ^:private preview-cap 2600)
(def ^:private preview-buffer-cap (* 2 preview-cap))

(defn- tail-on-word-boundary
  "When a single paragraph exceeds `cap`, return its trailing window starting
   on a clean whitespace boundary (never slicing mid-word; falls back to exact
   `cap` only if no whitespace exists inside the window)."
  [s cap]
  (let [n (count s)]
    (if (<= n cap)
      s
      (let [start (- n cap)
            window (subs s start)
            idx (when-let [m (re-find #"^\S*\s+" window)] (count m))]
        (if (and idx (< idx (count window)))
          (subs window idx)
          window)))))

(defn- bound-preview-buffer
  "Bound accumulated raw preview text without stripping trailing whitespace
   from the live streaming frontier (ADR 0190)."
  [s max-len]
  (let [n (count s)]
    (if (<= n max-len)
      s
      (let [cut (- n max-len)
            idx (.indexOf ^String s "\n\n" (int cut))]
        (if (and (>= idx 0) (< (+ idx 2) n))
          (subs s (+ idx 2))
          (let [sp (.indexOf ^String s " " (int cut))]
            (if (and (>= sp 0) (< (inc sp) n))
              (subs s (inc sp))
              (subs s cut))))))))

(defn- append-stream-delta
  "Pure accumulator: append raw non-empty SSE delta verbatim (preserving
   whitespace-only tokens and trailing spaces). Inserts a clean paragraph
   break when a prior round transition occurred and non-blank text arrives."
  [s delta]
  (let [cur (str (:stream-preview s))
        pending-break? (boolean (:stream-round-break? s))
        blank-delta? (str/blank? delta)]
    (cond
      (and pending-break? blank-delta?)
      s

      (and pending-break? (not (str/blank? cur)))
      (let [cur-trimmed (str/trimr cur)
            last-para (str/trim (or (last (str/split cur-trimmed #"\r?\n\r?\n")) ""))
            next-para (str/trim delta)]
        (if (and (not (str/blank? next-para)) (= last-para next-para))
          (assoc s :stream-round-break? false)
          (assoc s
                 :stream-preview (bound-preview-buffer (str cur-trimmed "\n\n" (str/triml delta))
                                                       preview-buffer-cap)
                 :stream-round-break? false)))

      :else
      (assoc s
             :stream-preview (bound-preview-buffer (str cur delta) preview-buffer-cap)
             :stream-round-break? false))))

(defn- fit-preview-paragraphs
  "Render-time windowing: keep live streaming thoughts intact (no mid-word
   slicing, no middle-truncate `…`). When accumulated thoughts exceed `cap`,
   drop oldest whole paragraphs from the front; if a single newest paragraph
   exceeds `cap`, keep its trailing word-bounded window so Telegram never
   rejects the Flow Card with 400 MESSAGE_TOO_LONG."
  [s cap]
  (let [trimmed (str/trim (str (or s "")))]
    (if (<= (count trimmed) cap)
      trimmed
      (let [paras (remove str/blank? (str/split trimmed #"\r?\n\r?\n"))]
        (loop [rev (rseq (vec paras)) acc () used 0]
          (if-let [p (first rev)]
            (let [cost (+ (count p) (if (empty? acc) 0 2))]
              (cond
                (<= (+ used cost) cap)
                (recur (next rev) (conj acc p) (+ used cost))

                (empty? acc)
                (tail-on-word-boundary p cap)

                :else
                (str/join "\n\n" acc)))
            (str/join "\n\n" acc)))))))

(defn- snap-live-frontier
  "While a round is actively streaming (`streaming?` true), hold display back
   to the last completed word boundary so Telegram never flashes half-words
   like `I found the m`. Preserves single-token previews, trailing whitespace,
   and sentence-ending punctuation verbatim."
  [s streaming?]
  (let [raw (str (or s ""))]
    (if (or (not streaming?)
            (str/blank? raw)
            (re-find #"[\s.!?,;:)\]`\"'\u2026]$" raw))
      raw
      (let [trimmed (str/replace raw #"\s+\S+$" "")]
        (if (or (= trimmed raw) (str/blank? trimmed))
          raw
          (str trimmed "…"))))))

(defn render-flow
  "Pure: flow state → final Telegram HTML. Renders Narrative Beat + Archetype
   Badge (and optional live streaming preview in rich HTML, never middle-truncated)
   while active, with the tool trace folded inside `<blockquote expandable>`."
  [{:keys [entries started-ms settled archetype archetype-label stream-preview stream-round-break?] :as state}]
  (let [deduped (dedup-exact-entries entries)
        line-strs (map exact-group-line-html deduped)
        n (count entries)
        real-n (count (remove :synthetic? entries))
        shown-n (if (pos? real-n) real-n n)
        dur (humanize-duration (- (System/currentTimeMillis) (or started-ms 0)))
        beat-hdr (when (and (not settled) (or archetype archetype-label (>= n 2)))
                   (str "<i>" (esc (delight/narrative-beat state)) "</i>\n"))
        live-preview (when (and (not settled) (not (str/blank? (str stream-preview))))
                       (-> stream-preview
                           (snap-live-frontier (not (boolean stream-round-break?)))
                           (fit-preview-paragraphs preview-cap)))
        preview-html (when (and live-preview (not (str/blank? live-preview)))
                       (tr/to-html live-preview))
        preview-blk (when preview-html
                      (str "\n💬 " preview-html))]
    (cond
      (and (zero? n) preview-html)
      (str (or beat-hdr "") "💬 " preview-html)

      (<= n 1)
      (str (or beat-hdr "") (or (first line-strs) "") (or preview-blk ""))

      :else
      (let [footer (if settled
                     (if (:ok? settled)
                       (str "✅ Finished (" shown-n " tool calls, " dur ")")
                       (str "❌ Failed (" shown-n " tool calls, " dur ")"))
                     (str "⚙️ Working • " shown-n " tool " (if (= 1 shown-n) "call" "calls") " • " dur))
            wrapper (+ (count "<blockquote expandable></blockquote>\n")
                       (count (or beat-hdr ""))
                       (count (or preview-blk "")))
            budget (max 120 (- render-cap wrapper (count footer)))
            full (str/join "\n" line-strs)
            body (if (<= (count full) budget)
                   full
                   (fit-groups (compress-entries entries) budget))]
        (str (or beat-hdr "") "<blockquote expandable>" body "</blockquote>\n" footer (or preview-blk ""))))))

(defn make-flow
  "Per-turn flow state: entries in order, the flow message id once sent,
   and the turn's start time. Nothing is sent until the first entry.
   Pass {:async? true} in live daemons so Telegram HTTP stalls never block
   the turn thread."
  ([] (make-flow {:async? false}))
  ([{:keys [async? session-id reply-to-id] :or {async? false}}]
   (atom {:entries []
          :msg-id nil
          :session-id session-id
          :reply-to-id reply-to-id
          :reaction-tracker (delight/new-reaction-tracker)
          :stream-preview ""
          :last-stream-edit-ms 0
          :last-sent-html nil
          :last-plan-html nil
          :last-edit-ms 0
          :started-ms (System/currentTimeMillis)
          :async? (boolean async?)
          :consecutive-errors 0
          :backoff-until 0
          :dirty? false
          :worker-running? false})))

(def ^:private min-async-edit-interval-ms 400)

(defn classify-telegram-error
  "Pure: classify a Telegram edit/send exception into :not-modified (benign
   no-op), :rate-limited (honor retry_after), or :transient (geometric backoff)."
  [e next-error-count]
  (let [msg (str (or (.getMessage ^Throwable e) ""))
        low (str/lower-case msg)
        data (when (instance? clojure.lang.IExceptionInfo e) (ex-data e))
        retry-s (or (:retry-after data)
                    (:retry_after data)
                    (get-in data [:body :parameters :retry_after])
                    (when-let [[_ n] (re-find #"retry[_ ]after[\":=\s]+(\d+)" low)]
                      (parse-long n)))]
    (cond
      (str/includes? low "message is not modified")
      {:kind :not-modified :backoff-ms 0}

      (or retry-s (= 429 (:status data)) (str/includes? low "too many requests"))
      {:kind :rate-limited :backoff-ms (* 1000 (max 1 (long (or retry-s 5))))}

      :else
      {:kind :transient :backoff-ms (* 5000 (min 6 (max 1 (long next-error-count))))})))

(defn- do-upsert!
  "Perform one Telegram flow send/edit with outbound HTML deduplication and
   classified failure backoff (benign 400 not-modified, 429 retry_after,
   or geometric backoff on unreachable API)."
  [flow telegram-cfg chat-id thread-id]
  (let [now (System/currentTimeMillis)
        state @flow]
    (when (>= now (long (or (:backoff-until state) 0)))
      (let [html (render-flow state)
            mid (:msg-id state)]
        (when-not (and mid (= html (:last-sent-html state)))
          (try
            (if mid
              (do
                (delivery/edit-message-text! telegram-cfg chat-id mid html {:parse-mode "HTML" :timeout-ms 8000})
                (when-not (:settled state)
                  (presence/typing! telegram-cfg chat-id {:thread-id thread-id}))
                (swap! flow assoc
                       :last-sent-html html
                       :last-edit-ms (System/currentTimeMillis)
                       :consecutive-errors 0
                       :backoff-until 0))
              (when (or (seq (:entries state)) (not (str/blank? (str (:stream-preview state)))))
                (let [{:keys [message-id]} (delivery/send-message! telegram-cfg chat-id html
                                                                   {:thread-id thread-id
                                                                    :parse-mode "HTML"})]
                  (swap! flow (fn [s]
                                (cond-> (assoc s
                                               :last-sent-html html
                                               :last-edit-ms (System/currentTimeMillis)
                                               :consecutive-errors 0
                                               :backoff-until 0)
                                  message-id (assoc :msg-id message-id))))
                  (presence/typing! telegram-cfg chat-id {:thread-id thread-id}))))
            (catch Exception e
              (let [n (inc (long (or (:consecutive-errors @flow) 0)))
                    {:keys [kind backoff-ms]} (classify-telegram-error e n)]
                (if (= :not-modified kind)
                  (swap! flow assoc :last-sent-html html :consecutive-errors 0 :backoff-until 0)
                  (do
                    (swap! flow assoc
                           :consecutive-errors n
                           :backoff-until (+ (System/currentTimeMillis) backoff-ms))
                    (binding [*out* *err*]
                      (println (str "telegram flow upsert failed: " (.getMessage e))))))))))))))

(defn- upsert!
  "Send the flow message on first entry, edit it in place after. Never
   throws into the turn — a broken status surface must not kill work.
   When :async? is true, coalesces rapid updates on a single background worker
   so Telegram latency or outages never stall the turn thread."
  [flow telegram-cfg chat-id thread-id]
  (if (:async? @flow)
    (let [should-start? (volatile! false)]
      (swap! flow
             (fn [s]
               (if (:worker-running? s)
                 (do (vreset! should-start? false)
                     (assoc s :dirty? true))
                 (do (vreset! should-start? true)
                     (assoc s :dirty? true :worker-running? true)))))
      (when @should-start?
        (future
          (try
            (loop []
              (let [run? (volatile! false)]
                (swap! flow
                       (fn [s]
                         (if (:dirty? s)
                           (do (vreset! run? true) (assoc s :dirty? false))
                           (do (vreset! run? false) (assoc s :worker-running? false)))))
                (when @run?
                  (let [{:keys [msg-id last-edit-ms settled]} @flow
                        wait-ms (when (and msg-id (not settled))
                                  (- min-async-edit-interval-ms
                                     (- (System/currentTimeMillis) (long (or last-edit-ms 0)))))]
                    (when (and wait-ms (pos? wait-ms))
                      (let [until (+ (System/currentTimeMillis) wait-ms)]
                        (loop []
                          (let [rem (- until (System/currentTimeMillis))]
                            (when (and (pos? rem) (not (:settled @flow)))
                              (Thread/sleep (min 20 rem))
                              (recur)))))))
                  (do-upsert! flow telegram-cfg chat-id thread-id)
                  (recur))))
            (catch Throwable _
              (swap! flow assoc :worker-running? false))))))
    (do-upsert! flow telegram-cfg chat-id thread-id)))

(defonce ^:private session-plan-msg-ids (atom {}))

(defn clear-plan-card-cache!
  "Clear cached cross-turn Telegram Plan Card message IDs (used by tests)."
  []
  (reset! session-plan-msg-ids {}))

(defn- do-upsert-plan-card!
  [flow telegram-cfg chat-id thread-id p]
  (when-let [html (plan/render-plan-card-html p)]
    (let [now (System/currentTimeMillis)
          {:keys [plan-msg-id last-plan-html backoff-until]} @flow
          plan-key [chat-id thread-id (:title p)]
          effective-id (or plan-msg-id (get @session-plan-msg-ids plan-key))]
      (when (and (>= now (long (or backoff-until 0)))
                 (not (and effective-id (= html last-plan-html))))
        (try
          (if effective-id
            (try
              (delivery/edit-message-text! telegram-cfg chat-id effective-id html
                                           {:parse-mode "HTML" :timeout-ms 8000})
              (swap! flow assoc :plan-msg-id effective-id :last-plan-html html
                     :consecutive-errors 0 :backoff-until 0)
              (catch Exception e
                (let [low (str/lower-case (str (or (.getMessage e) "")))]
                  (cond
                    (= :not-modified (:kind (classify-telegram-error e 1)))
                    (swap! flow assoc :plan-msg-id effective-id :last-plan-html html)

                    (or (str/includes? low "message to edit not found")
                        (str/includes? low "message_id_invalid"))
                    (do
                      (swap! session-plan-msg-ids dissoc plan-key)
                      (let [{:keys [message-id]} (delivery/send-message! telegram-cfg chat-id html
                                                                         {:thread-id thread-id
                                                                          :parse-mode "HTML"})]
                        (when message-id
                          (swap! session-plan-msg-ids assoc plan-key message-id)
                          (swap! flow assoc :plan-msg-id message-id :last-plan-html html))))

                    :else (throw e)))))
            (let [{:keys [message-id]} (delivery/send-message! telegram-cfg chat-id html
                                                               {:thread-id thread-id
                                                                :parse-mode "HTML"})]
              (when message-id
                (swap! session-plan-msg-ids assoc plan-key message-id)
                (swap! flow assoc :plan-msg-id message-id :last-plan-html html
                       :consecutive-errors 0 :backoff-until 0))))
          (catch Exception e
            (let [n (inc (long (or (:consecutive-errors @flow) 0)))
                  {:keys [kind backoff-ms]} (classify-telegram-error e n)]
              (when-not (= :not-modified kind)
                (swap! flow assoc
                       :consecutive-errors n
                       :backoff-until (+ (System/currentTimeMillis) backoff-ms))
                (binding [*out* *err*]
                  (println (str "telegram plan card upsert failed: " (.getMessage e))))))))))))

(defn- upsert-plan-card!
  "Send or edit in place a dedicated Telegram checklist card for `:plan/update`
   events (ADR 0136) with HTML deduplication, shared backoff, and cross-turn
   message reuse. Runs asynchronously when `:async?` is true so Telegram stalls
   never block the turn thread."
  [flow telegram-cfg chat-id thread-id p]
  (if (:async? @flow)
    (delight/run-parallel! #(do-upsert-plan-card! flow telegram-cfg chat-id thread-id p))
    (do-upsert-plan-card! flow telegram-cfg chat-id thread-id p)))

(defn- push-break-entry! [flow entry]
  (swap! flow (fn [s]
                (-> s
                    (update :entries conj entry)
                    (assoc :stream-round-break? true)))))

(defn flow-emit
  "The :status/emit handler for core/run-turn!: one entry per tool call,
   icon flipped on completion, plus live in-place Telegram plan cards on
   `:plan/update`. Delegates I/O to upsert! (non-blocking when `:async?` is true)."
  [flow telegram-cfg chat-id thread-id]
  (fn [{:keys [status tool args attempt max-attempts reason plan archetype label delta]}]
    (case status
      :archetype/active
      (swap! flow assoc :archetype archetype :archetype-label label)

      :text/delta
      (when (and (string? delta) (pos? (count delta)))
        (let [now (System/currentTimeMillis)
              should-edit? (volatile! false)]
          (swap! flow (fn [s]
                        (let [prev (:stream-preview s)
                              s* (append-stream-delta s delta)
                              next-p (:stream-preview s*)
                              elapsed (- now (long (or (:last-stream-edit-ms s) 0)))]
                          (if (and (>= elapsed 1200)
                                   (not= next-p prev)
                                   (not (str/blank? next-p)))
                            (do (vreset! should-edit? true)
                                (assoc s* :last-stream-edit-ms now))
                            s*))))
          (when @should-edit?
            (upsert! flow telegram-cfg chat-id thread-id))))

      :plan/update
      (do (swap! flow assoc :plan plan)
          (upsert-plan-card! flow telegram-cfg chat-id thread-id plan))

      :codemode/auto-promoted
      (do (push-break-entry! flow {:name "codemode" :context "auto-switched to :codemode" :status :ok :synthetic? true})
          (upsert! flow telegram-cfg chat-id thread-id))

      :infered/escalate
      (do (push-break-entry! flow {:name "escalate"
                                   :context (middle-truncate (str "auto-escalated (" (name (or reason :pressure)) ")") context-cap)
                                   :status :ok
                                   :synthetic? true})
          (upsert! flow telegram-cfg chat-id thread-id))

      :tool/call
      (do (push-break-entry! flow {:name tool :context (tool-context tool args) :status :running})
          (when-let [rid (:reply-to-id @flow)]
            (when-let [em (delight/phase-emoji tool :running)]
              (delight/run-parallel! #(delight/react-phase! (:reaction-tracker @flow) telegram-cfg chat-id rid em))))
          (upsert! flow telegram-cfg chat-id thread-id))

      :turn/self-heal
      (do (push-break-entry! flow {:name "self-heal"
                                   :context (middle-truncate
                                             (str "attempt " (or attempt 1)
                                                  (when max-attempts (str "/" max-attempts))
                                                  " · " (or reason "stream-cutoff"))
                                             context-cap)
                                   :status :ok
                                   :synthetic? true})
          (upsert! flow telegram-cfg chat-id thread-id))

      :fallback/switch
      (do (push-break-entry! flow {:name "fallback"
                                   :context (middle-truncate (str (or reason "switching provider")) context-cap)
                                   :status :ok
                                   :synthetic? true})
          (upsert! flow telegram-cfg chat-id thread-id))

      :workflow/phase
      (do (push-break-entry! flow {:name "workflow"
                                   :context (middle-truncate (str (or reason "phase")) context-cap)
                                   :status :ok
                                   :synthetic? true})
          (upsert! flow telegram-cfg chat-id thread-id))

      :tool/done
      (do (swap! flow
                 (fn [s]
                   (let [idx (last (keep-indexed
                                    (fn [i e]
                                      (when (and (= tool (:name e))
                                                 (= :running (:status e)))
                                        i))
                                    (:entries s)))]
                     (if idx
                       (assoc-in s [:entries idx :status]
                                 (if (:ok? args) :ok :failed))
                       s))))
          (upsert! flow telegram-cfg chat-id thread-id))

      nil)))

(defn- do-settle! [flow telegram-cfg chat-id]
  (let [{:keys [msg-id backoff-until last-sent-html] :as state} @flow]
    (when (and msg-id (>= (System/currentTimeMillis) (or backoff-until 0)))
      (let [html (render-flow state)]
        (when-not (= html last-sent-html)
          (try
            (delivery/edit-message-text! telegram-cfg chat-id msg-id html {:parse-mode "HTML"})
            (swap! flow assoc :last-sent-html html)
            (catch Exception e
              (when-not (= :not-modified (:kind (classify-telegram-error e 1)))
                (binding [*out* *err*]
                  (println (str "telegram flow settle failed: " (.getMessage e)
                                " data=" (pr-str (ex-data e)))))))))))))

(defn settle!
  "Final flow edit: the footer becomes ✅ Finished / ❌ Failed with the
   turn's wall-clock duration. No-op when the turn never called a tool.
   When :async? is true, routes through the same serialized `upsert!` worker
   so an in-flight pre-settled edit can never overwrite the settled card."
  [flow telegram-cfg chat-id ok?]
  (swap! flow assoc :settled {:ok? ok?})
  (when-let [rid (:reply-to-id @flow)]
    (delight/run-parallel!
     #(delight/react-phase! (:reaction-tracker @flow) telegram-cfg chat-id rid
                            (delight/phase-emoji nil (if ok? :settled-ok :settled-fail)))))
  (if (:async? @flow)
    (when (or (:msg-id @flow) (seq (:entries @flow)))
      (upsert! flow telegram-cfg chat-id nil)
      ;; Give the serialized worker a short bounded window to flush the settled
      ;; edit before the final reply lands, without stalling on slow/down APIs.
      (let [until (+ (System/currentTimeMillis) 200)]
        (loop []
          (when (and (:worker-running? @flow)
                     (< (System/currentTimeMillis) until))
            (Thread/sleep 10)
            (recur)))))
    (do-settle! flow telegram-cfg chat-id)))

(defn with-flow!
  "Run f (a thunk receiving the emit fn) inside a fresh flow: tool calls
   stream into ONE live topic message, settled ✅/❌ when f returns or
   throws. Goal commands run here — the authoring phase is where the
   minutes go, and until now it was invisible."
  [telegram-cfg chat-id thread-id f]
  (let [flow (make-flow)
        reply (try
                (f (flow-emit flow telegram-cfg chat-id thread-id))
                (catch Exception e
                  (settle! flow telegram-cfg chat-id false)
                  (throw e)))]
    (settle! flow telegram-cfg chat-id true)
    reply))
