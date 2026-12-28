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
  (:require [clojure.string :as str]))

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
   ;; Sliding no-progress clock (8 min): resets on every verified milestone
   ;; (passing test/check/build or inline verify_cmd, plan advance, non-churn
   ;; file mutation, or file delivery).
   ;; Never kills a healthy turn mid-finish; stops genuine spins quickly.
   :max-stagnant-ms (* 8 60 1000)
   ;; One-shot finish-up pacing nudge (10 min): accelerates slow turns to wrap
   ;; up and close the deliverable instead of starting exploratory side quests.
   :pacing-nudge-ms (* 10 60 1000)})

(defn new-tracker
  "Create a fresh pure progress-guard tracker."
  ([] (new-tracker (System/currentTimeMillis)))
  ([now-ms]
   {:file-edits {}
    :recent-outcomes []
    :syntax-err-streak 0
    :rounds-since-plan-progress 0
    :nudged-reasons #{}
    :started-at-ms (long now-ms)
    :last-progress-ms (long now-ms)
    :pacing-nudged? false}))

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
                  (boolean (re-find #"(?i)\b(test|lint|certify|chaos|verify|anti-slop|check|build|doctor|blood:(?:scan|brain|graph|bench|watch))\b"
                                    (str (or (:cmd args) (:command args) "")))))))))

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
                 max-stagnant-ms pacing-nudge-ms]}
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
                       (reduce (fn [m [req _res]]
                                 (reduce (fn [acc p] (update acc p (fnil inc 0)))
                                         m
                                         (edit-paths req)))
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
         [hot-file hot-count] (when (seq file-edits*)
                                (apply max-key val file-edits*))
         err-n (count (filter #(= :err %) outcomes*))
         err-ratio (if (pos? (count outcomes*))
                     (/ (double err-n) (double (count outcomes*)))
                     0.0)
         thrashing? (or (>= syntax-streak* syntax-streak-threshold)
                        (and (>= (count outcomes*) error-window)
                             (>= err-ratio (double error-ratio-threshold))))
         nudged (:nudged-reasons tracker)
         base {:file-edits file-edits*
               :recent-outcomes outcomes*
               :syntax-err-streak syntax-streak*
               :rounds-since-plan-progress stagnant*
               :nudged-reasons nudged
               :started-at-ms started-at
               :last-progress-ms last-progress*
               :pacing-nudged? (boolean (:pacing-nudged? tracker))}]
     (cond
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
