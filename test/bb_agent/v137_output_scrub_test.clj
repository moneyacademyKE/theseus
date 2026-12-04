(ns bb-agent.v137-output-scrub-test
  "Red/Green TDD tests for v1.37.0 (ADR 0053):
   1. Post-tool output secret scrubbing middleware before ACI offload & LLM return"
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.config :as config]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-v137-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest post-tool-pipeline-scrubs-secrets-before-offload-and-llm-return
  (let [home (tmp-dir "scrub")
        raw-key (str "sk-" "live-secret1234567890abcdef123456")
        aws-key (str "AKIA" "IOSFODNN7EXAMPLE")
        giant (str "ENV_DUMP\nOPENAI=" raw-key "\nAWS=" aws-key "\n"
                   (apply str (repeat 200 "normal log output line\n")))]
    (with-redefs [config/home (constantly home)]
      (testing "shell stdout secrets are redacted in both returned payload and saved offload file"
        (let [res (aw/post-tool-pipeline
                   {:tool/name "shell" :tool/args {:cmd "env"}}
                   {:status :ok :stdout giant :stderr (str "err " raw-key)}
                   {:session/id "s-scrub" :hooks/enabled? false
                    :aci/threshold 500 :aci/max-chars 400
                    :autonomy/record-in-tests? true})
              offload (:aci/offload-path res)]
          (is (pos? (long (or (:security/redacted-secrets res) 0))))
          (is (not (str/includes? (:stdout res) raw-key)))
          (is (not (str/includes? (:stdout res) aws-key)))
          (is (not (str/includes? (:stderr res) raw-key)))
          (is (string? offload))
          (is (fs/exists? offload))
          (let [saved (slurp offload)]
            (is (not (str/includes? saved raw-key)))
            (is (not (str/includes? saved aws-key)))))))))
