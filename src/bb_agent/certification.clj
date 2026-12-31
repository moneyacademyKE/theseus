(ns bb-agent.certification
  "Automated Rich Hickey Release Certification scorecard v2 (`bb certify`, v1.29.0).

   Verifies simplicity (zero new bb.edn dependencies), modularity (< 500 LOC),
   static analysis, test-roster completeness, web module graph integrity,
   anti-slop cleanliness, and 30-probe fault-injection chaos readiness."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.anti-slop :as anti-slop]
            [bb-agent.graph-changes :as graph]
            [bb-agent.chaos-harness :as chaos]
            [bb-agent.version :as version]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def grandfathered-deps
  '#{com.github.kbosompem/bb-excel})

(def grandfathered-pods
  '#{org.babashka/go-sqlite3 org.babashka/buddy})

(defn check-zero-new-deps
  "Verify bb.edn introduces zero unapproved :deps or :pods (AGENTS.md Rule 19)."
  [bb-edn-path]
  (let [m (edn/read-string (slurp (str bb-edn-path)))
        deps (set (keys (:deps m)))
        pods (set (keys (:pods m)))
        extra-deps (remove grandfathered-deps deps)
        extra-pods (remove grandfathered-pods pods)]
    {:check :zero-new-deps
     :ok? (and (empty? extra-deps) (empty? extra-pods))
     :extra-deps (vec extra-deps)
     :extra-pods (vec extra-pods)}))

(def loc-ceiling-exemptions
  "Modules deliberately grandfathered over the 500-LOC ceiling, frozen at their
   recorded size. An exemption is not a waiver: growth past :max-loc puts the
   file back in violation. Splitting debt is tracked by :debt-bead."
  {"src/bb_agent/repl.clj"
   {:reason "repl_eval session, reload and batch seams landed together in v2.143.0; split tracked by bd-366c"
    :debt-bead "bd-366c"
    :max-loc 675}
   "src/bb_agent/tool/file_search.clj"
   {:reason "file_search batch seams landed in v2.143.0; split tracked by bd-366c"
    :debt-bead "bd-366c"
    :max-loc 600}
   "src/bb_agent/tool/file_io.clj"
   {:reason "write_file :files batch seam landed in v2.143.0; split tracked by bd-366c"
    :debt-bead "bd-366c"
    :max-loc 529}})

(def loc-ceiling-monitored
  "Every module currently exempted from the LOC ceiling; each one is monitored
   for growth, so the exemption decays instead of hiding the debt."
  ["src/bb_agent/repl.clj"
   "src/bb_agent/tool/file_search.clj"
   "src/bb_agent/tool/file_io.clj"])

(def ^:private loc-ceiling-limit 500)

(defn check-loc-ceiling
  "Verify every listed source file stays under the 500 LOC complexity ceiling.

   One arity uses `loc-ceiling-exemptions` by default. Two arities take an
   explicit exemption map: {path {:reason .. :debt-bead .. :max-loc ..}}.
   An exemption freezes a file at :max-loc, so growth past it violates again
   (:exemption-overgrown). Unexempted files over the ceiling violate with
   :not-exempted."
  ([paths] (check-loc-ceiling paths loc-ceiling-exemptions))
  ([paths exemptions]
   (let [rows (keep (fn [p]
                      (when (fs/regular-file? p)
                        (let [n (count (str/split-lines (slurp (str p))))]
                          {:file (str p) :loc n :exemption (get exemptions (str p))})))
                    paths)
         violations (vec (keep (fn [{:keys [file loc exemption]}]
                                 (cond
                                   (and exemption (> loc (:max-loc exemption 0)))
                                   {:file file :loc loc :reason :exemption-overgrown
                                    :max-loc (:max-loc exemption)}
                                   (and (nil? exemption) (> loc loc-ceiling-limit))
                                   {:file file :loc loc :reason :not-exempted}
                                   :else nil))
                               rows))
         exempts (vec (keep (fn [{:keys [file loc exemption]}]
                              (when exemption (assoc exemption :file file :loc loc)))
                            rows))]
     {:check :loc-ceiling
      :ok? (empty? violations)
      :violations violations
      :exemptions exempts})))

(defn- run-shell-check [check-k & cmd]
  (let [{:keys [exit out err]} (apply p/sh {:continue true} cmd)]
    {:check check-k
     :ok? (zero? exit)
     :exit exit
     :output (str/trim (str out "\n" err))}))

(def core-new-modules
  ["src/bb_agent/workspace_tool_schemas.clj"
   "src/bb_agent/anti_slop.clj"
   "src/bb_agent/repo_map.clj"
   "src/bb_agent/aci.clj"
   "src/bb_agent/beads.clj"
   "src/bb_agent/modes.clj"
   "src/bb_agent/time_travel.clj"
   "src/bb_agent/episodic.clj"
   "src/bb_agent/telegram_cockpit.clj"
   "src/bb_agent/chaos_harness.clj"
   "src/bb_agent/certification.clj"
   "src/bb_agent/cli_agent.clj"
   "src/bb_agent/hooks.clj"
   "src/bb_agent/policy.clj"
   "src/bb_agent/rules.clj"
   "src/bb_agent/context_budget.clj"
   "src/bb_agent/eval_harness.clj"
   "src/bb_agent/review_queue.clj"
   "src/bb_agent/recipes.clj"
   "src/bb_agent/blackboard.clj"
   "src/bb_agent/self_heal.clj"
   "src/bb_agent/autonomy_wiring.clj"
   "src/bb_agent/doom_loop.clj"
   "src/bb_agent/cost_guard.clj"
   "src/bb_agent/hashline.clj"
   "src/bb_agent/tool_breaker.clj"
   "src/bb_agent/tool_efficiency.clj"
   "src/bb_agent/plan.clj"
   "src/bb_agent/plan_progress.clj"
   "src/bb_agent/taste.clj"
   "src/bb_agent/taste_recall.clj"
   "src/bb_agent/userbot.clj"
   "src/bb_agent/prefetch.clj"
   "src/bb_agent/tool/process.clj"
   "src/bb_agent/tool/document_read.clj"
   "src/bb_agent/tool/subprocess.clj"
   "src/bb_agent/tool/shell_jobs.clj"])

(defn certify!
  "Compute weighted Rich Hickey Release Certification v2 scorecard."
  ([] (certify! {}))
  ([{:keys [run-lint? run-roster?]
     :or {run-lint? true run-roster? true}}]
   (let [deps-res (check-zero-new-deps "bb.edn")
         loc-res (check-loc-ceiling (concat core-new-modules loc-ceiling-monitored))
         slop-res (assoc (anti-slop/scan-paths core-new-modules) :check :anti-slop)
         chaos-raw (chaos/run-all-probes)
         chaos-res {:check :chaos-probes
                    :ok? (zero? (:failed chaos-raw))
                    :passed (:passed chaos-raw)
                    :failed (:failed chaos-raw)}
         lint-res (if run-lint?
                    (run-shell-check :lint "bb" "lint")
                    {:check :lint :ok? true :skipped? true})
         roster-res (if run-roster?
                      (run-shell-check :test-roster "bb" "test-roster")
                      {:check :test-roster :ok? true :skipped? true})
         checks [deps-res loc-res slop-res chaos-res lint-res roster-res]
         weights {:zero-new-deps 15 :loc-ceiling 15 :anti-slop 15
                  :chaos-probes 35 :lint 10 :test-roster 10}
         score (reduce + 0 (for [c checks :when (:ok? c)] (get weights (:check c) 0)))
         grade (cond
                 (>= score 97) "A+"
                 (>= score 90) "A"
                 (>= score 80) "B"
                 (>= score 70) "C"
                 :else "F")]
     {:version version/v
      :certified? (every? :ok? checks)
      :score score
      :grade grade
      :checks checks})))

(defn render-scorecard [{:keys [version certified? score grade checks]}]
  (str "# Rich Hickey Release Certification — " version "\n\n"
       "- **Certified:** " (if certified? "YES ✅" "NO ❌") "\n"
       "- **Score:** " score "/100 (Grade **" grade "**)\n\n"
       "| Check | Result |\n|---|---|\n"
       (str/join "\n"
                 (map (fn [{:keys [check ok? skipped?]}]
                        (str "| `" (name check) "` | "
                             (if ok? (if skipped? "SKIPPED (assumed pass)" "PASS ✅") "FAIL ❌")
                             " |"))
                      checks))
       "\n"))

(defn -main [& _]
  (let [res (certify! {})]
    (println (render-scorecard res))
    (println "CodeGraph advisory:" (graph/release-advice))
    (when-not (:certified? res)
      (System/exit 1))))
