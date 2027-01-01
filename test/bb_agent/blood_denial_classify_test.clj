(ns bb-agent.blood-denial-classify-test
  "Parity, abstention, and benchmark suite for the native Blood denial
   message classifier against `infer-denial-attribution-clj`."
  (:require [bb-agent.blood-denial-classify :as bdc]
            [bb-agent.tool-telemetry :as tt]
            [clojure.test :refer [deftest is]]))

(def ^:private file-tool "write_file")
(def ^:private shell-tool "shell")
(def ^:private other-tool "job_output")

(def ^:private cases
  "70+ rows covering all 10 classes, precedence, flag gating, case folding,
   separators, word boundaries, negatives, and non-ASCII abstention."
  [[other-tool "Cannot write to protected path /etc/hosts" 1]
   [other-tool "PROTECTED_PATH denied" 1]
   [other-tool "Protected__Path" 1]
   [other-tool "protected - path" 1]
   [other-tool "outside the workspace root" 1]
   [other-tool "outsideworkspace" 1]
   [other-tool "outside the\nworkspace" 0]
   [other-tool "forbidden_path" 1]
   [other-tool "with forbidden path" 1]
   [file-tool "denied path" 1]
   [file-tool "this path is blocked" 1]
   [other-tool "denied path" 0]
   [file-tool "filepath" 0]
   [file-tool "my_path_here" 0]
   [other-tool "Blocked by constitution rule" 2]
   [other-tool "CONSTITUTION" 2]
   [other-tool "anti-constitutional" 2]
   [other-tool "Approval timed out after 60s" 3]
   [other-tool "time out" 3]
   [other-tool "TIMED-OUT" 3]
   [other-tool "timed_out" 3]
   [other-tool "prefix timeout suffix" 3]
   [other-tool "timedout" 3]
   [other-tool "timeouts" 0]
   [other-tool "No approver available" 4]
   [other-tool "no approver" 4]
   [other-tool "NO   APPROVERS" 0]
   [other-tool "no\tapprover" 4]
   [other-tool "no\napprover" 4]
   [other-tool "no_approver" 0]
   [other-tool "tool is dormant" 5]
   [other-tool "DORMANT" 5]
   [other-tool "dormant_tool" 0]
   [other-tool "not enabled in this deployment" 5]
   [other-tool "NOT ENABLED IN THIS DEPLOYMENT" 5]
   [other-tool "repl gate blocked" 6]
   [other-tool "repl-gate" 6]
   [other-tool "REPL_GATE" 6]
   [other-tool "repl_eval is disabled" 6]
   [other-tool "REPL_EVAL" 6]
   [other-tool "repl   gate" 6]
   [other-tool "SSRF blocked" 7]
   [other-tool "ssrf-guard" 7]
   [other-tool "secret-firewall denied" 8]
   [other-tool "SECRET FIREWALL" 8]
   [other-tool "secret__firewall" 8]
   [other-tool "secret-firewalled" 8]
   [other-tool "circuit_breaker open" 9]
   [other-tool "CIRCUIT - BREAKER" 9]
   [shell-tool "unsafe command" 10]
   [shell-tool "UNSAFE" 10]
   [shell-tool "catastrophic shell" 10]
   [shell-tool "Catastrophic" 10]
   [other-tool "unsafe command" 0]
   [other-tool "catastrophic" 0]
   [file-tool "unsafe command" 0]
   [shell-tool "denied" 0]
   [other-tool "denied" 0]
   [shell-tool "protected path + constitution + timed out + no approver + dormant + repl_gate + ssrf + secret firewall + circuit breaker + unsafe" 1]
   [shell-tool "constitution + timed out + no approver + dormant + repl_gate + ssrf + secret firewall + circuit breaker + unsafe" 2]
   [shell-tool "timed out + no approver + dormant + repl_gate + ssrf + secret firewall + circuit breaker + unsafe" 3]
   [shell-tool "no approver + dormant + repl_gate + ssrf + secret firewall + circuit breaker + unsafe" 4]
   [shell-tool "dormant + repl_gate + ssrf + secret firewall + circuit breaker + unsafe" 5]
   [shell-tool "repl_gate + ssrf + secret firewall + circuit breaker + unsafe" 6]
   [shell-tool "ssrf + secret firewall + circuit breaker + unsafe" 7]
   [shell-tool "secret firewall + circuit breaker + unsafe" 8]
   [shell-tool "circuit breaker + unsafe" 9]
   [file-tool "constitution + path" 1]
   [file-tool "ssrf + path" 1]
   [other-tool "constitution \u2014 timed out" ::bdc/unavailable]
   [other-tool "no approver \u00A0 dormant" ::bdc/unavailable]
   [other-tool "outside \u2028 workspace" ::bdc/unavailable]
   [other-tool "plain \u00E9" ::bdc/unavailable]
   [shell-tool "unsafe \u00E9" ::bdc/unavailable]])

(defn- mk-res [tool msg]
  {:status :denied :tool/name tool :executed? false :error/message msg})

(deftest native-library-is-live-test
  (is (bdc/ffi-available?) "libblood_denial_classify.dylib must be installed"))

(deftest parity-across-all-classes-and-flags-test
  (is (>= (count cases) 50))
  (doseq [[tool msg expected] cases]
    (let [flags (bit-or (if (#{"read_file" "write_file" "edit_file"
                               "clj_edit" "list_files" "search"} tool) 1 0)
                        (if (= "shell" tool) 2 0))
          code (bdc/classify msg flags)
          native (tt/infer-denial-attribution (mk-res tool msg))
          clj (tt/infer-denial-attribution-clj (mk-res tool msg))]
      (is (= expected code) (str "code for " tool " / " msg))
      (is (= clj native) (str "parity for " tool " / " msg))
      (is (some? (:denial/rule native)))
      (is (some? (:denial/category native))))))

(deftest non-ascii-exact-clojure-parity-test
  (doseq [msg ["constitution \u2014 timed out"
               "outside \u2014 workspace"
               "secret-firewall \u2018quoted\u2019"
               "no approver \u00A0"
               "\u00E9"]]
    (let [res (mk-res shell-tool msg)]
      (is (= ::bdc/unavailable (bdc/classify msg 3)))
      (is (= (tt/infer-denial-attribution-clj res)
             (tt/infer-denial-attribution res))))))

(deftest source-keywords-partial-overrides-and-non-denied-test
  (doseq [res [{:status :denied :tool/name "shell" :denial/source :approval}
               {:status :denied :tool/name "shell" :denial/source :approval
                :error/message "Approval timed out"}
               {:status :denied :tool/name "read_file" :denial/source :protected-path}
               {:status :denied :tool/name "shell" :denial/source :codemode-lock}
               {:status :denied :tool/name "shell" :denial/source :mode-fence}
               {:status :denied :tool/name "shell" :denial/source :custom-source}
               {:status :denied :tool/name "shell" :error/message "blocked"
                :denial/rule "explicit.rule"}
               {:status :denied :tool/name "shell" :error/message "blocked"
                :denial/category "explicit"}
               {:status :denied :tool/name "shell" :error/message "constitution"
                :denial/rule "explicit.rule" :denial/category "explicit"}
               {:status :ok :executed? true :tool/name "shell"}]]
    (is (= (tt/infer-denial-attribution-clj res)
           (tt/infer-denial-attribution res))
        (str "parity for " res))))

(deftest benchmark-native-vs-clojure-test
  (let [short-msg "secret-firewall denied"
        long-msg (str "prefix padding "
                      (apply str (repeat 700 "aaaaaaaaaaaaaaaa "))
                      "secret-firewall denied "
                      (apply str (repeat 120 "bbbbbbbbbbbbbbbb ")))
        _ (is (< 10000 (count long-msg)) "long message is ~10KB")
        bench (fn [msg tool]
                (let [res (mk-res tool msg)
                      n 500
                      _ (tt/infer-denial-attribution-clj res)
                      _ (tt/infer-denial-attribution res)
                      t0 (System/nanoTime)
                      _ (dotimes [_ n] (tt/infer-denial-attribution-clj res))
                      clj-ms (/ (- (System/nanoTime) t0) 1e6)
                      t1 (System/nanoTime)
                      _ (dotimes [_ n] (tt/infer-denial-attribution res))
                      native-ms (/ (- (System/nanoTime) t1) 1e6)]
                  {:clj-ms clj-ms :native-ms native-ms
                   :speedup (/ clj-ms native-ms)}))]
    (doseq [[label msg tool] [["short" short-msg other-tool]
                              ["~10KB" long-msg other-tool]]
            :let [{:keys [clj-ms native-ms speedup]} (bench msg tool)]]
      (is (= (tt/infer-denial-attribution (mk-res tool msg))
             (tt/infer-denial-attribution-clj (mk-res tool msg))))
      (println (format "BENCH %s: clj=%.2fms native=%.2fms speedup=%.2fx"
                       label clj-ms native-ms speedup)))))
