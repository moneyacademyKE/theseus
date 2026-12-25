(ns bb-agent.eval-harness
  "Deterministic Trajectory Recorder, Offline Replay & Regression Eval Harness (v1.24.0).

   Captures secret-scrubbed .traj.edn execution traces, replays tool calls
   offline with zero network/LLM dependencies, runs declarative assertion suites
   with pass@1 metrics, and diffs baseline vs candidate runs to block regressions."
  (:require [babashka.fs :as fs]
            [bb-agent.anti-slop :as anti-slop]
            [bb-agent.atomic-io :as aio]
            [bb-agent.eval-promote :as eval-promote]
            [bb-agent.config :as config]
            [bb-agent.policy :as policy]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- sanitize-id [s]
  (let [cleaned (str/replace (str (or s "eval")) #"[^A-Za-z0-9._-]" "-")]
    (if (str/blank? cleaned) "eval" cleaned)))

(defn- scrub-text [v]
  (if (string? v)
    (:redacted (policy/scan-secrets v))
    v))

(defn new-trajectory
  "Create an empty canonical trajectory record."
  ([id] (new-trajectory id {}))
  ([id metadata]
   {:id (sanitize-id id)
    :started-at (str (java.time.Instant/now))
    :status :running
    :metadata (or metadata {})
    :total-tokens 0
    :total-duration-ms 0
    :steps []}))

(defn record-step!
  "Append one secret-scrubbed tool step to `traj`."
  [traj {:keys [tool args output tokens duration-ms error?]}]
  (let [step-idx (inc (count (:steps traj)))
        tok (long (or tokens 0))
        dur (long (or duration-ms 0))
        clean-out (scrub-text (str (or output "")))
        clean-args (if (map? args)
                     (into {} (map (fn [[k v]] [k (scrub-text v)]) args))
                     args)
        entry {:seq step-idx
               :tool (str tool)
               :args clean-args
               :output clean-out
               :tokens tok
               :duration-ms dur
               :error? (boolean error?)}]
    (-> traj
        (update :steps conj entry)
        (update :total-tokens + tok)
        (update :total-duration-ms + dur))))

(defn finalize-trajectory!
  "Mark a trajectory completed with :status (:ok | :failed | :canceled) and summary."
  [traj {:keys [status summary] :or {status :ok}}]
  (assoc traj
         :status status
         :summary (scrub-text summary)
         :finished-at (str (java.time.Instant/now))))

(defn- evals-dir []
  (fs/path (config/home) "state" "evals"))

(defn save-trajectory!
  "Persist `traj` atomically as `.traj.edn` under `~/.theseus/state/evals/trajectories`."
  [traj]
  (let [dir (fs/path (evals-dir) "trajectories")
        path (str (fs/path dir (str (sanitize-id (:id traj)) ".traj.edn")))]
    (fs/create-dirs dir)
    (aio/write-private-file! path (pr-str traj))
    {:ok? true :id (:id traj) :path path}))

(defn load-trajectory
  "Load a saved `.traj.edn` file cleanly."
  [path]
  (edn/read-string (slurp (str path))))

(def default-trajectory-ttl-ms
  "Default 30-day retention window for non-golden trajectory files."
  (* 30 24 3600 1000))

(defn- golden-trajectory? [p]
  (or (str/includes? (str/lower-case (str (fs/file-name p))) "golden")
      (try
        (boolean (get-in (load-trajectory p) [:metadata :golden?]))
        (catch Exception e
          (binding [*out* *err*]
            (println (str "[eval-harness] unreadable trajectory during GC: " (.getMessage e))))
          false))))

(defn prune-trajectories!
  "Expire non-golden `.traj.edn` files older than `:ttl-ms` (default 30d).
   Dry-run by default; pass `{:apply? true}` to delete. Always preserves golden trajectories."
  ([] (prune-trajectories! {}))
  ([{:keys [ttl-ms now-ms apply?]
     :or {ttl-ms default-trajectory-ttl-ms
          now-ms (System/currentTimeMillis)
          apply? false}}]
   (let [dir (fs/path (evals-dir) "trajectories")
         cutoff (- (long now-ms) (long ttl-ms))
         files (if (fs/directory? dir)
                 (filter #(and (fs/regular-file? %)
                               (str/ends-with? (str (fs/file-name %)) ".traj.edn"))
                         (fs/list-dir dir))
                 [])
         expired (->> files
                      (filter (fn [p]
                                (and (< (.toMillis (fs/last-modified-time p)) cutoff)
                                     (not (golden-trajectory? p)))))
                      vec)
         pruned (if apply?
                  (count (keep (fn [p] (when (fs/delete-if-exists p) p)) expired))
                  0)]
     {:expired (count expired)
      :pruned pruned
      :remaining (- (count files) pruned)
      :applied? (boolean apply?)})))

(defn replay-trajectory
  "Deterministically replay `traj` against `handlers` map (tool-name -> (fn [args] output))."
  [traj handlers]
  (let [steps (:steps traj)
        checked (vec
                 (map-indexed
                  (fn [idx {:keys [tool args output]}]
                    (if-let [h (get handlers tool)]
                      (let [actual (str (h args))
                            match? (= (str output) actual)]
                        {:seq (inc idx) :tool tool :matched? match?
                         :expected output :actual actual})
                      {:seq (inc idx) :tool tool :matched? false :error :missing-handler}))
                  steps))
        divs (vec (remove :matched? checked))]
    {:id (:id traj)
     :steps-checked (count checked)
     :matched? (empty? divs)
     :divergences divs}))

(defn- tool-failures [steps {:keys [required-tools forbidden-tools]}]
  (let [used (set (map :tool steps))]
    (into #{} (concat (map #(vector :missing-required %) (remove used required-tools))
                      (map #(vector :used-forbidden %) (filter used forbidden-tools))))))

(defn- effective-scoring
  [{:keys [max-steps max-tokens max-ms required-tools forbidden-tools anti-slop-clean?]}]
  {:max-steps (when max-steps (long max-steps))
   :max-tokens (when max-tokens (long max-tokens))
   :max-ms (when max-ms (long max-ms))
   :required-tools (set required-tools)
   :forbidden-tools (set forbidden-tools)
   :anti-slop-clean? (boolean anti-slop-clean?)})

(defn- evaluate-assertions [traj {:keys [custom-pred] :as assertions}]
  (let [{:keys [max-steps max-tokens max-ms anti-slop-clean?] :as criteria} (effective-scoring assertions)
        steps (:steps traj)
        violations (set (map first (tool-failures steps criteria)))
        total-tok (long (or (:total-tokens traj) (reduce + 0 (map #(long (or (:tokens %) 0)) steps))))
        total-ms (long (or (:total-duration-ms traj) (reduce + 0 (map #(long (or (:duration-ms %) 0)) steps))))
        slop-hits (when anti-slop-clean?
                    (mapcat #(anti-slop/detect-file-slop "src/eval.clj" (str (:output %))) steps))
        failures (cond-> []
                   (and max-steps (> (count steps) max-steps))
                   (conj (str "steps " (count steps) " > max " max-steps))

                   (and max-tokens (> total-tok max-tokens))
                   (conj (str "tokens " total-tok " > max " max-tokens))

                   (and max-ms (> total-ms max-ms))
                   (conj (str "duration-ms " total-ms " > max " max-ms))

                   (violations :missing-required)
                   (conj "missing required tool(s)")

                   (violations :used-forbidden)
                   (conj "used forbidden tool(s)")

                   (seq slop-hits)
                   (conj (str "anti-slop findings: " (count slop-hits)))

                   (and custom-pred (not (custom-pred traj)))
                   (conj "custom-pred failed"))]
    (cond-> {:ok? (empty? failures)
             :steps (count steps)
             :tokens total-tok
             :duration-ms total-ms
             :failures failures}
      (and (not custom-pred)
           (every? string? (:required-tools criteria))
           (every? string? (:forbidden-tools criteria)))
      (assoc :scoring-criteria criteria))))

(defn run-eval-suite
  "Evaluate declarative golden cases against trajectories; computes pass-rate and persists optional run."
  ([suite-id cases] (run-eval-suite suite-id cases {}))
  ([suite-id cases {:keys [save?] :or {save? false}}]
   (let [case-results (mapv (fn [{:keys [id assertions trajectory run-fn]}]
                              (let [traj (or trajectory (when run-fn (run-fn)))
                                    ev (evaluate-assertions traj (or assertions {}))]
                                (assoc ev :id (str id))))
                            cases)
         passed (count (filter :ok? case-results))
         total (count case-results)
         run {:suite-id (sanitize-id suite-id)
              :ts (str (java.time.Instant/now))
              :passed passed
              :total total
              :pass-rate (if (pos? total) (/ (double passed) total) 0.0)
              :total-tokens (reduce + 0 (map :tokens case-results))
              :total-ms (reduce + 0 (map :duration-ms case-results))
              :cases case-results}]
     (when save?
       (let [dir (fs/path (evals-dir) "runs")
             path (str (fs/path dir (str (sanitize-id suite-id) "-" (System/currentTimeMillis) ".edn")))]
         (fs/create-dirs dir)
         (aio/write-private-file! path (pr-str run))))
     run)))

(defn list-eval-runs
  "Return recent saved eval run summaries newest-first."
  []
  (let [dir (fs/path (evals-dir) "runs")]
    (if-not (fs/directory? dir)
      []
      (->> (fs/glob dir "*.edn")
           (sort-by str)
           reverse
           (take 20)
           (mapv (fn [p]
                   (try (edn/read-string (slurp (str p)))
                        (catch Exception e
                          (binding [*out* *err*]
                            (println (str "[eval-harness] unreadable " p ": " (.getMessage e))))
                          nil))))
           (remove nil?)
           vec))))

(defn- scoring-issue [baseline-case candidate-case]
  (let [base (:scoring-criteria baseline-case)
        cand (:scoring-criteria candidate-case)]
    (cond
      (not (and (map? base) (map? cand))) :unverified
      (not= base cand) :changed)))

(defn compare-runs
  "Compare eval runs. A pass-rate delta requires the same cases and verified scoring.
   Token inflation and dropped cases are reported independently of scoring."
  ([baseline candidate] (compare-runs baseline candidate {}))
  ([baseline candidate {:keys [max-token-inflation-pct] :or {max-token-inflation-pct 25.0}}]
   (let [base-by-id (into {} (map (juxt :id identity) (:cases baseline)))
         cand-by-id (into {} (map (juxt :id identity) (:cases candidate)))
         dropped-cases (->> (keys base-by-id)
                            (remove #(contains? cand-by-id %))
                            sort
                            vec)
         added-cases (->> (keys cand-by-id) (remove #(contains? base-by-id %)) sort vec)
         scoring-issues (into {} (for [[cid b] base-by-id
                                        :let [c (get cand-by-id cid)
                                              issue (when c (scoring-issue b c))]
                                        :when issue]
                                    [cid issue]))
         comparable? (and (empty? dropped-cases) (empty? added-cases) (empty? scoring-issues)
                          (= (count base-by-id) (count (:cases baseline)))
                          (= (count cand-by-id) (count (:cases candidate))))
         newly-failing (vec (for [[cid c] cand-by-id
                                  :let [b (get base-by-id cid)]
                                  :when (and (:ok? b) (not (:ok? c))
                                             (not (contains? scoring-issues cid)))]
                              cid))
         inflations (vec (for [[cid c] cand-by-id
                               :let [b (get base-by-id cid)
                                     bt (double (max 1 (or (:tokens b) 0)))
                                     ct (double (or (:tokens c) 0))
                                     pct (* 100.0 (/ (- ct bt) bt))]
                               :when (and b (> pct (double max-token-inflation-pct)))]
                           {:id cid :baseline-tokens (long bt) :candidate-tokens (long ct)
                            :inflation-pct pct}))
         circularity? (boolean (seq dropped-cases))]
     {:comparable? comparable?
      :scoring-issues scoring-issues
      :newly-failing newly-failing
      :dropped-cases dropped-cases
      :added-cases added-cases
      :circularity-risk? circularity?
      :token-inflations inflations
      :pass-rate-delta (when comparable? (- (double (:pass-rate candidate)) (double (:pass-rate baseline))))
      :regression? (boolean (or (seq newly-failing) (seq inflations) circularity?))})))

(defn format-eval-report [{:keys [suite-id passed total pass-rate total-tokens cases]}]
  (str "🧪 **Eval Suite: `" suite-id "`** — " passed "/" total
       " passed (`" (format "%.0f%%" (* 100.0 (double pass-rate))) "`), " total-tokens " tok\n"
       (str/join "\n"
                 (map (fn [{:keys [id ok? steps tokens failures]}]
                        (str (if ok? "✅ " "❌ ") "`" id "` [" steps " steps, " tokens " tok]"
                             (when (seq failures) (str " — " (str/join "; " failures)))))
                      cases))))

(defn- correction-name? [x]
  (and (string? x) (re-matches #"[a-zA-Z][a-zA-Z0-9_-]{0,79}" x)))

(defn- validate-correction! [{:keys [id assertions] :as fixture}]
  (when-not (and (map? fixture)
                 (= #{:id :assertions} (set (keys fixture)))
                 (correction-name? id)
                 (map? assertions)
                 (seq assertions)
                 (every? #{:required-tools :forbidden-tools} (keys assertions))
                 (every? #(and (vector? %) (<= 1 (count %) 100) (every? correction-name? %))
                         (vals assertions))
                 (not-any? (set (:forbidden-tools assertions)) (:required-tools assertions)))
    (throw (ex-info "Expected a correction ID and non-overlapping :required-tools or :forbidden-tools vectors of tool names."
                    {:type :eval/invalid-correction})))
  fixture)

(defn- tool-only-trajectory! [label {:keys [steps] :as trace}]
  (when-not (and (map? trace) (vector? steps) (every? #(correction-name? (:tool %)) steps))
    (throw (ex-info (str "Expected a :steps vector with tool names in the " label " trajectory.")
                    {:type :eval/invalid-correction})))
  {:steps (mapv #(select-keys % [:tool]) steps)})

(defn compare-correction
  "Evaluate an explicitly authored tool-use correction against two selected traces.
   No chat intake, tool re-execution, persistence, or automatic promotion."
  [fixture before after]
  (let [{:keys [id assertions]} (validate-correction! fixture)
        evaluate (fn [label trace]
                   (run-eval-suite "correction" [{:id id :assertions assertions
                                                   :trajectory (tool-only-trajectory! label trace)}]))
        baseline (evaluate "baseline" before)
        candidate (evaluate "candidate" after)]
    {:status (cond
               (zero? (:passed candidate)) :candidate-failed
               (pos? (:passed baseline)) :baseline-passed
               :else :ready-for-review)
     :baseline baseline
     :candidate candidate
     :comparison (compare-runs baseline candidate)}))

(defn- read-correction-input [label path max-bytes]
  (try
    (when-not (and (fs/regular-file? path) (<= (fs/size path) max-bytes))
      (throw (ex-info "Not a regular file within the size limit" {})))
    (with-open [reader (java.io.PushbackReader. (io/reader path))]
      (let [eof (Object.)
            opts {:eof eof}
            value (edn/read opts reader)]
        (when (or (identical? value eof) (not (identical? eof (edn/read opts reader))))
          (throw (ex-info "Expected exactly one EDN value" {})))
        value))
    (catch Exception _
      (throw (ex-info (str "Cannot read the " label ": expected one EDN value in a regular file (at most "
                           max-bytes " bytes).")
                      {:type :eval/invalid-correction})))))

(defn compare-correction-files [fixture before after]
  (compare-correction (read-correction-input "correction fixture" fixture (* 16 1024))
                      (read-correction-input "baseline trajectory" before (* 8 1024 1024))
                      (read-correction-input "candidate trajectory" after (* 8 1024 1024))))

(defn- cohort-filename? [x]
  (and (string? x) (re-matches #"[A-Za-z0-9_-][A-Za-z0-9_.-]{0,139}\.edn" x)))

(defn- valid-signature? [{:keys [required-tools forbidden-tools]} signature]
  (let [allowed (into #{} (concat (map #(vector :missing-required %) required-tools)
                                  (map #(vector :used-forbidden %) forbidden-tools)))]
    (and (vector? signature)
         (<= 1 (count signature) (count allowed))
         (every? vector? signature)
         (every? allowed signature)
         (apply distinct? signature))))

(defn- validate-cohort! [pairs assertions]
  (when-not (and (vector? pairs)
                 (<= 2 (count pairs) 16)
                 (every? (fn [{:keys [id expect-before before after expect-failures] :as row}]
                           (and (map? row)
                                (= #{:id :expect-before :before :after} (set (keys (dissoc row :expect-failures))))
                                (or (not (contains? row :expect-failures))
                                    (and (= :fail expect-before) (valid-signature? assertions expect-failures)))
                                (correction-name? id)
                                (#{:pass :fail} expect-before)
                                (cohort-filename? before)
                                (cohort-filename? after)))
                         pairs)
                 (= #{:pass :fail} (set (map :expect-before pairs)))
                 (apply distinct? (map :id pairs))
                 (apply distinct? (mapcat (juxt :before :after) pairs)))
    (throw (ex-info "Expected 2–16 pairs with unique IDs and sibling EDN filenames, including both :fail and :pass baselines. Optional :expect-failures must list distinct fixture violations on a :fail baseline."
                    {:type :eval/invalid-correction})))
  pairs)

(defn- check-cohort-pair [fixture parent {:keys [id expect-before before after expect-failures]}]
  (let [load-trace (fn [label filename]
                     (let [path (fs/path parent filename)]
                       (when (fs/sym-link? path)
                         (throw (ex-info "Cohort trajectory files cannot be symlinks."
                                         {:type :eval/invalid-correction})))
                       (read-correction-input label (str path) (* 8 1024 1024))))
        before-trace (tool-only-trajectory! "baseline" (load-trace "baseline trajectory" before))
        after-trace (tool-only-trajectory! "candidate" (load-trace "candidate trajectory" after))
        before-failures (tool-failures (:steps before-trace) (:assertions fixture))
        after-failures (tool-failures (:steps after-trace) (:assertions fixture))
        before-verdict (if (empty? before-failures) :pass :fail)]
    (cond-> {:id id :expect-before expect-before
             :before before-verdict
             :after (if (empty? after-failures) :pass :fail)
             :baseline-matched? (and (= expect-before before-verdict)
                                     (or (nil? expect-failures) (= (set expect-failures) before-failures)))}
      expect-failures (assoc :expected-failures (vec (sort expect-failures))
                             :observed-failures (vec (sort before-failures))))))

(defn- correction-cohort [fixture manifest]
  (let [rule (validate-correction! (read-correction-input "correction fixture" fixture (* 16 1024)))
        pairs (validate-cohort! (read-correction-input "cohort manifest" manifest (* 16 1024)) (:assertions rule))
        rows (mapv #(check-cohort-pair rule (fs/parent (fs/absolutize manifest)) %) pairs)
        baseline-matches (count (filter :baseline-matched? rows))
        passed (fn [k] (count (filter #(= :pass (k %)) rows)))
        protections (filter #(= :pass (:expect-before %)) rows)]
    {:status (cond
               (not= baseline-matches (count rows)) :baseline-mismatch
               (not= (passed :after) (count rows)) :candidate-failed
               :else :ready-for-review)
     :rows rows
     :baseline-matches baseline-matches
     :baseline-passed (passed :before)
     :candidate-passed (passed :after)
     :control-count (count protections)}))

(defn- print-correction-cohort! [fixture manifest]
  (let [{:keys [status rows baseline-matches baseline-passed candidate-passed control-count]}
        (correction-cohort fixture manifest)
        total (count rows)]
    (printf "Pairs: %d (%d reproductions, %d controls)%n" total (- total control-count) control-count)
    (printf "Baseline expectations matched: %d/%d; passed before: %d/%d; passed after: %d/%d%n"
            baseline-matches total baseline-passed total candidate-passed total)
    (doseq [{:keys [id expect-before before after expected-failures observed-failures]} rows]
      (printf "%s: expected %s; %s -> %s%n" id (name expect-before) (name before) (name after))
      (when expected-failures
        (printf "  Baseline failure signature: expected %s; observed %s%n"
                (pr-str expected-failures) (pr-str observed-failures))))
    (println "Correction cohort:" (name status))
    status))

(defn- correction-command! [report]
  (try
    (when-not (= :ready-for-review (report)) (System/exit 1))
    (catch clojure.lang.ExceptionInfo e
      (if (= :eval/invalid-correction (:type (ex-data e)))
        (do (binding [*out* *err*] (println (ex-message e)))
            (System/exit 2))
        (throw e)))))

(defn- smoke! []
  (let [smoke [{:id "smoke-clean"
                :assertions {:max-steps 2 :max-tokens 200 :anti-slop-clean? true}
                :trajectory {:id "smoke-clean" :total-tokens 45
                             :steps [{:tool "read_file" :args {} :output "clean" :duration-ms 5}]}}]]
    (println (format-eval-report (run-eval-suite "builtin-smoke" smoke)))))

(def promote-session-turn! eval-promote/promote-session-turn!)

(defn -main [& args]
  (cond
    (empty? args) (smoke!)
    (and (<= 3 (count args) 4) (= "from-session" (first args)))
    (let [[_ sid idx-s out-p] args
          res (promote-session-turn! sid (parse-long idx-s) out-p)]
      (println (pr-str res)))
    (and (= 4 (count args)) (= "correction" (first args)))
    (correction-command!
     (fn []
       (let [{:keys [status baseline candidate]} (apply compare-correction-files (rest args))]
         (println "Baseline:" (format-eval-report baseline))
         (println "Candidate:" (format-eval-report candidate))
         (println "Correction:" (name status))
         status)))
    (and (= 3 (count args)) (= "correction-cohort" (first args)))
    (correction-command! #(apply print-correction-cohort! (rest args)))
    :else (do (binding [*out* *err*]
                (println "Usage: bb eval [correction <fixture.edn> <before.traj.edn> <after.traj.edn> | correction-cohort <fixture.edn> <pairs.edn>]"))
              (System/exit 2))))
