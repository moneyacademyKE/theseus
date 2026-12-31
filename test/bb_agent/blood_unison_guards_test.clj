(ns bb-agent.blood-unison-guards-test
  "Parity, content-addressed hash receipt, graceful fallback, and warm latency
  tests for `bb-agent.blood-unison-guards`."
  (:require [bb-agent.blood-unison-guards :as bug]
            [bb-agent.blood-unison-repl :as ur]
            [bb-agent.doom-loop :as dl]
            [bb-agent.test-support :as sup]
            [bb-agent.tool-repeat :as tr]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures
  :each
  (fn [f]
    (try
      (f)
      (finally
        (bug/close-all!)))))

(defn- hex64? [s]
  (boolean (and (string? s) (re-matches #"[0-9a-f]{64}" s))))

(deftest policy-hashes-deterministic-test
  (sup/live (ur/available?)
    (testing "both guardrail .bu modules load cleanly and return 64-hex content-addressed hashes"
      (let [h1 (bug/policy-hashes)]
        (is (true? (:ok? h1)) (str "policy-hashes failed: " (pr-str h1)))
        (is (= :bloodunison (:engine h1)))
        (is (hex64? (get-in h1 [:hashes :doom-loop])))
        (is (hex64? (get-in h1 [:hashes :tool-repeat])))
        (doseq [[mod-k mod-info] (:modules h1)
                [def-k digest] (:defs mod-info)]
          (is (hex64? digest) (str "expected 64-hex hash for " mod-k "/" def-k)))
        (testing "hashes are deterministic across close! + reload"
          (bug/close!)
          (let [h2 (bug/policy-hashes)]
            (is (true? (:ok? h2)))
            (is (= (:hashes h1) (:hashes h2)))
            (is (= (get-in h1 [:modules :doom-loop :defs])
                   (get-in h2 [:modules :doom-loop :defs])))
            (is (= (get-in h1 [:modules :tool-repeat :defs])
                   (get-in h2 [:modules :tool-repeat :defs])))))))))

(deftest doom-loop-classify-failure-parity-test
  (sup/live (ur/available?)
    (testing "all 8 inert failure classes and repair hints match bb-agent.doom-loop"
      (let [cases [{:expected :syntax
                    :res {:tool/name "run_workflow" :executed? false
                          :error/message "Workflow parse failed: unclosed delimiter"}}
                   {:expected :syntax
                    :res {:tool/name "bb_eval" :tool-calls 0
                          :stderr "EOF while reading string"}}
                   {:expected :script-shape
                    :res {:tool/name "run_workflow" :executed? false
                          :error/message "run_workflow requires a non-empty :script"}}
                   {:expected :sandbox
                    :res {:tool/name "run_workflow" :executed? false
                          :error/message "Sandbox denies forbidden direct call"}}
                   {:expected :codemode
                    :res {:tool/name "shell" :executed? false
                          :error/message "Tool is locked in mode-fence"}}
                   {:expected :edit-shape
                    :res {:tool/name "edit_file" :executed? false
                          :error/message "edit entry requires :path and :old"}}
                   {:expected :argv
                    :res {:tool/name "run_workflow" :executed? false
                          :error/message "pass an argv vector via sh-argv"}}
                   {:expected :eval
                    :res {:tool/name "run_workflow" :tool-calls 0
                          :error/message "Unable to resolve symbol: foo"}}
                   {:expected :inert
                    :res {:tool/name "run_workflow" :executed? false
                          :error/message "generic preflight refusal"}}]]
        (doseq [{:keys [expected res]} cases]
          (let [c (bug/classify-failure res)]
            (is (= :bloodunison (:engine c)))
            (is (true? (:inert? c)))
            (is (= expected (:class c)) (str "class mismatch for " (pr-str res)))
            (is (= (get dl/inert-repair expected (:eval dl/inert-repair))
                   (:repair c)))))))
    (testing "world-touching failure with :exit/code is NOT inert even if stderr mentions delimiter"
      (let [r {:tool/name "shell" :exit/code 1 :executed? false
               :stderr "unexpected delimiter in awk script"}
            c (bug/classify-failure r)]
        (is (= :bloodunison (:engine c)))
        (is (false? (:inert? c)))
        (is (nil? (:class c)))
        (is (false? (:read-only? c)))))
    (testing "read-only tool classification matches dl/read-only-tools 100%"
      (doseq [t (sort dl/read-only-tools)]
        (let [c (bug/classify-failure {:tool/name t :status :ok})]
          (is (= :bloodunison (:engine c)))
          (is (true? (:read-only? c)) (str "expected read-only for " t))))
      (doseq [t ["shell" "write_file" "edit_file" "run_workflow" "plan"]]
        (let [c (bug/classify-failure {:tool/name t :status :ok})]
          (is (false? (:read-only? c)) (str "expected mutating for " t)))))))

(deftest doom-loop-decision-full-parity-test
  (sup/live (ur/available?)
    (testing "world-touching streak: ok -> read-only preserves -> nudge -> trip -> mutating reset"
      (let [fail-r {:tool/name "shell" :status :error :exit/code 1 :stderr "boom: ECONNREFUSED"}
            ro-r {:tool/name "read_file" :status :ok :stdout "contents"}
            mut-r {:tool/name "edit_file" :status :ok :stdout "edited"}
            rounds [[fail-r] [ro-r] [fail-r] [fail-r] [mut-r] []]]
        (loop [t-bb (dl/new-tracker)
               t-bu (dl/new-tracker)
               xs rounds]
          (when-let [round (first xs)]
            (let [exp (dl/observe-results t-bb round)
                  act (bug/doom-loop-decision t-bu round)]
              (is (= :bloodunison (:engine act)))
              (is (= exp (dissoc act :engine))
                  (str "mismatch on round " (pr-str round)))
              (recur (:tracker exp) (:tracker act) (rest xs)))))))
    (testing "inert pre-execution streak: 6-round fuse with repeated nudges and differently-worded same class"
      (let [rounds [[{:tool/name "run_workflow" :status :error :executed? false
                      :error/message "Workflow parse failed: unclosed ["}]
                    [{:tool/name "run_workflow" :status :error :executed? false
                      :error/message "Unexpected token at col 9"}]
                    [{:tool/name "run_workflow" :status :error :tool-calls 0
                      :error/message "EOF while reading form"}]
                    [{:tool/name "run_workflow" :status :error :executed? false
                      :error/message "Unmatched delimiter )"}]
                    [{:tool/name "run_workflow" :status :error :executed? false
                      :error/message "Unclosed string literal"}]
                    [{:tool/name "run_workflow" :status :error :executed? false
                      :error/message "Workflow parse failed again"}]]]
        (loop [t-bb (dl/new-tracker)
               t-bu (dl/new-tracker)
               idx 1
               xs rounds]
          (when-let [round (first xs)]
            (let [exp (dl/observe-results t-bb round)
                  act (bug/doom-loop-decision t-bu round)]
              (is (= :bloodunison (:engine act)))
              (is (= exp (dissoc act :engine))
                  (str "inert mismatch at round " idx))
              (recur (:tracker exp) (:tracker act) (inc idx) (rest xs)))))))
    (testing "custom thresholds match bb-agent.doom-loop"
      (let [t0 (dl/new-tracker {:nudge-at 1 :trip-at 2 :inert-nudge-at 2 :inert-trip-at 4})
            r {:tool/name "shell" :status :error :exit/code 2 :stderr "fail"}
            e1 (dl/observe-results t0 [r])
            a1 (bug/doom-loop-decision t0 [r])
            e2 (dl/observe-results (:tracker e1) [r])
            a2 (bug/doom-loop-decision (:tracker a1) [r])]
        (is (= e1 (dissoc a1 :engine)))
        (is (= e2 (dissoc a2 :engine)))))))

(deftest tool-repeat-decision-full-parity-test
  (sup/live (ur/available?)
    (testing "consecutive identical calls + order-independent args + nudge-once + fresh reset"
      (let [calls [["read_file" {:path "a.clj" :start 1}]
                   ["read_file" {:start 1 :path "a.clj"}]
                   ["read_file" {:path "a.clj" :start 1}]
                   ["read_file" {:path "a.clj" :start 1}]
                   ["read_file" {:path "a.clj" :start 1}]
                   ["edit_file" {:path "a.clj" :old "x" :new "y"}]
                   ["edit_file" {:path "a.clj" :old "x" :new "y"}]]
            bb-atom (tr/create-tracker)
            bu-atom (tr/create-tracker)]
        (doseq [[tool args] calls]
          (let [exp (tr/observe! bb-atom tool args)
                act (bug/repeat-decision bu-atom tool args)]
            (is (= :bloodunison (:engine act)))
            (is (= exp (dissoc act :engine :state))
                (str "repeat mismatch on " tool " " (pr-str args)))
            (is (= @bb-atom @bu-atom))))))
    (testing "period-2 alternating ping-pong cycle (A -> B -> A -> B -> A -> B) + history cap > 8"
      (let [calls [["git_status" {:dir "x"}]
                   ["git_log" {:n 5}]
                   ["read_file" {:path "a"}]
                   ["search" {:q "foo"}]
                   ["read_file" {:path "a"}]
                   ["search" {:q "foo"}]
                   ["read_file" {:path "a"}]
                   ["search" {:q "foo"}]
                   ["read_file" {:path "a"}]
                   ["search" {:q "foo"}]]
            bb-atom (tr/create-tracker)]
        (loop [bu-state (bug/default-repeat-state)
               xs calls]
          (when-let [[tool args] (first xs)]
            (let [exp (tr/observe! bb-atom tool args)
                  act (bug/repeat-decision bu-state tool args)]
              (is (= :bloodunison (:engine act)))
              (is (= exp (dissoc act :engine :state))
                  (str "cycle mismatch on " tool " " (pr-str args)))
              (is (= @bb-atom (:state act)))
              (recur (:state act) (rest xs)))))))
    (testing "repetitive-tool-error? parity"
      (doseq [msg ["HTTP 500: repetitive tool calls detected"
                   "Error: Repetitive Tool Call in turn"
                   "DUPLICATE TOOL CALLS DETECTED by provider"
                   "normal rate limit 429"
                   ""
                   nil
                   42]]
        (is (= (tr/repetitive-tool-error? msg)
               (bug/repetitive-tool-error? msg))
            (str "repetitive-tool-error? mismatch for " (pr-str msg)))))
    (testing "prune-repetitive-tool-calls parity"
      (let [req-a {:role :assistant :content "" :tool/requests [{:tool/name "read_file" :tool/args {:p "a"}}]}
            res-a {:role :tool :tool/results [{:tool/name "read_file" :status :ok}]}
            prose {:role :assistant :content "Thinking..." :tool/requests [{:tool/name "read_file" :tool/args {:p "a"}}]}
            req-b {:role :assistant :content "" :tool/requests [{:tool/name "git_status" :tool/args {}}]}
            msgs [req-a res-a req-a res-a req-a res-a prose res-a req-b req-b]
            exp (tr/prune-repetitive-tool-calls msgs)
            act (bug/prune-repetitive-tool-calls msgs)]
        (is (= :bloodunison (:engine act)))
        (is (= exp (dissoc act :engine)))))))

(deftest graceful-babashka-fallback-test
  (testing "missing bloodunison binary falls back transparently to Babashka implementations"
    (let [missing-opts {:bin "/nonexistent/bloodunison-not-installed"}
          h (bug/policy-hashes missing-opts)]
      (is (false? (:ok? h)))
      (is (= :babashka-fallback (:engine h)))
      (is (empty? (:hashes h)))
      (let [c (bug/classify-failure {:tool/name "run_workflow" :executed? false
                                     :error/message "Workflow parse failed: unclosed"}
                                    missing-opts)]
        (is (= :babashka-fallback (:engine c)))
        (is (true? (:inert? c)))
        (is (= :syntax (:class c))))
      (let [t0 (dl/new-tracker)
            r {:tool/name "shell" :status :error :exit/code 1 :stderr "err"}
            exp (dl/observe-results t0 [r])
            act (bug/doom-loop-decision t0 [r] missing-opts)]
        (is (= :babashka-fallback (:engine act)))
        (is (= exp (dissoc act :engine))))
      (let [a1 (tr/create-tracker)
            a2 (tr/create-tracker)
            exp (tr/observe! a1 "read_file" {:p "x"})
            act (bug/repeat-decision a2 "read_file" {:p "x"} missing-opts)]
        (is (= :babashka-fallback (:engine act)))
        (is (= exp (dissoc act :engine :state)))
        (is (= @a1 @a2)))
      (is (true? (bug/repetitive-tool-error? "repetitive tool calls" missing-opts)))
      (let [pruned (bug/prune-repetitive-tool-calls [] missing-opts)]
        (is (= :babashka-fallback (:engine pruned)))
        (is (= [] (:messages pruned)))
        (is (= 0 (:removed pruned)))))))

(deftest warm-persistent-latency-test
  (sup/live (ur/available?)
    (testing "50 warm calls over the persistent --json session complete rapidly"
      (let [h (bug/policy-hashes)]
        (is (true? (:ok? h))))
      (let [n 50
            dl-t (dl/new-tracker)
            tr-s (bug/default-repeat-state)
            dl-r {:tool/name "shell" :status :error :exit/code 1 :stderr "ECONNREFUSED"}
            timings-ms
            (vec
             (for [i (range n)]
               (let [t0 (System/nanoTime)
                     _ (if (even? i)
                         (bug/doom-loop-decision dl-t [dl-r])
                         (bug/repeat-decision tr-s "read_file" {:path "a.clj" :line i}))
                     t1 (System/nanoTime)]
                 (/ (double (- t1 t0)) 1000000.0))))
            sorted (vec (sort timings-ms))
            median-ms (nth sorted (quot n 2))
            p95-ms (nth sorted (int (* 0.95 (dec n))))
            min-ms (first sorted)
            max-ms (last sorted)]
        (println (format "[blood_unison_guards] warm latency (%d calls): median=%.3fms p95=%.3fms min=%.3fms max=%.3fms"
                         n median-ms p95-ms min-ms max-ms))
        (is (< median-ms 100.0)
            (str "expected warm persistent median latency < 100ms, got " median-ms "ms"))))))
