(ns bb-agent.progress-guard
  "Pure, progress-aware anti-runaway watchdog (v2.41.0, ADR 0242; v2.83.0, ADR 0285).

   Detects zero-progress churn in ~2 minutes instead of waiting for a 15-minute
   wall-clock seatbelt:
   1. Same-file edit churn: 6+ edits to the same file without passing verification
      or plan progress -> nudge + escalate; 10+ -> force graceful synthesis.
   2. Rolling error-ratio / syntax-thrash breaker: >=60% errors over the last 10
      tool calls OR 5+ consecutive failing clj_edit/repl_eval calls -> nudge +
      escalate, then force graceful synthesis if it persists.
   3. Stagnant-plan watchdog: 25+ tool rounds with an active plan and no step
      completion -> nudge; 40+ -> force graceful synthesis."
  (:require [bb-agent.blood-progress-guard :as bpg]
            [clojure.string :as str]))

(def ^:private edit-tools
  #{"edit_file" "clj_edit" "write_file" "hashline_edit" "patch_file"})

(def ^:private syntax-tools
  #{"clj_edit" "repl_eval"})

(def ^:private delivery-tools
  #{"telegram_send_file" "web_send_file"})

(def default-opts
  {:edit-nudge-threshold 6
   :edit-stop-threshold 10
   :error-window 10
   :error-ratio-threshold 0.6
   :syntax-streak-threshold 5
   :stagnant-plan-nudge 25
   :stagnant-plan-stop 40
   ;; Repeated-signature breaker (v2.127.0, issue #58): the SAME failure three
   ;; times in a row means the model is stuck on one broken thing, not making
   ;; progress. Three -> force a strategy change, five -> stop and summarize.
   ;; This exists because the aggregate error-ratio breaker needs a 10-call
   ;; window, which is how a turn reached 66 minutes before anything tripped.
   :repeated-error-nudge 3
   :repeated-error-stop 5
   ;; Sliding no-progress clock (8 min): resets on every verified milestone
   ;; (passing test/check/build or inline verify_cmd, plan advance, non-churn
   ;; file mutation, or file delivery).
   ;; Stall warning (5 min): the clock rung below is the ONLY one in this ladder
   ;; without a nudge ahead of it, which is why it accounts for 81 of 123 halts
   ;; (66%) at a 0.0% verified outcome rate across 2283 tool calls. Warning 3
   ;; minutes before the kill gives the model one band of rounds to change
   ;; strategy; the kill itself stays exactly where it was.
   :stagnant-clock-nudge-ms (* 5 60 1000)
   :max-stagnant-ms (* 8 60 1000)
   ;; One-shot finish-up pacing nudge (10 min): accelerates slow turns to wrap
   ;; up and close the deliverable instead of starting exploratory side quests.
   :pacing-nudge-ms (* 10 60 1000)
   ;; Round-budget cliff (enforced, not prose): the prompt has told the model
   ;; "round-budget cliff fires at 65% of max rounds" with no code behind it.
   ;; The 300-turn window on 2026-12-30 held 5 turns with 45% of all tool
   ;; rounds (one turn: 127 calls) against a 24-round default. 65% -> nudge to
   ;; stop recon and land the deliverable; 90% -> synthesize.
   :round-budget-nudge-ratio 0.65
   :round-budget-stop-ratio 0.9
   :max-tool-rounds 24})

(defn new-tracker
  "Create a fresh pure progress-guard tracker."
  ([] (new-tracker (System/currentTimeMillis)))
  ([now-ms]
   {:file-edits {}
    :recent-outcomes []
    :syntax-err-streak 0
    :rounds-since-plan-progress 0
    :nudged-reasons #{}
    :err-sig nil
    :err-sig-streak 0
    :started-at-ms (long now-ms)
    :last-progress-ms (long now-ms)
    :pacing-nudged? false
    :rounds-total 0}))

(defn- native-fallback? [v]
  (or (= bpg/abstain v) (= bpg/unavailable v)))

(defn error-signature-clj
  "Pure Clojure reference for `error-signature`."
  [tool-name message]
  (let [m (-> (str message)
              (str/lower-case)
              (str/replace #"[\"'`][^\"'`\n]{0,120}[\"'`]" "\"~\"")
              (str/replace #"[\w.\-]+(?:/[\w.\-]+)+" "<path>")
              (str/replace #"\bline\s+\d+" "line #")
              (str/replace #":\d+(?::\d+)?" ":#")
              (str/replace #"\b\d{3,}\b" "#")
              (str/replace #"\s+" " ")
              (str/trim)
              (str/replace #"(.{90}).*" "$1"))]
    (str (or tool-name "?") "|" m)))

(defn error-signature
  "Normalized fingerprint of a failed call: the tool plus the message reduced
   to its shape. Line/column references, quoted spans, paths and long ids are
   collapsed — the same failure reported at a moved line IS the same failure.
   Small numbers are KEPT, so two different assertions failing stay two
   different failures and only a genuinely repeated failure can streak.
   Native Blood kernel first; falls back to `error-signature-clj` on abstention
   or an unavailable library."
  [tool-name message]
  (let [native (bpg/error-sig-native message)]
    (if (native-fallback? native)
      (error-signature-clj tool-name message)
      (str (or tool-name "?") "|" native))))

(def ^:private refusal-pattern
  #"(?i)(denied|refus|not permitted|forbid|unsafe|gate|requir|missing|unchanged|not found|no match|invalid|unclosed|unbalanced|stale|changed since|too large)")

(defn refusal-message?-clj
  "Pure Clojure reference for `refusal-message?`."
  [text]
  (boolean (re-find refusal-pattern (str text))))

(defn refusal-message?
  "True when `text` carries a refusal marker (denial, delimiter gate, stale
   read, missing file, bad call shape). Native Blood kernel first; falls back
   to `refusal-message?-clj` on abstention or an unavailable library."
  [text]
  (let [native (bpg/refusal-message-native? text)]
    (if (native-fallback? native)
      (refusal-message?-clj text)
      native)))

(def ^:private verify-shell-pattern
  #"(?i)\b(test|lint|certify|chaos|verify|anti-slop|check|build|doctor|blood:(?:scan|brain|graph|bench|watch))\b")

(defn verify-shell-cmd?-clj
  "Pure Clojure reference for `verify-shell-cmd?`."
  [cmd]
  (boolean (re-find verify-shell-pattern (str cmd))))

(defn verify-shell-cmd?
  "True when `cmd` names a verification shell command. Native Blood kernel
   first; falls back to `verify-shell-cmd?-clj` on abstention or an unavailable
   library."
  [cmd]
  (let [native (bpg/verify-shell-cmd-native? cmd)]
    (if (native-fallback? native)
      (verify-shell-cmd?-clj cmd)
      native)))

(defn edit-succeeded?
  "True only when a round actually moved bytes on disk.

   `file-edits*` counted every round whose REQUEST named a file, so nine refused
   edits against one file tripped `:same-file-edit-churn` and halted a live turn
   that had made two real edits. A refusal (denial, delimiter gate, stale read,
   bad call shape) never touched the file: it should cost a round, not a fuse. A
   `:status :error` carrying no refusal marker is the tail of a write that landed
   and then failed a downstream check, and those bytes genuinely changed."
  [res]
  (cond
    (not (map? res)) false
    (= :ok (:status res)) true
    (= :denied (:status res)) false
    (contains? #{:error :partial} (:status res))
    (not (refusal-message? (str (:error/message res) (:message res) (:reason res))))
    :else false))

(defn- inline-verify-passed? [res]
  (or (true? (get-in res [:verify :ok?]))
      (true? (get-in res [:result :verify :ok?]))))

(defn- verification-passed? [req res]
  (and (= :ok (:status res))
       (let [tname (:tool/name req)
             args (:tool/args req)]
         (or (and (contains? edit-tools tname)
                  (inline-verify-passed? res))
             (and (= "run_workflow" tname)
                  (map? (:result res))
                  (true? (:ok? (:result res)))
                  (or (contains? (:result res) :lint)
                      (contains? (:result res) :verify)))
             (and (= "repl_eval" tname)
                  (= "test" (some-> (:action args) str str/lower-case)))
             (and (= "shell" tname)
                  (verify-shell-cmd? (str (or (:cmd args) (:command args) ""))))))))

(defn- plan-progressed? [req res]
  (and (= :ok (:status res))
       (= "plan" (:tool/name req))
       (contains? #{"complete" "skip" "init" "verify_all"}
                  (some-> (get-in req [:tool/args :action]) str str/lower-case))))

(defn- delivery-succeeded? [req res]
  (and (= :ok (:status res))
       (contains? delivery-tools (:tool/name req))))

(defn- edit-paths [req]
  (when (contains? edit-tools (:tool/name req))
    (let [a (:tool/args req)
          single (or (:path a) (:file_path a) (:filename a) (:file a))
          batch (when (sequential? (:files a))
                  (keep (fn [item]
                          (when (map? item)
                            (or (:path item) (:file_path item) (:filename item) (:file item))))
                        (:files a)))]
      (seq (map str (cond-> []
                      single (conj single)
                      (seq batch) (into batch)))))))

(defn observe-round
  "Pure: update `tracker` from one round's `tool-requests` and `tool-results`.
   Returns {:tracker t* :verdict (:ok|:nudge|:synthesize) :escalate? bool
            :reason kw-or-nil :message string-or-nil}."
  ([tracker tool-requests tool-results]
   (observe-round tracker tool-requests tool-results {}))
  ([tracker tool-requests tool-results {:keys [plan-active? opts now-ms]}]
   (let [{:keys [edit-nudge-threshold edit-stop-threshold error-window
                 error-ratio-threshold syntax-streak-threshold
                 stagnant-plan-nudge stagnant-plan-stop
                 repeated-error-nudge repeated-error-stop
                 stagnant-clock-nudge-ms
                 max-stagnant-ms pacing-nudge-ms
                 round-budget-nudge-ratio round-budget-stop-ratio
                 max-tool-rounds]}
         (merge default-opts opts)
         now (long (or now-ms (System/currentTimeMillis)))
         started-at (long (or (:started-at-ms tracker) now))
         raw-pairs (map vector (or tool-requests []) (or tool-results []))
         pairs (vec (mapcat (fn [[_req res :as pair]]
                              (if-let [inner (seq (:workflow/inner-calls res))]
                                (cons pair
                                      (map (fn [ic]
                                             [{:tool/name (:tool/name ic)
                                               :tool/args (:tool/args ic)}
                                              {:tool/name (:tool/name ic)
                                               :status (:status ic)}])
                                           inner))
                                [pair]))
                            raw-pairs))
         verified? (boolean (some (fn [[req res]] (verification-passed? req res)) pairs))
         progressed? (boolean (some (fn [[req res]] (plan-progressed? req res)) pairs))
         delivered? (boolean (some (fn [[req res]] (delivery-succeeded? req res)) pairs))
         file-edits* (if (or verified? progressed?)
                       {}
                       (reduce (fn [m [req res]]
                                 (if (edit-succeeded? res)
                                   (reduce (fn [acc p] (update acc p (fnil inc 0)))
                                           m
                                           (edit-paths req))
                                   m))
                               (:file-edits tracker)
                               pairs))
         rolled-back? (boolean (some #(and (= "run_workflow" (:tool/name %))
                                           (true? (get-in % [:result :rolled-back?])))
                                     (or tool-results [])))
         productive-mutation? (and (not rolled-back?)
                                   (boolean
                                    (some (fn [[req res]]
                                            (when (= :ok (:status res))
                                              (some #(<= (long (get file-edits* % 0)) 3)
                                                    (edit-paths req))))
                                          pairs)))
         last-progress* (if (or verified? progressed? delivered? productive-mutation?)
                          now
                          (long (or (:last-progress-ms tracker) started-at)))
         stagnant-ms (- now last-progress*)
         elapsed-ms (- now started-at)
         stagnant-clock-hit? (and (number? max-stagnant-ms)
                                  (pos? (long max-stagnant-ms))
                                  (>= stagnant-ms (long max-stagnant-ms)))
         ;; Mutually exclusive with the hit above, so this rung cannot preempt
         ;; any existing stop rung; it only fills the 5-8 min gap.
         stagnant-nudge-due? (and (number? stagnant-clock-nudge-ms)
                                  (pos? (long stagnant-clock-nudge-ms))
                                  (>= stagnant-ms (long stagnant-clock-nudge-ms))
                                  (not stagnant-clock-hit?)
                                  (not (contains? (:nudged-reasons tracker) :stagnant-clock)))
         pacing-nudge-due? (and (not (:pacing-nudged? tracker))
                                (number? pacing-nudge-ms)
                                (pos? (long pacing-nudge-ms))
                                (>= elapsed-ms (long pacing-nudge-ms)))
         outcomes* (let [batch (->> (or tool-results [])
                                    (remove #(or (= :denied (:status %))
                                                 (= :running (:status %))
                                                 (some? (:loop-guard %))))
                                    (mapv (fn [r] (if (= :error (:status r)) :err :ok))))
                         combined (into (vec (:recent-outcomes tracker)) batch)]
                     (if (> (count combined) error-window)
                       (subvec combined (- (count combined) error-window))
                       combined))
         syntax-streak* (reduce (fn [streak [req res]]
                                  (if (and (contains? syntax-tools (:tool/name req))
                                           (not= :denied (:status res))
                                           (nil? (:loop-guard res)))
                                    (if (= :ok (:status res)) 0 (inc streak))
                                    streak))
                                (:syntax-err-streak tracker)
                                pairs)
         stagnant* (cond
                     (not plan-active?) 0
                     (or progressed? verified?) 0
                     :else (inc (long (:rounds-since-plan-progress tracker 0))))
         rounds-total* (inc (long (or (:rounds-total tracker) 0)))
         round-budget (max 1 (long (or max-tool-rounds 24)))
         budget-nudge-at (long (Math/ceil (* (double round-budget-nudge-ratio) round-budget)))
         budget-stop-at (long (Math/ceil (* (double round-budget-stop-ratio) round-budget)))
         [hot-file hot-count] (when (seq file-edits*)
                                (apply max-key val file-edits*))
         err-n (count (filter #(= :err %) outcomes*))
         err-ratio (if (pos? (count outcomes*))
                     (/ (double err-n) (double (count outcomes*)))
                     0.0)
         ;; Same-failure streak: the signature of this round's first error,
         ;; compared with the previous round's. A round with no error at all
         ;; breaks the chain (something else moved); a round that mixes one
         ;; failure with successes still counts, because the failure repeated.
         round-err-sig (first (keep (fn [[req res]]
                                      (when (and (= :error (:status res))
                                                 (nil? (:loop-guard res)))
                                        (error-signature (:tool/name req)
                                                         (or (:error/message res)
                                                             (:error/res res)
                                                             (:error res)))))
                                    pairs))
         [err-sig* err-streak*] (if (nil? round-err-sig)
                                  [nil 0]
                                  (if (= round-err-sig (:err-sig tracker))
                                    [round-err-sig (inc (long (:err-sig-streak tracker 0)))]
                                    [round-err-sig 1]))
         thrashing? (or (>= syntax-streak* syntax-streak-threshold)
                        (and (>= (count outcomes*) error-window)
                             (>= err-ratio (double error-ratio-threshold))))
         nudged (:nudged-reasons tracker)
         base {:file-edits file-edits*
               :recent-outcomes outcomes*
               :syntax-err-streak syntax-streak*
               :rounds-since-plan-progress stagnant*
               :nudged-reasons nudged
               :err-sig err-sig*
               :err-sig-streak err-streak*
               :started-at-ms started-at
               :last-progress-ms last-progress*
               :pacing-nudged? (boolean (:pacing-nudged? tracker))
               :rounds-total rounds-total*}]
     (cond
       (and (>= err-streak* (long repeated-error-stop)) (some? err-sig*))
       {:tracker base
        :verdict :synthesize
        :escalate? true
        :reason :repeated-error-signature
        :message (str "Progress guard: the same failure has now happened " err-streak*
                      " times in a row (" err-sig* "). Stop retrying it — change approach "
                      "(different tool, read the file, or report the blocker).")}

       (and (>= err-streak* (long repeated-error-nudge))
            (some? err-sig*)
            (not (contains? nudged :repeated-error-signature)))
       {:tracker (update base :nudged-reasons conj :repeated-error-signature)
        :verdict :nudge
        :escalate? false
        :reason :repeated-error-signature
        :message (str "⚠️ Progress guard: the same failure has now happened " err-streak*
                      " times in a row (" err-sig* "). Stop retrying it — change approach: "
                      "use a different tool, read the failing file, or report the blocker.")}

       ;; Stall warning — the clock rung below was the only one in this ladder
       ;; with no nudge ahead of it: it fired 81 of 123 halts (66%) at a 0.0%
       ;; verified outcome rate. Warn one band earlier; the kill stays put.
       stagnant-nudge-due?
       {:tracker (update base :nudged-reasons conj :stagnant-clock)
        :verdict :nudge
        :escalate? false
        :reason :stagnant-clock
        :message (str "⚠️ Progress guard: " (quot stagnant-ms 60000)
                      " minutes with zero verified progress (no passing test, plan advance, new file edit, or delivery). "
                      "More of the same tool calls will not rescue this — change approach or close the turn. Reply now with ONE of: "
                      "(a) the concrete deliverable you did produce (file, diff, command output, answer); or "
                      "(b) the exact blocker, what you tried, and the single next move you need from the user. "
                      "This turn is synthesized in "
                      (max 1 (quot (- (long max-stagnant-ms) stagnant-ms) 60000))
                      " minutes if nothing lands.")}

       stagnant-clock-hit?
       {:tracker base
        :verdict :synthesize
        :escalate? true
        :reason :stagnant-clock
        :message (str "Progress guard: " (quot stagnant-ms 60000)
                      " minutes elapsed with zero verified progress (no passing test, plan advance, new file edit, or delivery). Stop and summarize current state and blocker now.")}

       (and hot-count (>= hot-count edit-stop-threshold))
       {:tracker base
        :verdict :synthesize
        :escalate? true
        :reason :same-file-edit-churn
        :message (str "Progress guard: `" hot-file "` was edited " hot-count
                      " times without passing verification. Stop editing and summarize what landed and what remains.")}

       (and thrashing? (contains? nudged :error-thrash))
       {:tracker base
        :verdict :synthesize
        :escalate? true
        :reason :error-thrash
        :message (str "Progress guard: sustained tool/syntax error thrashing ("
                      err-n "/" (count outcomes*) " recent errors, syntax streak " syntax-streak*
                      "). Stop retrying and summarize what is blocking progress.")}

       (and plan-active? (>= stagnant* stagnant-plan-stop))
       {:tracker base
        :verdict :synthesize
        :escalate? true
        :reason :stagnant-plan
        :message (str "Progress guard: " stagnant*
                      " tool rounds elapsed without advancing the active plan. Summarize current state and blocker now.")}

       (and hot-count (>= hot-count edit-nudge-threshold) (not (contains? nudged :same-file-edit-churn)))
       {:tracker (update base :nudged-reasons conj :same-file-edit-churn)
        :verdict :nudge
        :escalate? true
        :reason :same-file-edit-churn
        :message (str "⚠️ Progress guard: you have edited `" hot-file "` " hot-count
                      " times without a passing test or plan advance. Stop tweaking — run one focused test/lint check or report what is blocking you.")}

       (and thrashing? (not (contains? nudged :error-thrash)))
       {:tracker (update base :nudged-reasons conj :error-thrash)
        :verdict :nudge
        :escalate? true
        :reason :error-thrash
        :message (str "⚠️ Progress guard: high error rate (" err-n "/" (count outcomes*)
                      " recent calls failed, syntax streak " syntax-streak*
                      "). Stop guessing — read the file/error carefully, simplify your approach, or report the blocker.")}

       (and plan-active? (>= stagnant* stagnant-plan-nudge) (not (contains? nudged :stagnant-plan)))
       {:tracker (update base :nudged-reasons conj :stagnant-plan)
        :verdict :nudge
        :escalate? true
        :reason :stagnant-plan
        :message (str "⚠️ Progress guard: " stagnant*
                      " tool rounds elapsed with no plan step completed. Either complete the current step with measured evidence or pause and report what is blocking it.")}

       ;; Round-budget cliff: the prompt has advertised "round-budget cliff fires
       ;; at 65% of max rounds" with no rung behind it. Measured on the 300-turn
       ;; window 2026-12-30: 5 of 40 working turns held 45% of every tool round
       ;; spent (one turn: 127 calls) against a 24-round default budget.
       (and (not plan-active?) (>= rounds-total* budget-stop-at))
       {:tracker base
        :verdict :synthesize
        :escalate? true
        :reason :round-budget
        :message (str "Progress guard: " rounds-total* " tool rounds used of " round-budget
                      " budgeted this turn — the round-budget cliff. Stop exploring and close: deliver what landed, name the blocker.")}

       (and (not plan-active?)
            (>= rounds-total* budget-nudge-at)
            (not (contains? nudged :round-budget)))
       {:tracker (update base :nudged-reasons conj :round-budget)
        :verdict :nudge
        :escalate? true
        :reason :round-budget
        :message (str "⚠️ Round-budget cliff: " rounds-total* " of " round-budget
                      " rounds used. Stop recon now — run one targeted check and land the deliverable.")}

       pacing-nudge-due?
       {:tracker (assoc base :pacing-nudged? true)
        :verdict :nudge
        :escalate? false
        :reason :pacing-nudge
        :message (str "⏱️ Pacing check (" (quot elapsed-ms 60000)
                      " min elapsed): stop exploratory reads or side quests, batch remaining checks into one call, and finish + verify the active deliverable now.")}

       :else
       {:tracker base
        :verdict :ok
        :escalate? false
        :reason nil
        :message nil}))))
