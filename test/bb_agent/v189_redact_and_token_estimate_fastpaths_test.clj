(ns bb-agent.v189-redact-and-token-estimate-fastpaths-test
  "v1.89.0 (ADR 0105) Red/Green TDD tests:
   1. redact/redact-secrets skips all 11 regex str/replace passes on clean text
      (returning identical string reference) while preserving 100% scrubbing parity
      for every secret shape (including mixed-case Bearer/Basic) and registered literals.
   2. context-budget/estimate-tokens computes structural token counts without
      allocating via pr-str, preserving exact string parity and monotonic scaling."
  (:require [bb-agent.context-budget :as cb]
            [bb-agent.redact :as redact]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest redact-secrets-fastpath-zero-alloc-clean-and-100pct-parity
  (testing "clean text skips str/replace and returns identical string reference"
    (redact/clear-registered-secrets!)
    (let [clean "Normal clean session turn with zero credentials or auth headers."]
      (with-redefs [str/replace (fn [& _] (throw (ex-info "must not call str/replace on clean text" {})))]
        (let [out (redact/redact-secrets clean)]
          (is (identical? clean out))))))
  (testing "all 11 secret shapes (including mixed-case Bearer/Basic) and registered literals are scrubbed"
    (try
      (redact/clear-registered-secrets!)
      (redact/register-secret! "my-custom-runtime-token-999")
      (let [samples [(str "123456789:AA" (apply str (repeat 24 "a")))
                     (str "sk-" (apply str (repeat 20 "b")))
                     (str "ghp_" (apply str (repeat 24 "c")))
                     (str "github_pat_" (apply str (repeat 24 "d")))
                     (str "xoxb-" (apply str (repeat 14 "e")))
                     (str "AKIA" (apply str (repeat 16 "F")))
                     (str "AIza" (apply str (repeat 32 "g")))
                     (str "eyJ" (apply str (repeat 12 "h")) "." (apply str (repeat 12 "i")) "." (apply str (repeat 12 "j")))
                     (str "-----" "BEGIN RSA PRIVATE KEY" "-----")
                     (str "bEaReR " (apply str (repeat 24 "k")))
                     (str "bAsIc " (apply str (repeat 20 "m")))
                     "prefix my-custom-runtime-token-999 suffix"]]
        (doseq [s samples]
          (let [redacted (redact/redact-secrets s)]
            (is (str/includes? redacted "<REDACTED-SECRET>")
                (str "expected redaction for sample: " (subs s 0 (min 18 (count s))))))))
      (finally
        (redact/clear-registered-secrets!)))))

(deftest context-budget-estimate-tokens-avoids-pr-str-and-preserves-semantics
  (testing "structured history/maps estimate tokens without calling pr-str"
    (let [msgs [{:role "user" :content "hello world"}
                {:role "assistant" :content (apply str (repeat 100 "token "))}]]
      (with-redefs [pr-str (fn [& _] (throw (ex-info "must not allocate via pr-str" {})))]
        (is (= 0 (cb/estimate-tokens nil)))
        (is (= 0 (cb/estimate-tokens "")))
        (is (= 0 (cb/estimate-tokens "   ")))
        (is (= 3 (cb/estimate-tokens "hello world")))
        (let [small (cb/estimate-tokens [{:role "user" :content "hi"}])
              large (cb/estimate-tokens msgs)]
          (is (pos? small))
          (is (> large small)))))))
