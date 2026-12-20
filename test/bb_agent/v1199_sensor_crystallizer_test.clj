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
