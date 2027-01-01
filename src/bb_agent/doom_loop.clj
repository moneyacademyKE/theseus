(ns bb-agent.doom-loop
  "Failure-signature doom-loop circuit breaker (v1.32.0, ADR 0048).

   Unlike identical-argument detectors (`tool-repeat`), catches an agent running
   varying commands that keep hitting the exact same normalized failure
   signature (`action-receipts/failure-key`):
   - Streak == nudge-at (default 2) -> :nudge (injects strategy-shift prompt)
   - Streak >= trip-at  (default 3) -> :trip  (halts runaway loop cleanly)
   - Any clean :ok tool result resets the streak immediately.

   Two kinds of failure, two fuses (owner directive 2026-12-30). A round that
   MUTATED THE WORLD, or tried to, keeps the 3-round fuse: repeating it corrupts
   state. A round the runtime REJECTED BEFORE EXECUTION (preflight parse, script
   shape, sandbox denial, mode lock) touched nothing and costs only a round, so it
   gets a longer fuse (default 6) and a nudge naming the working call form instead
   of strategy advice. Halting a whole turn on the third malformed `run_workflow`
   threw away verified edits and taught the model nothing."
  (:require [bb-agent.action-receipts :as receipts]
            [bb-agent.blood-turn-guard :as blood-turn-guard]
            [clojure.string :as str]))

(def default-nudge-at 2)
(def default-trip-at 3)
(def default-inert-nudge-at 2)
(def default-inert-trip-at 6)

(def read-only-tools
  "Pure inspection tools whose :ok outcome does not mutate state and therefore
   must NOT reset an active failure streak (prevents fail -> read_file -> fail
   zombie loops from escaping detection; ADR 0060)."
  #{"read_file" "list_files" "grep" "glob" "find_files"
    "search" "search_files" "read_memory" "search_memory"
    "git_status" "git_diff" "git_log" "web_search" "browser_read"})

(def inert-repair
  "Failure class -> the concrete working call form. An inert rejection needs a shape
   fix, not source inspection: nothing ran, so there is no state left to go read."
  {:syntax       "close every bracket in order (an open '[' wants its ']'), keep the script short and multi-line",
   :script-shape "the body belongs in :script and the data in :args, as sibling keys; big strings go in :args and are read back from args",
   :sandbox      "swap the refused call for its Code Mode form: slurp -> t/read-file, spit -> t/write-file, Thread/sleep -> t/shell, shell/bb_eval -> t/shell or bb-cmd",
   :codemode     "the tool is fenced by :tools/mode; emit the working form named verbatim in the denial",
   :edit-shape   "every edit entry needs :path, :old, :new; use (edit-many [{:path p :old a :new b}])",
   :argv         "pass an argv vector, not a hand-quoted command line: (sh-argv [\"bb\" \"lint\"] {:cwd repo})",
   :eval         "the script parsed but threw before any tool ran, so a symbol or arity is wrong; simplify the form and print intermediates instead of resending it"})

(defn new-tracker
  ([] (new-tracker {}))
  ([{:keys [nudge-at trip-at inert-nudge-at inert-trip-at]
     :or {nudge-at default-nudge-at
          trip-at default-trip-at
          inert-nudge-at default-inert-nudge-at
          inert-trip-at default-inert-trip-at}}]
   {:last-key nil
    :streak 0
    :nudge-at (max 1 (long nudge-at))
    :trip-at (max 2 (long trip-at))
    :inert-nudge-at (max 1 (long inert-nudge-at))
    :inert-trip-at (max 2 (long inert-trip-at))}))

(defn- failed-result? [r]
  (or (contains? #{:error :partial} (:status r))
      (and (integer? (:exit/code r)) (not (zero? (:exit/code r))))))

(defn- result-error-text [r]
  (str/trim (str (or (:error/message r) "") " " (or (:stderr r) "") " " (or (:stdout r) ""))))

(defn- result-failure-key [r]
  (let [tname (or (:tool/name r) "tool")
        txt (result-error-text r)]
    (receipts/failure-key (keyword tname) txt)))

(defn inert-rejection?
  "True when the runtime refused a call BEFORE executing anything: no `:exit/code`
   (a real command ran and reported one), and either an explicit `:executed? false`
   or a workflow that fired zero inner tool calls. Structural rather than
   text-matched, so a genuine command failure whose stderr happens to mention a
   delimiter keeps the short world-touching fuse."
  [r]
  (and (not (integer? (:exit/code r)))
       (or (false? (:executed? r))
           (and (integer? (:tool-calls r)) (zero? (long (:tool-calls r)))))))

(defn- inert-class-clj
  "Pure-Clojure coarse shape of an inert rejection. Keying the streak by CLASS
   instead of the exact normalized hash lets differently-worded rejections of the
   same mistake accumulate one streak rather than hiding in fresh signatures.
   This is the reference implementation and the native fallback."
  [r]
  (let [m (str (or (:error/message r) "") " " (or (:stderr r) ""))
        l (str/lower-case m)]
    (cond
      (or (str/includes? l "delimiter")
          (str/includes? l "workflow parse failed")
          (str/includes? l "unexpected token")
          (str/includes? l "unclosed")
          (str/includes? l "eof while reading"))
      :syntax

      (or (str/includes? l "requires a non-empty")
          (str/includes? m ":script"))
      :script-shape

      (or (str/includes? l "sandbox denies")
          (str/includes? l "unsafe path")
          (str/includes? l "forbidden direct call"))
      :sandbox

      (or (str/includes? l "locked in")
          (str/includes? l "mode-fence"))
      :codemode

      (str/includes? m "requires :path")
      :edit-shape

      (or (str/includes? l "argv")
          (str/includes? m "sh-argv"))
      :argv

      (or (str/includes? l "unable to resolve")
          (str/includes? l "no matching method")
          (str/includes? l "cannot call")
          (str/includes? l "could not find namespace")
          (str/includes? l "wrong number of arguments"))
      :eval

      :else :inert)))

(defn- inert-class
  "Classify an inert rejection. Runs the zero-heap native Blood scanner when
   `libblood_turn_guard` is installed and falls back to `inert-class-clj`
   (identical verdicts) when it is not, or when the message carries a non-ASCII
   byte: `str/lower-case` folds Unicode and the ASCII-only scanner cannot promise
   parity there, so the scanner defers rather than guessing."
  [r]
  (let [m (str (or (:error/message r) "") " " (or (:stderr r) ""))
        native (try (blood-turn-guard/inert-class-native m)
                    (catch Throwable _ blood-turn-guard/unavailable))]
    ;; ::unavailable is ITSELF a keyword, so the sentinel has to be excluded
    ;; explicitly or the wired path would hand back a "class" that is not one.
    (if (and (keyword? native) (not= native blood-turn-guard/unavailable))
      native
      (inert-class-clj r))))

(defn- nudge-message [fkey streak]
  (str "[System: Doom-loop warning — " streak " consecutive tool calls hit the same failure signature ("
       fkey "). Stop retrying variations of the same failing command. Read the underlying error, "
       "inspect the relevant source file, change strategy, or revert to a checkpoint before continuing.]"))

(defn- inert-nudge-message [tool-name class streak trip-ceil]
  (str "[System: repeated pre-execution rejection — " streak " consecutive `" tool-name
       "` calls were refused before running, same " (name class)
       " signature. NONE of them executed and nothing on disk changed, so inspecting source will not help. "
       "Change the call form, not the wording: " (get inert-repair class (:eval inert-repair)) ". "
       (- trip-ceil streak) " identical rejections left before this turn halts; if the corrected form "
       "still fails, report the exact blocker instead of retrying.]"))

(defn- trip-message [fkey streak]
  (str "🛑 Doom-loop circuit breaker tripped after " streak
       " consecutive tool failures with the same normalized signature (`" fkey "`). "
       "Halting turn to prevent wasted tokens — inspect the failing tool output above and adjust approach."))

(defn- inert-trip-message [tool-name class streak]
  (str "🛑 Halting turn after " streak " consecutive `" tool-name "` rejections of the same "
       (name class) " call form. None of them ever executed, so nothing needs reverting — this is a "
       "call-form wall, not a broken system. Report the exact blocker with the verbatim error, "
       "and keep any edits already verified this turn."))

(defn observe-results
  "Fold a round's `tool-results` into `tracker`.
   Returns {:verdict :ok|:nudge|:trip :tracker tracker* :failure-key k :nudge str
   :message str :inert? bool}. An inert round nudges on EVERY round at or above its
   nudge ceiling (countdown visible) rather than once, because each malformed retry
   is cheap but otherwise silent; a world-touching round keeps the v1.32 behavior of
   nudging exactly once at nudge-at."
  [tracker tool-results]
  (let [t (or tracker (new-tracker))
        results (or tool-results [])
        failed (filter failed-result? results)
        all-read-only? (and (seq results)
                            (every? #(contains? read-only-tools (str (:tool/name %))) results))]
    (if (empty? failed)
      {:verdict :ok
       :tracker (if all-read-only?
                  t
                  (assoc t :last-key nil :streak 0))}
      (let [r (last failed)
            tool-name (str (or (:tool/name r) "tool"))
            inert? (inert-rejection? r)
            class (when inert? (inert-class r))
            fkey (if inert?
                   (str tool-name ":inert:" (name class))
                   (result-failure-key r))
            nudge-ceil (if inert? (long (:inert-nudge-at t)) (long (:nudge-at t)))
            trip-ceil (if inert? (long (:inert-trip-at t)) (long (:trip-at t)))
            streak (if (= fkey (:last-key t))
                     (inc (long (:streak t)))
                     1)
            t* (assoc t :last-key fkey :streak streak)]
        (cond
          (>= streak trip-ceil)
          {:verdict :trip
           :tracker t*
           :failure-key fkey
           :streak streak
           :inert? inert?
           :message (if inert?
                      (inert-trip-message tool-name class streak)
                      (trip-message fkey streak))}

          (if inert? (>= streak nudge-ceil) (= streak nudge-ceil))
          {:verdict :nudge
           :tracker t*
           :failure-key fkey
           :streak streak
           :inert? inert?
           :nudge (if inert?
                    (inert-nudge-message tool-name class streak trip-ceil)
                    (nudge-message fkey streak))}

          :else
          {:verdict :ok
           :tracker t*
           :failure-key fkey
           :streak streak
           :inert? inert?})))))
