(require '[clojure.edn :as edn] '[clojure.java.io :as io] '[clojure.string :as str])

(def ^:private sessions-dir "/Users/moe/theseus/state/sessions")

(defn- read-turns []
  (let [fs (vec (filter #(and (str/ends-with? (str %) ".edn")
                              (not (str/starts-with? (.getName (io/file %)) ".")))
                        (file-seq (io/file sessions-dir))))
        turns (atom [])]
    (doseq [f fs]
      (when-let [d (try (edn/read-string (slurp f))
                        (catch Exception _ ::unreadable))]
        (when (vector? d) (swap! turns into d))))
    {:files (count fs) :turns @turns}))

(defn- pct [n d]
  (format "%.2f" (if (pos? d) (* 100.0 (/ (double n) d)) 0.0)))

(defn- ratio [n d fmt]
  (format fmt (if (pos? d) (/ (double n) d) 0.0)))

(defn- turn-outcome
  "Canonical outcome key from session_ops/extract-turn-provenance. Provenance
   wins whenever it carries :turn/outcome; legacy :turn/ok is only a fallback
   for older turns written before provenance existed."
  [turn]
  (if-let [outcome (get-in turn [:turn/provenance :turn/outcome])]
    outcome
    (cond
      (true? (:turn/ok turn)) :verified
      (false? (:turn/ok turn)) :failed
      :else :unverified)))

(defn- turn-ok? [turn]
  (= :verified (turn-outcome turn)))

(defn- turn-failed? [turn]
  (= :failed (turn-outcome turn)))

(defn- report-row [label xs]
  (let [tr (mapcat :tool/results xs)
        reqs (mapcat :tool/requests xs)
        edits (count (filter #{"edit_file" "write_file" "clj_edit"} (map :tool/name reqs)))
        err (count (filter #(= :error (:status %)) tr))
        deny (count (filter #(= :denied (:status %)) tr))
        ok (count (filter turn-ok? xs))
        halt (count (filter turn-failed? xs))
        ph (count (filter #(true? (:turn/progress-halted? %)) xs))
        n (count xs)]
    {:label label
     :turns n
     :tool_calls (count reqs)
     :edits edits
     :turns_per_edit (ratio n edits "%.3f")
     :tools_per_edit (ratio (count tr) edits "%.2f")
     :turn_ok ok
     :turn_halted halt
     :progress_halted ph
     :outcome_rate_pct (pct ok n)
     :halted_pct (pct halt n)
     :error err
     :denied deny
     :error_denied_pct (pct (+ err deny) (count tr))}))

(defn- report [label xs]
  (let [{:keys [turns tool_calls edits turns_per_edit tools_per_edit
                turn_ok turn_halted progress_halted outcome_rate_pct
                halted_pct error denied error_denied_pct]} (report-row label xs)]
    (println label
             "| turns=" turns
             "| tool_calls=" tool_calls
             "| edits=" edits
             "| turns_per_edit=" turns_per_edit
             "| tools_per_edit=" tools_per_edit
             "| turn_ok=" turn_ok
             "| turn_halted=" turn_halted
             "| progress_halted=" progress_halted
             "| outcome_rate_pct=" outcome_rate_pct
             "| halted_pct=" halted_pct
             "| error=" error "| denied=" denied
             "| error_denied_pct=" error_denied_pct)))

(defn- prefix [s n]
  (subs s 0 (min n (count s))))

(defn- prefix [s n]
  (subs s 0 (min n (count s))))

(defn- defect-class [r]
  (let [m (str (or (:error/message r) "")
               " " (or (:denial/reason r) "")
               " " (or (:error r) ""))]
    (cond
      (:denial/source r) (str "DENY:" (name (:denial/source r)))
      (:timed-out? r) "TIMEOUT"
      (re-find #"(?i)unclosed|unexpected closing|mismatched delimiter|unmatched delimiter|invalid clojure syntax" m) "DELIM/SYNTAX"
      (re-find #"(?i)shell command failed|nonzero|exit code" m) "SHELL-FAIL"
      (re-find #"(?i)requires :path|must be a non-empty|anchor|old_text|batch edit failed|old not found" m) "EDIT-SHAPE/ANCHOR"
      (re-find #"(?i)repl-driven gate" m) "REPL-GATE"
      (re-find #"(?i)loop guard" m) "LOOP-GUARD"
      (re-find #"(?i)batch gate" m) "BATCH-GATE"
      (re-find #"(?i)locked in :codemode" m) "CODEMODE-LOCK"
      :else (str "OTHER:" (:tool/name r) ":" (prefix m 60)))))

(defn- classes [label xs n]
  (let [bad (->> (mapcat :tool/results xs)
                 (filter #(contains? #{:error :denied} (:status %))))]
    (println label "_BAD=" (count bad))
    (doseq [[k v] (take n (sort-by (comp - val) (frequencies (map defect-class bad))))]
      (println "  " v k))
    (println label "_BY_TOOL"
             (pr-str (take 8 (sort-by (comp - val) (frequencies (map :tool/name bad))))))))

(when-not (= "true" (System/getProperty "turn.efficiency.baseline.no-main"))
  (let [{:keys [files turns]} (read-turns)
        fresh (vec (sort-by :turn/started-at-ms (filterv #(some? (:turn/started-at-ms %)) turns)))
        win (vec (take-last 200 fresh))]
    (println "EDN_FILES=" files)
    (report "ALL" turns)
    (report "FRESH" fresh)
    (report "LAST200" win)
    (classes "LAST200" win 15)))
