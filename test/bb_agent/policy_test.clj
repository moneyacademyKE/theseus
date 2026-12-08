(ns bb-agent.policy-test
  "Red/green TDD tests for v1.21.0 Declarative Permission Policy & Secret Firewall."
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [bb-agent.config :as config]
            [bb-agent.policy :as policy]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-policy-test-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest precedence-and-sandbox-profiles
  (let [ws (tmp-dir "ws")
        rules [{:id "allow-all-src" :decision :allow :tool "write_file" :path-glob "src/**"}
               {:id "ask-shell" :decision :ask :tool "shell"}
               {:id "deny-env" :decision :deny :tool "*" :path-glob "**/.env*"}]]
    (testing "deny always overrides allow even when allow appears earlier"
      (let [d (policy/evaluate-action rules {:workspace ws :tool "write_file" :path "src/.env.local"})]
        (is (= :deny (:decision d)))
        (is (= "deny-env" (:matched-rule d)))))
    (testing "allow permits normal workspace writes under rules"
      (let [d (policy/evaluate-action rules {:workspace ws :tool "write_file" :path "src/core.clj"})]
        (is (= :allow (:decision d)))))
    (testing "named sandbox profiles restrict tools deterministically"
      (is (= :deny (:decision (policy/evaluate-profile :strict-readonly {:workspace ws :tool "write_file" :path "src/a.clj"}))))
      (is (= :allow (:decision (policy/evaluate-profile :strict-readonly {:workspace ws :tool "read_file" :path "src/a.clj"}))))
      (is (= :deny (:decision (policy/evaluate-profile :workspace-write {:workspace ws :tool "write_file" :path "/etc/passwd"}))))
      (is (= :allow (:decision (policy/evaluate-profile :workspace-write {:workspace ws :tool "write_file" :path "src/ok.clj"})))))))

(deftest workspace-jail-blocks-traversal-and-symlink-escape
  (let [ws (tmp-dir "jail")
        outside (tmp-dir "outside")
        secret-file (str outside "/secret.txt")
        link-file (str ws "/escape-link.txt")]
    (spit secret-file "top-secret\n")
    (is (true? (:confined? (policy/check-workspace-jail ws (str ws "/ok.txt")))))
    (is (false? (:confined? (policy/check-workspace-jail ws "../../etc/passwd"))))
    (when (platform/symlinks-supported?)
      (fs/create-sym-link link-file secret-file)
      (is (false? (:confined? (policy/check-workspace-jail ws link-file)))))))

(deftest secret-firewall-detects-redacts-and-audits-safely
  (let [home (tmp-dir "home")
        fake-gh (str "ghp_" (apply str (repeat 24 "a")))
        fake-sk (str "sk-" "ant-api03-" (apply str (repeat 20 "Z")))
        text (str "export TOKEN=" fake-gh " API=" fake-sk)]
    (with-redefs [config/home (constantly home)]
      (let [scan (policy/scan-secrets text)]
        (is (true? (:blocked? scan)))
        (is (= 2 (count (:findings scan))))
        (is (not (str/includes? (:redacted scan) fake-gh)))
        (is (not (str/includes? (:redacted scan) fake-sk))))
      (is (false? (:blocked? (policy/scan-secrets text {:allowlist [fake-gh fake-sk]}))))
      (policy/record-audit! {:session "s1" :tool "shell" :decision :deny :reason "secret leak"})
      (is (= 1 (count (policy/read-audit 10)))))))

(deftest rule-auditor-and-profile-persistence
  (let [home (tmp-dir "persist")]
    (with-redefs [config/home (constantly home)]
      (policy/set-profile! "sess-1" :autonomous-safe)
      (is (= :autonomous-safe (policy/get-profile "sess-1")))
      (let [audit (policy/audit-rules [{:id "r1" :decision :allow :tool "shell"}
                                       {:id "r2" :decision :deny :tool "shell"}])]
        (is (= 1 (:shadowed-count audit)))
        (is (string? (policy/format-policy-report "sess-1")))))))
