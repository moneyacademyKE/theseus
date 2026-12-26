(ns bb-agent.v200-ultraflagship-test
  "Verification suite for Ultraflagship v2.0.0 (ADR 0201 — Living Babashka RDD Supercomputer):
   1. Virtual-Thread parallel `sci/fork` speculative universe evaluator (`speculative.clj` + `repl_eval`)
   2. Atomic multi-file lossless `rewrite-clj` AST transactions (`ast_tx.clj` + `clj_edit op=tx`)
   3. Sub-millisecond persistent per-session warm SCI sandbox (`warm_eval.clj` + `bb_eval warm=true`)
   4. Self-healing compaction anchor probe validator (`compression/validate-and-heal-compaction`)"
  (:require [babashka.fs :as fs]
            [bb-agent.clj-edit :as clj-edit]
            [bb-agent.compression :as compression]
            [bb-agent.repl :as repl]
            [bb-agent.speculative :as spec]
            [bb-agent.tool.bb-eval :as bb-eval]
            [bb-agent.warm-eval :as warm]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest speculative-sci-fork-verifies-competing-implementations-in-parallel-on-virtual-threads
  (testing "isolated sci/fork universes run concurrently on JDK 25 virtual threads and rank winners"
    (let [res (repl/run-repl-tool!
               {:action "speculate"
                :setup "(def target-inputs [0 1 5 10])"
                :candidates [{:id "buggy" :code "(defn sq [n] (+ n n))"}
                             {:id "correct-fast" :code "(defn sq [n] (* n n))"}
                             {:id "throws" :code "(defn sq [n] (/ 1 0)) (sq 1)"}
                             {:id "correct-loop" :code "(defn sq [n] (reduce + 0 (repeat n n)))"}]
                :verify "(every? #(= (* % %) (sq %)) target-inputs)"})]
      (is (= :ok (:status res)) (pr-str res))
      (is (true? (:virtual-threads? res)) "must execute on JDK 25 Virtual Threads")
      (is (= 2 (:verified-count res)))
      (is (= 4 (:total-candidates res)))
      (is (#{"correct-fast" "correct-loop"} (:winner res)))
      (let [by-id (into {} (map (juxt :id identity) (:leaderboard res)))]
        (is (false? (:verified? (get by-id "buggy"))))
        (is (false? (:ok? (get by-id "throws"))))
        (is (true? (:verified? (get by-id "correct-fast")))))))
  (testing "sibling forks are completely isolated (defs in one branch never leak to another)"
    (let [res (spec/speculate!
               {:setup "(def shared 10)"
                :candidates [{:id "a" :code "(def secret 1) (+ shared secret)"}
                             {:id "b" :code "(if (resolve 'secret) :leaked (+ shared 2))"}]
                :verify "true"})
          by-id (into {} (map (juxt :id identity) (:leaderboard res)))]
      (is (= "11" (:value (get by-id "a"))))
      (is (= "12" (:value (get by-id "b"))) "branch b must never observe branch a's def")))
  (testing "mutable setup atoms are isolated per universe and winner is solo-reconfirmed (bd-e174)"
    (let [res (spec/speculate!
               {:setup "(def n (atom 0))"
                :candidates [{:id "inc" :code "(swap! n inc)"}
                             {:id "noop" :code "(Thread/sleep 20) @n"}]
                :verify "(= 1 @n)"})
          by-id (into {} (map (juxt :id identity) (:leaderboard res)))]
      (is (= "inc" (:winner res)))
      (is (true? (:winner-confirmed? res)))
      (is (true? (:selection-decisive? res)))
      (is (= 1 (:verified-count res)))
      (is (true? (:reconfirmed? (get by-id "inc"))))
      (is (false? (:verified? (get by-id "noop")))
          "noop candidate must never inherit sibling's atom mutation"))))

(deftest atomic-multi-file-ast-tx-commits-all-or-nothing-and-preserves-comments
  (let [ws (str (fs/create-temp-dir {:prefix "theseus-v200-asttx-"}))]
    (try
      (let [f1 (str (fs/path ws "src" "demo" "a.clj"))
            f2 (str (fs/path ws "src" "demo" "b.clj"))
            orig1 "(ns demo.a)\n;; keep-comment-a\n(defn alpha [x] (+ x 1))\n"
            orig2 "(ns demo.b)\n;; keep-comment-b\n(defn beta [y] (* y 2))\n"]
        (fs/create-dirs (fs/parent f1))
        (spit f1 orig1)
        (spit f2 orig2)
        (testing "if file 2 fails pre-commit verification, file 1 is NEVER modified on disk"
          (let [bad-res (clj-edit/clj-edit!
                         {:op "tx"
                          :cwd ws
                          :reload? false
                          :edits [{:path f1 :op "replace_form" :symbol "alpha" :form "(defn alpha [x] (+ x 10))"}
                                  {:path f2 :op "replace_form" :symbol "beta" :form "(defn beta [y] (unresolved-boom y))"}]})]
            (is (= :error (:status bad-res)) (pr-str bad-res))
            (is (false? (:committed? bad-res)))
            (is (= orig1 (slurp f1)) "file 1 must remain completely untouched on tx abort")
            (is (= orig2 (slurp f2)))))
        (testing "dry_run validates both files without touching disk"
          (let [dry (clj-edit/clj-edit!
                     {:op "tx" :cwd ws :dry_run true :reload? false
                      :edits [{:path f1 :op "replace_form" :symbol "alpha" :form "(defn alpha [x] (+ x 10))"}
                              {:path f2 :op "replace_form" :symbol "beta" :form "(defn beta [y] (* y 3))"}]})]
            (is (= :ok (:status dry)) (pr-str dry))
            (is (true? (:dry-run? dry)))
            (is (false? (:committed? dry)))
            (is (= orig1 (slurp f1)))))
        (testing "valid multi-file tx commits atomically and preserves all comments"
          (let [ok (clj-edit/clj-edit!
                    {:op "tx" :cwd ws :reload? false
                     :edits [{:path f1 :op "replace_form" :symbol "alpha" :form "(defn alpha [x] (+ x 10))"}
                             {:path f2 :op "replace_form" :symbol "beta" :form "(defn beta [y] (* y 3))"}]})]
            (is (= :ok (:status ok)) (pr-str ok))
            (is (true? (:committed? ok)))
            (is (str/includes? (slurp f1) ";; keep-comment-a"))
            (is (str/includes? (slurp f1) "(+ x 10)"))
            (is (str/includes? (slurp f2) ";; keep-comment-b"))
            (is (str/includes? (slurp f2) "(* y 3)")))))
      (finally
        (fs/delete-tree ws)))))

(deftest warm-in-process-bb-eval-preserves-state-across-calls-and-isolates-sessions
  (let [s1 "warm-test-s1"
        s2 "warm-test-s2"]
    (try
      (warm/reset-session! s1)
      (warm/reset-session! s2)
      (let [r1 (bb-eval/run-bb-eval! {:warm true :session/id s1 :code "(def answer 41) (println \"hi\") answer"})
            r2 (bb-eval/run-bb-eval! {:warm true :session/id s1 :code "(inc answer)"})
            r3 (bb-eval/run-bb-eval! {:warm true :session/id s2 :code "(if (resolve 'answer) :leaked :isolated)"})]
        (is (= :ok (:status r1)) (pr-str r1))
        (is (true? (:warm? r1)))
        (is (= "hi\n" (:stdout r1)))
        (is (= :ok (:status r2)) (pr-str r2))
        (is (= "42" (:value r2)) "session s1 must retain defs across calls")
        (is (= 2 (:eval-count r2)))
        (is (= ":isolated" (:value r3)) "session s2 must stay completely isolated from s1"))
      (finally
        (warm/reset-session! s1)
        (warm/reset-session! s2)))))

(deftest compaction-probe-self-heals-dropped-file-and-failure-anchors
  (let [msg {:role :system :content "[Compacted summary]\nWorked on refactoring."}
        mem {:files ["src/bb_agent/speculative.clj" "src/bb_agent/ast_tx.clj"]
             :failed ["shell (error): exit 1"]}
        {:keys [message healed-anchors]} (compression/validate-and-heal-compaction msg mem)]
    (is (= 3 (count healed-anchors)))
    (is (str/includes? (:content message) "[Anchor Self-Heal"))
    (is (str/includes? (:content message) "src/bb_agent/speculative.clj"))
    (is (str/includes? (:content message) "shell (error): exit 1"))
    (let [{:keys [healed-anchors]} (compression/validate-and-heal-compaction message mem)]
      (is (empty? healed-anchors) "already-present anchors are not re-appended"))))
