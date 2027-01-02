(ns turns-objective
  "Windowed objective for the turns-per-step hill climb.

   One window = the last N session turns on disk, in turn order. Per window it
   reports rounds-per-turn, the bad-round rate, the waste taxonomy that names
   which seam to fix next, the verified outcome rate over turns that did real
   work, and one scalar fitness so two windows compare at a glance:

     fitness = (work-outcome-rate + 0.01) / (1 + rounds-per-turn)

   Usage:
     bb scripts/turns_objective.bb
     bb scripts/turns_objective.bb --window 300 --sessions DIR
     bb scripts/turns_objective.bb --window 100 --windows 3
     bb scripts/turns_objective.bb --selftest"
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [babashka.cli :as cli]
            [babashka.fs :as fs]))

(def default-sessions "/Users/moe/theseus/state/sessions")

(defn- bad? [res]
  (contains? #{:error :denied} (or (:status res) (:tool/status res))))

(def ^:private evidence-limit 400)

(defn- clip-text [s n]
  (let [s (str/trim (str s))]
    (if (> (count s) n) (str (subs s 0 n) " ...") s)))

(defn- evidence-parts
  "Every scrap of evidence a failed round carries, in the order a reader wants
   it: the tool's own message, then stderr, then output, then the exit code.
   A generic wrapper (`Shell command failed`, `bb_eval exited 1`) names no
   cause; the cause lives in stderr, and a ruler that reads only the message
   files it under :other, where no seam can act on it."
  [res]
  (->> [(:error/message res) (:denial/reason res) (:stderr res) (:output res)
        (when (some? (:exit/code res)) (str "exit code " (:exit/code res)))]
       (map #(clip-text % evidence-limit))
       (remove str/blank?)
       (distinct)))

(defn- result-msg [res]
  (str/join " | " (evidence-parts res)))

(defn- evidence-bearing?
  "Does this failed result still carry evidence of its cause? A live result
   keeps :stderr, :output and an exit code. A COMPACTED turn keeps only
   :tool/name, :status and a 160-char :error/message (session/slim-old-turn),
   so its failures name nothing: a wrapper string left there is not a seam,
   it is the absence of one."
  [res]
  (or (seq (str (:stderr res "")))
      (seq (str (:output res "")))
      (some? (:exit/code res))
      (some? (:exit res))))

(def ^:private lock-re #"(?i)codemode")
(def ^:private delim-re #"(?i)unclosed|mismatched delimiter|unmatched delimiter|expected .* to match|mismatched '|unexpected closing|extra closing|workflow parse failed|invalid clojure syntax")
(def ^:private edit-re #"(?i)requires :path|old_text|old not found|no match|must be a non-empty|anchor")
(def ^:private script-re #"(?i)unable to resolve symbol|cannot call|no matching method|wrong number of args|sandbox denies")

;; bd-ca47: 25 of 40 bad rounds in the last 100-turn window fell into :other, which
;; named no seam and therefore fixed none. Each bucket below is one real message
;; family observed in that window; `selftest` carries a case for every one.
(def ^:private batch-gate-re #"(?i)batch commands in ONE call|single-command shell|shell \{:commands")
(def ^:private truncated-json-re #"(?i)malformed or truncated json|bytes arrived before the cut")
(def ^:private repl-gate-re #"(?i)repl.?gate|repl-driven gate|substantive `?repl_eval|no successful `?repl_eval")
(def ^:private alias-refusal-re #"(?i)not found in `:auto-resolve`|alias `[^`]+` not found")
(def ^:private not-fully-read-re #"(?i)not been read in full|read in full|fully.?read|must read the file first")
(def ^:private repeat-guard-re #"(?i)loop guard|identical repeat|repeating the same|no new information|already (?:run|executed|tried)")
(def ^:private plan-step-re #"(?i)step_id|in_progress step to advance|batch_update entry")
;; bd-e2f9: a delimiter fault is a PARSE fault and belongs to `delim-re`. This bucket
;; carries only scripts that parsed and then blew up on shape, so `Unclosed` /
;; `EOF while reading` are NOT here: they were stealing 28 of 51 rounds in the
;; last-300 window from :delimiter, which is the whole difference between a real
;; ranking and a plausible one.
(def ^:private script-shape-re
  #"(?i)class java\.lang\.(NullPointerException|ClassCastException)|cannot be cast to|requires a non-empty :script|Tool failed: \(\)|rejects long single-line scripts")
(def ^:private shell-failure-re #"(?i)^Shell command failed")
(def ^:private range-re #"(?i)Range \[\d+, \d+\) out of bounds for length \d+")
(def ^:private arity-re #"(?i)ArityException|Wrong number of args")
(def ^:private unresolved-re #"(?i)Unable to resolve symbol")
(def ^:private batch-fail-re #"(?i):batch failed at index")
(def ^:private timeout-re #"(?i)Timed out shell command|REPL eval timed out|Read timed out|request timed out")
(def ^:private stale-read-re #"(?i)modified externally since your last read_file")
(def ^:private noop-re #"(?i)No-op edit")
(def ^:private plan-invalid-re #"(?i)batch_update invalid|No active plan for this session")
(def ^:private let-shape-re #"(?i)let requires an even number of forms")
(def ^:private bitop-re #"(?i)bit operation")
(def ^:private noimpl-re #"(?i)No implementation")
(def ^:private resolve-denied-re #"(?i)resolve is not allowed")
(def ^:private shell-denied-re #"(?i)Denied unsafe shell command|denied by the tool constitution|Shell safety floor blocked")
(def ^:private rate-limit-re #"(?i)HTTP 429|too many requests|rate limit")
(def ^:private eval-error-re #"(?i)bb_eval exited \d+|----- Error")
(def ^:private not-found-re #"(?i)File not found|file does not exist|not found in dialogs|no bead |No top-level form named")
(def ^:private lease-re #"(?i)already claimed under a live lease|is not leased to")
(def ^:private test-failure-re #"(?i)Tests failed: fail=|Tests failed:")
(def ^:private tool-failed-re #"(?i)Tool failed:")
(def ^:private rpc-error-re #"(?i)rpc error|request error")
(def ^:private file-too-large-re #"(?i)File too large")
(def ^:private invalid-request-re #"(?i)Invalid inspect request|Revision requires an active taste rule ID")

(defn waste-class
  "Bucket one failed round into the class a seam can actually act on."
  [tool res]
  (let [m (result-msg res)]
    (cond
      (re-find batch-gate-re m) :batch-gate
      (re-find shell-denied-re m) :shell-denied
      (re-find rate-limit-re m) :rate-limit
      (re-find truncated-json-re m) :truncated-json
      (re-find lock-re m) :codemode-lock
      (re-find repl-gate-re m) :repl-gate
      (re-find alias-refusal-re m) :alias-refusal
      (re-find not-fully-read-re m) :not-fully-read
      (re-find repeat-guard-re m) :repeat-guard
      (re-find plan-step-re m) :plan-step-id
      (re-find script-shape-re m) :script-shape
      (re-find shell-failure-re m) :shell-failure
      (re-find edit-re m) :edit-shape
      (re-find delim-re m) :delimiter
      (and (= "run_workflow" tool) (re-find script-re m)) :script-api
      (re-find range-re m) :subs-range
      (re-find arity-re m) :arity
      (re-find unresolved-re m) :unresolved-symbol
      (re-find batch-fail-re m) :batch-failed
      (re-find timeout-re m) :timeout
      (re-find stale-read-re m) :stale-read
      (re-find noop-re m) :no-op-edit
      (re-find plan-invalid-re m) :plan-invalid
      (re-find let-shape-re m) :let-shape
      (re-find bitop-re m) :bit-op
      (re-find noimpl-re m) :no-impl
      (re-find resolve-denied-re m) :resolve-denied
      (re-find eval-error-re m) :eval-error
      (re-find lease-re m) :lease-conflict
      (re-find test-failure-re m) :test-failure
      (re-find rpc-error-re m) :rpc-error
      (re-find file-too-large-re m) :file-too-large
      (re-find invalid-request-re m) :invalid-request
      (re-find tool-failed-re m) :tool-failed
      (re-find not-found-re m) :not-found
      :else :other)))

(defn turn-rounds
  "Rounds for one turn. `:tool/results` is the source of truth: session compaction
   (session/slim-old-turn) drops `:tool/requests` and keeps `:tool/results`, so a
   turn that pairs requests with results counts ZERO rounds and reads as free
   work. Requests are consulted only for the tool NAME, and only when present.

   Each round also carries `:blind?`: true when the turn was compacted AND the
   result kept no stderr/output/exit code. Such a round still counts as a round
   and as a bad round, but it must never vote for a named seam (bd-2074)."
  [t]
  (let [reqs (vec (or (:tool/requests t) []))
        res (vec (or (:tool/results t) []))
        compacted? (boolean (:session/compacted? t))]
    (mapv (fn [i r] {:tool (or (get-in reqs [i :tool/name]) (:tool/name r))
                      :res r
                      :bad? (bad? r)
                      :blind? (and compacted? (not (evidence-bearing? r)))})
          (range (count res))
          res)))

(defn turn-outcome [t]
  (let [prov (:turn/provenance t)]
    (cond
      (true? (:turn/ok t)) :verified
      (= :verified (:turn/outcome prov)) :verified
      (= :failed (:turn/outcome prov)) :failed
      (and (string? (:assistant/final t)) (seq (str/trim (:assistant/final t)))) :answered
      :else :unknown)))

(defn- r3 [x] (/ (double (Math/round (* 1000.0 (double x)))) 1000.0))

(defn score
  "Score one window of turns. `work-turns` are the turns that spent at least
   one round; the outcome rate over those is the honest denominator."
  [turns]
  (let [turns (vec turns)
        per (mapv turn-rounds turns)
        counts (mapv count per)
        bad (vec (mapcat (fn [rs] (filterv :bad? rs)) per))
        work (filterv (fn [i] (pos? (nth counts i))) (range (count turns)))
        work-outs (mapv (fn [i] (turn-outcome (nth turns i))) work)
        n (count turns)
        total (reduce + 0 counts)
        rpt (if (pos? n) (/ (double total) n) 0.0)
        wor (if (seq work) (/ (double (count (filter #{:verified} work-outs))) (count work)) 0.0)
        orate (if (pos? n) (/ (double (count (filter #(= :verified (turn-outcome %)) turns))) n) 0.0)]
    {:turns n
     :work-turns (count work)
     :rounds total
     :rounds-per-turn (r3 rpt)
     :rounds-max (if (seq counts) (apply max counts) 0)
     :bad-rounds (count bad)
     :bad-rate (r3 (if (pos? total) (/ (double (count bad)) total) 0.0))
     :outcome-rate (r3 orate)
     :work-outcome-rate (r3 wor)
     ;; bd-2074: a stripped compacted result is REPORTED (:blind-rounds) and
     ;; never ranked. The ranking is what steers which seam gets fixed next,
     ;; so a vote cast on evidence that no longer exists must not count.
     :waste (into (sorted-map)
                  (frequencies (map (fn [x] (waste-class (:tool x) (:res x)))
                                    (remove :blind? bad))))
     :blind-rounds (count (filter :blind? bad))
     :compacted-turns (count (filter :session/compacted? turns))
     :fitness (r3 (/ (+ wor 0.01) (+ 1.0 rpt)))}))

(defn window-reports [turns window-n k]
  (let [turns (vec turns)
        total (count turns)]
    (vec (for [i (range k)
               :let [end (- total (* i window-n))
                     start (max 0 (- end window-n))]
               :when (pos? (- end start))]
           {:window (inc i) :from start :to end
            :score (score (subvec turns start end))}))))

(defn session-turns [dir]
  (let [files (->> (file-seq (fs/file dir))
                   (filter (fn [f] (and (fs/regular-file? f) (= "edn" (fs/extension f)))))
                   (sort-by (fn [f] (str (fs/last-modified-time f)))))]
    (vec (mapcat (fn [f]
                   (try (let [d (edn/read-string (slurp (str f)))]
                          (if (and (vector? d) (every? map? d)) d []))
                        (catch Exception _ [])))
                 files))))

(defn report-line [{:keys [window from to score]}]
  (format (str "window %d  turns[%d..%d]  rounds/turn %.2f  max-rounds %d  "
               "bad-rate %.3f  work-outcome %.3f  fitness %.3f  blind-rounds %d  waste %s")
          window from to (:rounds-per-turn score) (:rounds-max score)
          (:bad-rate score) (:work-outcome-rate score) (:fitness score)
          (:blind-rounds score) (pr-str (:waste score))))

(defn- turn [rounds final ok?]
  {:tool/requests (mapv (fn [_] {:tool/name "run_workflow"}) rounds)
   :tool/results rounds :assistant/final final :turn/ok ok?})

(def ^:private waste-cases
  "One real observed message family per bucket, from the last 100-turn window."
  [["shell" "Refused: batch commands in ONE call via shell {:commands [...]}" :batch-gate]
   ["edit_file" "Malformed or truncated JSON in tool arguments (1 bytes arrived before the cut)" :truncated-json]
   ["shell" "`shell` is locked in `:codemode`" :codemode-lock]
   ["write_file" "Refused: :repl-gate — no substantive repl_eval has run yet in this turn" :repl-gate]
   ["edit_file" "Refused: invalid Clojure syntax: Alias `common` not found in `:auto-resolve` (line 228, col 26)" :alias-refusal]
   ["edit_file" "Refused: file has not been read in full; read_file it first" :not-fully-read]
   ["job_output" "loop guard: identical repeat of a call already answered" :repeat-guard]
   ["plan" "batch_update entry requires integer :step_id (got \"1\")" :plan-step-id]
   ["edit_file" "Refused: :old_text not found in file" :edit-shape]
   ["run_workflow" "Mismatched delimiter ')' at line 3, col 1" :delimiter]
   ["edit_file" "Refused: invalid Clojure syntax after edit: Extra closing ')' at line 98, col 52" :delimiter]
   ["run_workflow" "Unable to resolve symbol: args/e1" :script-api]
   ["run_workflow" "class java.lang.NullPointerException" :script-shape]
   ["run_workflow" "run_workflow requires a non-empty :script" :script-shape]
   ;; bd-e2f9: delimiter faults wearing the :script-shape name, from the corpus
   ["run_workflow" "Unclosed '(' opened at line 4, col 1 (expected ')')" :delimiter]
   ["run_workflow" "Invalid Clojure syntax in :form: EOF while reading, expected ) to match ( at [1,1]" :delimiter]
   ["run_workflow" "Unclosed string opened at line 11, col 19 — the closing \" is missing, so every delimiter after it is swallowed" :delimiter]
   ["shell" "Shell command failed" :shell-failure]
   ["shell" "command not found: frobnicate" :other]
   ["run_workflow" "Range [0, 300) out of bounds for length 0" :subs-range]
   ["repl_eval" "class clojure.lang.ArityException: Wrong number of args (3) passed to: :s" :arity]
   ["repl_eval" "class clojure.lang.ExceptionInfo: Unable to resolve symbol: str" :unresolved-symbol]
   ["repl_eval" "repl_eval :batch failed at index 2: Tests failed: fail=1 error=0" :batch-failed]
   ["shell" "Timed out shell command after 30000ms" :timeout]
   ["edit_file" "Refused: file was modified externally since your last read_file" :stale-read]
   ["edit_file" "No-op edit: new_text is identical to existing content" :no-op-edit]
   ["plan" "batch_update invalid :status nil (expected done, in_progress, skipped, or failed)" :plan-invalid]
   ["run_workflow" "let requires an even number of forms in binding vector" :let-shape]
   ["repl_eval" "class java.lang.IllegalArgumentException: bit operation" :bit-op]
   ["repl_eval" "class java.lang.IllegalArgumentException: No implementation found" :no-impl]
   ["run_workflow" "resolve is not allowed!" :resolve-denied]
   ["repl_eval" "Clojure syntax error: Mismatched ')' at line 3, col 1" :delimiter]
   ["write_file" "Refused: invalid Clojure syntax in /Users/moe/theseus/theseus/test/bb_agent/x.clj" :delimiter]
   ["write_file" "REPL-driven gate: evaluate and verify your expression before editing" :repl-gate]])

(defn- selftest-waste-buckets []
  (doseq [[tool msg want] waste-cases]
    (let [got (waste-class tool {:error/message msg})]
      (assert (= want got) (str "waste-class " tool " => " (pr-str got) " want " (pr-str want) " :: " msg))))
  (assert (= :alias-refusal (waste-class "write_file" {:error/message "Alias `x` not found in `:auto-resolve`"}))
          "the alias refusal must never hide in :other")
  ;; bd-eba7: a generic wrapper (`bb_eval exited 1`, `Shell command failed`)
  ;; names no cause; the cause lives in stderr. A ruler that reads only
  ;; :error/message files these under :other, where no seam can act on them.
  (assert (= :delimiter
             (waste-class "repl_eval" {:error/message "----- Error ------"
                                       :stderr "Message:  Unmatched delimiter: ], expected: ) to match ( at [3 14]"}))
          "a stderr-borne cause must never hide in :other")
  (assert (= :eval-error
             (waste-class "bb_eval" {:error/message "bb_eval exited 1"
                                     :stderr "----- Error ------\nType: java.lang.NumberFormatException\nMessage:  For input string: \".3\""}))
          "a generic exit wrapper is named by its stderr")
  (assert (= :not-found (waste-class "read_file" {:error/message "File not found: /x/y.clj"}))
          "a missing path is a named class, not :other")
  (assert (= :lease-conflict (waste-class "beads" {:error/message "bd-2c17 is already claimed under a live lease"}))
          "a bead lease conflict is a named class, not :other")
  (assert (= :test-failure (waste-class "repl_eval" {:error/message "Tests failed: fail=4 error=0"}))
          "a failing suite is a named class, not :other")
  (assert (= :other (waste-class "shell" {:status :error :denial/reason ""}))
          "an empty message stays :other"))

(defn selftest []
  (let [a (turn [{:status :ok}] "done" true)
        b (turn [{:status :denied :denial/reason "`shell` is locked in `:codemode`"}
                 {:status :ok}] "ok" false)
        c (turn [{:status :ok}
                 {:status :error :error/message "Mismatched delimiter ')' at line 3"}
                 {:status :ok}] "ok" true)
        s (score [a b c])
        reports (window-reports [a b c] 2 2)]
    (assert (= 3 (:turns s)) (str "turns " (:turns s)))
    (assert (= 6 (:rounds s)) (str "rounds " (:rounds s)))
    (assert (= 2.0 (:rounds-per-turn s)) (str "rpt " (:rounds-per-turn s)))
    (assert (= 3 (:rounds-max s)) (str "max " (:rounds-max s)))
    (assert (= 2 (:bad-rounds s)) (str "bad " (:bad-rounds s)))
    (assert (= 3 (:work-turns s)) (str "work " (:work-turns s)))
    (assert (= {:codemode-lock 1 :delimiter 1} (:waste s)) (pr-str (:waste s)))
    (assert (= 0.667 (:work-outcome-rate s)) (str "wor " (:work-outcome-rate s)))
    (assert (= 0.226 (:fitness s)) (str "fitness " (:fitness s)))
    (assert (= 2 (count reports)) (str "windows " (count reports)))
    (assert (= [1 3] ((juxt :from :to) (first reports))) "w1 bounds")
    (assert (= [0 1] ((juxt :from :to) (second reports))) "w2 bounds")
    (assert (str/includes? (report-line (first reports)) "rounds/turn"))
    (selftest-waste-buckets)
    (let [compacted {:session/compacted? true
                     :tool/results [{:tool/name "shell" :status :ok}
                                    {:tool/name "shell" :status :error :error/message "boom"}]}
          rounds (turn-rounds compacted)]
      (assert (= 2 (count rounds)) "a compacted turn still counts its rounds")
      (assert (= "shell" (:tool (first rounds))) "the tool name survives compaction")
      (assert (true? (:bad? (second rounds))) "a compacted error round is still bad")
      (println "COMPACTED OK"))
    ;; bd-2074: a compacted turn's results are stripped of stderr, output and
    ;; exit code, so a bare wrapper left there names NO seam. It is reported
    ;; (:blind-rounds) and never ranked, while a full turn carrying the same
    ;; message PLUS stderr and an exit code still votes.
    (let [stripped {:session/compacted? true
                    :tool/results [{:tool/name "shell" :status :error
                                    :error/message "Shell command failed"}]}
          full {:tool/requests [{:tool/name "shell"}]
                :tool/results [{:tool/name "shell" :status :error
                                :error/message "Shell command failed"
                                :stderr "command not found: frobnicate"
                                :exit/code 127}]}
          ss (score [stripped full])]
      (assert (= 2 (:rounds ss)) "a stripped compacted turn still counts its rounds")
      (assert (= 2 (:bad-rounds ss)) "a stripped compacted round is still bad")
      (assert (= 1 (:blind-rounds ss)) "a stripped compacted result is reported blind")
      (assert (= 1 (:compacted-turns ss)) "the compacted turn is counted")
      (assert (= {} (:waste (score [stripped])))
              "a stripped compacted result must never vote as :shell-failure")
      (assert (= 1 (get (:waste ss) :shell-failure))
              "only the full turn with stderr and an exit code votes as :shell-failure")
      (println "BLIND OK"))
    (println "SELFTEST OK")))

(defn -main [opts]
  (if (:selftest opts)
    (selftest)
    (let [turns (session-turns (or (:sessions opts) default-sessions))
          n (or (:window opts) 300)
          k (or (:windows opts) 1)
          reports (window-reports turns n k)]
      (doseq [r reports] (println (report-line r)))
      (println)
      (println (pr-str (mapv (fn [r] (assoc (:score r) :window (:window r))) reports)))
      (first reports))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main (cli/parse-opts *command-line-args*)))
