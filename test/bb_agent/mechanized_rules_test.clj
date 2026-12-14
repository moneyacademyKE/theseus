(ns bb-agent.mechanized-rules-test
  "ADR 0143: Red/Green TDD for all 7 mechanized archived rules:
   1. stuck-phase-diagnosis (:fail-history on plan steps)
   2. capability-manifests (:may-touch fail-closed write guard)
   3. mcp-policy (Code-Mode-only :max-tools gate in mcp-client/list-tools)
   4. attempt-ledger (record zero-output RSI attempts & skip fresh zeros)
   5. theme-dedup-at-propose (Jaccard theme dedup in rsi-learn/propose!)
   6. win-ledger (verified wins aggregate by archetype/tool-mode in rsi/digest)
   7. lesson-recall-budget + source-revocation (brain/recall-lessons & knowledge/revoke-source!)"
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.brain :as brain]
            [bb-agent.config :as config]
            [bb-agent.knowledge :as knowledge]
            [bb-agent.mcp-client :as mcp]
            [bb-agent.plan :as plan]
            [bb-agent.rsi :as rsi]
            [bb-agent.rsi-learn :as rl]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- with-temp-home [f]
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-mech-"}))]
    (try
      (with-redefs [config/home (fn [] dir)]
        (f dir))
      (finally
        (fs/delete-tree dir)))))

;; ── 1. stuck-phase-diagnosis ────────────────────────────────────────────────

(deftest plan-records-full-fail-history-and-renders-in-plan-state
  (with-temp-home
   (fn [dir]
     (plan/init-plan! "s-stuck" "Fix Bug" ["Step 1"])
     (let [r1 (plan/complete-step! "s-stuck" 1 {:verify-cmd "echo 'err-alpha' >&2; exit 1" :cwd dir})
           r2 (plan/complete-step! "s-stuck" 1 {:verify-cmd "echo 'err-beta' >&2; exit 2" :cwd dir})
           st (first (:steps (plan/load-plan "s-stuck")))
           blk (plan/plan-state-block "s-stuck")]
       (is (= 1 (count (:fail-history r1))))
       (is (= 2 (count (:fail-history r2))))
       (is (= 2 (count (:fail-history st))))
       (is (str/includes? blk "err-alpha"))
       (is (str/includes? blk "err-beta"))))))

;; ── 2. capability-manifests (:may-touch) ────────────────────────────────────

(deftest plan-may-touch-manifest-blocks-out-of-scope-writes
  (with-temp-home
   (fn [dir]
     (let [ws (str (fs/path dir "ws"))]
       (fs/create-dirs (fs/path ws "src"))
       (fs/create-dirs (fs/path ws "ops"))
       (plan/init-plan! "s-man" "Scoped Edit" ["Edit src"] {:may-touch ["src/**"]})
       (is (true? (:allowed? (plan/may-touch-check "s-man" (str (fs/path ws "src/a.clj")) ws))))
       (is (false? (:allowed? (plan/may-touch-check "s-man" (str (fs/path ws "ops/deploy.sh")) ws))))
       (let [chk (aw/pre-tool-gate
                  {:tool/name "write_file"
                   :tool/args {:path (str (fs/path ws "ops/deploy.sh")) :content "x"}}
                  {:session/id "s-man" :cwd ws :hooks/enabled? false :rules/enforce? false})]
         (is (true? (:blocked? chk)))
         (is (= :plan-manifest (:source chk))))))))

;; ── 3. mcp-policy (Code-Mode-only MCP gate) ─────────────────────────────────

(deftest mcp-list-tools-refuses-bloated-per-operation-servers
  (let [mk-client (fn [n extra]
                    (merge {:url "http://127.0.0.1:9999/mcp"
                            :session-id "s1"
                            :initialized? true
                            :protocol-version "2025-03-26"
                            :next-id (atom 0)
                            :transport (fn [_url req]
                                         (let [parsed (json/parse-string (:body req) true)]
                                           {:status 200
                                            :headers {"content-type" "application/json"}
                                            :body (json/generate-string
                                                   {:jsonrpc "2.0"
                                                    :id (:id parsed)
                                                    :result {:tools (mapv (fn [i]
                                                                            {:name (str "op_" i)
                                                                             :description "op"})
                                                                          (range n))}})}))}
                           extra))
        small-res (mcp/list-tools (mk-client 2 {}))
        big-res (mcp/list-tools (mk-client 12 {}))
        opt-in-res (mcp/list-tools (mk-client 12 {:allow-per-operation? true}))]
    (is (true? (:ok? small-res)))
    (is (false? (:ok? big-res)))
    (is (true? (:mcp/policy-refused? big-res)))
    (is (= 12 (:tool-count big-res)))
    (is (true? (:ok? opt-in-res)))))

;; ── 4. attempt-ledger (record the zero) ─────────────────────────────────────

(deftest rsi-learn-attempt-ledger-records-and-skips-fresh-zeros
  (with-temp-home
   (fn [_dir]
     (is (false? (rl/recent-zero-attempt? "dead-query" {})))
     (rl/record-attempt! {:target "dead-query" :kind :query :outcome :zero :detail "0 results"})
     (is (true? (rl/recent-zero-attempt? "dead-query" {})))
     (is (false? (rl/recent-zero-attempt? "dead-query" {:ttl-hours 0}))))))

;; ── 5. theme-dedup-at-propose ───────────────────────────────────────────────

(deftest rsi-learn-propose-dedupes-overlapping-themes-across-different-repos
  (with-temp-home
   (fn [dir]
     (let [imp (fs/path dir "brain" "improvements.md")
           rec (fs/path dir "recs.md")]
       (fs/create-dirs (fs/parent imp))
       (spit (str imp)
             (str "## alpha/ruyi-memory\n"
                  "- id: 101\n"
                  "- act: knowledge\n"
                  "- theme: nightly convergence profile absorption distills session logs into compact behavioral lessons\n\n"))
       (spit (str rec)
             (str "## beta/dream-loop\n"
                  "- id: 202\n"
                  "- act: knowledge\n"
                  "- theme: nightly convergence profile absorption distills session logs into compact behavioral lessons\n\n"
                  "## gamma/quantum-scheduler\n"
                  "- id: 303\n"
                  "- act: code\n"
                  "- theme: deterministic cron jitter calibration for distributed wakeups\n"))
       (let [res (rl/propose! (str rec))]
         (is (= 1 (:added res)))
         (is (= 1 (:skipped-by-theme res))))))))

;; ── 6. win-ledger ───────────────────────────────────────────────────────────

(deftest rsi-digest-aggregates-verified-wins-by-archetype-and-tool-mode
  (let [events [{:usage/event :turn :provider :anthropic :ok true
                 :turn/archetype :scientific-debugger :tools/mode :codemode :tool/calls 3 :ms 1200}
                {:usage/event :turn :provider :anthropic :ok true
                 :turn/archetype :scientific-debugger :tools/mode :codemode :tool/calls 5 :ms 1800}
                {:usage/event :turn :provider :anthropic :ok false
                 :turn/archetype :scientific-debugger :tools/mode :codemode :tool/calls 9 :ms 4000}]
        d (rsi/digest events)
        w (get-in d [:wins [:scientific-debugger :codemode]])]
    (is (= 2 (:wins w)))
    (is (== 4.0 (:avg-tool-calls w)))
    (is (== 1500.0 (:avg-ms w)))))

;; ── 7. lesson-recall-budget + source-revocation ─────────────────────────────

(deftest brain-recall-budget-and-knowledge-source-revocation
  (with-temp-home
   (fn [dir]
     (let [kdir (fs/path dir "brain" "knowledge")]
       (fs/create-dirs kdir)
       (spit (str (fs/path kdir "good-a.md"))
             "---\nOwns: caching rules\n---\n# Caching A\nSource: https://github.com/good/repo\nCache invalidation discipline.\n")
       (spit (str (fs/path kdir "bad-b.md"))
             "---\nOwns: caching traps\n---\n# Caching B\nSource: https://github.com/bad/poison-repo\nBad advice about caching.\n")
       (spit (str (fs/path kdir "good-c.md"))
             (str "---\nOwns: caching perf\n---\n# Caching C\n" (apply str (repeat 3000 "x")) "\n"))
       ;; Recall budget caps pages and chars
       (let [r (brain/recall-lessons (str (fs/path dir "brain")) "caching" {:max-pages 2 :max-chars 500})]
         (is (<= (count (:pages r)) 2))
         (is (<= (:total-chars r) 500))
         (is (true? (:capped? r))))
       ;; Revoking bad/poison-repo quarantines bad-b.md and hides it from knowledge-index + recall-lessons
       (let [rev (knowledge/revoke-source! (str kdir) "bad/poison-repo" {:reason "discredited benchmark"})]
         (is (= 1 (count (:quarantined rev))))
         (is (str/includes? (slurp (str (fs/path kdir "bad-b.md"))) "status: quarantined"))
         (is (not (some #(str/includes? % "bad-b.md") (brain/knowledge-index (str (fs/path dir "brain"))))))
         (let [r2 (brain/recall-lessons (str (fs/path dir "brain")) "caching" {:max-pages 5 :max-chars 10000})]
           (is (not (some #(= "bad-b.md" (:name %)) (:pages r2))))))))))
