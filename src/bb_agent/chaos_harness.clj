(ns bb-agent.chaos-harness
  "Deterministic 15-probe fault-injection chaos suite for Theseus (v1.19.0).

   Proves offline/corrupt/concurrent resilience across every critical seam in
   isolated temp directories — zero side effects on live ~/.theseus state."
  (:require [babashka.fs :as fs]
            [bb-agent.aci :as aci]
            [bb-agent.anti-slop :as anti-slop]
            [bb-agent.beads :as beads]
            [bb-agent.config :as config]
            [bb-agent.episodic :as ep]
            [bb-agent.modes :as modes]
            [bb-agent.orchestrator :as orch]
            [bb-agent.outbox :as outbox]
            [bb-agent.pending-turns :as pt]
            [bb-agent.repo-map :as repo-map]
            [bb-agent.session-lane :as lane]
            [bb-agent.telegram-rich :as tr]
            [bb-agent.time-travel :as tt]
            [clojure.string :as str]))

(defn- temp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-chaos-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(defn- run-probe [id f]
  (let [t0 (System/nanoTime)]
    (try
      (let [ok? (boolean (f))]
        {:probe id
         :ok? ok?
         :ms (quot (- (System/nanoTime) t0) 1000000)})
      (catch Throwable t
        {:probe id
         :ok? false
         :error (.getMessage t)
         :ms (quot (- (System/nanoTime) t0) 1000000)}))))

(defn- storage-probes []
  [(run-probe :corrupt-pending-turns
              #(let [h (temp-dir "pt")]
                 (with-redefs [config/home (constantly h)]
                   (fs/create-dirs (fs/path h "state"))
                   (spit (str (fs/path h "state" "pending-turns.edn")) "{corrupt")
                   (and (empty? (pt/recoverable :telegram))
                        (some? (pt/record-start! {:session/id "ok-1" :channel :telegram :prompt "hi"}))))))
   (run-probe :outbox-poison-and-replay
              #(let [h (temp-dir "ob")
                     cfg {:outbox-root (str h "/ob")}]
                 (fs/create-dirs (str h "/ob/dead"))
                 (spit (str h "/ob/poison.edn") "{bad")
                 (spit (str h "/ob/dead/r1.edn")
                       (pr-str {:id "r1" :method "sendMessage" :attempts 5 :params {:chat_id 1 :text "x"}}))
                 (let [d (outbox/drain! cfg (fn [_] :ok))
                       rep (outbox/replay-dead! cfg)]
                   (and (= 1 (:poison d)) (= 1 (:replayed rep))))))
   (run-probe :corrupt-orchestrator-list
              #(let [h (temp-dir "orch")]
                 (with-redefs [config/home (constantly h)]
                   (fs/create-dirs (fs/path h "state" "orchestrator"))
                   (spit (str (fs/path h "state" "orchestrator" "bad.edn")) "[1 2")
                   (vector? (orch/list-runs)))))
   (run-probe :beads-corrupt-and-cycle-guard
              #(let [ws (temp-dir "beads")]
                 (fs/create-dirs (fs/path ws ".beads"))
                 (spit (str (fs/path ws ".beads" "tasks.edn")) "{broken")
                 (let [a (beads/add-bead! ws {:id "a" :title "A"})
                       b (beads/add-bead! ws {:id "b" :title "B" :depends-on ["a"]})]
                   (and (= "a" (:id a))
                        (try (beads/add-dependency! ws (:id a) (:id b)) false
                             (catch Exception _ true))))))
   (run-probe :episodic-corrupt-and-supersede
              #(let [h (temp-dir "ep")]
                 (with-redefs [config/home (constantly h)]
                   (fs/create-dirs (fs/path h "state"))
                   (spit (str (fs/path h "state" "episodic.edn")) ":::bad")
                   (let [m1 (ep/remember! "old val")
                         m2 (ep/supersede! (:id m1) "new val")]
                     (= (:id m2) (:superseded-by (ep/get-memory (:id m1))))))))])

(defn- concurrency-probes []
  [(run-probe :path-traversal-rejections
              #(let [h (temp-dir "trav")
                     ws (str h "/ws")]
                 (fs/create-dirs ws)
                 (and (false? (orch/valid-run-id? "../../etc/passwd"))
                      (false? (beads/valid-worktree-slug? "../evil"))
                      (false? (:ok? (tt/restore-file! "s" ws "step-1" "../../etc/passwd"))))))
   (run-probe :session-lane-fifo-and-parallel
              #(let [lanes (lane/make-lanes {:max-workers 4 :name-prefix "chaos"})
                     order (atom [])
                     f1 (lane/submit! lanes :s1 (fn [] (Thread/sleep 25) (swap! order conj 1) :a))
                     f2 (lane/submit! lanes :s1 (fn [] (swap! order conj 2) :b))
                     par (lane/submit! lanes :s2 (fn [] :fast))]
                 (try
                   (and (= :fast @par) (= :a @f1) (= :b @f2) (= [1 2] @order))
                   (finally (lane/shutdown! lanes)))))
   (run-probe :concurrent-pending-turns-writes
              #(let [h (temp-dir "conc")]
                 (with-redefs [config/home (constantly h)]
                   (let [futs (mapv (fn [i]
                                      (future
                                        (pt/record-start! {:session/id (str "s-" i) :channel :web :prompt "p"})
                                        (pt/record-tool! (str "s-" i) {:tool "read_file" :context "x" :ok? true})))
                                    (range 10))]
                     (doseq [f futs] @f)
                     (= 10 (count (pt/recoverable :web)))))))
   (run-probe :orchestrator-crash-resume-and-cancel
              #(let [h (temp-dir "ocr")]
                 (with-redefs [config/home (constantly h)]
                   (fs/create-dirs (fs/path h "state" "orchestrator"))
                   (spit (str (fs/path h "state" "orchestrator" "c1.edn"))
                         (pr-str {:run-id "c1" :goal "g" :status :running
                                  :phases {:gap-analysis {:status :done}}}))
                   (let [r (orch/resume! "c1" {:run-agent (fn [{:keys [phase]}]
                                                            (when (= :implement phase) (orch/request-stop! "c1"))
                                                            {:ok? true :summary "ok"})
                                               :run-gate (fn [_] {:ok? true :exit 0 :output "ok"})})]
                     (= :canceled (:status r))))))
   (run-probe :time-travel-timeline-isolation
              #(let [h (temp-dir "tt")
                     ws (str h "/ws")]
                 (fs/create-dirs ws)
                 (with-redefs [config/home (constantly h)]
                   (spit (str ws "/k.txt") "v1\n")
                   (let [s1 (tt/record-checkpoint! "chaos-tt" ws "one")]
                     (and (:ok? s1) (= "step-1" (:step-id s1)))))))])

(defn- subsystem-probes []
  [(run-probe :anti-slop-true-positive-and-clean-self
              #(let [sample (str "(" "prn :x)\n")
                     dirty (anti-slop/detect-file-slop "src/x.clj" sample)
                     clean (anti-slop/scan-paths ["src/bb_agent/anti_slop.clj"])]
                 (and (seq dirty) (true? (:ok? clean)))))
   (run-probe :repo-map-fuzz-malformed-inputs
              #(let [d (temp-dir "rm")]
                 (spit (str d "/broken.clj") "(defn ((( broken")
                 (spit (str d "/empty.js") "")
                 (let [idx (repo-map/build-index d {:use-cache? false})]
                   (>= (get-in idx [:stats :files]) 2))))
   (run-probe :aci-giant-payload-bound
              #(let [huge (apply str (repeat 20000 "0123456789abcdef\n"))
                     res (aci/compress-tool-output huge {:max-chars 600})]
                 (and (<= (count (:output res)) 640)
                      (> (:ratio res) 0.95))))
   (run-probe :modes-readonly-tool-fence
              #(and (false? (modes/tool-allowed? :architect "write_file"))
                    (false? (modes/tool-allowed? :review "shell"))
                    (true? (modes/tool-allowed? :code "write_file"))))
   (run-probe :telegram-html-balanced-chunks
              #(let [html (str "<pre>" (str/join "\n" (repeat 90 "(+ 1 2)")) "</pre>")
                     chunks (tr/split-message-html-safe html 320)]
                 (and (> (count chunks) 1)
                      (every? (fn [c] (and (str/includes? c "<pre>") (str/includes? c "</pre>"))) chunks))))])

(defn run-all-probes
  "Execute all 15 fault-injection chaos probes and return summary + per-probe receipts."
  []
  (let [t0 (System/nanoTime)
        results (vec (concat (storage-probes)
                             (concurrency-probes)
                             (subsystem-probes)))
        passed (count (filter :ok? results))
        failed (- (count results) passed)]
    {:passed passed
     :failed failed
     :duration-ms (quot (- (System/nanoTime) t0) 1000000)
     :results results}))

(defn format-chaos-report [{:keys [passed failed duration-ms results]}]
  (str "⚡ Chaos Harness: " passed "/" (+ passed failed) " probes passed (" duration-ms "ms)\n"
       (str/join "\n"
                 (map (fn [{:keys [probe ok? ms error]}]
                        (str (if ok? "✅ " "❌ ") (name probe) " (" ms "ms)"
                             (when error (str " — " error))))
                      results))))

(defn -main [& _]
  (let [res (run-all-probes)]
    (println (format-chaos-report res))
    (when (pos? (:failed res))
      (System/exit 1))))
