(ns bb-agent.telegram-flow-render
  "Pure HTML rendering, run-length compression, failure spotlighting, preview
   windowing, mid-stream HTML tag balancing, and redacted tool-context hints
   for Telegram Flow Cards (ADRs 0190, 0241, 0258)."
  (:require [bb-agent.session :as session]
            [bb-agent.flow-orb :as orb]
            [bb-agent.telegram-delight :as delight]
            [bb-agent.telegram-rich :as tr]
            [clojure.string :as str]))

(def context-cap 64)
(def render-cap 3900)
(def preview-cap 2600)
(def preview-buffer-cap (* 2 preview-cap))

(defn esc [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")))

(defn middle-truncate [s n]
  (let [s (str s)]
    (if (<= (count s) n)
      s
      (let [head (quot n 2)
            tail (- n head 1)]
        (str (subs s 0 head) "…" (subs s (- (count s) tail)))))))

(defn humanize-duration [ms]
  (let [secs (max 0 (quot (long ms) 1000))]
    (if (< secs 60)
      (str secs "s")
      (str (quot secs 60) " min " (mod secs 60) "s"))))

(defn- format-tool-timing
  "Compact latency badge: completed calls >= 1s show `(3.2s)` / `(1m 12s)`;
   in-flight calls running >= 5s show `(12s…)`. Fast calls stay clean."
  [{:keys [status duration-ms started-ms]} now-ms]
  (cond
    (and (not= :running status) (number? duration-ms) (>= duration-ms 1000))
    (if (< duration-ms 60000)
      (format " <i>(%.1fs)</i>" (/ (double duration-ms) 1000.0))
      (str " <i>(" (humanize-duration duration-ms) ")</i>"))

    (and (= :running status) (number? started-ms))
    (let [elapsed (- (long now-ms) (long started-ms))]
      (when (>= elapsed 5000)
        (str " <i>(" (humanize-duration elapsed) "…)</i>")))

    :else nil))

(def ^:private workflow-fn-re
  #"\(\s*([a-zA-Z][a-zA-Z0-9_.*!?/-]{1,40})")

(def ^:private workflow-noise-fns
  #{"let" "do" "fn" "if" "when" "when-let" "if-let" "cond" "for" "doseq"
    "map" "mapv" "filter" "reduce" "into" "str" "vec" "set" "first" "rest"
    "get" "get-in" "assoc" "update" "println" "pr-str" "try" "catch"})

(defn- workflow-context-hint
  "Extract a readable summary of what a `run_workflow` snippet is doing
   (e.g. `verify-changed!`, `edit-and-verify!`, `read-many → lint-changed`)
   instead of dumping raw Clojure map syntax."
  [args]
  (let [code (str (or (:code args) (:script args) ""))
        calls (->> (re-seq workflow-fn-re code)
                   (map second)
                   (remove workflow-noise-fns)
                   distinct
                   (take 3)
                   vec)]
    (cond
      (not (str/blank? (str (:label args)))) (str (:label args))
      (seq calls) (str/join " → " calls)
      (not (str/blank? code)) (-> code str/trim (str/replace #"\s+" " "))
      :else (pr-str args))))

(defn tool-context
  "The one-line hint for a tool call: concise action/query/path hints for
   modern Theseus tools (Code Mode, CodeGraph, Beads, Session Search, Userbot)
   and a bounded pr-str fallback. Always secret-redacted."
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
              "run_workflow" (workflow-context-hint args)
              "repo_map" (str (or (:graph_op args) "map")
                              (when-let [q (or (:query args) (:mode args) (:path args))]
                                (str " " q)))
              "beads_task" (str (or (:action args) "list")
                                (when-let [t (or (:id args) (:title args))]
                                  (str " " t)))
              "session_search" (or (:query args) (:session_id args) "recent")
              "skill_manage" (str (or (:action args) "list")
                                  (when-let [s (:slug args)] (str " " s)))
              "tg_userbot" (str (or (:action args) "status")
                                (when-let [t (or (:chat args) (:target args) (:query args))]
                                  (str " " t)))
              "memory" (str (or (:action args) "search")
                            (when-let [q (or (:query args) (:text args))]
                              (str " " q)))
              "plan" (str (or (:action args) "update")
                          (when-let [t (:title args)] (str " " t)))
              "web_search" (:query args)
              "browser_read" (:url args)
              "subagent" (or (:role args) (:task args))
              "taste_profile" (or (:action args) "list")
              (pr-str args))]
    (middle-truncate (session/redact-secrets (str raw)) context-cap)))

(defn dedup-exact-entries
  "Pure: entry maps → exact-duplicate groups. Collapses consecutive :ok
   calls with the exact same :name AND :context into {:count N}, keeping
   every distinct context, every :running call, and every :failed call."
  [entries]
  (reduce (fn [groups e]
            (let [top (peek groups)]
              (if (and (= :ok (:status e))
                       (= :ok (:status top))
                       (= (:name e) (:name top))
                       (= (:context e) (:context top)))
                (update groups (dec (count groups))
                        (fn [g]
                          (-> g
                              (update :count inc)
                              (update :duration-ms (fn [d]
                                                     (when (or d (:duration-ms e))
                                                       (+ (long (or d 0)) (long (or (:duration-ms e) 0)))))))))
                (conj groups (assoc e :count 1)))))
          []
          entries))

(defn compress-entries
  "Pure: entry maps → run-length groups. Consecutive :ok calls to the same
   tool collapse into one {:count N} group; :running and :failed entries
   always stay individual."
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

(defn- status-icon
  "Row marker straight off `bb-agent.flow-orb`: a running row wears its orb,
   a settled row states the verdict."
  [{:keys [name status]}]
  (orb/row-glyph name status))

(defn- line-html [{:keys [name context] :as entry} now-ms]
  (let [label (str (status-icon entry) " " (esc name))
        timing (format-tool-timing entry now-ms)]
    (str (if (str/blank? context)
           (str "<b>" label "</b>")
           (str "<b>" label "</b> <code>" (esc context) "</code>"))
         (or timing ""))))

(defn- exact-group-line-html [{:keys [name context count] :as entry} now-ms]
  (if (> count 1)
    (let [label (str (status-icon entry) " " (esc name) " ×" count)
          timing (format-tool-timing entry now-ms)]
      (str (if (str/blank? context)
             (str "<b>" label "</b>")
             (str "<b>" label "</b> <code>" (esc context) "</code>"))
           (or timing "")))
    (line-html entry now-ms)))

(defn- group-line-html [{:keys [name count] :as entry} now-ms]
  (if (> count 1)
    (str "<b>" (status-icon entry) " " (esc name) " ×" count "</b>")
    (line-html entry now-ms)))

(defn fit-groups
  "Pure: compressed groups → a single string under budget chars, keeping
   the head line, the longest tail that fits, and spotlighting the most
   recent dropped failure if truncation hides one."
  [groups budget now-ms]
  (let [head (group-line-html (first groups) now-ms)
        tail (vec (rest groups))
        render (fn [k]
                 (let [drop-n (- (count tail) k)
                       dropped (when (pos? drop-n) (subvec tail 0 drop-n))
                       kept (subvec tail (max 0 drop-n))
                       spot-fail (when (seq dropped)
                                   (last (filter #(= :failed (:status %)) dropped)))
                       dropped-calls (when (seq dropped)
                                       (- (reduce + (map :count dropped))
                                          (if spot-fail (long (:count spot-fail)) 0)))]
                   (str/join "\n"
                             (concat [head]
                                     (when (and dropped-calls (pos? dropped-calls))
                                       [(str "… " dropped-calls " earlier calls")])
                                     (when spot-fail
                                       [(group-line-html spot-fail now-ms)])
                                     (map #(group-line-html % now-ms) kept)))))]
    (loop [k (count tail)]
      (if (or (zero? k) (<= (count (render k)) budget))
        (render k)
        (recur (dec k))))))

(defn- tail-on-word-boundary [s cap]
  (let [n (count s)]
    (if (<= n cap)
      s
      (let [start (- n cap)
            window (subs s start)
            idx (when-let [m (re-find #"^\S*\s+" window)] (count m))]
        (if (and idx (< idx (count window)))
          (subs window idx)
          window)))))

(defn bound-preview-buffer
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

(defn append-stream-delta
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

(defn fit-preview-paragraphs [s cap]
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

(defn snap-live-frontier [s streaming?]
  (let [raw (str (or s ""))]
    (if (or (not streaming?)
            (str/blank? raw)
            (re-find #"[\s.!?,;:)\]`\"'\u2026]$" raw))
      raw
      (let [trimmed (str/replace raw #"\s+\S+$" "")]
        (if (or (= trimmed raw) (str/blank? trimmed))
          raw
          (str trimmed "…"))))))

(def ^:private balanceable-tags #{"b" "i" "u" "s" "code" "pre"})

(defn balance-html-tags
  "Close any dangling Telegram inline HTML tags (`<b>`, `<i>`, `<code>`,
   `<pre>`, `<u>`, `<s>`) left open by mid-stream partial markdown or
   paragraph windowing so Telegram never rejects an edit with 400 parse error."
  [html]
  (let [s (str (or html ""))
        stack (reduce
               (fn [stk [_ slash tag]]
                 (let [t (str/lower-case tag)]
                   (if-not (contains? balanceable-tags t)
                     stk
                     (if (seq slash)
                       (if (= t (peek stk)) (pop stk) stk)
                       (conj stk t)))))
               []
               (re-seq #"<(/?)([a-zA-Z]+)(?:\s[^>]*)?>" s))]
    (if (empty? stack)
      s
      (str s (apply str (map #(str "</" % ">") (rseq stack)))))))

(defn- effort-mode-pill [{:keys [effort tools-mode]}]
  (let [e-pill (case (some-> effort str str/lower-case)
                 "low" "🪶 low"
                 "medium" "⚙️ med"
                 "high" "⚡ high"
                 "max" "🧠 max"
                 nil)
        m-pill (when (= :codemode tools-mode) "🧩 codemode")]
    (when (or e-pill m-pill)
      (str/join " · " (remove nil? [e-pill m-pill])))))

(defn render-flow
  "Pure: flow state → final Telegram HTML. Renders rotating Eileen Narrative
   Beat + Archetype/Effort Badges + visual plan beads (`▰▰▱▱▱`) + live
   streaming narration while active, with the tool trace folded inside
   `<blockquote expandable>` and plan beads preserved in the settled footer."
  [{:keys [entries started-ms settled archetype archetype-label plan stream-preview
           reasoning-preview workflow-narration stream-round-break? workflow-inner-ops] :as state}]
  (let [now-ms (System/currentTimeMillis)
        deduped (dedup-exact-entries entries)
        line-strs (map #(exact-group-line-html % now-ms) deduped)
        n (count entries)
        real-entries (remove :synthetic? entries)
        real-n (count real-entries)
        shown-n (if (pos? real-n) real-n n)
        fail-n (count (filter #(= :failed (:status %)) real-entries))
        dur (humanize-duration (- now-ms (or started-ms 0)))
        pill (effort-mode-pill state)
        plan-bar (delight/plan-beads-bar plan)
        beat-hdr (when (and (not settled) (or archetype archetype-label pill plan-bar (>= n 2)))
                   (let [beat (delight/narrative-beat state)
                         full-hdr (if pill (str beat " · " pill) beat)]
                     (str "<i>" (esc full-hdr) "</i>\n")))
        live-preview (when (and (not settled) (not (str/blank? (str stream-preview))))
                       (-> stream-preview
                           (snap-live-frontier (not (boolean stream-round-break?)))
                           (fit-preview-paragraphs preview-cap)))
        preview-html (when (and live-preview (not (str/blank? live-preview)))
                       (balance-html-tags (tr/to-html live-preview)))
        thought-tail (when (and (not settled) (nil? preview-html)
                                (not (str/blank? (str reasoning-preview))))
                       (-> reasoning-preview
                           str/trim
                           (str/replace #"\s+" " ")
                           (snap-live-frontier true)
                           (tail-on-word-boundary 260)))
        wf-narr (when (and (not settled) (nil? preview-html) (nil? thought-tail)
                           (not (str/blank? (str workflow-narration))))
                  (middle-truncate (str/trim (str workflow-narration)) 160))
        preview-blk (cond
                      preview-html (str "\n💬 " preview-html)
                      (and thought-tail (not (str/blank? thought-tail)))
                      (str "\n💭 <i>" (esc thought-tail) "</i>")
                      (and wf-narr (not (str/blank? wf-narr)))
                      (str "\n💬 <i>" (esc wf-narr) "</i>")
                      :else nil)]
    (cond
      (and (zero? n) preview-html)
      (str (or beat-hdr "") "💬 " preview-html)

      (and (zero? n) thought-tail (not (str/blank? thought-tail)))
      (str (or beat-hdr "") "💭 <i>" (esc thought-tail) "</i>")

      (<= n 1)
      (str (or beat-hdr "")
           (or (first line-strs) "")
           (when (and settled plan-bar) (str "\n📋 " (esc plan-bar)))
           (or preview-blk ""))

      :else
      (let [extras (cond-> []
                     (and settled plan-bar)
                     (conj plan-bar)
                     (and settled (:ok? settled) (pos? fail-n))
                     (conj (str fail-n " hiccup" (when (not= 1 fail-n) "s")))
                     (and settled (number? workflow-inner-ops) (pos? workflow-inner-ops))
                     (conj (str workflow-inner-ops " inner ops")))
            extra-str (when (seq extras) (str " · " (str/join " · " extras)))
            signoff (when settled
                      (when-let [sb (delight/settled-beat {:ok? (:ok? settled)
                                                           :tool-count shown-n
                                                           :fail-count fail-n})]
                        (str "\n<i>" (esc sb) "</i>")))
            footer (if settled
                     (if (:ok? settled)
                       (str "✅ Finished (" shown-n " tool calls, " dur ")" (or extra-str "") (or signoff ""))
                       (str "❌ Failed (" shown-n " tool calls, " dur ")" (or extra-str "") (or signoff "")))
                     ;; the live footer wears the turn's own orb, not a hardcoded
                     ;; gear: a turn building is ✍️, a turn reasoning is 🧩
                     (str (orb/row-glyph (:name (last real-entries)) :running)
                          " Working • " shown-n " tool " (if (= 1 shown-n) "call" "calls") " • " dur))
            wrapper (+ (count "<blockquote expandable></blockquote>\n")
                       (count (or beat-hdr ""))
                       (count (or preview-blk "")))
            budget (max 120 (- render-cap wrapper (count footer)))
            full (str/join "\n" line-strs)
            body (if (<= (count full) budget)
                   full
                   (fit-groups (compress-entries entries) budget now-ms))]
        (str (or beat-hdr "") "<blockquote expandable>" body "</blockquote>\n" footer (or preview-blk ""))))))
