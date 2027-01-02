(ns bb-agent.v1199-sensor-crystallizer-test
  "Verification suite for v1.199.0 (ADR 0200):
   1. Live Post-Edit Sensor Loop (`sensor_loop/after-edit!` + `post-tool-pipeline` wiring)
   2. Episodic Recovery Crystallizer (`crystallizer/observe-outcome!`, live error-time
      hint injection, secret redaction, and `sync-knowledge!` Markdown export)"
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.config :as config]
            [bb-agent.crystallizer :as cryst]
            [bb-agent.sensor-loop :as sensor]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-home [f]
  (let [home (str (fs/create-temp-dir {:prefix "theseus-v1199-home-"}))]
    (try
      (cryst/clear-pending!)
      (with-redefs [config/home (constantly home)]
        (f home))
      (finally
        (cryst/clear-pending!)
        (fs/delete-tree home)))))

(deftest post-edit-sensor-catches-syntax-and-kondo-issues-and-discovers-paired-test
  (let [ws (str (fs/create-temp-dir {:prefix "theseus-v1199-ws-"}))]
    (try
      (let [src-file (str (fs/path ws "src" "demo" "calc.clj"))
            test-file (str (fs/path ws "test" "demo" "calc_test.clj"))]
        (fs/create-dirs (fs/parent src-file))
        (fs/create-dirs (fs/parent test-file))
        (spit test-file "(ns demo.calc-test)\n")
        (testing "clean file passes sensor and discovers paired test namespace"
          (spit src-file "(ns demo.calc)\n(defn add [a b] (+ a b))\n")
          (let [rep (sensor/after-edit! src-file {:cwd ws})]
            (is (true? (:ok? rep)) (pr-str rep))
            (is (empty? (:issues rep)))
            (is (= "demo.calc-test" (:paired-test rep)))))
        (testing "broken syntax is caught immediately by parse sensor"
          (spit src-file "(ns demo.calc)\n(defn broken [x (+ x 1))\n")
          (let [rep (sensor/after-edit! src-file {:cwd ws})]
            (is (false? (:ok? rep)))
            (is (seq (:issues rep)))
            (is (str/includes? (:advisory rep) "Post-Edit Sensor caught"))))
        (testing "unresolved symbol is caught by single-file clj-kondo sensor"
          (spit src-file "(ns demo.calc)\n(defn oops [x] (nonexistent-fn x))\n")
          (let [rep (sensor/after-edit! src-file {:cwd ws})]
            (when (sensor/resolve-kondo-bin)
              (is (false? (:ok? rep)) (pr-str rep))
              (is (some #(str/includes? % "nonexistent-fn") (:issues rep)))))))
      (finally
        (fs/delete-tree ws)))))

(deftest post-tool-pipeline-wires-sensor-loop-and-crystallizer-end-to-end
  (with-tmp-home
    (fn [_home]
      (let [ws (str (fs/create-temp-dir {:prefix "theseus-v1199-e2e-"}))
            src-file (str (fs/path ws "src" "demo" "mod.clj"))
            cfg {:cwd ws :session/id "s-v1199" :autonomy/record-in-tests? true :hooks/enabled? false}]
        (try
          (fs/create-dirs (fs/parent src-file))
          (spit src-file "(ns demo.mod)\n(defn bad [x (+ x 1))\n")
          ;; 1. Edit returns :ok but post-edit sensor immediately flags the syntax defect
          (let [edit-res (aw/post-tool-pipeline
                          {:tool/name "write_file" :tool/args {:path src-file :content (slurp src-file)}}
                          {:status :ok :output "wrote file"}
                          cfg)]
            (is (false? (get-in edit-res [:sensor/report :ok?])))
            (is (str/includes? (str (get-in edit-res [:sensor/report :advisory])) "Post-Edit Sensor")))
          ;; 2. Failure -> recovery crystallizes a recipe, and the NEXT matching failure gets the live hint!
          (let [fail-1 (aw/post-tool-pipeline
                        {:tool/name "shell" :tool/args {:cmd "bb nonexistent-task"}}
                        {:status :error :error/message "Task not found: nonexistent-task" :exit/code 1}
                        cfg)
                _recover (aw/post-tool-pipeline
                          {:tool/name "repl_eval" :tool/args {:action "eval" :code "(+ 1 1)"}}
                          {:status :ok :output "2"}
                          cfg)
                fail-2 (aw/post-tool-pipeline
                        {:tool/name "shell" :tool/args {:cmd "bb nonexistent-task"}}
                        {:status :error :error/message "Task not found: nonexistent-task" :exit/code 1}
                        cfg)]
            (is (nil? (:crystallizer/recovery-hint fail-1)) "no hint before first crystallized recovery")
            (is (string? (:crystallizer/recovery-hint fail-2)) "second failure receives verified recovery hint")
            (is (str/includes? (:crystallizer/recovery-hint fail-2) "repl_eval")))
          ;; 3. Second recovery brings wins -> 2 and sync-knowledge! renders Markdown playbook
          (aw/post-tool-pipeline
           {:tool/name "repl_eval" :tool/args {:action "eval" :code "(+ 2 2)"}}
           {:status :ok :output "4"}
           cfg)
          (let [synced (cryst/sync-knowledge!)]
            (is (= 1 (:count synced)))
            (is (str/includes? (slurp (:path synced)) "repl_eval"))
            (is (str/includes? (cryst/format-status) "2 wins")))
          (finally
            (fs/delete-tree ws)))))))

(deftest backfill-from-sessions-mines-successful-turns-with-majority-vote-and-dry-run
  (with-tmp-home
    (fn [home]
      (let [sdir (str (fs/path home "state" "sessions"))]
        (fs/create-dirs sdir)
        ;; Session 1: positional tool/requests + tool/results (no :tool/id),
        ;; one failed/abandoned turn (blank :assistant/final, must be ignored),
        ;; and two successful turns where repl_eval beats read_file by majority vote.
        (spit (str (fs/path sdir "s1.edn"))
              (pr-str
               [{:user/input "abandoned"
                 :assistant/final ""
                 :tool/requests [{:tool/name "shell" :tool/args {:cmd "bb fail"}}
                                 {:tool/name "write_file" :tool/args {:path "ignored.clj"}}]
                 :tool/results [{:tool/name "shell" :status :error :error/message "Task not found: nope"}
                                {:tool/name "write_file" :status :ok}]}
                {:user/input "fix 1"
                 :assistant/final "Done 1."
                 :tool/requests [{:tool/name "shell" :tool/args {:cmd "bb fail"}}
                                 {:tool/name "repl_eval" :tool/args {:action "eval" :target "bb-agent.core"}}]
                 :tool/results [{:tool/name "shell" :status :error :error/message "Task not found: nope"}
                                {:tool/name "repl_eval" :status :ok}]}
                {:user/input "fix 2"
                 :assistant/final "Done 2."
                 :tool/requests [{:tool/name "shell" :tool/args {:cmd "bb fail"}}
                                 {:tool/name "read_file" :tool/args {:path "bb.edn"}}]
                 :tool/results [{:tool/name "shell" :status :error :error/message "Task not found: nope"}
                                {:tool/name "read_file" :status :ok}]}]))
        ;; Session 2: map wrapper {:turns [...]} with another repl_eval win (2 vs 1 majority)
        (spit (str (fs/path sdir "s2.edn"))
              (pr-str
               {:turns [{:user/input "fix 3"
                         :assistant/final "Done 3."
                         :tool/requests [{:tool/name "shell" :tool/args {:cmd "bb fail"}}
                                         {:tool/name "repl_eval" :tool/args {:action "eval" :target "bb-agent.core"}}]
                         :tool/results [{:tool/name "shell" :status :error :error/message "Task not found: nope"}
                                        {:tool/name "repl_eval" :status :ok}]}]}))
        (testing "dry-run reports counts without writing recipes.edn"
          (let [dry (cryst/backfill-from-sessions! {:dry-run? true})]
            (is (true? (:dry-run? dry)))
            (is (= 2 (:files-scanned dry)))
            (is (= 4 (:turns-scanned dry)))
            (is (= 3 (:successful-turns dry)))
            (is (= 3 (:pairs-extracted dry)))
            (is (= 1 (:recipes-stored dry)))
            (is (= 1 (:high-confidence dry)))
            (is (empty? (cryst/load-recipes)))))
        (testing "live backfill persists majority-vote recipe idempotently and syncs knowledge"
          (let [r1 (cryst/backfill-from-sessions!)
                recipes1 (cryst/load-recipes)
                rec (first (vals recipes1))
                _ (cryst/backfill-from-sessions!)
                recipes2 (cryst/load-recipes)
                synced (cryst/sync-knowledge!)]
            (is (false? (:dry-run? r1)))
            (is (= 1 (count recipes1)))
            (is (= "repl_eval" (:recovery-tool rec)))
            (is (= "repl_eval eval bb-agent.core" (:recovery-hint rec)))
            (is (= 3 (:wins rec)))
            (is (= (:wins rec) (:wins (first (vals recipes2)))) "idempotent across re-runs")
            (is (= 1 (:count synced)))
            (is (str/includes? (slurp (:path synced)) "repl_eval eval bb-agent.core"))))
        (testing "retired tools like launch_goal are excluded from extraction and recording"
          (is (empty? (cryst/extract-turn-recoveries
                       {:assistant/final "Done."
                        :tool/requests [{:tool/name "read_file" :tool/args {:path "x"}}
                                        {:tool/name "launch_goal" :tool/args {:spec "y"}}]
                        :tool/results [{:tool/name "read_file" :status :error :error/message "missing"}
                                       {:tool/name "launch_goal" :status :ok}]})))
          (is (nil? (cryst/record-recovery! {:failure/key "read_file:abc" :failed-tool "read_file"
                                             :recovery-tool "launch_goal" :recovery-hint "launch_goal"}))))))))

(deftest hint-efficacy-tracks-shown-helped-auto-suppresses-and-prunes
  (with-tmp-home
    (fn [_home]
      ;; Seed one recipe via a real failure -> recovery
      (cryst/observe-outcome! {:session-id "s-eff" :tool "shell" :args {:cmd "bad"} :ok? false :error "boom-99"})
      (cryst/observe-outcome! {:session-id "s-eff" :tool "repl_eval" :args {:action "eval"} :ok? true})
      ;; 5 consecutive failures where the hint is shown and NEVER followed by recovery
      (dotimes [_ 5]
        (let [r (cryst/observe-outcome! {:session-id "s-eff" :tool "shell" :args {:cmd "bad"} :ok? false :error "boom-99"})]
          (is (string? (:hint r)))))
      ;; 6th failure: hit-rate is 0/5 (< 20%) => hint is auto-suppressed!
      (let [suppressed (cryst/observe-outcome! {:session-id "s-eff" :tool "shell" :args {:cmd "bad"} :ok? false :error "boom-99"})
            rep (cryst/efficacy-report)
            dry (cryst/prune-low-efficacy! {:dry-run? true})
            pruned (cryst/prune-low-efficacy! {})]
        (is (nil? (:hint suppressed)) "ineffective hint auto-suppressed after 5 misses")
        (is (= 5 (:hints-shown rep)))
        (is (= 0 (:hints-helped rep)))
        (is (= 1 (count (:low-efficacy rep))))
        (is (= 1 (:low-efficacy-count dry)))
        (is (= 0 (:pruned-count dry)))
        (is (= 1 (:pruned-count pruned)))
        (is (empty? (cryst/load-recipes)))))))

(deftest hit-rate-verdict-uses-a-wilson-interval-not-a-bare-ratio
  (testing "a 0/5 recipe is unmeasured, not low-efficacy — its 95% upper bound is ~43% > the 20% floor"
    (is (= :no-measurable-effect (cryst/hit-rate-verdict {:hints-shown 5 :hints-helped 0}))))
  (testing "0/40 is measurably below the floor (upper bound ~8.8%)"
    (is (= :hurts (cryst/hit-rate-verdict {:hints-shown 40 :hints-helped 0}))))
  (testing "4/5 is measurably above the floor (lower bound ~37.6%)"
    (is (= :helps (cryst/hit-rate-verdict {:hints-shown 5 :hints-helped 4}))))
  (testing "no shows at all says nothing"
    (is (= :no-measurable-effect (cryst/hit-rate-verdict {:hints-shown 0 :hints-helped 0}))))
  (testing "the report row carries the verdict and the summary stops calling it low-efficacy"
    (with-tmp-home
      (fn [_home]
        (cryst/observe-outcome! {:session-id "s-w" :tool "shell" :args {:cmd "bad"} :ok? false :error "boom-w1"})
        (cryst/observe-outcome! {:session-id "s-w" :tool "repl_eval" :args {:action "eval"} :ok? true})
        (dotimes [_ 5]
          (cryst/observe-outcome! {:session-id "s-w" :tool "shell" :args {:cmd "bad"} :ok? false :error "boom-w1"}))
        (let [row (first (:low-efficacy (cryst/efficacy-report)))
              txt (with-out-str (cryst/-main "efficacy"))]
          (is (= :no-measurable-effect (:verdict row)))
          (is (str/includes? txt "unmeasured")))))))
