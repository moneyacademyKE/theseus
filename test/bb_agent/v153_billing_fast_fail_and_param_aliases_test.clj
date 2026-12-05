(ns bb-agent.v153-billing-fast-fail-and-param-aliases-test
  (:require [bb-agent.error-classifier :as ec]
            [bb-agent.fallback :as fallback]
            [bb-agent.retry :as retry]
            [bb-agent.tool.common :as common]
            [clojure.test :refer [deftest is testing]]))

(deftest billing-and-quota-errors-classify-as-non-retryable-billing-test
  (testing "402, insufficient_quota, spend_limit_exceeded, and credit balance errors are :billing and not retryable"
    (doseq [msg ["HTTP 402 Payment Required"
                 "HTTP 429: insufficient_quota — you exceeded your current quota"
                 "API error: billing_hard_limit reached"
                 "429 spend_limit_exceeded for organization"
                 "Your credit balance is too low to access the Anthropic API"]]
      (let [c (ec/classify msg)]
        (is (= :billing (:kind c)) msg)
        (is (false? (ec/retryable? c)) msg))))
  (testing "Transient 429 rate-limit / too many requests remains retryable :rate-limit"
    (doseq [msg ["HTTP 429 Too Many Requests"
                 "Rate limit exceeded, retry after 2s"]]
      (let [c (ec/classify msg)]
        (is (= :rate-limit (:kind c)) msg)
        (is (true? (ec/retryable? c)) msg)))))

(deftest retry-fails-fast-on-billing-and-fallback-immediately-rescues-test
  (testing "retry/with-retries makes 1 attempt with 0 sleeps on :billing, and fallback/try-chain advances immediately"
    (let [sleeps (atom 0)
          calls (atom 0)
          r (retry/with-retries
              {:max-attempts 3
               :sleep (fn [_] (swap! sleeps inc))}
              (fn []
                (swap! calls inc)
                (throw (ex-info "HTTP 429: insufficient_quota" {:status 429}))))]
      (is (= :non-retryable (:outcome r)))
      (is (= :billing (:kind r)))
      (is (= 1 @calls))
      (is (= 0 @sleeps)))
    (let [res (fallback/try-chain
               [{:provider :primary :model "m1"}
                {:provider :backup :model "m2"}]
               (fn [step]
                 (if (= :primary (:provider step))
                   (throw (ex-info "HTTP 402 Payment Required" {:status 402}))
                   {:content "rescued"})))]
      (is (= "rescued" (:content res)))
      (is (= :backup (:fallback/served-by res)))
      (is (= :billing (:fallback/kind (first (:fallback/tried res))))))))

(deftest tool-heal-coerces-camelcase-and-shell-parameter-aliases-test
  (testing "heal-args maps camelCase edit/read/shell aliases and chains type coercion without overriding canonical keys"
    (let [healed-edit (common/heal-args
                       "edit_file"
                       {:filePath "src/a.clj"
                        :oldText "foo"
                        :newText "bar"
                        :replaceAll "true"
                        :startLine "3"
                        :endLine "7"})
          healed-shell (common/heal-args
                        "shell"
                        {:command "echo hi"
                         :workdir "/tmp"
                         :timeout_ms "2500"})
          canonical-wins (common/heal-args
                          "edit_file"
                          {:path "real.clj"
                           :filePath "ignored.clj"
                           :old_text "real-old"
                           :oldText "ignored-old"})]
      (is (= "src/a.clj" (:path healed-edit)))
      (is (= "foo" (:old_text healed-edit)))
      (is (= "bar" (:new_text healed-edit)))
      (is (true? (:replace_all healed-edit)))
      (is (= 3 (:start_line healed-edit)))
      (is (= 7 (:end_line healed-edit)))
      (is (= "echo hi" (:cmd healed-shell)))
      (is (= "/tmp" (:cwd healed-shell)))
      (is (= 2500 (:timeout-ms healed-shell)))
      (is (= "real.clj" (:path canonical-wins)))
      (is (= "real-old" (:old_text canonical-wins))))))
