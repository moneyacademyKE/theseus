(ns bb-agent.v164-web-headers-and-secret-firewall-test
  (:require [bb-agent.autonomy-wiring :as aw]
            [bb-agent.policy :as policy]
            [bb-agent.web :as web]
            [bb-agent.web-http :as http]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest web-http-respond-and-html-shell-emit-defense-in-depth-headers-test
  (testing "web-http/respond emits X-Content-Type-Options, X-Frame-Options, and Referrer-Policy on all responses"
    (let [res (http/json-res 200 {:ok true})
          hdrs (:headers res)]
      (is (= "nosniff" (get hdrs "X-Content-Type-Options")))
      (is (= "DENY" (get hdrs "X-Frame-Options")))
      (is (= "no-referrer" (get hdrs "Referrer-Policy")))))
  (testing "GET / emits HTTP Content-Security-Policy with frame-ancestors 'none' and object-src 'none'"
    (let [res (web/app {:request-method :get :uri "/"})
          hdrs (:headers res)
          csp (get hdrs "Content-Security-Policy")]
      (is (= 200 (:status res)))
      (is (= "nosniff" (get hdrs "X-Content-Type-Options")))
      (is (= "DENY" (get hdrs "X-Frame-Options")))
      (is (= "no-referrer" (get hdrs "Referrer-Policy")))
      (is (string? csp))
      (is (str/includes? csp "frame-ancestors 'none'"))
      (is (str/includes? csp "object-src 'none'"))
      (is (str/includes? csp "script-src 'self'")))))

(deftest secret-firewall-detects-google-telegram-and-db-url-credentials-test
  (let [fake-google (str "AI" "za" (apply str (repeat 35 "a")))
        fake-tg (str "123456789" ":" "AA" (apply str (repeat 33 "b")))
        fake-pg (str "postgres://" "produser" ":" "X9kL2mPq8vRz" "@db.internal:5432/app")]
    (testing "policy/scan-secrets blocks and redacts Google/Gemini, Telegram bot, and DB URL credentials"
      (let [s1 (policy/scan-secrets (str "key=" fake-google))
            s2 (policy/scan-secrets (str "bot=" fake-tg))
            s3 (policy/scan-secrets (str "DATABASE_URL=" fake-pg))]
        (is (true? (:blocked? s1)))
        (is (= :google-api-key (get-in s1 [:findings 0 :kind])))
        (is (str/includes? (:redacted s1) "[REDACTED:google-api-key]"))
        (is (true? (:blocked? s2)))
        (is (= :telegram-bot-token (get-in s2 [:findings 0 :kind])))
        (is (str/includes? (:redacted s2) "[REDACTED:telegram-bot-token]"))
        (is (true? (:blocked? s3)))
        (is (= :database-url-credential (get-in s3 [:findings 0 :kind])))
        (is (str/includes? (:redacted s3) "[REDACTED:database-url-credential]"))))
    (testing "Dummy placeholder DB URLs do not trigger false positives"
      (doseq [dummy ["postgres://user:password@localhost:5432/dev"
                     "postgres://user:changeme@localhost:5432/dev"
                     "redis://default:example@127.0.0.1:6379/0"]]
        (is (false? (:blocked? (policy/scan-secrets dummy)))
            (str "Expected no false positive for: " dummy))))
    (testing "post-tool-pipeline automatically scrubs leaked Telegram bot tokens from shell output"
      (let [post (aw/post-tool-pipeline
                  {:tool/name "shell" :tool/args {:cmd "env"}}
                  {:status :ok :stdout (str "TOKEN=" fake-tg)}
                  {:session/id "v164-scrub" :hooks/enabled? false})]
        (is (not (str/includes? (:stdout post) fake-tg)))
        (is (str/includes? (:stdout post) "[REDACTED:telegram-bot-token]"))))))
