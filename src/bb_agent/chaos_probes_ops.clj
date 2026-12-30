(ns bb-agent.chaos-probes-ops
  "Ops, security, schedule, tool-heal, and cyclic loop-guard chaos probes
   (extracted from bb-agent.chaos-harness to keep every chaos module well under 500 LOC)."
  (:require [babashka.fs :as fs]
            [bb-agent.action-receipts :as ar]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.beads :as beads]
            [bb-agent.compression :as comp]
            [bb-agent.config :as config]
            [bb-agent.doom-loop :as dl]
            [bb-agent.eval-harness :as eh]
            [bb-agent.mcp-client :as mcp]
            [bb-agent.outbox :as outbox]
            [bb-agent.platform :as platform]
            [bb-agent.provider :as prov]
            [bb-agent.repl :as repl]
            [bb-agent.repl-session :as rsession]
            [bb-agent.retry :as retry]
            [bb-agent.rsi :as rsi]
            [bb-agent.schedule :as sched]
            [bb-agent.security :as sec]
            [bb-agent.self-heal :as heal]
            [bb-agent.shell-lexer :as sl]
            [bb-agent.subagent :as subagent]
            [bb-agent.taste :as taste]
            [bb-agent.telegram-flow :as tflow]
            [bb-agent.tool :as tool]
            [bb-agent.tool.common :as tcommon]
            [bb-agent.tool.path :as tpath]
            [bb-agent.tools :as tools]
            [bb-agent.tool-breaker :as tb]
            [bb-agent.tool-name-heal :as tnh]
            [bb-agent.tool-repeat :as trep]
            [bb-agent.tool.process :as tproc]
            [cheshire.core :as json]
            [clojure.string :as str]))

(defn ops-security-probes
  "Return the ops, security, schedule, and loop-guard chaos probe results."
  [run-probe temp-dir]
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
              #(= {:path "a.clj"} (tnh/repair-json-args "```json\n{\"path\": \"a.clj\",}\n```")))
   (run-probe :doom-loop-survives-read-only-interleaving
              #(let [r1 (dl/observe-results (dl/new-tracker) [{:tool/name "shell" :status :error :error/message "err /tmp/1.clj"}])
                     r-ro (dl/observe-results (:tracker r1) [{:tool/name "read_file" :status :ok :content "x"}])
                     r2 (dl/observe-results (:tracker r-ro) [{:tool/name "shell" :status :error :error/message "err /tmp/2.clj"}])
                     r3 (dl/observe-results (:tracker r2) [{:tool/name "shell" :status :error :error/message "err /tmp/3.clj"}])]
                 (and (= 1 (:streak (:tracker r-ro))) (= :nudge (:verdict r2)) (= :trip (:verdict r3)))))
   (run-probe :tool-repeat-detects-period-2-cycle
              #(let [t (trep/create-tracker)]
                 (dotimes [_ 2]
                   (trep/observe! t "read_file" {:path "a.clj"})
                   (trep/observe! t "shell" {:cmd "bb test"}))
                 (trep/observe! t "read_file" {:path "a.clj"})
                 (let [v6 (trep/observe! t "shell" {:cmd "bb test"})]
                   (and (= :nudge-now (:verdict v6)) (= :cycle-2 (:pattern v6))))))
   (run-probe :infered-headers-and-meta-roundtrip
              #(let [h (prov/infered-request-headers :infered-local {:session/id "s1" :infered/tier "strong"})
                     m (prov/extract-infered-meta {"x-infered-selected-model" "mm/M" "x-infered-provider" "mm"})]
                 (and (= "s1" (get h "x-session-id")) (= "strong" (get h "x-infered-tier"))
                      (= "mm/M" (:selected-model m)) (= "mm" (:provider m)))))
   (run-probe :tool-relative-path-resolves-cwd
              #(let [ws (temp-dir "relcwd")]
                 (spit (str ws "/p.txt") "ok")
                 (= "ok" (:content (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path "p.txt"}}
                                                             {:cwd ws :approval/mode :auto-all})))))
   (run-probe :outbox-terminal-error-fast-dlq-no-head-of-line-block
              #(let [d (temp-dir "obterm")
                     cfg {:outbox-root d :outbox-backoff-ms [5000]}
                     _ (outbox/enqueue! cfg {:method "sendMessage" :params {:chat_id 1} :routing {:chat-id 1}})
                     _ (outbox/enqueue! cfg {:method "sendMessage" :params {:chat_id 2} :routing {:chat-id 2}})
                     res (outbox/drain! cfg (fn [r] (when (= 1 (get-in r [:params :chat_id]))
                                                      (throw (ex-info "terminal" {:kind :terminal})))))]
                 (and (= 1 (:dead res)) (= 1 (:sent res)) (not (:circuit-broken? res)))))
   (run-probe :self-heal-trims-oversized-logs
              #(let [h (temp-dir "shlog")
                     lp (str (fs/path h "state" "schedule-tick.log"))]
                 (fs/create-dirs (fs/path h "state"))
                 (spit lp (apply str (repeat 200 "daemon-cycles=1 daemon-ran=0\n")))
                 (with-redefs [config/home (constantly h)]
                   (let [r (heal/heal! {:apply? true :max-log-bytes 512 :keep-log-bytes 128})]
                     (and (= 1 (:trimmed-logs r)) (<= (fs/size lp) 128))))))
   (run-probe :graceful-max-rounds-synthesizes-answer
              #(let [h (temp-dir "gmr")
                     ws (temp-dir "gmrws")
                     _ (spit (str ws "/a.txt") "x")]
                 (with-redefs [config/home (constantly h)
                               prov/complete (fn [_ req]
                                               (if (empty? (:provider/tools req))
                                                 {:role :assistant :content "synthesized" :tool/requests []}
                                                 {:role :assistant :content "" :tool/requests [{:tool/id "1" :tool/name "read_file" :tool/args {:path "a.txt"}}]}))]
                   (let [t ((requiring-resolve 'bb-agent.core/run-turn!)
                            {:provider :fake :model "m" :session/id "c-gmr" :cwd ws :approval/mode :auto-all
                             :max-rounds 1 :nudge-final-rounds 0 :graceful-max-rounds? true
                             ;; the 65%/90% cliff fires at round 1 of max-rounds 1 and
                             ;; synthesizes on its own terms; push it out of reach so
                             ;; :graceful-max-rounds? is what produces the answer
                             :progress-guard {:round-budget-nudge-ratio 99.0
                                              :round-budget-stop-ratio 99.0}}
                            "go")]
                     (and (= "synthesized" (:assistant/final t)) (true? (:turn/max-rounds-synthesized? t)))))))
   (run-probe :infered-context-window-and-target-masking
              #(let [pruned (comp/prune-old-tool-results
                             [{:role :tool :tool/results [{:tool/name "read_file" :status :ok :path "a.clj" :content "xyz"}]}
                              {:role :tool :tool/results [{:tool/name "read_file" :status :ok :path "b.clj" :content "ok"}]}]
                             1)]
                 (and (= 128000 (comp/model-context-tokens "infered/auto"))
                      (str/includes? (:content (first pruned)) "path=a.clj"))))
   (run-probe :tools-active-definitions-canonical-order
              #(let [ns (mapv (fn [d] (get-in d [:function :name])) (tools/active-definitions nil))]
                 (= (vec (sort ns)) ns)))
   (run-probe :write-file-blocks-external-modification-sha256
              #(let [ws (temp-dir "stalew")
                     f (str ws "/doc.txt")
                     cfg {:session/id (str "c-stale-" (random-uuid)) :cwd ws :approval/mode :auto-all :repl/enforce false}]
                 (spit f "v1\n")
                 (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path "doc.txt"}} cfg)
                 (spit f "v2-ext\n")
                 (let [w (tool/handle-tool-request {:tool/name "write_file" :tool/args {:path "doc.txt" :content "clobber\n"}} cfg)]
                   (and (= :error (:status w)) (true? (:stale-read? w)) (= "v2-ext\n" (slurp f))))))
   (run-probe :write-file-allows-identical-byte-mtime-touch
              #(let [ws (temp-dir "mtw")
                     f (str ws "/doc.txt")
                     cfg {:session/id (str "c-mt-" (random-uuid)) :cwd ws :approval/mode :auto-all :repl/enforce false}]
                 (spit f "v1\n")
                 (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path "doc.txt"}} cfg)
                 (fs/set-last-modified-time f (+ (System/currentTimeMillis) 60000))
                 (= :ok (:status (tool/handle-tool-request {:tool/name "write_file" :tool/args {:path "doc.txt" :content "v2\n"}} cfg)))))
   (run-probe :post-tool-compresses-and-offloads-error-shell-output
              #(let [h (temp-dir "errspill")
                     big (str (str/join "\n" (repeat 200 "PASS ok")) "\nFAIL in (t)\nRan 201 tests containing 201 assertions.\n")]
                 (with-redefs [config/home (constantly h)]
                   (let [out (aw/post-tool-pipeline
                              {:tool/name "shell" :tool/args {:cmd "bb test"}}
                              {:tool/name "shell" :status :error :executed? true :exit/code 1 :stdout big :stderr big}
                              {:session/id "c-errspill" :hooks/enabled? false :aci/threshold 400 :aci/max-chars 500 :autonomy/record-in-tests? true})]
                     (and (true? (:aci/compressed? out))
                          (< (count (:stdout out)) (count big))
                          (< (count (:stderr out)) (count big))
                          (fs/regular-file? (:aci/offload-path out))
                          (fs/regular-file? (:aci/stderr-offload-path out)))))))
   (run-probe :edit-file-blocks-external-modification-sha256
              #(let [ws (temp-dir "staleed")
                     f (str ws "/doc.txt")
                     cfg {:session/id (str "c-staleed-" (random-uuid)) :cwd ws :approval/mode :auto-all :repl/enforce false}]
                 (spit f "a\nb\nc\n")
                 (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path "doc.txt"}} cfg)
                 (spit f "hdr\na\nb\nc\n")
                 (let [e (tool/handle-tool-request {:tool/name "edit_file" :tool/args {:path "doc.txt" :start_line 2 :end_line 2 :new_text "x"}} cfg)]
                   (and (= :error (:status e)) (true? (:stale-read? e)) (= "hdr\na\nb\nc\n" (slurp f))))))
   (run-probe :search-prunes-vendor-dirs-and-clips-minified-lines
              #(let [ws (temp-dir "srchprn")
                     cfg {:cwd ws :approval/mode :auto-all :hooks/enabled? false}
                     nm (fs/path ws "node_modules" "a.js")
                     src (fs/path ws "src" "min.js")]
                 (fs/create-dirs (fs/parent nm))
                 (fs/create-dirs (fs/parent src))
                 (spit (str nm) "NEEDLE_V151\n")
                 (spit (str src) (str (apply str (repeat 2000 "x")) "NEEDLE_V151" (apply str (repeat 2000 "y")) "\n"))
                 (let [r (tool/handle-tool-request {:tool/name "search" :tool/args {:path ws :query "NEEDLE_V151"}} cfg)
                       m (first (:matches r))]
                   (and (= :ok (:status r))
                        (= 1 (count (:matches r)))
                        (true? (:line/truncated? m))
                        (<= (count (:line/text m)) 560)
                        (str/includes? (:line/text m) "NEEDLE_V151")))))
   (run-probe :search-signals-truncated-when-match-cap-exceeded
              #(let [ws (temp-dir "srchcap")
                     f (str (fs/path ws "many.txt"))
                     cfg {:cwd ws :approval/mode :auto-all :hooks/enabled? false}]
                 (spit f (str/join "\n" (map (fn [i] (str "CAP_HIT_" i)) (range 120))))
                 (let [r (tool/handle-tool-request {:tool/name "search" :tool/args {:path f :query "CAP_HIT_"}} cfg)]
                   (and (= :ok (:status r)) (true? (:truncated? r))))))
   (run-probe :shell-closes-stdin-and-sets-noninteractive-env
              #(let [ws (temp-dir "shstdin")
                     env (tproc/sanitized-shell-env {"PAGER" "less" "OPENAI_API_KEY" "sk-x"})
                     r (tool/handle-tool-request
                        {:tool/name "shell" :tool/args {:cmd "cat" :cwd ws :timeout-ms 1000}}
                        {:cwd ws :approval/mode :auto-all :hooks/enabled? false})]
                 (and (= :ok (:status r))
                      (nil? (:timed-out? r))
                      (= "0" (get env "GIT_TERMINAL_PROMPT"))
                      (= "cat" (get env "PAGER"))
                      (= "true" (get env "CI"))
                      (not (contains? env "OPENAI_API_KEY")))))
   (run-probe :core-recovers-from-blank-assistant-reply
              #(let [h (temp-dir "blankr")
                     ws (temp-dir "blankws")
                     calls (atom 0)]
                 (with-redefs [config/home (constantly h)
                               prov/complete (fn [_ _]
                                               (if (= 1 (swap! calls inc))
                                                 {:role :assistant :content "" :tool/requests []}
                                                 {:role :assistant :content "recovered" :tool/requests []}))]
                   (let [t ((requiring-resolve 'bb-agent.core/run-turn!)
                            {:provider :fake :model "m" :session/id "c-blank" :cwd ws :approval/mode :auto-all :max-rounds 4}
                            "go")]
                     (and (= 2 @calls) (= "recovered" (:assistant/final t)))))))
   (run-probe :billing-quota-error-fails-fast-without-retry
              #(let [calls (atom 0)
                     r (retry/with-retries
                         {:max-attempts 3 :sleep (fn [_] nil)}
                         (fn []
                           (swap! calls inc)
                           (throw (ex-info "HTTP 429: insufficient_quota" {:status 429}))))]
                 (and (= :non-retryable (:outcome r))
                      (= :billing (:kind r))
                      (= 1 @calls))))
   (run-probe :tool-heal-maps-camelcase-and-shell-param-aliases
              #(let [e (tcommon/heal-args "edit_file" {:filePath "a.clj" :oldText "x" :newText "y" :startLine "2" :replaceAll "true"})
                     s (tcommon/heal-args "shell" {:command "ls" :workdir "/tmp" :timeout_ms "1200"})]
                 (and (= "a.clj" (:path e)) (= "x" (:old_text e)) (= "y" (:new_text e))
                      (= 2 (:start_line e)) (true? (:replace_all e))
                      (= "ls" (:cmd s)) (= "/tmp" (:cwd s)) (= 1200 (:timeout-ms s)))))
   (run-probe :write-and-edit-block-git-hooks-config-and-hook-tampering
              #(let [ws (temp-dir "githooks")
                     h (fs/path ws ".git" "hooks" "pre-commit")
                     c (fs/path ws ".git" "config")
                     hk (fs/path ws ".theseus" "hooks.edn")
                     cfg {:cwd ws :approval/mode :auto-all :hooks/enabled? false :repl/enforce false}]
                 (fs/create-dirs (fs/parent h))
                 (fs/create-dirs (fs/parent hk))
                 (spit (str h) "#!/bin/sh\n")
                 (spit (str c) "[core]\n")
                 (spit (str hk) "[]\n")
                 (every? (fn [p]
                           (let [w (tool/handle-tool-request {:tool/name "write_file" :tool/args {:path (str p) :content "bad"}} cfg)
                                 e (tool/handle-tool-request {:tool/name "edit_file" :tool/args {:path (str p) :old_text "[" :new_text "x"}} cfg)]
                             (and (= :error (:status w)) (false? (:executed? w))
                                  (= :error (:status e)) (false? (:executed? e)))))
                         [h c hk])))
   (run-probe :subagent-enforces-max-depth-and-read-only-mode
              #(let [h (temp-dir "subdep")
                     seen (atom nil)]
                 (with-redefs [config/home (constantly h)]
                   (let [cfg {:cwd h :subagent/allow-nesting true :subagent/max-depth 2
                              :subagent/runner (fn [c _] (reset! seen c) {:assistant/final "ok" :turn/ok true})}
                         ok (subagent/run-subagent! {:prompt "scan" :read_only true} (assoc cfg :subagent/depth 1))
                         blk (subagent/run-subagent! {:prompt "too deep"} (assoc cfg :subagent/depth 2))]
                     (and (= :ok (:status ok)) (= :plan (:mode @seen)) (true? (:read-only? ok))
                          (= :error (:status blk)) (false? (:executed? blk)))))))
   (run-probe :shell-lexer-blocks-destructive-git-allows-quoted-and-lease
              #(and (every? (fn [c] (let [v (sl/catastrophic-command? c)]
                                      (and (:catastrophic? v) (= :destructive-git (:reason v)))))
                            ["git reset --hard" "git clean -fdx" "git push -f" "git checkout -- ." "git restore ."])
                    (every? (fn [c] (false? (:catastrophic? (sl/catastrophic-command? c))))
                            ["git push --force-with-lease" "echo \"git reset --hard\""])))
   (run-probe :edit-file-preserves-crlf-and-utf8-bom
              #(let [ws (temp-dir "crlfbom")
                     f (str (fs/path ws "win.txt"))
                     cfg {:cwd ws :approval/mode :auto-all :hooks/enabled? false :repl/enforce false}]
                 (spit f "\uFEFFa\r\nb\r\n")
                 (let [r (tool/handle-tool-request {:tool/name "edit_file" :tool/args {:path f :old_text "a\nb" :new_text "a\nb2"}} cfg)]
                   (and (= :ok (:status r)) (= "\uFEFFa\r\nb2\r\n" (slurp f))))))
   (run-probe :read-file-auto-paginates-large-files-without-marking-fully-read
              #(let [ws (temp-dir "readpag")
                     f (str (fs/path ws "big.log"))
                     cfg {:cwd ws :session/id (str "c-pag-" (random-uuid)) :approval/mode :auto-all :hooks/enabled? false :repl/enforce false}]
                 (spit f (str/join "\n" (map (fn [i] (str "row-" i)) (range 2200))))
                 (let [r (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path f}} cfg)
                       w (tool/handle-tool-request {:tool/name "write_file" :tool/args {:path f :content "wipe"}} cfg)]
                   (and (= :ok (:status r)) (true? (:truncated? r)) (= 2000 (:end-line r))
                        (= :error (:status w)) (false? (:executed? w))))))
   (run-probe :security-allows-leading-utf8-bom-blocks-midtext-zero-width
              #(let [ok (sec/scan-injection "\uFEFF(ns bom.ok)\n")
                     bad (sec/scan-injection "hi \uFEFF hidden")]
                 (and (false? (:suspicious? ok))
                      (true? (:suspicious? bad))
                      (boolean (some #{:zero-width-chars} (:signals bad))))))
   (run-probe :mcp-call-tool-bounds-oversized-result-and-carries-progress-token
              #(let [seen (atom nil)
                     q (atom [{:status 200 :headers {"content-type" "application/json"}
                               :body (json/generate-string {:jsonrpc "2.0" :id 1 :result {:protocolVersion "2025-03-26" :capabilities {:tools {}}}})}
                              {:status 202 :body "" :headers {}}
                              {:status 200 :headers {"content-type" "application/json"}
                               :body (json/generate-string {:jsonrpc "2.0" :id 2 :result {:content [{:type "text" :text (apply str (repeat 1500 "Q"))}]}})}])
                     c (mcp/connect {:url "http://127.0.0.1:9210/mcp"
                                     :max-result-chars 200
                                     :transport (fn [_ req]
                                                  (reset! seen (:body req))
                                                  (let [r (first @q)] (swap! q rest) r))})
                     res (mcp/call-tool c "dump" {} {:progress-token "pt-1"})
                     txt (get-in res [:result :content 0 :text])]
                 (and (true? (:ok? res)) (true? (:truncated? res))
                      (< (count txt) 400)
                      (str/includes? txt "[MCP result truncated:")
                      (str/includes? (str @seen) "pt-1"))))
   (run-probe :tool-breaker-guards-browser-cli-in-pre-tool-gate
              #(try
                 (tb/reset!)
                 (dotimes [_ 3] (tb/record-outcome! "browser_cli" false {:now-ms 10000}))
                 (let [g (aw/pre-tool-gate {:tool/name "browser_cli" :tool/args {:url "https://example.com"}}
                                           {:hooks/enabled? false :tool-breaker/now-ms 11000})]
                   (and (tb/guarded-tool? "browser_cli") (true? (:blocked? g)) (= :tool-breaker (:source g))))
                 (finally (tb/reset!))))
   (run-probe :ssrf-blocks-ipv4-mapped-ipv6-decimal-cgnat-and-userinfo
              #(and (every? (comp false? :allowed? sec/check-url-ssrf)
                            ["http://[::ffff:127.0.0.1]/"
                             "http://[::ffff:169.254.169.254]/"
                             "http://2130706433/"
                             "http://0x7f000001/"
                             "http://100.100.100.200/"
                             "http://user:pass@example.com/"
                             "http://localhost./"])
                    (true? (:allowed? (sec/check-url-ssrf "https://example.com/")))))
   (run-probe :symlink-ancestor-and-browser-cli-security-parity
              #(let [tmp (fs/create-temp-dir {:prefix "theseus-chaos-v158-"})]
                 (try
                   (let [gdir (fs/path tmp "repo" ".git")
                         link (fs/path tmp "ws" "lnk")
                         sym? (platform/symlinks-supported?)]
                     (fs/create-dirs gdir)
                     (fs/create-dirs (fs/parent link))
                     (when sym? (fs/create-sym-link link gdir))
                     (let [nested (if sym?
                                    (fs/path link "hooks" "deep" "pre-commit")
                                    (fs/path gdir "hooks" "deep" "pre-commit"))
                           fake-ghp (str "ghp" "_" (apply str (repeat 36 "a")))
                           res (aw/post-tool-pipeline
                                {:tool/name "browser_cli" :tool/args {:url "https://example.com"}}
                                {:status :ok :output (str "ok " fake-ghp)}
                                {:session/id "c-v158" :hooks/enabled? false :tool-breaker/enabled? false})]
                       (and (true? (tpath/protected-write-path? (str nested)))
                            (contains? sec/external-source-tools "browser_cli")
                            (str/includes? (:output res) "<untrusted_tool_output tool=\"browser_cli\">")
                            (pos? (long (or (:security/redacted-secrets res) 0))))))
                   (finally (fs/delete-tree tmp)))))
   (run-probe :shell-timeout-preserves-partial-output-and-exit-124-hint
              #(let [tmp (fs/create-temp-dir {:prefix "theseus-chaos-v159-sh-"})
                     sh (get tproc/handlers "shell")]
                 (try
                   (let [res (sh {:cmd "echo before-hang; sleep 10" :cwd (str tmp) :timeout-ms 250})
                         post (aw/post-tool-pipeline {:tool/name "shell" :tool/args {:cmd "sleep 10"}}
                                                     res {:session/id "c-v159" :hooks/enabled? false})]
                     (and (true? (:timed-out? res))
                          (= 124 (:exit/code res))
                          (str/includes? (str (:stdout res)) "before-hang")
                          (str/includes? (str (:aci/exit-hint post)) "Timeout")))
                   (finally (fs/delete-tree tmp)))))
   (run-probe :edit-file-reports-ambiguous-lines-and-nearest-line-hint
              #(let [tmp (fs/create-temp-dir {:prefix "theseus-chaos-v159-ed-"})
                     f (fs/path tmp "x.clj")]
                 (try
                   (spit (str f) "(ns x)\n(def dup 1)\n(defn calc-sum [xs] xs)\n(def dup 1)\n")
                   (let [cfg {:approval/mode :auto-all :hooks/enabled? false}
                         amb (tool/handle-tool-request {:tool/name "edit_file"
                                                        :tool/args {:path (str f) :old_text "(def dup 1)" :new_text "(def dup 2)"}}
                                                       cfg)
                         miss (tool/handle-tool-request {:tool/name "edit_file"
                                                         :tool/args {:path (str f) :old_text "(defn calc-sum [ys] ys)" :new_text "(defn calc-sum [] 0)"}}
                                                        cfg)]
                     (and (= [2 4] (:match-lines amb))
                          (= 3 (:nearest-line miss))
                          (str/includes? (str (:error/message miss)) "line 3")))
                   (finally (fs/delete-tree tmp)))))
   (run-probe :telegram-flow-preserves-whitespace-round-breaks-and-4096-bound
              #(let [f (tflow/make-flow {:async? false})
                     emit (tflow/flow-emit f {} 1 nil)
                     mega (str/join " " (repeat 600 "streamingword"))]
                 (doseq [tok ["Hello" " " "world." "\n\n" "Live traffic. " "The router works."]]
                   (emit {:status :text/delta :delta tok}))
                 (emit {:status :fallback/switch :reason "503"})
                 (emit {:status :text/delta :delta "Resumed cleanly."})
                 (let [p1 (:stream-preview @f)
                       f2 (tflow/make-flow {:async? false})
                       e2 (tflow/flow-emit f2 {} 1 nil)]
                   (e2 {:status :text/delta :delta mega})
                   (let [html (tflow/render-flow @f2)]
                     (and (= "Hello world.\n\nLive traffic. The router works.\n\nResumed cleanly." p1)
                          (< (count html) 4096)
                          (str/starts-with? html "💬 streamingword"))))))
   (run-probe :rdd-inspect-ns-deps-returns-aliases-refers-and-live-dependents
              #(let [tmp (str (fs/create-temp-dir {:prefix "theseus-chaos-nsdeps-"}))
                     home (str (fs/create-temp-dir {:prefix "theseus-chaos-nsdeps-home-"}))]
                 (try
                   (with-redefs [config/home (constantly home)]
                     (fs/create-dirs (fs/path tmp "src" "demo"))
                     (spit (str (fs/path tmp "bb.edn")) (pr-str {:paths ["src"]}))
                     (spit (str (fs/path tmp "src" "demo" "core.clj"))
                           "(ns demo.core (:require [clojure.string :as s] [clojure.set :refer [union]])) (defn hi [x] (s/upper-case x))")
                     (spit (str (fs/path tmp "src" "demo" "app.clj"))
                           "(ns demo.app (:require [demo.core :as dc])) (defn run [] (dc/hi \"ok\"))")
                     (repl/run-repl-tool! {:action "eval" :code "(require (quote demo.app))" :cwd tmp :session/id "c-nsd"})
                     (let [r1 (repl/run-repl-tool! {:action "inspect" :kind "ns-deps" :target "demo.core" :cwd tmp :session/id "c-nsd"})
                           r2 (repl/run-repl-tool! {:action "inspect" :kind "ns_deps" :file "src/demo/core.clj" :cwd tmp :session/id "c-nsd"})]
                       (and (= :ok (:status r1))
                            (= {"s" "clojure.string"} (:ns/aliases r1))
                            (= {"clojure.set" ["union"]} (:ns/refers r1))
                            (= ["demo.app"] (:ns/dependents r1))
                            (= :ok (:status r2))
                            (= ["demo.app"] (:ns/dependents r2)))))
                   (finally
                     (rsession/stop-server! tmp)
                     (fs/delete-tree tmp)
                     (fs/delete-tree home)))))
   (run-probe :taste-profile-audit-detects-contradictions-redundancy-and-unreachable
              #(let [home (str (fs/create-temp-dir {:prefix "theseus-chaos-taste-audit-"}))]
                 (try
                   (with-redefs [config/home (constantly home)]
                     (taste/handle-tool {:action "record" :rule "Use json for API" :domain "code"
                                         :prefer_terms ["json"] :require_terms ["api"] :exclude_terms ["cli"]})
                     (taste/handle-tool {:action "record" :rule "Avoid json for CLI" :domain "code"
                                         :avoid_terms ["json"] :require_terms ["cli"] :exclude_terms ["api"]})
                     (let [clean (taste/handle-tool {:action "audit" :domain "code"})]
                       (taste/handle-tool {:action "record" :rule "Prefer babashka" :domain "ops" :prefer_terms ["babashka"]})
                       (let [sp (str (fs/path home "state" "taste.edn")), st (taste/load-store)] (spit sp (pr-str (assoc-in st [:rules "tst-leg"] {:id "tst-leg" :polarity :avoid :domain :ops :rule "Avoid babashka" :prefer-terms [] :avoid-terms ["babashka"] :confidence 0.8 :reinforcements 1 :source :explicit :pinned? false :superseded-by nil}))))
                       (taste/handle-tool {:action "record" :rule "Impossible scope" :domain "ops"
                                           :require_terms ["ship"] :exclude_terms ["ship"]})
                       (let [bad (taste/handle-tool {:action "audit" :domain "ops"})]
                         (and (true? (:ok? clean))
                              (false? (:ok? bad))
                              (= 1 (count (:contradictions bad)))
                              (= 1 (count (:unreachable bad)))))))
                   (finally (fs/delete-tree home)))))
   (run-probe :rsi-analyze-surfaces-recurring-failure-signatures-and-deduplicates-proposals
              #(let [home (str (fs/create-temp-dir {:prefix "theseus-chaos-rsi-sig-"}))]
                 (try
                   (with-redefs [config/home (constantly home)]
                     (dotimes [_ 4] (ar/append-receipt! {:tool "shell" :ok? false :failure/key "shell:timeout"}))
                     (dotimes [_ 2] (ar/append-receipt! {:tool "read_file" :ok? false :failure/key "read_file:enoent"}))
                     (let [events (vec (concat (repeat 25 {:usage/event :turn :provider :openai :ok true})
                                               (repeat 26 {:usage/event :tool :tool/name "shell" :tool/status :ok :ok true})
                                               (repeat 4 {:usage/event :tool :tool/name "shell" :tool/status :error :ok false})))
                           res (rsi/analyze {:events events :min-events 20})
                           p1 (rsi/propose! {:events events :min-events 20})
                           p2 (rsi/propose! {:events events :min-events 20})
                           sig (first (filter (fn [o] (= :failure-signature (:kind o))) (:opportunities res)))]
                       (and (= "shell:timeout" (:signature sig))
                            (= 4 (:count sig))
                            (= {:added 1 :skipped 0} p1)
                            (= {:added 0 :skipped 1} p2))))
                   (finally (fs/delete-tree home)))))
   (run-probe :subagent-attaches-bounded-parent-checkpoint-handoff-and-respects-opt-out
              #(let [home (str (fs/create-temp-dir {:prefix "theseus-chaos-sub-handoff-"}))]
                 (try
                   (with-redefs [config/home (constantly home)]
                     (comp/save-checkpoint!
                      "c-parent"
                      {:last-summarized-turn 2
                       :memory {:files ["src/a.clj"] :failed ["regex-patch"]}})
                     (let [seen (atom [])
                           runner (fn [_cfg p] (swap! seen conj p) {:assistant/final "ok" :turn/ok true})
                           cfg {:cwd home :session/id "c-parent" :subagent/runner runner}
                           r1 (subagent/run-subagent! {:prompt "Verify fix"} cfg)
                           r2 (subagent/run-subagent! {:prompt "Fresh task" :include_handoff false} cfg)]
                       (and (true? (:subagent/handoff-attached? r1))
                            (str/includes? (first @seen) "src/a.clj")
                            (str/includes? (first @seen) "regex-patch")
                            (false? (:subagent/handoff-attached? r2))
                            (= "Fresh task" (second @seen)))))
                   (finally (fs/delete-tree home)))))])
