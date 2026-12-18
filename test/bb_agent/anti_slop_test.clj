(ns bb-agent.anti-slop-test
  "Red/green TDD suite for v1.10.0 Anti-Slop Quality Gates (30 features)."
  (:require [babashka.fs :as fs]
            [bb-agent.anti-slop :as anti-slop]
            [bb-agent.config :as config]
            [bb-agent.orchestrator :as orch]
            [bb-agent.telegram-intake :as intake]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- temp-dir []
  (let [d (str (fs/temp-dir) "/theseus-antislop-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest file-slop-detectors-catch-all-15-patterns-with-allowlist
  (let [bad-clj (str "(ns demo.slop)\n"
                     ";; TODO fix later\n"
                     "(defn oops []\n"
                     "  (prn :debug)\n"
                     "  (try (/ 1 0) " "(catch Exception _ " "nil))\n"
                     "  \"/Users/someone/secret/path\"\n"
                     "  \"" (str "sk-" (apply str (take 24 (cycle "TEST0123456789")))) "\")\n"
                     ";; (def a 1)\n;; (def b 2)\n;; (def c 3)\n;; (def d 4)\n"
                     "(defn dup []\n  (+ 1 1)\n  (+ 1 1)\n)\n")
        findings (anti-slop/detect-file-slop "src/demo/slop.clj" bad-clj)
        rules (set (map :rule findings))]
    (is (contains? rules :todo-placeholder))
    (is (contains? rules :debug-print))
    (is (contains? rules :empty-catch))
    (is (contains? rules :hardcoded-user-path))
    (is (contains? rules :hardcoded-secret))
    (is (contains? rules :dead-comment-block))
    (is (contains? rules :duplicate-line))
    (testing "ellipsis, stub, merge-conflict, unbalanced delimiter, and JS/CSS sinks"
      (let [js-findings (anti-slop/detect-file-slop
                         "web/js/bad.js"
                         (str "// " "... rest of code\n"
                              "eval('1');\nel.innerHTML = x;\n"
                              "// " (apply str (repeat 7 \<)) " HEAD\n"
                              "throw new Error('Not" "Implemented');\n"))
            js-rules (set (map :rule js-findings))
            css-findings (anti-slop/detect-file-slop
                          "web/css/bad.css"
                          ".a { color: #ff00aa !important; }\n")
            css-rules (set (map :rule css-findings))
            clj-unbal (anti-slop/detect-file-slop "src/bad.clj" "(defn x [] (+ 1 2")]
        (is (contains? js-rules :ellipsis-leak))
        (is (contains? js-rules :unsafe-js-sink))
        (is (contains? js-rules :merge-conflict))
        (is (contains? js-rules :stub-body))
        (is (contains? css-rules :css-magic-hex))
        (is (contains? css-rules :css-important))
        (is (some #(= :unbalanced-delimiters (:rule %)) clj-unbal))))
    (testing "anti-slop:allow suppresses only named rule on that line"
      (let [allowed (anti-slop/detect-file-slop
                     "src/ok.clj"
                     "(prn :ok) ;; anti-slop:allow debug-print\n")]
        (is (empty? allowed))))))

(deftest diff-and-claim-verification-gates
  (testing "diff audit catches missing tests, assertion weakening, bloat, suppressions, binaries"
    (let [sample-diff (str "diff --git a/src/foo.clj b/src/foo.clj\n"
                           "+++ b/src/foo.clj\n"
                           "+ ;; :level :off\n"
                           (apply str (repeat 85 "+ (def line-x 1)\n"))
                           "diff --git a/test/foo_test.clj b/test/foo_test.clj\n"
                           "- (is (= 1 1))\n"
                           "- (is (= 2 2))\n"
                           "+ (is true)\n")
          audit (anti-slop/audit-diff sample-diff {:changed-files ["src/foo.clj" "build/app.bin"]
                                                   :claim :refactor})
          rules (set (map :rule (:findings audit)))]
      (is (contains? rules :assertion-weakening))
      (is (contains? rules :suppression-added))
      (is (contains? rules :binary-artifact-staged))
      (is (pos? (:score audit))))
    (let [no-tests (anti-slop/audit-diff "" {:changed-files ["src/bb_agent/x.clj"]})]
      (is (some #(= :missing-test-cochange (:rule %)) (:findings no-tests)))))
  (testing "claim verifier flags unbacked 'all tests pass' claims"
    (let [fake (anti-slop/audit-claim "All tests pass and everything works cleanly!" [])
          real (anti-slop/audit-claim "Ran bb test: 10 tests, 0 failures." [{:cmd "bb test" :exit 0}])]
      (is (not (:ok? fake)))
      (is (true? (:ok? real))))))

(deftest scan-paths-remediation-cli-and-self-audit
  (let [dir (temp-dir)]
    (spit (str dir "/dirty.clj") "(ns d)\n(defn f [] (prn 1))\n")
    (let [res (anti-slop/scan-paths [dir])
          prompt (anti-slop/remediation-prompt (:findings res))
          report (anti-slop/format-report res)]
      (is (= 1 (count (:findings res))))
      (is (str/includes? prompt "debug-print"))
      (is (str/includes? report "Anti-Slop Audit"))))
  (testing "self-check: src/bb_agent/anti_slop.clj must pass its own scan cleanly"
    (let [self-res (anti-slop/scan-paths ["src/bb_agent/anti_slop.clj"])]
      (is (true? (:ok? self-res)) (pr-str (:findings self-res)))))
  (testing "orchestrator & /antislop chat integration"
    (let [home (temp-dir)]
      (with-redefs [config/home (constantly home)]
        (is (= :anti-slop (intake/chat-command "/antislop")))
        (is (string? (intake/handle-chat-command :anti-slop "s1" "/antislop src/bb_agent/anti_slop.clj" nil nil)))
        (let [res (orch/run! "test slop gate"
                             {:run-id "slop-gate-1"
                              :phases [:implement]
                              :anti-slop? true
                              :anti-slop-paths ["src/bb_agent/anti_slop.clj"]
                              :run-agent (fn [_] {:ok? true :summary "impl"})
                              :run-gate (fn [_] {:ok? true :exit 0 :output "ok"})})]
          (is (= :done (:status res))))))))
