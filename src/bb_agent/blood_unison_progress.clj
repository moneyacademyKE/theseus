(ns bb-agent.blood-unison-progress
  "Warm persistent BloodUnison runner for Progress Guard and Compression Budget
  policies, with content-addressed hash receipts and graceful Babashka fallback.

  Loads `resources/bloodunison/progress_guard.bu` and
  `resources/bloodunison/compression_budget.bu` once per sticky session via
  `bb-agent.blood-unison-session` (`bloodunison repl --json`). Subsequent policy
  evaluations execute in a single NDJSON round-trip over the warm process, and
  fall back seamlessly to `bb-agent.progress-guard` /
  `bb-agent.compression-budget` when the native binary is unavailable."
  (:require [bb-agent.blood-unison-session :as ses]
            [bb-agent.compression-budget :as comp]
            [bb-agent.progress-guard :as pg]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.io File]))

(def progress-guard-module-rel "resources/bloodunison/progress_guard.bu")
(def compression-budget-module-rel "resources/bloodunison/compression_budget.bu")

(def ^:private loaded-sessions
  "Map of session-key -> {:hashes {...} :modules {...} :bin ...} for sessions
  that have already required both Wave 2 `.bu` modules."
  (atom {}))

(def ^:private load-lock (Object.))

(def ^:private edit-tools
  #{"edit_file" "clj_edit" "write_file" "hashline_edit" "patch_file"})

(def ^:private syntax-tools
  #{"clj_edit" "repl_eval"})

(def ^:private delivery-tools
  #{"telegram_send_file" "web_send_file"})

(defn- bu-str
  "Encode `s` as a BloodUnison double-quoted string literal."
  [s]
  (json/generate-string (if (nil? s) "" (str s))))

(defn- resolve-module-path
  "Resolve a `.bu` resource path against `(:dir opts)` or the JVM working dir."
  [rel-path opts]
  (let [base (or (:dir opts) (System/getProperty "user.dir") ".")
        candidate (File. (str base) (str rel-path))
        fallback (File. (str (System/getProperty "user.dir") ".") (str rel-path))]
    (cond
      (.exists candidate) (.getCanonicalPath candidate)
      (.exists fallback) (.getCanonicalPath fallback)
      :else (.getPath candidate))))

(defn- session-opts [opts]
  (select-keys (or opts {}) [:dir :bin :timeout-ms :idle-ms]))

(defn- load-modules!
  "Require both `.bu` policy files into the sticky session and collect their
  content-addressed `:hash` receipts."
  [opts]
  (let [sopts (session-opts opts)
        k (ses/session-key sopts)
        pg-path (resolve-module-path progress-guard-module-rel sopts)
        comp-path (resolve-module-path compression-budget-module-rel sopts)
        lines [(str "(require " (bu-str pg-path) ")")
               (str "(require " (bu-str comp-path) ")")
               ":hash pg-classify-tool"
               ":hash pg-error-thrashing?"
               ":hash pg-ceil-ratio"
               ":hash pg-decide-verdict"
               ":hash comp-model-context-tokens"
               ":hash comp-bounded-output-tokens"
               ":hash comp-calibrate-token-report"
               ":hash comp-history-budget-chars"
               ":hash comp-estimate-tokens"
               ":hash comp-prune-old-count"
               ":hash comp-emergency-trim-plan"
               ":hash comp-selective-prune-window"
               ":hash comp-evaluate-budget"]
        res (ses/eval! lines sopts)]
    (if (and (:ok? res) (:all-ok? res) (= (count lines) (count (:results res))))
      (let [rs (:results res)
            h (fn [idx] (str (:hash (nth rs idx))))
            entry {:ok? true
                   :engine :bloodunison
                   :bin (:bin res)
                   :modules {:progress-guard
                             {:path pg-path
                              :defs {:pg-classify-tool (h 2)
                                     :pg-error-thrashing? (h 3)
                                     :pg-ceil-ratio (h 4)
                                     :pg-decide-verdict (h 5)}}
                             :compression-budget
                             {:path comp-path
                              :defs {:comp-model-context-tokens (h 6)
                                     :comp-bounded-output-tokens (h 7)
                                     :comp-calibrate-token-report (h 8)
                                     :comp-history-budget-chars (h 9)
                                     :comp-estimate-tokens (h 10)
                                     :comp-prune-old-count (h 11)
                                     :comp-emergency-trim-plan (h 12)
                                     :comp-selective-prune-window (h 13)
                                     :comp-evaluate-budget (h 14)}}}
                   :hashes {:progress-guard (h 5)
                            :compression-budget (h 14)}}]
        (swap! loaded-sessions assoc k entry)
        entry)
      (do
        (swap! loaded-sessions dissoc k)
        {:ok? false
         :engine :babashka-fallback
         :error (or (:error res) :load-failed)
         :err (or (:err res)
                  (->> (:results res)
                       (remove :ok)
                       (map :error)
                       (remove str/blank?)
                       (str/join "; ")))
         :hashes {}}))))

(defn- ensure-loaded!
  "Ensure the sticky session for `opts` has both `.bu` modules loaded."
  [opts]
  (let [sopts (session-opts opts)
        k (ses/session-key sopts)]
    (if-let [cached (get @loaded-sessions k)]
      cached
      (locking load-lock
        (or (get @loaded-sessions k)
            (load-modules! sopts))))))

(defn- eval-policy-line!
  "Evaluate one expression line in the warm policy session, reloading once if
  the sticky session restarted."
  [expr opts]
  (let [sopts (session-opts opts)
        loaded (ensure-loaded! sopts)]
    (if-not (:ok? loaded)
      {:ok? false :error (:error loaded) :err (:err loaded)}
      (let [res (ses/eval! [expr] sopts)
            rec (first (:results res))]
        (cond
          (and (:ok? res) (:ok rec))
          {:ok? true :output (:output rec) :type (:type rec) :hash (:hash rec)}

          (or (:restarted? res)
              (and rec (str/includes? (str (:error rec)) "no definition found")))
          (let [reloaded (locking load-lock (load-modules! sopts))]
            (if-not (:ok? reloaded)
              {:ok? false :error (:error reloaded) :err (:err reloaded)}
              (let [res2 (ses/eval! [expr] sopts)
                    rec2 (first (:results res2))]
                (if (and (:ok? res2) (:ok rec2))
                  {:ok? true :output (:output rec2) :type (:type rec2) :hash (:hash rec2)}
                  {:ok? false :error :eval-failed :err (or (:error rec2) (:err res2))}))))

          :else
          {:ok? false :error (or (:error res) :eval-failed) :err (or (:error rec) (:err res))})))))

;; ---------------------------------------------------------------------------
;; Public lifecycle & content-addressed hash receipts
;; ---------------------------------------------------------------------------

(defn policy-hashes
  "Return content-addressed `:hash` receipts for both loaded BloodUnison
  modules (`progress_guard.bu` and `compression_budget.bu`)."
  ([] (policy-hashes {}))
  ([opts] (ensure-loaded! opts)))

(defn close!
  "Close the warm BloodUnison session for `(:dir opts)` and clear its cache."
  ([] (close! {}))
  ([opts]
   (let [sopts (session-opts opts)
         k (ses/session-key sopts)]
     (locking load-lock
       (swap! loaded-sessions dissoc k)
       (ses/stop! sopts)))))

(defn close-all!
  "Close all warm BloodUnison sessions and clear the module cache."
  []
  (locking load-lock
    (reset! loaded-sessions {})
    (ses/stop-all!)))

;; ---------------------------------------------------------------------------
;; Progress Guard policies (with graceful Babashka fallback)
;; ---------------------------------------------------------------------------

(defn- ratio->ppm [r]
  (long (Math/round (* (double (or r 0.0)) 1000000.0))))

(defn- nonneg-long [x]
  (if (number? x) (max 0 (long x)) 0))

(defn- nudged->mask [nudged]
  (let [s (set nudged)]
    (+ (if (contains? s :repeated-error-signature) 1 0)
       (if (contains? s :stagnant-clock) 2 0)
       (if (contains? s :same-file-edit-churn) 4 0)
       (if (contains? s :error-thrash) 8 0)
       (if (contains? s :stagnant-plan) 16 0)
       (if (contains? s :round-budget) 32 0))))

(defn classify-tool
  "Classify `tool-name` into `:edit?`, `:syntax?`, and `:delivery?` flags via
  warm BloodUnison `progress_guard.bu`, with Babashka fallback."
  ([tool-name] (classify-tool tool-name {}))
  ([tool-name opts]
   (let [t (if (nil? tool-name) "" (str tool-name))
         res (eval-policy-line! (str "(pg-classify-tool " (bu-str t) ")") opts)]
     (if (:ok? res)
       (let [p (json/parse-string (str (:output res)) true)]
         {:engine :bloodunison
          :edit? (= 1 (long (:edit p)))
          :syntax? (= 1 (long (:syntax p)))
          :delivery? (= 1 (long (:delivery p)))})
       {:engine :babashka-fallback
        :edit? (contains? edit-tools t)
        :syntax? (contains? syntax-tools t)
        :delivery? (contains? delivery-tools t)}))))

(defn error-thrashing?
  "Evaluate the rolling error-ratio / syntax-streak thrashing predicate via
  warm BloodUnison `progress_guard.bu`, with Babashka fallback."
  ([metrics] (error-thrashing? metrics {}))
  ([{:keys [syntax-streak syntax-streak-threshold err-n outcome-count
            error-window error-ratio-threshold]
     :or {syntax-streak 0 syntax-streak-threshold 5
          err-n 0 outcome-count 0
          error-window 10 error-ratio-threshold 0.6}} opts]
   (let [expr (str "(pg-error-thrashing? "
                   (long syntax-streak) " " (long syntax-streak-threshold) " "
                   (long err-n) " " (long outcome-count) " "
                   (long error-window) " " (ratio->ppm error-ratio-threshold) ")")
         res (eval-policy-line! expr opts)]
     (if (:ok? res)
       (= "1" (str/trim (str (:output res))))
       (or (>= (long syntax-streak) (long syntax-streak-threshold))
           (and (>= (long outcome-count) (long error-window))
                (pos? (long outcome-count))
                (>= (/ (double err-n) (double outcome-count))
                    (double error-ratio-threshold))))))))

(defn- inline-verify-passed? [res]
  (or (true? (get-in res [:verify :ok?]))
      (true? (get-in res [:result :verify :ok?]))))

(defn- verification-passed? [req res]
  (and (= :ok (:status res))
       (let [tname (:tool/name req)
             args (:tool/args req)]
         (or (and (contains? edit-tools tname) (inline-verify-passed? res))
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

(defn- format-verdict-message
  [verdict reason {:keys [err-streak err-sig stagnant-ms max-stagnant-ms
                          hot-file hot-count err-n outcome-count syntax-streak
                          stagnant-plan rounds-total round-budget elapsed-ms]}]
  (case [verdict reason]
    [:synthesize :repeated-error-signature]
    (str "Progress guard: the same failure has now happened " err-streak
         " times in a row (" err-sig "). Stop retrying it — change approach "
         "(different tool, read the file, or report the blocker).")

    [:nudge :repeated-error-signature]
    (str "⚠️ Progress guard: the same failure has now happened " err-streak
         " times in a row (" err-sig "). Stop retrying it — change approach: "
         "use a different tool, read the failing file, or report the blocker.")

    [:nudge :stagnant-clock]
    (str "⚠️ Progress guard: " (quot stagnant-ms 60000)
         " minutes with zero verified progress (no passing test, plan advance, new file edit, or delivery). "
         "More of the same tool calls will not rescue this — change approach or close the turn. Reply now with ONE of: "
         "(a) the concrete deliverable you did produce (file, diff, command output, answer); or "
         "(b) the exact blocker, what you tried, and the single next move you need from the user. "
         "This turn is synthesized in "
         (max 1 (quot (- (long max-stagnant-ms) stagnant-ms) 60000))
         " minutes if nothing lands.")

    [:synthesize :stagnant-clock]
    (str "Progress guard: " (quot stagnant-ms 60000)
         " minutes elapsed with zero verified progress (no passing test, plan advance, new file edit, or delivery). Stop and summarize current state and blocker now.")

    [:synthesize :same-file-edit-churn]
    (str "Progress guard: `" hot-file "` was edited " hot-count
         " times without passing verification. Stop editing and summarize what landed and what remains.")

    [:synthesize :error-thrash]
    (str "Progress guard: sustained tool/syntax error thrashing ("
         err-n "/" outcome-count " recent errors, syntax streak " syntax-streak
         "). Stop retrying and summarize what is blocking progress.")

    [:synthesize :stagnant-plan]
    (str "Progress guard: " stagnant-plan
         " tool rounds elapsed without advancing the active plan. Summarize current state and blocker now.")

    [:nudge :same-file-edit-churn]
    (str "⚠️ Progress guard: you have edited `" hot-file "` " hot-count
         " times without a passing test or plan advance. Stop tweaking — run one focused test/lint check or report what is blocking you.")

    [:nudge :error-thrash]
    (str "⚠️ Progress guard: high error rate (" err-n "/" outcome-count
         " recent calls failed, syntax streak " syntax-streak
         "). Stop guessing — read the file/error carefully, simplify your approach, or report the blocker.")

    [:nudge :stagnant-plan]
    (str "⚠️ Progress guard: " stagnant-plan
         " tool rounds elapsed with no plan step completed. Either complete the current step with measured evidence or pause and report what is blocking it.")

    [:synthesize :round-budget]
    (str "Progress guard: " rounds-total " tool rounds used of " round-budget
         " budgeted this turn — the round-budget cliff. Stop exploring and close: deliver what landed, name the blocker.")

    [:nudge :round-budget]
    (str "⚠️ Round-budget cliff: " rounds-total " of " round-budget
         " rounds used. Stop recon now — run one targeted check and land the deliverable.")

    [:nudge :pacing-nudge]
    (str "⏱️ Pacing check (" (quot elapsed-ms 60000)
         " min elapsed): stop exploratory reads or side quests, batch remaining checks into one call, and finish + verify the active deliverable now.")

    nil))

(defn decide-verdict
  "Evaluate the pure progress-guard halt/nudge/ok ladder via warm BloodUnison
  `progress_guard.bu`, falling back to Babashka when unavailable."
  ([signals] (decide-verdict signals {}))
  ([signals opts]
   (let [cfg (merge pg/default-opts (:opts signals))
         expr (str "(pg-decide-verdict "
                   (long (or (:err-streak signals) 0)) " "
                   (if (:has-err-sig? signals) 1 0) " "
                   (long (:repeated-error-nudge cfg)) " "
                   (long (:repeated-error-stop cfg)) " "
                   (long (or (:stagnant-ms signals) 0)) " "
                   (nonneg-long (:stagnant-clock-nudge-ms cfg)) " "
                   (nonneg-long (:max-stagnant-ms cfg)) " "
                   (long (or (:elapsed-ms signals) 0)) " "
                   (nonneg-long (:pacing-nudge-ms cfg)) " "
                   (if (:pacing-nudged? signals) 1 0) " "
                   (long (or (:hot-count signals) 0)) " "
                   (long (:edit-nudge-threshold cfg)) " "
                   (long (:edit-stop-threshold cfg)) " "
                   (long (or (:syntax-streak signals) 0)) " "
                   (long (:syntax-streak-threshold cfg)) " "
                   (long (or (:err-n signals) 0)) " "
                   (long (or (:outcome-count signals) 0)) " "
                   (long (:error-window cfg)) " "
                   (ratio->ppm (:error-ratio-threshold cfg)) " "
                   (if (:plan-active? signals) 1 0) " "
                   (long (or (:stagnant-plan signals) 0)) " "
                   (long (:stagnant-plan-nudge cfg)) " "
                   (long (:stagnant-plan-stop cfg)) " "
                   (long (or (:rounds-total signals) 0)) " "
                   (long (or (:max-tool-rounds cfg) 24)) " "
                   (ratio->ppm (:round-budget-nudge-ratio cfg)) " "
                   (ratio->ppm (:round-budget-stop-ratio cfg)) " "
                   (nudged->mask (:nudged-reasons signals)) ")")
         res (eval-policy-line! expr opts)]
     (when (:ok? res)
       (let [p (json/parse-string (str (:output res)) true)
             rstr (str (:reason p))
             nstr (str (:nudge_add p))]
         {:engine :bloodunison
          :verdict (keyword (str (:verdict p)))
          :escalate? (= 1 (long (:escalate p)))
          :reason (when-not (str/blank? rstr) (keyword rstr))
          :nudge-add (when-not (str/blank? nstr) (keyword nstr))
          :pacing-set? (= 1 (long (:pacing_set p)))
          :thrashing? (= 1 (long (:thrashing p)))
          :stagnant-clock-hit? (= 1 (long (:stagnant_clock_hit p)))
          :stagnant-nudge-due? (= 1 (long (:stagnant_nudge_due p)))
          :pacing-nudge-due? (= 1 (long (:pacing_nudge_due p)))
          :budget-nudge-at (long (:budget_nudge_at p))
          :budget-stop-at (long (:budget_stop_at p))})))))

(defn observe-round
  "Drop-in parity wrapper for `bb-agent.progress-guard/observe-round` that
  executes the halt/nudge/ok verdict ladder in warm BloodUnison
  `progress_guard.bu`, falling back transparently to `bb-agent.progress-guard`."
  ([tracker tool-requests tool-results]
   (observe-round tracker tool-requests tool-results {}))
  ([tracker tool-requests tool-results
    {:keys [plan-active? opts now-ms] :as round-opts}]
   (let [sopts (session-opts round-opts)
         cfg (merge pg/default-opts opts)
         {:keys [error-window max-stagnant-ms max-tool-rounds]} cfg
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
                                 (if (pg/edit-succeeded? res)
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
         [hot-file hot-count] (when (seq file-edits*) (apply max-key val file-edits*))
         err-n (count (filter #(= :err %) outcomes*))
         round-err-sig (first (keep (fn [[req res]]
                                      (when (and (= :error (:status res))
                                                 (nil? (:loop-guard res)))
                                        (pg/error-signature (:tool/name req)
                                                            (or (:error/message res)
                                                                (:error/res res)
                                                                (:error res)))))
                                    pairs))
         [err-sig* err-streak*] (if (nil? round-err-sig)
                                  [nil 0]
                                  (if (= round-err-sig (:err-sig tracker))
                                    [round-err-sig (inc (long (:err-sig-streak tracker 0)))]
                                    [round-err-sig 1]))
         base {:file-edits file-edits*
               :recent-outcomes outcomes*
               :syntax-err-streak syntax-streak*
               :rounds-since-plan-progress stagnant*
               :nudged-reasons (:nudged-reasons tracker)
               :err-sig err-sig*
               :err-sig-streak err-streak*
               :started-at-ms started-at
               :last-progress-ms last-progress*
               :pacing-nudged? (boolean (:pacing-nudged? tracker))
               :rounds-total rounds-total*}
         decision (decide-verdict {:err-streak err-streak*
                                   :has-err-sig? (some? err-sig*)
                                   :stagnant-ms stagnant-ms
                                   :elapsed-ms elapsed-ms
                                   :pacing-nudged? (:pacing-nudged? tracker)
                                   :hot-count (or hot-count 0)
                                   :syntax-streak syntax-streak*
                                   :err-n err-n
                                   :outcome-count (count outcomes*)
                                   :plan-active? (boolean plan-active?)
                                   :stagnant-plan stagnant*
                                   :rounds-total rounds-total*
                                   :nudged-reasons (:nudged-reasons tracker)
                                   :opts opts}
                                  sopts)]
     (if decision
       (let [tracker* (cond-> base
                        (:nudge-add decision) (update :nudged-reasons conj (:nudge-add decision))
                        (:pacing-set? decision) (assoc :pacing-nudged? true))
             msg (format-verdict-message (:verdict decision) (:reason decision)
                                         {:err-streak err-streak*
                                          :err-sig err-sig*
                                          :stagnant-ms stagnant-ms
                                          :max-stagnant-ms max-stagnant-ms
                                          :hot-file hot-file
                                          :hot-count hot-count
                                          :err-n err-n
                                          :outcome-count (count outcomes*)
                                          :syntax-streak syntax-streak*
                                          :stagnant-plan stagnant*
                                          :rounds-total rounds-total*
                                          :round-budget round-budget
                                          :elapsed-ms elapsed-ms})]
         {:engine :bloodunison
          :tracker tracker*
          :verdict (:verdict decision)
          :escalate? (:escalate? decision)
          :reason (:reason decision)
          :message msg})
       (assoc (pg/observe-round tracker tool-requests tool-results
                                {:plan-active? plan-active? :opts opts :now-ms now})
              :engine :babashka-fallback)))))

;; ---------------------------------------------------------------------------
;; Compression Budget policies (with graceful Babashka fallback)
;; ---------------------------------------------------------------------------

(defn model-context-tokens
  "Approximate context window in tokens for `model` via warm BloodUnison
  `compression_budget.bu`, falling back to `bb-agent.compression-budget`."
  ([model] (model-context-tokens model {}))
  ([model opts]
   (let [res (eval-policy-line! (str "(comp-model-context-tokens " (bu-str model) ")") opts)]
     (if (:ok? res)
       (Long/parseLong (str/trim (str (:output res))))
       (comp/model-context-tokens model)))))

(defn bounded-output-tokens
  "Cap `requested-max-tokens` at 20% of `model`'s context window (floored at 256)
  via warm BloodUnison `compression_budget.bu`, with Babashka fallback."
  ([model requested-max-tokens] (bounded-output-tokens model requested-max-tokens {}))
  ([model requested-max-tokens opts]
   (let [req (long (or requested-max-tokens 4096))
         res (eval-policy-line! (str "(comp-bounded-output-tokens " (bu-str model) " " req ")") opts)]
     (if (:ok? res)
       (Long/parseLong (str/trim (str (:output res))))
       (comp/bounded-output-tokens model requested-max-tokens)))))

(defn calibrate-token-report
  "Sanity-check a provider's reported token count against a local estimate via
  warm BloodUnison `compression_budget.bu`, with Babashka fallback."
  ([reported estimated] (calibrate-token-report reported estimated {}))
  ([reported estimated opts]
   (let [has-rep (if (number? reported) 1 0)
         rep (if (number? reported) (long reported) 0)
         est (long (or estimated 0))
         res (eval-policy-line! (str "(comp-calibrate-token-report " rep " " has-rep " " est ")") opts)]
     (if (:ok? res)
       (Long/parseLong (str/trim (str (:output res))))
       (comp/calibrate-token-report reported estimated)))))

(defn history-budget-chars
  "Character budget for replayed session history via warm BloodUnison
  `compression_budget.bu`, with Babashka fallback."
  ([cfg overhead-chars] (history-budget-chars cfg overhead-chars {}))
  ([cfg overhead-chars opts]
   (let [explicit (:history-budget-chars cfg)
         has-exp (if (some? explicit) 1 0)
         exp-val (if (some? explicit) (long explicit) 0)
         ov (long (or overhead-chars 0))
         res (eval-policy-line!
              (str "(comp-history-budget-chars " (bu-str (:model cfg)) " " exp-val " " has-exp " " ov ")")
              opts)]
     (if (:ok? res)
       (Long/parseLong (str/trim (str (:output res))))
       (comp/history-budget-chars cfg overhead-chars)))))

(defn estimate-tokens
  "Unified token estimate (`ceil(chars / 4)`) via warm BloodUnison
  `compression_budget.bu`. Accepts a message sequence or integer char count."
  ([messages-or-chars] (estimate-tokens messages-or-chars {}))
  ([messages-or-chars opts]
   (let [total-chars (if (number? messages-or-chars)
                       (long messages-or-chars)
                       (long (comp/count-chars messages-or-chars)))
         res (eval-policy-line! (str "(comp-estimate-tokens " total-chars ")") opts)]
     (if (:ok? res)
       (Long/parseLong (str/trim (str (:output res))))
       (if (number? messages-or-chars)
         (long (Math/ceil (/ (double (max 0 total-chars)) comp/chars-per-token)))
         (comp/estimate-tokens messages-or-chars))))))

(defn prune-old-count
  "Number of oldest tool messages to prune given `tool-count` and `keep-recent`
  via warm BloodUnison `compression_budget.bu`, with Babashka fallback."
  ([tool-count keep-recent] (prune-old-count tool-count keep-recent {}))
  ([tool-count keep-recent opts]
   (let [tc (long tool-count)
         kr (long keep-recent)
         res (eval-policy-line! (str "(comp-prune-old-count " tc " " kr ")") opts)]
     (if (:ok? res)
       (Long/parseLong (str/trim (str (:output res))))
       (if (> tc kr) (min tc (- tc kr)) 0)))))

(defn emergency-trim-plan
  "Compute the emergency history trim plan (`:drop-oldest`, `:truncate-content`,
  or `:noop`) via warm BloodUnison `compression_budget.bu`, with Babashka fallback."
  ([non-sys-count content-len] (emergency-trim-plan non-sys-count content-len {}))
  ([non-sys-count content-len opts]
   (let [n (long non-sys-count)
         clen (long content-len)
         res (eval-policy-line! (str "(comp-emergency-trim-plan " n " " clen ")") opts)]
     (if (:ok? res)
       (let [p (json/parse-string (str (:output res)) true)]
         {:engine :bloodunison
          :mode (keyword (str (:mode p)))
          :drop-n (long (:drop_n p))
          :keep-n (long (:keep_n p))
          :head-n (long (:head_n p))
          :tail-n (long (:tail_n p))})
       (cond
         (> n 2)
         {:engine :babashka-fallback :mode :drop-oldest
          :drop-n (max 1 (quot n 2)) :keep-n 0 :head-n 0 :tail-n 0}
         (> clen 8000)
         (let [keep-n (max 2000 (quot clen 2))
               head-n (quot keep-n 2)]
           {:engine :babashka-fallback :mode :truncate-content
            :drop-n 0 :keep-n keep-n :head-n head-n :tail-n (- keep-n head-n)})
         :else
         {:engine :babashka-fallback :mode :noop
          :drop-n 0 :keep-n 0 :head-n 0 :tail-n 0})))))

(defn selective-prune-window
  "Compute cache-safe selective pruning boundaries (`:cutoff`, `:min-idx`,
  `:eligible-span`) via warm BloodUnison `compression_budget.bu`, with fallback."
  ([msg-count window-opts] (selective-prune-window msg-count window-opts {}))
  ([msg-count {:keys [protect-recent cache-prefix-end allow-cache-bust?]
               :or {protect-recent 4 cache-prefix-end 0 allow-cache-bust? false}} opts]
   (let [n (long msg-count)
         pr (long protect-recent)
         cpe (long cache-prefix-end)
         bust (if allow-cache-bust? 1 0)
         res (eval-policy-line!
              (str "(comp-selective-prune-window " n " " pr " " cpe " " bust ")")
              opts)]
     (if (:ok? res)
       (let [p (json/parse-string (str (:output res)) true)]
         {:engine :bloodunison
          :cutoff (long (:cutoff p))
          :min-idx (long (:min_idx p))
          :eligible-span (long (:eligible_span p))})
       (let [cutoff (max 0 (- n (max 0 pr)))
             min-idx (if allow-cache-bust? 0 (max 0 cpe))]
         {:engine :babashka-fallback
          :cutoff cutoff
          :min-idx min-idx
          :eligible-span (max 0 (- cutoff min-idx))})))))

(defn evaluate-compression-budget
  "Single-round-trip composite compression budget evaluation via warm
  BloodUnison `compression_budget.bu`, with Babashka fallback."
  ([input] (evaluate-compression-budget input {}))
  ([{:keys [model requested-max-tokens history-budget-chars overhead-chars
            total-chars messages reported-tokens]
     :or {requested-max-tokens 4096 overhead-chars 0}} opts]
   (let [chars-n (long (or total-chars (if messages (comp/count-chars messages) 0)))
         has-exp (if (some? history-budget-chars) 1 0)
         exp-val (if (some? history-budget-chars) (long history-budget-chars) 0)
         has-rep (if (number? reported-tokens) 1 0)
         rep-val (if (number? reported-tokens) (long reported-tokens) 0)
         req (long (or requested-max-tokens 4096))
         ov (long (or overhead-chars 0))
         res (eval-policy-line!
              (str "(comp-evaluate-budget "
                   (bu-str model) " " req " " exp-val " " has-exp " "
                   ov " " chars-n " " rep-val " " has-rep ")")
              opts)]
     (if (:ok? res)
       (let [p (json/parse-string (str (:output res)) true)]
         {:engine :bloodunison
          :model-context-tokens (long (:model_context_tokens p))
          :bounded-output-tokens (long (:bounded_output_tokens p))
          :history-budget-chars (long (:history_budget_chars p))
          :estimated-tokens (long (:estimated_tokens p))
          :calibrated-tokens (long (:calibrated_tokens p))
          :over-budget? (= 1 (long (:over_budget p)))
          :compaction-trigger? (= 1 (long (:compaction_trigger p)))
          :remaining-chars (long (:remaining_chars p))})
       (let [cfg (cond-> {:model model}
                   (some? history-budget-chars) (assoc :history-budget-chars history-budget-chars))
             ctx-tok (comp/model-context-tokens model)
             out-tok (comp/bounded-output-tokens model req)
             hb (comp/history-budget-chars cfg ov)
             est (long (Math/ceil (/ (double (max 0 chars-n)) comp/chars-per-token)))
             cal (comp/calibrate-token-report reported-tokens est)
             over? (> chars-n hb)]
         {:engine :babashka-fallback
          :model-context-tokens ctx-tok
          :bounded-output-tokens out-tok
          :history-budget-chars hb
          :estimated-tokens est
          :calibrated-tokens cal
          :over-budget? over?
          :compaction-trigger? over?
          :remaining-chars (max 0 (- hb chars-n))})))))
