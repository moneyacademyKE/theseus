(ns bb-agent.repl-eval-ergonomics-test
  "Absence-gated regression tests for `repl_eval` ergonomics fixes (Bottleneck #5):
   1. Qualified test selector normalization (`ns/ns`, `ns-a/ns-b`, bare ns in `:vars`/`:var`).
   2. `:vars` without `:ns`/`:file` accepting `:code`/`:symbol` as namespace fallback,
      plus symbol-where-seq-expected guards so `Don't know how to create ISeq from: clojure.lang.Symbol`
      never escapes raw."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.repl :as repl]
            [bb-agent.repl-ops :as repl-ops]
            [bb-agent.repl-retest :as repl-retest]
            [bb-agent.repl-session :as repl-session]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest selected-test-vars-normalizes-ns-selectors-and-guards-symbols
  (testing "ns-a/ns-b, ns/ns, and bare namespace entries normalize to :ns-targets"
    (let [r1 (repl-ops/selected-test-vars ["ergo.alpha-test/ergo.beta-test"] nil nil)
          r2 (repl-ops/selected-test-vars ["ergo.beta-test/ergo.beta-test"] nil nil)
          r3 (repl-ops/selected-test-vars ["ergo.beta-test"] nil "ergo.alpha-test")
          r4 (repl-ops/selected-test-vars ["ergo.alpha-test" "ergo.beta-test"] nil nil)]
      (is (= "ergo.beta-test" (:ns r1)))
      (is (= ["ergo.beta-test"] (:ns-targets r1)))
      (is (nil? (:qualified r1)))
      (is (= ["ergo.beta-test"] (:ns-targets r2)))
      (is (= ["ergo.beta-test"] (:ns-targets r3)))
      (is (= ["ergo.alpha-test" "ergo.beta-test"] (:ns-targets r4)))))

  (testing "symbol passed to :vars or inside :vars never throws ISeq error"
    (let [r-sym (repl-ops/selected-test-vars 'ergo.beta-test/beta-ok-test nil nil)
          r-vec-sym (repl-ops/selected-test-vars ['ergo.beta-test/beta-ok-test 'other-ok] nil nil)
          r-ns-sym (repl-ops/selected-test-vars 'ergo.beta-test nil nil)
          r-bad (repl-ops/selected-test-vars 123 nil nil)]
      (is (= {:ns "ergo.beta-test" :qualified ["ergo.beta-test/beta-ok-test"]} r-sym))
      (is (= {:ns "ergo.beta-test"
              :qualified ["ergo.beta-test/beta-ok-test" "ergo.beta-test/other-ok"]}
             r-vec-sym))
      (is (= ["ergo.beta-test"] (:ns-targets r-ns-sym)))
      (is (string? (:error r-bad)))))

  (testing "retest target resolver guards non-sequential :vars symbol without throwing"
    (let [t (repl-retest/resolve-retest-target
             {:test/run-id "run-sym"
              :test/rerun {:vars 'ergo.beta-test/beta-ok-test}
              :test/selection {:ns "ergo.beta-test" :reload? true}}
             {})]
      (is (= :last-selection (:mode t)))))

  (testing "negative invariants for invalid :vars remain intact"
    (is (string? (:error (repl-ops/selected-test-vars [] nil "ergo.alpha-test"))))
    (is (string? (:error (repl-ops/selected-test-vars ["ergo.alpha-test/a" "other/b"] nil nil))))
    (is (string? (:error (repl-ops/selected-test-vars ["ergo.alpha-test/a" "a"] nil nil))))
    (is (string? (:error (repl-ops/selected-test-vars ["bare-var"] nil nil))))))

(deftest repl-eval-test-normalizes-ns-selectors-and-code-symbol-fallbacks-end-to-end
  (let [home (str (fs/create-temp-dir {:prefix "theseus-ergo-home-"}))
        ws (str (fs/create-temp-dir {:prefix "theseus-ergo-ws-"}))
        run #(repl/run-repl-tool! (merge {:cwd ws :session/id "ergo-sess"} %))]
    (try
      (fs/create-dirs (fs/path ws "test" "ergo"))
      (spit (str (fs/path ws "bb.edn")) (pr-str {:paths ["test"]}))
      (spit (str (fs/path ws "test" "ergo" "alpha_test.clj"))
            (str "(ns ergo.alpha-test (:require [clojure.test :refer [deftest is]]))\n"
                 "(deftest alpha-ok-test (is (= 1 1)))\n"))
      (spit (str (fs/path ws "test" "ergo" "beta_test.clj"))
            (str "(ns ergo.beta-test (:require [clojure.test :refer [deftest is]]))\n"
                 "(deftest beta-ok-test (is (= 2 (+ 1 1))))\n"
                 "(deftest beta-two-test (is (= 4 (* 2 2))))\n"))
      (with-redefs [config/home (constantly home)]
        (testing "ns-a/ns-b and ns/ns in :var and :vars resolve cleanly to namespace run"
          (doseq [args [{:action "test" :var "ergo.alpha-test/ergo.beta-test"}
                        {:action "test" :ns "ergo.alpha-test" :var "ergo.beta-test"}
                        {:action "test" :vars ["ergo.alpha-test/ergo.beta-test"]}
                        {:action "test" :ns "ergo.alpha-test" :vars ["ergo.beta-test"]}
                        {:action "test" :var "ergo.beta-test/ergo.beta-test"}
                        {:action "test" :vars ["ergo.beta-test"]}]]
            (let [r (run args)]
              (is (= :ok (:status r)) (str "failed for " (pr-str args) ": " (pr-str r)))
              (is (= "ergo.beta-test" (:test/ns r)))
              (is (= {:test 2 :pass 2 :fail 0 :error 0} (:test/summary r))))))

        (testing "multiple bare namespaces in :vars run all of them"
          (let [r (run {:action "test" :vars ["ergo.alpha-test" "ergo.beta-test"]})]
            (is (= :ok (:status r)) (pr-str r))
            (is (= {:test 3 :pass 3 :fail 0 :error 0} (:test/summary r)))
            (is (= ["ergo.alpha-test" "ergo.beta-test"] (:test/namespaces r)))))

        (testing "nonexistent ns-a/ns-b returns a crisp error with actionable hint"
          (let [r (run {:action "test" :var "ergo.alpha-test/ergo.no-such-test"})]
            (is (= :error (:status r)))
            (is (str/includes? (str (:error/message r)) "pass :ns"))))

        (testing ":vars without :ns/:file accepts :code or :symbol as namespace fallback"
          (let [r-code (run {:action "test" :vars ["beta-ok-test"] :code "ergo.beta-test"})
                r-sym-str (run {:action "test" :vars ["beta-ok-test"] :symbol "ergo.beta-test"})
                r-sym (run {:action "test" :vars ["beta-ok-test"] :symbol 'ergo.beta-test})
                r-bad-code (run {:action "test" :vars ["beta-ok-test"] :code "(+ 1 2)"})]
            (is (= :ok (:status r-code)) (pr-str r-code))
            (is (= {:test 1 :pass 1 :fail 0 :error 0} (:test/summary r-code)))
            (is (= :ok (:status r-sym-str)) (pr-str r-sym-str))
            (is (= {:test 1 :pass 1 :fail 0 :error 0} (:test/summary r-sym-str)))
            (is (= :ok (:status r-sym)) (pr-str r-sym))
            (is (= {:test 1 :pass 1 :fail 0 :error 0} (:test/summary r-sym)))
            (is (= :error (:status r-bad-code)))
            (is (str/includes? (str (:error/message r-bad-code)) ":vars needs a namespace"))))

        (testing "bare symbol passed to :vars executes cleanly instead of throwing ISeq"
          (let [r (run {:action "test" :vars 'ergo.beta-test/beta-ok-test})]
            (is (= :ok (:status r)) (pr-str r))
            (is (= {:test 1 :pass 1 :fail 0 :error 0} (:test/summary r))))))
      (finally
        (repl-session/stop-server! ws)
        (fs/delete-tree ws)
        (fs/delete-tree home)))))
