(ns bb-agent.v142-shell-env-hygiene-test
  "Red/Green TDD tests for v1.42.0 (ADR 0058):
   1. Shell child-process secret env scrubbing (sanitized-shell-env) + :timed-out? true provenance
   2. browser_cli SSRF guard parity in autonomy_wiring/pre-tool-gate"
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.config :as config]
            [bb-agent.tool :as tool]
            [bb-agent.tool.process :as tproc]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-v142-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest shell-env-sanitization-strips-secrets-and-preserves-safe-vars
  (testing "sanitized-shell-env drops LLM, bot, cloud, and password env vars while keeping PATH/HOME"
    (let [raw {"PATH" "/usr/bin:/bin"
               "HOME" "/Users/test"
               "LANG" "en_US.UTF-8"
               "OPENAI_API_KEY" "fake-openai"
               "ANTHROPIC_API_KEY" "fake-anth"
               "TELEGRAM_BOT_TOKEN" "fake-tg"
               "AWS_SECRET_ACCESS_KEY" "fake-aws"
               "THESEUS_WEB_PASSWORD" "fake-pw"
               "CUSTOM_API_KEY" "fake-custom"}
          clean (tproc/sanitized-shell-env raw)]
      (is (= "/usr/bin:/bin" (get clean "PATH")))
      (is (= "/Users/test" (get clean "HOME")))
      (is (= "en_US.UTF-8" (get clean "LANG")))
      (is (not (contains? clean "OPENAI_API_KEY")))
      (is (not (contains? clean "ANTHROPIC_API_KEY")))
      (is (not (contains? clean "TELEGRAM_BOT_TOKEN")))
      (is (not (contains? clean "AWS_SECRET_ACCESS_KEY")))
      (is (not (contains? clean "THESEUS_WEB_PASSWORD")))
      (is (not (contains? clean "CUSTOM_API_KEY")))))
  (testing "run-shell! sets :timed-out? true when command exceeds timeout-ms"
    (let [home (tmp-dir "tmo")]
      (with-redefs [config/home (constantly home)]
        (let [res (tool/handle-tool-request
                   {:tool/name "shell" :approval/policy :auto-all
                    :tool/args {:cmd "sleep 2" :cwd home :timeout-ms 100}}
                   {:session/id "s-tmo" :cwd home})]
          (is (= :error (:status res)))
          (is (true? (:timed-out? res))))))))

(deftest browser-cli-enforces-ssrf-guard-in-pre-tool-gate
  (testing "browser_cli targeting cloud metadata is blocked by :ssrf-guard"
    (let [gate (aw/pre-tool-gate
                {:tool/name "browser_cli"
                 :tool/args {:url "http://169.254.169.254/latest/meta-data/"}}
                {:session/id "s-bcli" :hooks/enabled? false})]
      (is (true? (:blocked? gate)))
      (is (= :ssrf-guard (:source gate)))))
  (testing "browser_cli targeting public https URL is allowed"
    (let [gate (aw/pre-tool-gate
                {:tool/name "browser_cli"
                 :tool/args {:url "https://example.com"}}
                {:session/id "s-bcli" :hooks/enabled? false})]
      (is (false? (:blocked? gate))))))
