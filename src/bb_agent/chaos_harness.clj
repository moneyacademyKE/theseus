(ns bb-agent.chaos-harness
  "Deterministic 30-probe fault-injection chaos suite for Theseus (v1.29.0).

   Proves offline/corrupt/concurrent resilience across every critical seam in
   isolated temp directories — zero side effects on live ~/.theseus state."
  (:require [babashka.fs :as fs]
            [bb-agent.aci :as aci]
            [bb-agent.anti-slop :as anti-slop]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.beads :as beads]
            [bb-agent.blackboard :as bb]
            [bb-agent.compression :as compression]
            [bb-agent.config :as config]
            [bb-agent.context-budget :as cb]
            [bb-agent.cost-guard :as cg]
            [bb-agent.doom-loop :as dl]
            [bb-agent.episodic :as ep]
            [bb-agent.eval-harness :as eh]
            [bb-agent.hashline :as hl]
            [bb-agent.hooks :as hooks]
            [bb-agent.modes :as modes]
            [bb-agent.orchestrator :as orch]
            [bb-agent.outbox :as outbox]
            [bb-agent.pending-turns :as pt]
            [bb-agent.policy :as policy]
            [bb-agent.recipes :as recipes]
            [bb-agent.repo-map :as repo-map]
            [bb-agent.review-queue :as rq]
            [bb-agent.rules :as rules]
            [bb-agent.schedule :as sched]
            [bb-agent.security :as sec]
            [bb-agent.self-heal :as heal]
            [bb-agent.session-lane :as lane]
            [bb-agent.telegram-rich :as tr]
            [bb-agent.time-travel :as tt]
            [bb-agent.tool-breaker :as tb]
            [bb-agent.tool-name-heal :as tnh]
            [bb-agent.tool.file :as tfile]
            [bb-agent.tool.process :as tproc]
            [clojure.edn :as edn]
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

(defn- governance-probes []
  [(run-probe :hooks-exit-2-hard-block
              #(let [res (hooks/run-hooks! (hooks/preset-hooks)
                                           {:event :pre-tool-use :tool "shell"
                                            :input {:command "git push origin main --force"}})]
                 (and (false? (:allowed? res)) (= "block-force-push" (:blocked-by res)))))
   (run-probe :hooks-timeout-fail-closed
              #(let [h {:id "t-closed" :event :pre-tool-use :tool "*" :timeout-ms 30
                        :on-error :fail-closed :command ["sh" "-c" "sleep 1"]}
                     res (hooks/run-hooks! [h] {:event :pre-tool-use :tool "read_file"})]
                 (and (false? (:allowed? res)) (= "t-closed" (:blocked-by res)))))
   (run-probe :policy-deny-overrides-allow
              #(let [rules [{:id "a" :decision :allow :tool "write_file" :path-glob "src/**"}
                            {:id "d" :decision :deny :tool "write_file" :path-glob "**/.env*"}]
                     d (policy/evaluate-action rules {:tool "write_file" :path "src/.env"})]
                 (= :deny (:decision d))))
   (run-probe :policy-symlink-jail-escape-blocked
              #(let [ws (temp-dir "pws")
                     out (temp-dir "pout")
                     sec (str out "/x.txt")
                     lnk (str ws "/esc.txt")]
                 (spit sec "secret")
                 (fs/create-sym-link lnk sec)
                 (false? (:confined? (policy/check-workspace-jail ws lnk)))))
   (run-probe :policy-secret-firewall-redacts
              #(let [tok (str "ghp_" (apply str (repeat 24 "z")))
                     res (policy/scan-secrets (str "Authorization: " tok))]
                 (and (true? (:blocked? res)) (not (str/includes? (:redacted res) tok)))))])

(defn- quality-probes []
  [(run-probe :rules-glob-scoping-isolates-stacks
              #(let [ws (temp-dir "rglob")]
                 (fs/create-dirs (fs/path ws ".theseus" "rules"))
                 (spit (str (fs/path ws ".theseus" "rules" "be.mdc"))
                       "---\nglobs: src/**/*.clj\n---\nClojure only.")
                 (empty? (rules/rules-for-files ws ["web/js/app.js"]))))
   (run-probe :rules-direction-forbid-catches-violation
              #(let [ws (temp-dir "rdir")]
                 (fs/create-dirs (fs/path ws ".theseus" "rules"))
                 (spit (str (fs/path ws ".theseus" "rules" "fe.mdc"))
                       "---\nglobs: web/**/*.js\nforbid:\n  - innerHTML\n---\nDOM only.")
                 (false? (:compliant? (rules/check-direction-compliance ws "web/js/a.js" "x.innerHTML = 'y';")))))
   (run-probe :context-budget-cache-buster-detection
              #(let [res (cb/detect-cache-busters {:system "Boot 2026-12-03T16:00:00Z" :rules "static"})]
                 (false? (:cache-safe? res))))
   (run-probe :context-budget-rot-and-pinned-eviction
              #(let [ev (cb/plan-evictions [{:id "pin" :pinned? true :tokens 500}
                                            {:id "old" :role :tool :pinned? false :tokens 900}]
                                           {:target-free-tokens 600})]
                 (and (= ["old"] (:evict-ids ev)) (:target-met? ev))))
   (run-probe :eval-harness-offline-replay-and-regression
              #(let [base (eh/run-eval-suite "b" [{:id "1" :assertions {:max-tokens 100}
                                                   :trajectory {:id "1" :total-tokens 40 :steps []}}])
                     cand (eh/run-eval-suite "c" [{:id "1" :assertions {:max-tokens 100}
                                                   :trajectory {:id "1" :total-tokens 180 :steps []}}])]
                 (true? (:regression? (eh/compare-runs base cand {})))))])

(defn- swarm-heal-probes []
  [(run-probe :review-queue-multi-lens-risk-verdict
              #(let [tok (str "ghp_" (apply str (repeat 24 "k")))
                     pkt (rq/build-review-packet {:title "bad" :diff (str "+++ b/src/x.clj\n+" tok "\n")})]
                 (and (= :request-changes (:verdict pkt)) (>= (:risk-score pkt) 55))))
   (run-probe :recipes-shell-escape-and-cycle-guard
              #(let [p (recipes/plan-recipe {:id "r" :params {:x {:type :string}}
                                             :steps [{:id "s" :kind :shell :command "echo {{x}}"}]}
                                            {:x "a';rm -rf /"})
                     a {:id "a" :steps [{:id "call-b" :kind :recipe :recipe "b"}]}
                     b {:id "b" :steps [{:id "call-a" :kind :recipe :recipe "a"}]}
                     c (recipes/run-recipe! a {} {:registry {"a" a "b" b}})]
                 (and (true? (:ok? p)) (= :recipe-cycle (:error c)))))
   (run-probe :blackboard-cas-conflict-and-ttl-expiry
              #(let [h (temp-dir "bbcas")]
                 (with-redefs [config/home (constantly h)]
                   (let [_ (bb/cas-put! "k" 1 0 "w1")
                         conflict (bb/cas-put! "k" 2 0 "w2")
                         _ (bb/acquire-lease! "f.clj" "dead" {:ttl-ms 10 :now-ms 100})
                         ok (bb/acquire-lease! "f.clj" "live" {:ttl-ms 1000 :now-ms 500})]
                     (and (= :version-conflict (:error conflict)) (true? (:ok? ok)))))))
   (run-probe :blackboard-handoff-drift-and-deadlock
              #(let [h (temp-dir "bbho")
                     ws (temp-dir "bbws")]
                 (spit (str ws "/a.clj") "v1")
                 (with-redefs [config/home (constantly h)]
                   (let [ho (bb/create-handoff! {:from "a" :to "b" :workspace ws :files ["a.clj"]})
                         _ (spit (str ws "/a.clj") "v2")
                         acc (bb/accept-handoff! (:id ho) ws)
                         cyc (bb/detect-wait-cycles [{:waiter "1" :holder "2"} {:waiter "2" :holder "1"}])]
                     (and (= :handoff-drift (:error acc)) (seq cyc))))))
   (run-probe :self-heal-corrupt-edn-quarantine
              #(let [h (temp-dir "sh")]
                 (with-redefs [config/home (constantly h)]
                   (fs/create-dirs (fs/path h "state"))
                   (let [f (str (fs/path h "state" "review-queue.edn"))]
                     (spit f "{bad")
                     (let [rep (heal/heal! {:apply? true})]
                       (and (true? (:applied? rep))
                            (= 1 (count (:quarantined rep)))
                            (= [] (edn/read-string (slurp f)))))))))
   (run-probe :aci-offload-and-exit-repair
              #(let [h (temp-dir "acioff")]
                 (with-redefs [config/home (constantly h)]
                   (let [p (aci/offload-output! "s1" "shell" "raw-middle-payload")
                         hint (aci/diagnose-exit 127 "command not found")]
                     (and (fs/regular-file? p)
                          (= "raw-middle-payload" (slurp p))
                          (string? hint))))))
   (run-probe :doom-loop-failure-signature-trip
              #(let [t0 (dl/new-tracker)
                     r1 (dl/observe-results t0 [{:tool/name "shell" :status :error :error/message "err at /a/1.clj"}])
                     r2 (dl/observe-results (:tracker r1) [{:tool/name "shell" :status :error :error/message "err at /b/2.clj"}])
                     r3 (dl/observe-results (:tracker r2) [{:tool/name "shell" :status :error :error/message "err at /c/3.clj"}])]
                 (and (= :nudge (:verdict r2)) (= :trip (:verdict r3)))))
   (run-probe :cost-guard-budget-halt
              #(let [h (temp-dir "cghalt")]
                 (with-redefs [config/home (constantly h)]
                   (fs/create-dirs (fs/path h "state"))
                   (spit (str (fs/path h "state" "usage.edn"))
                         (pr-str [{:usage/event :turn :session/id "s1" :cost/usd 3.5 :tokens/total 1000
                                   :timestamp (str (java.time.Instant/now))}]))
                   (= :halt (:status (cg/evaluate {:cost-guard/daily-usd 2.0 :session/id "s1"}))))))
   (run-probe :unicode-smuggling-neutralized
              #(let [tag (String. (Character/toChars 0xE0020))
                     res (sec/sanitize-untrusted-text (str "A\u200B" tag "B") {:tool "web_search" :wrap? true})]
                 (and (= 2 (:stripped-count res))
                      (str/includes? (:text res) "<untrusted_tool_output tool=\"web_search\">")
                      (not (str/includes? (:text res) tag)))))
   (run-probe :self-heal-tool-outputs-ttl-gc
              #(let [h (temp-dir "tgc")
                     d (fs/path h "state" "tool-outputs")
                     day-ms (* 24 3600 1000)
                     now (* 30 day-ms)]
                 (fs/create-dirs d)
                 (let [old-f (str (fs/path d "stale.txt"))]
                   (spit old-f "old")
                   (fs/set-last-modified-time old-f (- now (* 10 day-ms)))
                   (with-redefs [config/home (constantly h)]
                     (let [rep (heal/heal! {:apply? true :now-ms now})]
                       (and (= 1 (:pruned-tool-outputs rep))
                            (not (fs/exists? old-f))))))))
   (run-probe :hashline-staleness-rejects-drift
              #(let [orig "a\nb\nc\n"
                     stale (str "2:" (hl/line-hash "x"))
                     res (hl/apply-hashline-edit orig {:start_anchor stale :new_text "z"})]
                 (and (string? (:error res))
                      (str/includes? (:error res) (hl/line-hash "b")))))
   (run-probe :outbox-dead-letter-ttl-prune
              #(let [h (temp-dir "obdlq")
                     day-ms (* 24 3600 1000)
                     now (* 40 day-ms)
                     cfg {:outbox-root (str h "/ob")}
                     d (fs/path h "ob" "dead")]
                 (fs/create-dirs d)
                 (let [old-f (str (fs/path d "old.edn"))]
                   (spit old-f "{:id \"old\"}")
                   (fs/set-last-modified-time old-f (- now (* 20 day-ms)))
                   (let [res (outbox/prune-dead! cfg {:apply? true :now-ms now})]
                     (and (= 1 (:pruned res)) (not (fs/exists? old-f)))))))])

(defn- hardening-probes []
  [(run-probe :write-file-json-edn-syntax-guard
              #(and (false? (:ok? (tfile/syntax-check-content "cfg.json" "{\"a\":1,}")))
                    (true? (:ok? (tfile/syntax-check-content "cfg.json" "{\"a\":1}")))
                    (false? (:ok? (tfile/syntax-check-content "cfg.edn" "{:a [1 2")))
                    (true? (:ok? (tfile/syntax-check-content "cfg.edn" "{:t #inst \"2026-12-04T00:00:00Z\"}")))))
   (run-probe :compaction-preserves-offload-handle
              #(let [p "/tmp/offload-chaos.txt"
                     msgs [{:role :user :content "go"}
                           {:role :tool :tool/results [{:tool/name "shell" :status :error :stdout "boom"
                                                        :aci/offload-path p :aci/exit-hint "Exit 127: missing"}]}
                           {:role :tool :tool/results [{:tool/name "read_file" :status :ok :content "ok"}]}]
                     pruned (compression/prune-old-tool-results msgs 1)
                     crumb (:content (nth pruned 1))]
                 (and (string? crumb)
                      (str/includes? crumb p)
                      (str/includes? crumb "Exit 127"))))
   (run-probe :tool-breaker-open-cooldown-half-open
              #(do (tb/reset!)
                   (try
                     (dotimes [i 3] (tb/record-outcome! "web_search" false {:now-ms (+ 1000 i)}))
                     (let [blk (tb/allow? "web_search" {:now-ms 2000})
                           half (tb/allow? "web_search" {:now-ms 70000})]
                       (tb/record-outcome! "web_search" true {:now-ms 70100})
                       (and (false? (:allowed? blk))
                            (= :open (:state blk))
                            (true? (:allowed? half))
                            (= :half-open (:state half))
                            (= :closed (:state (tb/allow? "web_search" {:now-ms 70200})))))
                     (finally (tb/reset!)))))
   (run-probe :cost-guard-velocity-spike-halt
              #(let [now 1800000000000
                     ts (fn [d] (str (java.time.Instant/ofEpochMilli (+ now d))))
                     evs [{:usage/event :turn :session/id "c" :timestamp (ts -60000) :cost/usd 3.0}]
                     sum (cg/summarize-spend evs {:now-ms now})]
                 (and (= 1 (:velocity-turns sum))
                      (>= (:velocity-usd sum) 3.0))))
   (run-probe :post-tool-output-secret-scrub
              #(let [raw (str "sk-" "live-secret1234567890abcdef123456")
                     res (aw/post-tool-pipeline
                          {:tool/name "shell" :tool/args {:cmd "env"}}
                          {:status :ok :stdout (str "TOKEN=" raw)}
                          {:session/id "c-scrub" :hooks/enabled? false})]
                 (and (pos? (long (or (:security/redacted-secrets res) 0)))
                      (not (str/includes? (:stdout res) raw)))))
   (run-probe :policy-secret-firewall-redacts-multi
              #(let [k1 (str "AKIA" "IOSFODNN7EXAMPLE")
                     k2 (str "ghp_" "1234567890abcdefghijklmnopqrstuvwxyz")
                     scan (policy/scan-secrets (str "a=" k1 " b=" k2))]
                 (and (:blocked? scan)
                      (>= (count (:findings scan)) 2)
                      (not (str/includes? (:redacted scan) k1))
                      (not (str/includes? (:redacted scan) k2)))))
   (run-probe :episodic-jaccard-consolidation
              #(let [h (temp-dir "epjac")
                     now (* 40 86400000)]
                 (with-redefs [config/home (constantly h)]
                   (let [m1 (ep/remember! "Use Babashka for scripting instead of Python" {:tier :working :now-ms (- now 172800000)})
                         m2 (ep/remember! "Use Babashka for scripting instead of Python always" {:tier :working :now-ms (- now 86400000)})
                         res (ep/consolidate! {:now-ms now})]
                     (and (= 1 (:deduplicated res))
                          (= (:id m2) (:superseded-by (ep/get-memory (:id m1)))))))))
   (run-probe :autonomy-episodic-recall-injection
              #(let [h (temp-dir "epinj")]
                 (with-redefs [config/home (constantly h)]
                   (ep/remember! "Always use Babashka for scripting" {:tier :core :pinned? true})
                   (let [prep (aw/enrich-turn-context {:session/id "c-ep" :hooks/enabled? false} "script" [])]
                     (and (string? (:extra-system prep))
                          (str/includes? (:extra-system prep) "Babashka"))))))])

(defn- ops-security-probes []
  [(run-probe :beads-wave-planner-bounded-and-blocked
              #(let [ws (temp-dir "bdwaves")
                     a (beads/add-bead! ws {:title "A" :priority :p1})
                     _ (beads/add-bead! ws {:title "B" :priority :p1})
                     _ (beads/add-bead! ws {:title "C" :priority :p1})
                     _ (beads/add-bead! ws {:title "D" :priority :p2 :depends-on [(:id a)]})
                     g (beads/add-bead! ws {:title "G" :priority :p2 :depends-on ["bd-nope"]})
                     rep (beads/plan-waves-report ws {:max-parallel 2})]
                 (and (every? (fn [w] (<= (count w) 2)) (:waves rep))
                      (= 1 (count (:blocked rep)))
                      (= (:id g) (:id (first (:blocked rep)))))))
   (run-probe :tool-breaker-report-and-operator-reset
              #(do (tb/reset!)
                   (try
                     (dotimes [i 3] (tb/record-outcome! "web_search" false {:now-ms (+ 1000 i)}))
                     (let [rep (tb/format-report)]
                       (tb/reset!)
                       (and (str/includes? rep "web_search")
                            (empty? (tb/snapshot))))
                     (finally (tb/reset!)))))
   (run-probe :eval-trajectory-ttl-gc-preserves-golden
              #(let [h (temp-dir "trajgc")
                     day-ms (* 24 3600 1000)
                     now (* 60 day-ms)]
                 (with-redefs [config/home (constantly h)]
                   (let [old-r (eh/save-trajectory! (eh/new-trajectory "old-t" {}))
                         gold-r (eh/save-trajectory! (eh/new-trajectory "gold-t" {:golden? true}))]
                     (fs/set-last-modified-time (:path old-r) (- now (* 45 day-ms)))
                     (fs/set-last-modified-time (:path gold-r) (- now (* 45 day-ms)))
                     (let [res (eh/prune-trajectories! {:apply? true :now-ms now})]
                       (and (= 1 (:pruned res))
                            (not (fs/exists? (:path old-r)))
                            (fs/exists? (:path gold-r))))))))
   (run-probe :eval-trajectory-scrubs-secrets-on-record
              #(let [raw (str "sk-" "live-secret1234567890abcdef123456")
                     s (first (:steps (eh/record-step! (eh/new-trajectory "sec-t" {}) {:tool "shell" :args {:cmd raw} :output (str "out=" raw)})))]
                 (and (not (str/includes? (str (:output s)) raw)) (not (str/includes? (pr-str (:args s)) raw)))))
   (run-probe :ssrf-guard-blocks-metadata-and-private-ips
              #(and (every? (comp false? :allowed? sec/check-url-ssrf)
                            ["http://169.254.169.254/latest/meta-data/" "http://metadata.google.internal/" "http://10.0.0.1/" "http://192.168.1.1/" "file:///etc/passwd"])
                    (true? (:allowed? (sec/check-url-ssrf "https://example.com")))))
   (run-probe :pre-tool-gate-blocks-ssrf-browser-read
              #(let [g (aw/pre-tool-gate {:tool/name "browser_read" :tool/args {:url "http://169.254.169.254/latest/meta-data/"}} {:session/id "c-ssrf" :hooks/enabled? false})]
                 (and (true? (:blocked? g)) (= :ssrf-guard (:source g)))))
   (run-probe :shell-env-strips-daemon-secrets
              #(let [c (tproc/sanitized-shell-env {"PATH" "/bin" "OPENAI_API_KEY" "x" "TELEGRAM_BOT_TOKEN" "y" "AWS_SECRET_ACCESS_KEY" "z"})]
                 (and (= "/bin" (get c "PATH")) (not (contains? c "OPENAI_API_KEY")) (not (contains? c "TELEGRAM_BOT_TOKEN")) (not (contains? c "AWS_SECRET_ACCESS_KEY")))))
   (run-probe :pre-tool-gate-blocks-ssrf-browser-cli
              #(let [g (aw/pre-tool-gate {:tool/name "browser_cli" :tool/args {:url "http://169.254.169.254/latest/meta-data/"}} {:session/id "c-bcli" :hooks/enabled? false})]
                 (and (true? (:blocked? g)) (= :ssrf-guard (:source g)))))
   (run-probe :schedule-run-log-trim-preserves-cursors
              #(let [evs (into [{:schedule/id "rare" :at "2026-11-01T00:00:00Z"}] (repeat 20 {:schedule/id "freq" :at "2026-12-01T00:00:00Z"}))
                     tr (sched/trim-run-log evs 5)]
                 (and (<= (count tr) 6) (some (fn [e] (= "rare" (:schedule/id e))) tr))))
   (run-probe :tool-json-args-auto-heal
              #(= {:path "a.clj"} (tnh/repair-json-args "```json\n{\"path\": \"a.clj\",}\n```")))])

(defn run-all-probes
  "Execute all fault-injection chaos probes and return summary + per-probe receipts."
  []
  (let [t0 (System/nanoTime)
        results (vec (concat (storage-probes)
                             (concurrency-probes)
                             (subsystem-probes)
                             (governance-probes)
                             (quality-probes)
                             (swarm-heal-probes)
                             (hardening-probes)
                             (ops-security-probes)))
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
