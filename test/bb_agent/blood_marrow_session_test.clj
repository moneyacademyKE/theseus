(ns bb-agent.blood-marrow-session-test
  "Tests for persistent warm `bloodunison marrow --json` sessions."
  (:require [babashka.fs :as fs]
            [bb-agent.blood-codemode :as cm]
            [bb-agent.blood-marrow-session :as ms]
            [bb-agent.test-support :as sup]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures
  :each
  (fn [f]
    (try
      (f)
      (finally
        (ms/close-all!)))))

(deftest missing-binary-test
  (testing "absent binary returns structured :binary-missing without throwing"
    (let [r (ms/eval! "(+ 1 2)" {:session-id "missing-bin"
                                 :bin "/nonexistent/bloodunison-not-here"})]
      (is (false? (:ok? r)))
      (is (= :binary-missing (:error r)))
      (is (empty? (ms/sessions))))))

(deftest blank-line-test
  (testing "blank lines are never sent to the pipe"
    (let [r (ms/eval! "   \n" {:session-id "blank-test"})]
      (is (false? (:ok? r)))
      (is (true? (:skipped? r)))
      (is (empty? (ms/sessions))))))

(deftest parse-ndjson-line-test
  (testing "valid NDJSON normalizes to structured map"
    (let [r (ms/parse-ndjson-line
             "{\"ok\":true,\"output\":\"42\",\"error\":\"\",\"prompt\":\"marrow> \",\"escrow\":0}")]
      (is (= {:ok? true :output "42" :error "" :prompt "marrow> " :escrow 0} r))))
  (testing "malformed JSON returns structured error"
    (let [r (ms/parse-ndjson-line "{not json")]
      (is (false? (:ok? r)))
      (is (str/includes? (:error r) "invalid JSON")))))

(deftest codemode-marrow-eval-binding-test
  (testing "blood-codemode exposes marrow-eval! in bindings-map and helpers-doc"
    (let [bm (cm/bindings-map)]
      (is (fn? (get bm 'marrow-eval!)))
      (is (str/includes? cm/helpers-doc "marrow-eval!")))
    (with-redefs [ms/eval! (fn [expr opts] {:ok? true :output (str "stub:" expr) :opts opts})]
      (is (= {:ok? true :output "stub:(+ 1 2)" :opts {:session-id "cm-test"}}
             ((get (cm/bindings-map) 'marrow-eval!) "(+ 1 2)" {:session-id "cm-test"}))))))

(deftest live-marrow-session-roundtrip-test
  (sup/live (ms/available?)
    (let [opts {:session-id "live-roundtrip"}]
      (testing "define inc1 and inc2 persist across warm calls"
        (let [r1 (ms/eval! "(define inc1 (lam (x) (+ x 1)))" opts)
              r2 (ms/eval! "(define inc2 (lam (x) (inc1 (inc1 x))))" opts)
              r3 (ms/eval! "(inc2 40)" opts)]
          (is (true? (:ok? r1)) (pr-str r1))
          (is (true? (:ok? r2)) (pr-str r2))
          (is (true? (:ok? r3)) (pr-str r3))
          (is (= "42" (:output r3)))
          (is (= 0 (:escrow r3)))
          (is (number? (:ms r3)))))

      (testing "doc!, callers!, where!, xray! inspect live session defs"
        (let [d (ms/doc! 'inc1 opts)
              c (ms/callers! 'inc1 opts)
              w (ms/where! 'inc1 opts)
              x (ms/xray! 'inc2 opts)]
          (is (true? (:ok? d)) (pr-str d))
          (is (str/includes? (:output d) "inc1"))
          (is (str/includes? (:output d) "hash:"))
          (is (true? (:ok? c)) (pr-str c))
          (is (str/includes? (:output c) "inc2"))
          (is (true? (:ok? w)) (pr-str w))
          (is (str/includes? (:output w) "inc1"))
          (is (true? (:ok? x)) (pr-str x))
          (is (str/includes? (:output x) "inc2"))))

      (testing "break! arms breakpoint and traces hit"
        (let [b (ms/break! 'inc1 opts)
              hit (ms/eval! "(inc1 5)" opts)
              ub (ms/eval! ":unbreak inc1" opts)]
          (is (true? (:ok? b)) (pr-str b))
          (is (str/includes? (:output b) "inc1"))
          (is (true? (:ok? hit)) (pr-str hit))
          (is (str/includes? (:output hit) "[break] hit: inc1"))
          (is (str/includes? (:output hit) "6"))
          (is (true? (:ok? ub)) (pr-str ub))))

      (testing "load-file! loads a .bu file into the warm session"
        (let [tmp (fs/create-temp-file {:prefix "marrow-load-" :suffix ".bu"})]
          (try
            (spit (str tmp) "(define loaded-val 77)\n")
            (let [lr (ms/load-file! (str tmp) opts)
                  vr (ms/eval! "loaded-val" opts)]
              (is (true? (:ok? lr)) (pr-str lr))
              (is (true? (:ok? vr)) (pr-str vr))
              (is (= "77" (:output vr))))
            (finally
              (fs/delete-if-exists tmp)))))

      (testing "fork! and back! branch and return on a suspended ability"
        (let [susp (ms/eval! "(do State get)" opts)
              fk (ms/fork! opts)
              res (ms/eval! ":provide (lam (op args) 41)" opts)
              bk (ms/back! opts)
              ab (ms/eval! ":abort" opts)]
          (is (true? (:ok? susp)) (pr-str susp))
          (is (str/includes? (:prompt susp) "needs[State]"))
          (is (true? (:ok? fk)) (pr-str fk))
          (is (str/includes? (:output fk) "forked branch 1"))
          (is (true? (:ok? res)) (pr-str res))
          (is (str/includes? (:output res) "41"))
          (is (true? (:ok? bk)) (pr-str bk))
          (is (str/includes? (:output bk) "returned to parent branch"))
          (is (true? (:ok? ab)) (pr-str ab))))

      (testing "reset! clears session bindings and close! shuts down the process"
        (let [rs (ms/reset! opts)
              after (ms/eval! "inc1" opts)
              cl1 (ms/close! opts)
              cl2 (ms/close! opts)]
          (is (true? (:ok? rs)) (pr-str rs))
          (is (false? (:ok? after)) (pr-str after))
          (is (true? (:closed? cl1)))
          (is (true? (:already-closed? cl2)))
          (is (empty? (ms/sessions))))))))

(deftest live-warm-latency-50-calls-test
  (sup/live (ms/available?)
    (let [opts {:session-id "warm-latency-bench"}
          ;; Warm up process spawn + initial JIT/cache
          _ (ms/eval! "(define add1 (lam (x) (+ x 1)))" opts)
          results (mapv (fn [i] (ms/eval! (str "(add1 " i ")") opts)) (range 50))
          latencies (sort (mapv :ms results))
          n (count latencies)
          mn (first latencies)
          mx (last latencies)
          med (nth latencies (quot n 2))
          p95 (nth latencies (int (Math/floor (* 0.95 (dec n)))))]
      (println (format "marrow warm latency (n=%d): min=%.3fms median=%.3fms p95=%.3fms max=%.3fms"
                       n mn med p95 mx))
      (is (= 50 n))
      (is (every? :ok? results))
      (is (= "50" (:output (last results))))
      (ms/close! opts))))
