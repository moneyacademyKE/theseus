(ns bb-agent.repl-batch-test
  "Tests for Wave 1 batch `repl_eval` (`:codes` / `:batch`) and
   `write_file {:files [...]}` `:repl-gate` parity."
  (:require [bb-agent.repl :as repl]
            [bb-agent.repl-ops :as repl-ops]
            [clojure.test :refer [deftest is testing]]))

(defn- make-sticky-evaluator
  "In-process sticky evaluator keyed by [cwd session-id] so tests verify real
   sequential `def` carry-over and argument inheritance without spawning nREPL."
  []
  (let [sessions (atom {})
        calls (atom [])]
    {:calls calls
     :eval-fn (fn [{:keys [code cwd session-id] :as opts}]
                (swap! calls conj opts)
                (let [k [cwd session-id]
                      ns-obj (or (get @sessions k)
                                 (let [n (create-ns (gensym "repl-batch-test-"))]
                                   (binding [*ns* n] (refer-clojure))
                                   (swap! sessions assoc k n)
                                   n))]
                  (try
                    (let [v (binding [*ns* ns-obj]
                              (eval (read-string code)))]
                      {:ok? true
                       :mode :nrepl
                       :ms 1
                       :ns (or (:ns opts) (str (ns-name ns-obj)))
                       :value (pr-str v)})
                    (catch Exception e
                      {:ok? false
                       :mode :nrepl
                       :ms 1
                       :error (or (ex-message e) (str e))}))))}))

(deftest codes-batch-runs-sequentially-with-sticky-state-test
  (let [{:keys [calls eval-fn]} (make-sticky-evaluator)]
    (with-redefs [repl/eval-code! eval-fn
                  repl-ops/record-journal! (constantly true)]
      (let [res (repl/run-repl-tool!
                 {:codes ["(def x 10)" "(+ x 32)"]
                  :ns "my.app"
                  :cwd "/tmp/work"
                  :timeout_ms 7500
                  :session/id "sess-codes"})]
        (is (= :ok (:status res)))
        (is (true? (:batch? res)))
        (is (true? (:all-ok? res)))
        (is (= 2 (:count res)))
        (is (= 2 (count (:results res))))
        (is (= "42" (:value (second (:results res)))))
        (testing "top-level context is inherited by every step"
          (is (= 2 (count @calls)))
          (is (every? #(= "my.app" (:ns %)) @calls))
          (is (every? #(= "/tmp/work" (:cwd %)) @calls))
          (is (every? #(= 7500 (:timeout-ms %)) @calls))
          (is (every? #(= "sess-codes" (:session-id %)) @calls)))))))

(deftest batch-actions-run-sequentially-and-inherit-context-test
  (let [{:keys [calls eval-fn]} (make-sticky-evaluator)]
    (with-redefs [repl/eval-code! eval-fn
                  repl-ops/record-journal! (constantly true)]
      (let [res (repl/run-repl-tool!
                 {:batch [{:action "eval" :code "(do (def y 5) y)"}
                          {:action "eval" :code "(* y y)"}]
                  :cwd "/tmp/work"
                  :ns "my.app"
                  :timeout_ms 6000
                  :session/id "sess-batch"})]
        (is (= :ok (:status res)))
        (is (true? (:batch? res)))
        (is (true? (:all-ok? res)))
        (is (= 2 (:count res)))
        (is (= ["5" "25"] (mapv :value (:results res))))
        (is (= 2 (count @calls)))
        (is (every? #(= "/tmp/work" (:cwd %)) @calls))
        (is (every? #(= "sess-batch" (:session-id %)) @calls))))))

(deftest batch-fail-fast-true-vs-false-test
  (testing "fail_fast defaults to true, stops at index 1, and skips index 2"
    (let [{:keys [calls eval-fn]} (make-sticky-evaluator)]
      (with-redefs [repl/eval-code! eval-fn
                    repl-ops/record-journal! (constantly true)]
        (let [res (repl/run-repl-tool!
                   {:codes ["(+ 1 1)" "(/ 1 0)" "(+ 2 2)"]
                    :cwd "/tmp/work"
                    :session/id "sess-ff-true"})]
          (is (= :error (:status res)))
          (is (true? (:batch? res)))
          (is (false? (:all-ok? res)))
          (is (= 1 (:failed-index res)))
          (is (= 2 (:count res)))
          (is (= 2 (count (:results res))))
          (is (= 2 (count @calls)))
          (is (= :ok (:status (first (:results res)))))
          (is (= :error (:status (second (:results res)))))))))
  (testing "fail_fast false continues past step 1 error to step 2"
    (let [{:keys [calls eval-fn]} (make-sticky-evaluator)]
      (with-redefs [repl/eval-code! eval-fn
                    repl-ops/record-journal! (constantly true)]
        (let [res (repl/run-repl-tool!
                   {:batch [{:action "eval" :code "(+ 1 1)"}
                            {:action "eval" :code "(/ 1 0)"}
                            {:action "eval" :code "(+ 2 2)"}]
                    :fail_fast false
                    :cwd "/tmp/work"
                    :session/id "sess-ff-false"})]
          (is (= :error (:status res)))
          (is (true? (:batch? res)))
          (is (false? (:all-ok? res)))
          (is (= 1 (:failed-index res)))
          (is (= 3 (:count res)))
          (is (= 3 (count (:results res))))
          (is (= 3 (count @calls)))
          (is (= [:ok :error :ok] (mapv :status (:results res))))
          (is (= "4" (:value (nth (:results res) 2)))))))))

(deftest batch-validation-empty-over-limit-and-both-test
  (testing "empty :codes [] and :batch [] return :error"
    (let [r1 (repl/run-repl-tool! {:codes []})
          r2 (repl/run-repl-tool! {:batch []})]
      (is (= :error (:status r1)))
      (is (true? (:batch? r1)))
      (is (false? (:all-ok? r1)))
      (is (= 0 (:count r1)))
      (is (= :error (:status r2)))
      (is (true? (:batch? r2)))
      (is (false? (:all-ok? r2)))
      (is (= 0 (:count r2)))))
  (testing "more than 12 items returns :error"
    (let [r1 (repl/run-repl-tool! {:codes (vec (repeat 13 "(+ 1 1)"))})
          r2 (repl/run-repl-tool! {:batch (vec (repeat 13 {:action "eval" :code "(+ 1 1)"}))})]
      (is (= :error (:status r1)))
      (is (= :error (:status r2)))))
  (testing "providing both :codes and :batch returns :error"
    (let [r (repl/run-repl-tool! {:codes ["1"] :batch [{:action "eval" :code "1"}]})]
      (is (= :error (:status r))))))

(deftest write-file-batched-files-repl-gate-parity-test
  (let [cfg {:repl/enforce true :repl/evals (atom 0)}]
    (testing "write_file {:files [...]} blocks when any item targets production src/"
      (is (true? (repl/repl-gate-blocked? cfg "write_file" nil
                                          {:files [{:path "/tmp/ok.bb"}
                                                   {:path "src/foo/bar.clj"}]})))
      (is (true? (repl/repl-gate-blocked? cfg "write_file" nil
                                          {:files [{:path "/tmp/ok.bb"}
                                                   {:file_path "src/foo/bar.clj"}]})))
      (is (true? (repl/repl-gate-blocked? cfg "write_file" nil
                                          {:files [{:path "/tmp/ok.bb"}
                                                   {:filepath "src/foo/bar.clj"}]})))
      (is (true? (repl/repl-gate-blocked? cfg "write_file" nil
                                          {"files" [{"path" "/tmp/ok.bb"}
                                                    {"file_path" "src/foo/bar.clj"}]}))))
    (testing "write_file {:files [...]} allows when all items are exempt (tmp/test)"
      (is (false? (repl/repl-gate-blocked? cfg "write_file" nil
                                           {:files [{:path "/tmp/ok.bb"}
                                                    {:path "test/foo/bar_test.clj"}]})))
      (is (false? (repl/repl-gate-blocked? cfg "write_file" nil
                                           {:files [{:file_path "/tmp/ok.bb"}
                                                    {:filepath "test/foo/bar_test.clj"}]}))))))
