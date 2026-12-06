(ns bb-agent.v163-retry-after-and-browser-ssrf-test
  (:require [bb-agent.browser-tool :as browser]
            [bb-agent.retry :as retry]
            [clojure.test :refer [deftest is testing]]))

(deftest parse-retry-after-ms-delta-seconds-and-http-date-test
  (let [now-ms (.toEpochMilli (java.time.Instant/parse "2026-12-06T08:00:00Z"))]
    (testing "Delta-seconds (int, float, string) parse cleanly and clamp to 30000ms"
      (is (= 4000 (retry/parse-retry-after-ms "4" now-ms)))
      (is (= 1500 (retry/parse-retry-after-ms "1.5" now-ms)))
      (is (= 30000 (retry/parse-retry-after-ms "120" now-ms)))
      (is (nil? (retry/parse-retry-after-ms "0" now-ms)))
      (is (nil? (retry/parse-retry-after-ms "-5" now-ms))))
    (testing "RFC 1123 HTTP-date parses relative to now-ms and clamps to 30000ms"
      (is (= 7000 (retry/parse-retry-after-ms "Sun, 06 Dec 2026 08:00:07 GMT" now-ms)))
      (is (= 30000 (retry/parse-retry-after-ms "Sun, 06 Dec 2026 08:05:00 GMT" now-ms)))
      (is (nil? (retry/parse-retry-after-ms "Sun, 06 Dec 2026 07:59:50 GMT" now-ms)))
      (is (nil? (retry/parse-retry-after-ms "not-a-date" now-ms))))))

(deftest with-retries-honors-retry-after-header-string-and-http-date-test
  (let [now-ms (.toEpochMilli (java.time.Instant/parse "2026-12-06T08:00:00Z"))
        slept (atom [])
        calls (atom 0)]
    (testing "with-retries reads :headers Retry-After HTTP-date using injected :clock"
      (let [res (retry/with-retries
                  {:max-attempts 3
                   :clock (constantly now-ms)
                   :sleep #(swap! slept conj %)
                   :rand (constantly 0.5)}
                  (fn []
                    (let [n (swap! calls inc)]
                      (if (= n 1)
                        (throw (ex-info "429 too many requests"
                                        {:headers {"Retry-After" "Sun, 06 Dec 2026 08:00:06 GMT"}}))
                        :ok))))]
        (is (= :success (:outcome res)))
        (is (= :ok (:value res)))
        (is (= [6000] @slept))))
    (testing "with-retries reads :retry-after delta-seconds string from ex-data"
      (reset! slept [])
      (reset! calls 0)
      (let [res (retry/with-retries
                  {:max-attempts 2
                   :clock (constantly now-ms)
                   :sleep #(swap! slept conj %)
                   :rand (constantly 0.5)}
                  (fn []
                    (let [n (swap! calls inc)]
                      (if (= n 1)
                        (throw (ex-info "529 overloaded" {:retry-after "3.5"}))
                        :recovered))))]
        (is (= :success (:outcome res)))
        (is (= [3500] @slept))))))

(deftest browser-read-blocks-hardened-ssrf-encodings-test
  (testing "browser_read refuses decimal/hex/octal/shorthand IPv4, hex IPv4-mapped IPv6, and trailing-dot localhost before MCP connect"
    (doseq [u ["https://2130706433/"
               "https://0x7f000001/"
               "https://0177.0.0.1/"
               "https://127.1/"
               "https://[::ffff:7f00:1]/"
               "https://[::ffff:a9fe:a9fe]/"
               "https://localhost./"
               "https://mybox.local/"]]
      (let [res (browser/read-page {:url u})]
        (is (= :error (:status res)) (str "Expected blocked: " u))
        (is (false? (:executed? res)) (str "Expected :executed? false (pre-connect reject) for: " u))))))
