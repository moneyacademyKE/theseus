(ns bb-agent.tool-telemetry-attribution-test
  "Regression tests for Bottlenecks #1b & #4 in `bb-agent.tool`:
   - Every denied tool call records non-nil `:denial/rule` and `:denial/category`
     in `usage.edn` (preserving explicit values when present).
   - `job_output` normal lifecycle statuses (`:running`, `:done`, `:killed`,
     `:finished-no-exit-code`) record `:tool/status :ok` and `:ok true` in
     `usage/tool-event!` without mutating the returned result map."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.tool :as tool]
            [bb-agent.usage :as usage]
            [clojure.test :refer [deftest is testing]]))

(deftest infer-denial-attribution-covers-all-known-sources-test
  (testing "known denial sources infer clean non-nil keyword rule and category"
    (doseq [[src expected-rule expected-cat]
            [[:approval         :approval/rejected          :approval]
             [:no-approver      :approval/no-approver       :approval]
             [:dormant          :tool/dormant               :capability]
             [:codemode-lock    :codemode/locked            :mode]
             [:shell-batch-gate :efficiency/shell-batch-gate :efficiency]
             [:plan-gate        :plan-gate/no-active-plan   :gate]
             [:plan-manifest    :plan-manifest/out-of-scope :gate]
             [:repl-gate        :repl-gate/unverified       :gate]
             [:skill-gate       :skill-gate/unreviewed      :gate]
             [:taint            :security/taint-gate        :security]
             [:mode-fence       :mode/fence                 :mode]
             [:tool-breaker     :reliability/circuit-breaker :reliability]
             [:shell-safety     :security/shell-safety      :security]
             [:secret-firewall  :security/secret-firewall   :security]
             [:ssrf-guard       :security/ssrf-guard        :security]
             [:policy-deny      :policy/denied              :policy]
             [:hook-block       :hook/blocked               :hook]
             [:direction-forbid :rules/direction-forbid     :rules]
             [:constitution     :constitution/blocked       :constitution]
             [:protected-path   :security/protected-path    :security]]]
      (let [res (tool/infer-denial-attribution
                 {:tool/name "shell"
                  :status :denied
                  :executed? false
                  :denial/source src
                  :error/message "denied"})]
        (is (= expected-rule (:denial/rule res)) (str "rule for " src))
        (is (= expected-cat (:denial/category res)) (str "category for " src)))))

  (testing "approval timeout is distinguished from generic approval rejection"
    (let [res (tool/infer-denial-attribution
               {:tool/name "shell"
                :status :denied
                :denial/source :approval
                :error/message "Approval timed out after 60s"})]
      (is (= :approval/timeout (:denial/rule res)))
      (is (= :approval (:denial/category res)))))

  (testing "nil-source denials infer from message/tool and always fall back cleanly"
    (let [prot (tool/infer-denial-attribution
                {:tool/name "write_file" :status :denied
                 :error/message "Cannot write to protected path /etc/hosts"})
          const (tool/infer-denial-attribution
                 {:tool/name "shell" :status :denied
                  :error/message "Blocked by constitution rule"})
          bare (tool/infer-denial-attribution
                {:tool/name "shell" :status :denied
                 :error/message "Denied"})]
      (is (= :security/protected-path (:denial/rule prot)))
      (is (= :security (:denial/category prot)))
      (is (= :constitution/blocked (:denial/rule const)))
      (is (= :constitution (:denial/category const)))
      (is (= :policy/denied (:denial/rule bare)))
      (is (= :policy (:denial/category bare)))))

  (testing "explicit rule and category are preserved verbatim"
    (let [res (tool/infer-denial-attribution
               {:tool/name "write_file"
                :status :denied
                :denial/source :approval
                :denial/rule "write_file.mutating"
                :denial/category "mutating"
                :error/message "explicit"})]
      (is (= "write_file.mutating" (:denial/rule res)))
      (is (= "mutating" (:denial/category res)))))

  (testing "non-denied results pass through untouched"
    (let [ok {:tool/name "read_file" :status :ok :executed? true}
          err {:tool/name "shell" :status :error :executed? true :error/message "boom"}]
      (is (= ok (tool/infer-denial-attribution ok)))
      (is (= err (tool/infer-denial-attribution err))))))

(deftest handle-tool-request-denials-always-log-attribution-test
  (let [home (fs/create-temp-dir {:prefix "tool-denial-attr-test-"})]
    (with-redefs [config/home (fn [] (str home))]
      (testing "no-approver denial logs non-nil rule and category"
        (let [res (tool/handle-tool-request
                   {:tool/name "shell"
                    :tool/args {:cmd "echo hi"}
                    :session/id "attr-s1"}
                   {:approval/mode :ask})
              ev (last (usage/load-events))]
          (is (= :denied (:status res)))
          (is (= :approval/no-approver (:denial/rule res)))
          (is (= :approval (:denial/category res)))
          (is (= :denied (:tool/status ev)))
          (is (false? (:ok ev)))
          (is (= :approval/no-approver (:denial/rule ev)))
          (is (= :approval (:denial/category ev)))))

      (testing "rejected approval logs :approval/rejected"
        (let [res (tool/handle-tool-request
                   {:tool/name "shell"
                    :tool/args {:cmd "echo hi"}
                    :session/id "attr-s2"}
                   {:approval/mode :ask
                    :approval/ask (constantly :denied)})
              ev (last (usage/load-events))]
          (is (= :denied (:status res)))
          (is (= :approval/rejected (:denial/rule ev)))
          (is (= :approval (:denial/category ev)))))

      (testing "mode-fence denial logs :mode/fence and :mode"
        (let [res (tool/handle-tool-request
                   {:tool/name "write_file"
                    :tool/args {:path "foo.txt" :content "x"}
                    :session/id "attr-s3"}
                   {:approval/mode :auto-all
                    :mode :ask})
              ev (last (usage/load-events))]
          (is (= :denied (:status res)))
          (is (= :mode/fence (:denial/rule ev)))
          (is (= :mode (:denial/category ev)))))

      (testing "codemode-lock denial logs :codemode/locked and :mode"
        (let [res (tool/handle-tool-request
                   {:tool/name "shell"
                    :tool/args {:cmd "echo hi"}
                    :session/id "attr-s4"}
                   {:approval/mode :auto-all
                    :tools/mode :codemode})
              ev (last (usage/load-events))]
          (is (= :denied (:status res)))
          (is (= :codemode/locked (:denial/rule ev)))
          (is (= :mode (:denial/category ev)))))

      (testing "every recorded denial event in usage ledger has non-nil rule & category"
        (let [denials (filter #(= :denied (:tool/status %)) (usage/load-events))]
          (is (>= (count denials) 4))
          (is (every? #(some? (:denial/rule %)) denials))
          (is (every? #(some? (:denial/category %)) denials)))))))

(deftest job-output-lifecycle-statuses-record-ok-telemetry-without-mutating-result-test
  (let [home (fs/create-temp-dir {:prefix "job-output-telemetry-test-"})]
    (with-redefs [config/home (fn [] (str home))]
      (testing "normal job_output lifecycle statuses record :tool/status :ok and :ok true"
        (doseq [st [:running :done :killed :finished-no-exit-code]]
          (with-redefs [tool/execute-tool-request
                        (fn [_req]
                          {:tool/name "job_output"
                           :status st
                           :executed? true
                           :job/id "sh-test-1"
                           :stdout "hello"})]
            (let [res (tool/handle-tool-request
                       {:tool/name "job_output"
                        :tool/args {:id "sh-test-1"}
                        :session/id (str "job-ok-" (name st))}
                       {:approval/mode :auto-all})
                  ev (last (usage/load-events))]
              (is (= st (:status res))
                  (str "returned result map must keep lifecycle status " st))
              (is (= "job_output" (:tool/name ev)))
              (is (= :ok (:tool/status ev))
                  (str "telemetry status must be :ok for lifecycle status " st))
              (is (true? (:ok ev))
                  (str "telemetry :ok must be true for lifecycle status " st))))))

      (testing "genuine job_output errors still record :tool/status :error and :ok false"
        (let [res (tool/handle-tool-request
                   {:tool/name "job_output"
                    :tool/args {:id "sh-does-not-exist"}
                    :session/id "job-err-1"}
                   {:approval/mode :auto-all})
              ev (last (usage/load-events))]
          (is (= :error (:status res)))
          (is (= :error (:tool/status ev)))
          (is (false? (:ok ev))))))))
