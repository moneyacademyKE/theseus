(ns bb-agent.v141-ssrf-guard-test
  "Red/Green TDD tests for v1.41.0 (ADR 0057):
   1. Pure deterministic SSRF & URL scheme/egress guard (security/check-url-ssrf)
   2. Live enforcement in autonomy_wiring/pre-tool-gate for browser_read & a2a_task"
  (:require [bb-agent.autonomy-wiring :as aw]
            [bb-agent.security :as sec]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest ssrf-url-validator-blocks-schemes-metadata-private-and-loopback
  (testing "allows normal public https and http URLs"
    (is (true? (:allowed? (sec/check-url-ssrf "https://example.com/docs"))))
    (is (true? (:allowed? (sec/check-url-ssrf "http://news.ycombinator.com")))))
  (testing "blocks non-HTTP schemes"
    (is (false? (:allowed? (sec/check-url-ssrf "file:///etc/passwd"))))
    (is (false? (:allowed? (sec/check-url-ssrf "gopher://127.0.0.1:6379/")))))
  (testing "blocks cloud metadata and link-local addresses"
    (is (false? (:allowed? (sec/check-url-ssrf "http://169.254.169.254/latest/meta-data/"))))
    (is (false? (:allowed? (sec/check-url-ssrf "http://metadata.google.internal/computeMetadata/v1/")))))
  (testing "blocks RFC 1918 private subnets and 0.0.0.0"
    (is (false? (:allowed? (sec/check-url-ssrf "http://10.0.0.5/admin"))))
    (is (false? (:allowed? (sec/check-url-ssrf "http://192.168.1.1/"))))
    (is (false? (:allowed? (sec/check-url-ssrf "http://172.16.4.2/"))))
    (is (false? (:allowed? (sec/check-url-ssrf "http://0.0.0.0:8080/")))))
  (testing "blocks loopback by default, allows when :allow-localhost? true"
    (is (false? (:allowed? (sec/check-url-ssrf "http://127.0.0.1:7777/api/health"))))
    (is (false? (:allowed? (sec/check-url-ssrf "http://localhost:3000"))))
    (is (true? (:allowed? (sec/check-url-ssrf "http://localhost:3000" {:allow-localhost? true}))))))

(deftest pre-tool-gate-enforces-ssrf-guard-on-external-url-tools
  (testing "browser_read targeting cloud metadata is blocked with :source :ssrf-guard"
    (let [gate (aw/pre-tool-gate
                {:tool/name "browser_read"
                 :tool/args {:url "http://169.254.169.254/latest/meta-data/"}}
                {:session/id "s-ssrf" :hooks/enabled? false})]
      (is (true? (:blocked? gate)))
      (is (= :ssrf-guard (:source gate)))
      (is (str/includes? (str/lower-case (:reason gate)) "ssrf"))))
  (testing "a2a_task targeting RFC 1918 private IP is blocked"
    (let [gate (aw/pre-tool-gate
                {:tool/name "a2a_task"
                 :tool/args {:endpoint "http://10.20.30.40/a2a"}}
                {:session/id "s-ssrf" :hooks/enabled? false})]
      (is (true? (:blocked? gate)))
      (is (= :ssrf-guard (:source gate)))))
  (testing "browser_read targeting public https URL passes SSRF guard"
    (let [gate (aw/pre-tool-gate
                {:tool/name "browser_read"
                 :tool/args {:url "https://example.com"}}
                {:session/id "s-ssrf" :hooks/enabled? false})]
      (is (false? (:blocked? gate))))))
