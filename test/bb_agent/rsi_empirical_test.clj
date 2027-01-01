(ns bb-agent.rsi-empirical-test
  (:require [babashka.fs :as fs]
            [bb-agent.action-receipts :as receipts]
            [bb-agent.autonomy-wiring :as wiring]
            [bb-agent.cli :as cli]
            [bb-agent.config :as config]
            [bb-agent.usage :as usage]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [bb-agent.eval-harness :as eh]
            [bb-agent.rsi :as rsi]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.time Instant]))

(declare delete-tree-quietly!)

(defn- with-tmp-home [f]
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-rsi-emp-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (f tmp))
      (finally
        (delete-tree-quietly! tmp)))))

(defn- delete-tree-quietly!
  "Delete a temp home, tolerating a writer that is still filling it.

  A background receipt/usage writer can recreate a file inside `state/`
  between the directory walk and the unlink, so a single `fs/delete-tree`
  can fail with DirectoryNotEmptyException. Retrying a few times lets the
  writer settle; a home that still cannot be removed is reported, not
  swallowed."
  [path]
  (let [attempts 5]
    (loop [n 0]
      (let [res (try {:ok (fs/delete-tree path)}
                     (catch Exception e {:err (ex-message e)}))]
        (cond
          (:ok res) path
          (>= n attempts) (do (println "[rsi-empirical-test] could not delete" path (:err res)) path)
          :else (do (Thread/sleep 50) (recur (inc n))))))))

(defn- receipt-at [at fkey]
  (cond-> {:at (.toEpochMilli (Instant/parse at)) :session/id "evidence-test"
           :tool "shell" :ok? (nil? fkey)}
    fkey (assoc :failure/key fkey)))

(defn- write-cli-evidence-fixture! [tmp start cut end]
  (let [receipt-file (fs/path tmp "state" "receipts" "2026-01.jsonl")
        before [[start "shell" :error "shell:old"]
                [start "shell" :ok nil]
                [start "read_file" :error "read_file:old"]]
        after (concat (repeat 2 [cut "shell" :ok nil])
                      [[cut "read_file" :ok nil]
                       [cut "read_file" :ok :missing]
                       [end "shell" :error "shell:outside"]])]
    (fs/create-dirs (fs/parent receipt-file))
    (doseq [[at tool status key] (concat before after)]
      (usage/append-event! {:usage/event :tool :created/at at :session/id "evidence-test"
                            :tool/name tool :tool/status status :ok (= :ok status)})
      (when-not (= :missing key)
        (spit (str receipt-file)
              (str (json/generate-string (assoc (receipt-at at key) :tool tool)) "\n")
              :append true)))))

(deftest receipts-persist-pii-free-failure-keys-and-cluster-cleanly
  (with-tmp-home
    (fn [_]
      (let [p1 (receipts/append-receipt! {:session/id "s1" :tool "edit_file" :kind :error :ok? false :ms 12
                                          :error "old_text not found in /Users/moe/repo/a.clj at line 42"})
            _ (receipts/append-receipt! {:session/id "s2" :tool "edit_file" :kind :error :ok? false :ms 15
                                         :error "old_text not found in /Users/bob/other/b.clj at line 99"})
            _ (receipts/append-receipt! {:session/id "s3" :tool "shell" :kind :ok :ok? true :ms 5})
            ;; Inject one malformed JSONL line to verify resilience
            _ (spit (str p1) "{not valid json\n" :append true)
            loaded (receipts/load-receipts)
            clusters (receipts/failure-clusters {:limit 5})
            raw-log (slurp (str p1))]
        (is (= 3 (count loaded)))
        (is (not (str/includes? raw-log "/Users/moe")))
        (is (= 1 (count clusters)))
        (is (= "edit_file" (:tool (first clusters))))
        (is (= 2 (:count (first clusters))))
        (is (str/starts-with? (:failure/key (first clusters)) "edit_file:"))))))

(deftest autonomy-post-tool-pipeline-persists-failure-key-on-tool-error
  (with-tmp-home
    (fn [tmp]
      (wiring/post-tool-pipeline
       {:tool/name "shell" :tool/args {:cmd "false"}}
       {:status :error :error/message "command failed at /tmp/secret/run.sh exit 1" :ms 8}
       {:session/id "s-pipe" :cwd tmp :hooks/enabled? false :autonomy/record-in-tests? true})
      (let [clusters (receipts/failure-clusters {})]
        (is (= 1 (count clusters)))
        (is (= "shell" (:tool (first clusters))))
        (is (= 1 (:count (first clusters))))))))

(deftest eval-harness-compare-runs-blocks-dropped-cases-circularity
  (let [run (fn [id traces]
              (eh/run-eval-suite id (mapv (fn [[case-id tokens]]
                                           {:id case-id
                                            :assertions {:max-tokens 115}
                                            :trajectory {:steps [] :total-tokens tokens}})
                                         traces)))
        baseline (run "baseline" [["c1" 100] ["c2" 120]])
        shrunk-candidate (run "shrunk" [["c1" 95]])
        honest-candidate (run "honest" [["c1" 100] ["c2" 110]])
        bad-diff (eh/compare-runs baseline shrunk-candidate {})
        good-diff (eh/compare-runs baseline honest-candidate {})]
    (testing "dropping a failing baseline case triggers circularity-risk and regression"
      (is (= ["c2"] (:dropped-cases bad-diff)))
      (is (nil? (:pass-rate-delta bad-diff)))
      (is (true? (:circularity-risk? bad-diff)))
      (is (true? (:regression? bad-diff))))
    (testing "retaining all baseline cases and fixing c2 passes cleanly"
      (is (empty? (:dropped-cases good-diff)))
      (is (false? (:circularity-risk? good-diff)))
      (is (false? (:regression? good-diff)))
      (is (true? (:comparable? good-diff)))
      (is (= 0.5 (:pass-rate-delta good-diff))))))

(deftest rsi-digest-includes-failure-clusters-and-compare-digests-computes-deltas
  (with-tmp-home
    (fn [_]
      (receipts/append-receipt! {:session/id "s1" :tool "repl_eval" :kind :error :ok? false :ms 10
                                 :error "Could not locate foo.bar"})
      (let [d (rsi/digest [])
            md-path (rsi/write-digest! d)
            md (slurp (str md-path))]
        (is (= 1 (count (:failure-clusters d))))
        (is (str/includes? md "Top Failure Signatures"))
        (is (str/includes? md "repl_eval")))))
  (let [before {:tools {"shell" {:calls 20 :ok 14 :fail 6}
                        "edit_file" {:calls 10 :ok 9 :fail 1}}
                :failure-clusters [{:failure/key "shell:aaa" :tool "shell" :count 6}
                                   {:failure/key "edit_file:bbb" :tool "edit_file" :count 1}]}
        after {:tools {"shell" {:calls 20 :ok 19 :fail 1}
                       "edit_file" {:calls 10 :ok 7 :fail 3}}
               :failure-clusters [{:failure/key "shell:aaa" :tool "shell" :count 1}
                                  {:failure/key "edit_file:ccc" :tool "edit_file" :count 3}]}
        delta (rsi/compare-digests before after)]
    (is (= ["shell"] (:improved-tools delta)))
    (is (= ["edit_file"] (:regressed-tools delta)))
    (is (true? (:net-improved? delta)))
    (is (false? (get-in delta [:signature-deltas :measured?])))
    (is (empty? (get-in delta [:signature-deltas :resolved])))))

(deftest real-usage-writer-signals-survive-mixed-tool-traffic
  (with-tmp-home
    (fn [_]
      (dotimes [i 50]
        (usage/append-event!
         (usage/event
          (cond-> {:session-id "rsi-replay" :provider :anthropic :model "primary" :ok true}
            (< i 20) (assoc :signals {:correction? true :repeated-prompt? true :brevity :shorter}
                            :fallback-tried [:anthropic] :fallback-served :openai :fallback-model "backup")))))
      (let [turn-opportunities #(filterv (comp #{:friction-signals :fallback-pressure} :kind)
                                        (:opportunities (rsi/analyze)))
            before (turn-opportunities)]
        (dotimes [_ 150]
          (usage/tool-event! {:session-id "rsi-replay" :tool "shell" :status :ok :ok true}))
        (is (= 200 (count (usage/load-events))))
        (is (= #{:corrections :repeated-prompts :brevity-shorter} (set (keep :signal before))))
        (is (= 1 (count (filter #(= :fallback-pressure (:kind %)) before))))
        (is (every? #(str/includes? (:detail %) "20/50 turns") before))
        (is (= before (turn-opportunities)))))))

(deftest only-observed-like-for-like-tool-rates-are-compared
  (let [before {:tools {"shell" {:calls 10 :fail 5} "read_file" {:calls 10 :fail 0}}}]
    (doseq [after [{} {:tools {"shell" {:calls 0 :fail 0}}}
                   {:tool-sample-complete? false :tools (:tools before)}]]
      (let [delta (rsi/compare-digests before after)]
        (is (= ["read_file" "shell"] (:not-measured-tools delta)))
        (is (nil? (:overall-fail-rate-delta delta)))
        (is (empty? (:improved-tools delta)))
        (is (false? (:net-improved? delta)))))
    (let [after {:tools {"shell" {:calls 2 :fail 1} "read_file" {:calls 80 :fail 0}}}
          delta (rsi/compare-digests before after)]
      (is (= 0.0 (:overall-fail-rate-delta delta)))
      (is (false? (:net-improved? delta))))))

(deftest daily-cycle-persists-full-bounded-evidence-and-follows-activation
  (with-tmp-home
    (fn [tmp]
      (let [cut "2026-01-02T21:00:00Z"
            start "2026-01-01T21:00:00Z"
            end "2026-01-03T21:00:00Z"
            now (Instant/parse "2026-01-03T22:00:00Z")
            run #(rsi/cycle! {:now %1 :propose? %2})
            root (fs/path tmp "state" "rsi" "evidence")
            daily-file (fs/path root "daily" "2026-01-03.edn")
            result-file (fs/path root "results" "activation-sample.edn")
            receipt-file (fs/path tmp "state" "receipts" "2026-01.jsonl")
            persistent "shell:zz-persistent"
            gone "shell:gone"
            never-in-window "shell:outside"
            distractors (mapv #(str "shell:distraction-" %) (range 10))]
        (fs/create-dirs (fs/parent receipt-file))
        (spit (str receipt-file)
              (str/join "\n" (map json/generate-string
                                     (concat [(receipt-at start persistent) (receipt-at start gone)
                                              (receipt-at cut persistent) (receipt-at cut nil)
                                              (receipt-at end never-in-window)]
                                             (mapcat (fn [k] (repeat 2 (receipt-at cut k))) distractors)))))
        (doseq [[at status] (concat [["2026-01-01T20:59:59Z" :error] [start :error] [start :error]
                                          [cut :error] [end :error]]
                                         (repeat 20 [cut :error]) [[cut :ok]])]
          (usage/append-event! {:usage/event :tool :created/at at :session/id "evidence-test"
                                :tool/name "shell" :tool/status status :ok (= :ok status)}))
        (is (not-any? #(= persistent (:failure/key %)) (receipts/failure-clusters)))
        (is (= {:id "activation-sample" :deployed-at cut} (rsi/track-fix! "activation-sample" cut)))
        (is (thrown? Exception (rsi/track-fix! "activation-sample" start)))
        (is (thrown? Exception (rsi/track-fix! "../unsafe" cut)))
        (is (= :pending (get-in (run (Instant/parse cut) false) [:evidence :fixes 0 :status])))
        (let [dry (run now false) daily (get-in dry [:evidence :daily])
              fix (get-in dry [:evidence :fixes 0])
              sig (get-in daily [:comparison :signature-deltas])]
          (is (:blocked dry) "proposal minimum does not block evidence")
          (is (= [start cut end] [(get-in daily [:before :start]) (get-in daily [:before :end])
                                  (get-in daily [:after :end])]))
          (is (= [2 22] (mapv #(get-in daily [% :tools "shell" :calls]) [:before :after])))
          (is (= (- (/ 21.0 22) 1.0) (get-in daily [:comparison :overall-fail-rate-delta])))
          (is (= [gone] (:resolved sig)))
          (is (= (set distractors) (set (:new sig))))
          (is (= 1 (get-in daily [:after :signature-sample :counts persistent :count])))
          (is (= (:comparison daily) (:comparison fix)))
          (is (not (fs/exists? daily-file)))
          (is (not (fs/exists? result-file)))
          (let [written (run now true)]
            (is (str/includes? (slurp (:digest-path written)) "Daily comparison:"))
            (is (= daily (edn/read-string (slurp (str daily-file)))))
            (is (= fix (edn/read-string (slurp (str result-file))))))
          (with-redefs [receipts/read-receipt-sample
                        (constantly {:rows [(receipt-at start persistent)] :complete? true})]
            (let [signatures (get-in (run now false) [:evidence :daily :comparison :signature-deltas])]
              (is (= [persistent] (:not-measured signatures)))
              (is (empty? (:resolved signatures)))))
          (spit (str receipt-file) "\n{broken\n" :append true)
          (let [rerun (run now false)]
            (is (false? (get-in rerun [:evidence :daily :comparison :signature-deltas :measured?])))
            (is (= fix (get-in rerun [:evidence :fixes 0])) "do not rewrite a finished fix readout")))))))


(deftest cli-activation-evidence-is-read-only-and-matched
  (with-tmp-home
    (fn [tmp]
      (let [start "2026-01-01T12:00:00Z"
            cut "2026-01-02T12:00:00Z"
            end "2026-01-03T12:00:00Z"
            report rsi/activation-report
            run (fn [now]
                  (with-redefs [rsi/activation-report #(report % now)]
                    (edn/read-string (with-out-str (cli/-main "rsi" "evidence" cut)))))
            files #(into {} (map (fn [p] [(str p) (slurp (str p))]))
                         (filter fs/regular-file? (fs/glob tmp "**")))]
        (write-cli-evidence-fixture! tmp start cut end)
        ;; Quiesce the ledger before the snapshot: the background flusher
        ;; writes the pending :tool events to disk ~250ms after the append,
        ;; and a write landing between the snapshot and the comparison would
        ;; look like the read-only CLI had mutated the ledger.
        (usage/flush-pending!)
        (let [original (files)
              result (run (Instant/parse end))
              sig (get-in result [:comparison :signature-deltas])]
          (is (seq original))
          (is (= {:status :pending :ready-at end} (run (Instant/parse cut))))
          (is (= :measured-window (:status result)))
          (is (= [start cut cut end] (mapv #(get-in result %) [[:before :start] [:before :end]
                                                              [:after :start] [:after :end]])))
          (is (= [[3 2] [4 0]]
                 (mapv (fn [w] (let [rows (vals (get-in result [w :tools]))]
                                 [(reduce + (map :calls rows)) (reduce + (map :fail rows))]))
                       [:before :after])))
          (is (= ["shell:old"] (:resolved sig)))
          (is (= ["read_file:old"] (:not-measured sig)))
          (is (= original (files)))
          (is (not (fs/exists? (fs/path tmp "state" "rsi")))))))))


(deftest matched-signature-rates-use-own-tool-exposure-and-surface-a-watch
  (with-tmp-home
    (fn [tmp]
      (let [start "2026-01-01T21:00:00Z"
            cut "2026-01-02T21:00:00Z"
            now (Instant/parse "2026-01-03T21:00:00Z")
            ledger (fs/path tmp "state" "receipts" "2026-01.jsonl")
            report rsi/activation-report]
        (fs/create-dirs (fs/parent ledger))
        (doseq [[tool at calls failures received]
                [["shell" start 4 2 4] ["shell" cut 12 3 12]
                 ["read_file" start 4 1 4] ["read_file" cut 12 3 12]
                 ["edit_file" start 12 3 12] ["edit_file" cut 4 2 4]
                 ["search" start 4 1 4] ["search" cut 4 0 3]
                 ["write_file" start 4 1 4] ["write_file" cut 4 0 4]
                 ["repo_map" start 4 0 4] ["repo_map" cut 4 1 4]]
                i (range calls)
                :let [ok? (>= i failures)]]
          (usage/append-event! {:usage/event :tool :created/at at :session/id "evidence-test"
                                :tool/name tool :tool/status (if ok? :ok :error) :ok ok?})
          (when (< i received)
            (spit (str ledger)
                  (str (json/generate-string (assoc (receipt-at at (when-not ok? (str tool ":fixture")))
                                                    :tool tool)) "\n")
                  :append true)))
        (let [activation (with-redefs [rsi/activation-report #(report % now)]
                           (edn/read-string (with-out-str (cli/-main "rsi" "evidence" cut))))
              {:keys [by-signature] :as sig} (get-in activation [:comparison :signature-deltas])
              daily (first (:evidence-lines (rsi/cycle! {:now now :propose? false})))]
          (is (= ["shell:fixture"] (:improved sig)))
          (is (= ["read_file:fixture"] (:unchanged sig)))
          (is (= ["edit_file:fixture"] (:worsened sig)))
          (is (= {:tool "edit_file" :before-count 3 :before-calls 12 :after-count 2 :after-calls 4
                  :delta-fail-rate 0.25 :direction :worsened}
                 (get by-signature "edit_file:fixture")))
          (is (= ["write_file:fixture"] (:resolved sig)))
          (is (= ["repo_map:fixture"] (:new sig)))
          (is (= ["search:fixture"] (:not-measured sig)))
          (is (not (contains? by-signature "search:fixture")))
          (is (str/includes? daily (str "signature watch: edit_file:fixture 3/12 → 2/4 (+25.00 pp); "
                                        "repo_map:fixture 0/4 → 1/4 (+25.00 pp)")))
          (is (not (str/includes? daily "search:fixture"))))))))

(deftest equal-receipt-totals-do-not-prove-attribution
  (with-tmp-home
    (fn [tmp]
      (let [start "2026-01-01T21:00:00Z"
            cut "2026-01-02T21:00:00Z"
            now (Instant/parse "2026-01-03T21:00:00Z")
            ledger (fs/path tmp "state" "receipts" "2026-01.jsonl")
            report rsi/activation-report]
        (fs/create-dirs (fs/parent ledger))
        (doseq [[tool after-session after-ok? receipt?]
                [["shell" "different-session" true true]
                 ["read_file" "evidence-test" false true]
                 ["search" "evidence-test" true true]
                 ["edit_file" "evidence-test" true false]
                 ["repo_map" "evidence-test" true true]]
                at [start cut]
                :let [before? (= start at)
                      signature (when (and before? (not= tool "repo_map")) (str tool ":fixture"))
                      ok? (if before? (nil? signature) after-ok?)]]
          (usage/append-event! {:usage/event :tool :created/at at :session/id "evidence-test"
                                :tool/name tool :tool/status (if ok? :ok :error) :ok ok?})
          (when (or before? receipt?)
            (spit (str ledger)
                  (str (json/generate-string (assoc (receipt-at at signature) :tool tool
                                                     :session/id (if before? "evidence-test" after-session))) "\n")
                  :append true)))
        (let [activation (with-redefs [rsi/activation-report #(report % now)]
                           (edn/read-string (with-out-str (cli/-main "rsi" "evidence" cut))))
              sig (get-in activation [:comparison :signature-deltas])
              cov (:coverage-by-tool sig)
              daily (first (:evidence-lines (rsi/cycle! {:now now :propose? false})))]
          (is (= ["search:fixture"] (:resolved sig)))
          (is (= ["edit_file:fixture" "read_file:fixture" "shell:fixture"] (:not-measured sig)))
          (is (= {:usage-calls 1 :receipt-calls 0 :status :count-mismatch}
                 (get-in cov ["edit_file" :after])))
          (is (= [:attribution-mismatch :attribution-mismatch :matched]
                 (mapv #(get-in cov [% :after :status]) ["shell" "read_file" "repo_map"])))
          (is (str/includes? daily "receipt coverage: 2/5 tools matched")))))))

(deftest activation-series-shows-repeatability-and-missing-exposure
  (with-tmp-home
    (fn [tmp]
      (let [cut "2026-01-02T12:00:00Z"
            now (Instant/parse "2026-01-05T12:00:00Z")
            report rsi/activation-series]
        (write-cli-evidence-fixture! tmp "2026-01-01T12:00:00Z" cut "2026-01-03T12:00:00Z")
        (doseq [at ["2025-12-31T12:00:00Z" "2026-01-03T12:00:00Z"]]
          (usage/append-event! {:usage/event :tool :created/at at :session/id "evidence-test"
                                :tool/name "shell" :tool/status :ok :ok true}))
        (let [result (with-redefs [rsi/activation-series #(report %1 %2 now)]
                       (edn/read-string (with-out-str (cli/-main "rsi" "evidence" cut "--days" "4"))))
              [first-day second-day empty-day pending-day] (:pairs result)
              shell (fn [pair] (select-keys (get-in pair [:comparison :tool-deltas "shell"])
                                             [:before-calls :after-calls :delta-fail-rate]))]
          (is (= [4 3] ((juxt :requested-pairs :completed-pairs) result)))
          (is (= {:before-calls 2 :after-calls 2 :delta-fail-rate -0.5} (shell first-day)))
          (is (= {:before-calls 1 :after-calls 2 :delta-fail-rate 0.5} (shell second-day)))
          (is (= {:improved 1 :regressed 1 :not-measured 1 :pending 1}
                 (get-in result [:by-tool "shell"])))
          (is (= :complete (:status empty-day)))
          (is (empty? (shell empty-day)))
          (is (= {:day 4 :status :pending :ready-at "2026-01-06T12:00:00Z"} pending-day))
          (is (not (fs/exists? (fs/path tmp "state" "rsi")))))
        (with-redefs-fn {#'cli/usage! (fn [_ code] code)}
          #(doseq [args [["--days"] ["--days" "0"] ["--days" "8"] ["--days" "x"]
                         ["--days" "2" "extra"] ["--day" "2"]
                         ["--days" "2" "--signature"] ["--days" "2" "--signature" ""]
                         ["--days" "2" "--signature" "shell:old" "extra"]]]
             (is (= 2 (apply cli/-main "rsi" "evidence" cut args)))))))))

(deftest activation-series-follows-exact-signatures
  (with-tmp-home
    (fn [tmp]
      (let [cut "2026-01-02T12:00:00Z"
            now (Instant/parse "2026-01-05T12:00:00Z")
            ledger (fs/path tmp "state" "receipts" "2026-01.jsonl")
            report rsi/activation-series]
        (write-cli-evidence-fixture! tmp "2026-01-01T12:00:00Z" cut "2026-01-03T12:00:00Z")
        ;; The fixture's end-boundary shell failure is a first sighting on day 2.
        (let [at "2026-01-03T12:00:00Z"]
          (usage/append-event! {:usage/event :tool :created/at at :session/id "evidence-test"
                                :tool/name "shell" :tool/status :error :ok false})
          (spit (str ledger) (str (json/generate-string (receipt-at at "shell:old")) "\n") :append true))
        (let [run (fn [& args]
                    (with-redefs [rsi/activation-series #(report %1 %2 now)]
                      (with-redefs-fn {#'cli/usage! (fn [_ code] (println code))}
                        #(edn/read-string
                          (with-out-str (apply cli/-main "rsi" "evidence" cut "--days" "4" args))))))
              series (run)
              focused (run "--signature" "shell:old")
              old (get-in series [:by-signature "shell:old"])]
          (is (= [2] (:return-days old)))
          (is (= [] (get-in series [:by-signature "shell:outside" :return-days])))
          (is (= :count-mismatch (get-in series [:by-signature "read_file:old" :after-days 0 :reason])))
          (is (= [{:day 1 :status :not-seen :count 0 :calls 2}
                  {:day 2 :status :observed :count 1 :calls 2}
                  {:day 3 :status :not-measured :reason :no-exposure}
                  {:day 4 :status :pending}]
                 (:after-days old)))
          (is (= {:activation cut :requested-pairs 4 :completed-pairs 3
                  :signature "shell:old" :follow-through old}
                 (update focused :follow-through dissoc :matched-days :matched-summary)))
          (is (< (count (pr-str focused)) (count (pr-str series))))
          (is (= {:status :not-in-sample} (:follow-through (run "--signature" "shell")))))))))

(deftest focused-signature-compares-matched-exposure
  (with-tmp-home
    (fn [tmp]
      (let [cut "2026-01-04T12:00:00Z"
            now (Instant/parse "2026-01-07T12:00:00Z")
            sig "shell:fixture"
            ledger (fs/path tmp "state" "receipts" "2026-01.jsonl")
            report rsi/activation-series
            ;; [timestamp usage calls, exact failures, receipts]; the second
            ;; post day is clean, the third has a missing success receipt.
            daily [["2026-01-03T12:00:00Z" 2 2 2] [cut 8 7 8]
                   ["2026-01-02T12:00:00Z" 8 2 8] ["2026-01-05T12:00:00Z" 2 0 2]
                   ["2026-01-01T12:00:00Z" 2 2 2] ["2026-01-06T12:00:00Z" 2 0 1]]]
        (fs/create-dirs (fs/parent ledger))
        (doseq [[at calls failures received] daily
                i (range calls)
                :let [bad? (< i failures)]]
          (usage/append-event! {:usage/event :tool :created/at at :session/id "evidence-test"
                                :tool/name "shell" :ok (not bad?) :tool/status (if bad? :error :ok)})
          (when (< i received)
            (spit (str ledger) (str (json/generate-string (receipt-at at (when bad? sig))) "\n") :append true)))
        (let [{:keys [matched-summary matched-days]}
              (with-redefs [rsi/activation-series #(report %1 %2 now)]
                (:follow-through
                 (edn/read-string (with-out-str
                                    (cli/-main "rsi" "evidence" cut "--days" "4" "--signature" sig)))))]
          (is (= {:pair-statuses {:matched 2 :not-measured 1 :pending 1}
                  :before-count 4 :before-calls 10 :after-count 7 :after-calls 10
                  :mean-paired-rate-delta -0.1875 :pair-directions {:lower 2}}
                 matched-summary))
          (is (= [{:day 1 :status :matched :before-count 2 :before-calls 2 :after-count 7 :after-calls 8}
                  {:day 2 :status :matched :before-count 2 :before-calls 8 :after-count 0 :after-calls 2}
                  {:day 3 :status :not-measured :before-coverage :matched :after-coverage :count-mismatch}
                  {:day 4 :status :pending}]
                 matched-days)))))))

(deftest analyze-and-propose-surface-recurring-failure-signatures
  ;; ADR 0193: recurring action-receipt failure signatures surface in rsi/analyze
  ;; even when aggregate tool failure rate stays below 20%, and propose! deduplicates.
  (with-tmp-home
    (fn [_tmp]
      (dotimes [_ 4] (receipts/append-receipt! {:tool "shell" :ok? false :failure/key "shell:timeout"}))
      (dotimes [_ 2] (receipts/append-receipt! {:tool "read_file" :ok? false :failure/key "read_file:enoent"}))
      (let [turns (vec (repeat 25 {:usage/event :turn :provider :openai :ok true}))
            tools (vec (concat (repeat 26 {:usage/event :tool :tool/name "shell" :tool/status :ok :ok true})
                               (repeat 4 {:usage/event :tool :tool/name "shell" :tool/status :error :ok false})))
            events (into turns tools)
            analysis (rsi/analyze {:events events :min-events 20})
            sig-opps (filterv #(= :failure-signature (:kind %)) (:opportunities analysis))
            first-prop (rsi/propose! {:events events :min-events 20})
            second-prop (rsi/propose! {:events events :min-events 20})]
        (is (= 1 (count sig-opps)))
        (is (= "shell:timeout" (:signature (first sig-opps))))
        (is (= 4 (:count (first sig-opps))))
        (is (str/includes? (:suggestion (first sig-opps)) "--signature shell:timeout"))
        (is (= {:added 1 :skipped 0} first-prop))
        (is (= {:added 0 :skipped 1} second-prop))))))

(deftest analyze-and-propose-close-post-fix-regression-loop
  ;; ADR 0197: measured post-fix regressions surface as :fix-regression opportunities
  ;; in rsi/analyze & rsi/propose! (deduplicated), while :pending and clean fixes stay silent.
  (with-tmp-home
    (fn [_tmp]
      (let [turns (vec (repeat 25 {:usage/event :turn :provider :openai :ok true}))
            observed {:fixes [{:id "pending-fix" :status :pending}
                              {:id "clean-fix" :status :measured-window
                               :comparison {:regressed-tools [] :signature-deltas {:worsened [] :new []}}}
                              {:id "v1.195.0-patch" :status :measured-window
                               :comparison {:regressed-tools ["shell"]
                                            :signature-deltas {:worsened ["shell:timeout"]
                                                               :new ["shell:exit-124"]}}}]}
            analysis (rsi/analyze {:events turns :min-events 20 :evidence observed})
            reg-opps (filterv #(= :fix-regression (:kind %)) (:opportunities analysis))
            first-prop (rsi/propose! {:events turns :min-events 20 :evidence observed})
            second-prop (rsi/propose! {:events turns :min-events 20 :evidence observed})]
        (is (= 1 (count reg-opps)))
        (is (= "v1.195.0-patch" (:fix/id (first reg-opps))))
        (is (= ["shell"] (:regressed-tools (first reg-opps))))
        (is (= ["shell:timeout"] (:worsened-signatures (first reg-opps))))
        (is (= ["shell:exit-124"] (:new-signatures (first reg-opps))))
        (is (str/includes? (:suggestion (first reg-opps)) "v1.195.0-patch"))
        (is (= {:added 1 :skipped 0} first-prop))
        (is (= {:added 0 :skipped 1} second-prop))))))

(deftest failure-labels-are-pii-free-readable-and-digest-excludes-probe-sessions
  ;; ADR 0214: receipts persist secret-redacted, PII-free :failure/label alongside
  ;; :failure/key; rsi/digest filters probe-session? rows and renders labels in
  ;; digest.md and rsi/analyze opportunities.
  (with-tmp-home
    (fn [_tmp]
      (let [fixture-token (str "sk-" (apply str (repeat 24 "x")))
            lbl (receipts/failure-label
                 (str "Auth error for moe@example.com at /Users/moe/x.clj token " fixture-token " | line 7"))]
        (is (string? lbl))
        (is (not (str/includes? lbl "moe@example.com")))
        (is (not (str/includes? lbl "/Users/moe")))
        (is (not (str/includes? lbl fixture-token)))
        (is (not (str/includes? lbl "|"))))
      (dotimes [_ 4]
        (receipts/append-receipt! {:session/id "chaos-v213-1" :tool "shell" :ok? false
                                   :error "synthetic chaos fixture failure"}))
      (dotimes [_ 3]
        (receipts/append-receipt! {:session/id "tg-live-1" :tool "edit_file" :ok? false
                                   :error "old_text not found in /Users/moe/repo/a.clj at line 42"}))
      (let [d (rsi/digest [])
            md (slurp (str (rsi/write-digest! d)))
            a (rsi/analyze {:min-events 0 :events [] :taste-compliance {:rules []}})
            sig-opp (first (filter #(= :failure-signature (:kind %)) (:opportunities a)))]
        (is (= 1 (count (:failure-clusters d))))
        (is (= "edit_file" (:tool (first (:failure-clusters d)))))
        (is (= "old_text not found in <path> at line <n>" (:failure/label (first (:failure-clusters d)))))
        (is (str/includes? md "| failure-key | tool | count | label |"))
        (is (str/includes? md "old_text not found in <path> at line <n>"))
        (is (= "old_text not found in <path> at line <n>" (:label sig-opp)))
        (is (str/includes? (:suggestion sig-opp) "old_text not found in <path> at line <n>"))))))

(deftest rsi-evidence-fails-closed-and-alerts-on-tampered-receipt-chain
  (with-tmp-home
    (fn [_tmp]
      (let [p (receipts/append-receipt! {:session/id "tg-1" :tool "shell" :ok? false :ms 5 :error "boom"})
            _ (receipts/append-receipt! {:session/id "tg-1" :tool "shell" :ok? true :ms 3})
            clean-s (receipts/read-receipt-sample)
            clean-a (rsi/analyze {:min-events 0 :events [] :taste-compliance {:rules []}})]
        (is (true? (:chain-ok? clean-s)))
        (is (true? (:complete? clean-s)))
        (is (empty? (filter #(= :receipt-integrity (:kind %)) (:opportunities clean-a))))
        ;; Tamper with receipt chain
        (spit (str p) (str/replace-first (slurp (str p)) "\"ok?\":false" "\"ok?\":true"))
        (let [bad-s (receipts/read-receipt-sample)
              bad-a (rsi/analyze {:min-events 0 :events [] :taste-compliance {:rules []}})
              int-opp (first (filter #(= :receipt-integrity (:kind %)) (:opportunities bad-a)))]
          (is (false? (:chain-ok? bad-s)))
          (is (false? (:complete? bad-s)))
          (is (some? int-opp))
          (is (pos? (:breaks int-opp))))))))
