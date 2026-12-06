(ns bb-agent.v175-sse-replay-and-shutdown-drain-test
  "ADR 0091 (v1.75.0): Web Deck gapless SSE (`id:` / `Last-Event-ID` replay),
   bounded history ring buffer, dead-channel eviction, and graceful
   `server_shutdown` drain."
  (:require [bb-agent.web :as web]
            [bb-agent.web-auth :as auth]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest sse-frame-and-history-ring-buffer-test
  (let [clients-atom @#'web/sse-clients
        history-atom @#'web/sse-history
        seq-atom @#'web/sse-seq
        orig-clients @clients-atom
        orig-history @history-atom
        orig-seq @seq-atom
        sent (atom [])]
    (try
      (reset! clients-atom {:ch1 {:token "t1" :fp-sent nil}})
      (reset! history-atom [])
      (reset! seq-atom 0)
      (with-redefs [auth/session-live? (constantly true)
                    web/sse-write! (fn [ch chunk] (swap! sent conj [ch chunk]) true)]
        (testing "push-snapshot! stamps monotonic id: and appends to bounded sse-history"
          (dotimes [i 20]
            (#'web/push-snapshot! {:status {:now i} :turns [i]}))
          (is (= 20 @seq-atom))
          (is (= 16 (count @history-atom)) "ring buffer capped at 16 entries")
          (is (= 5 (:id (first @history-atom))))
          (is (= 20 (:id (last @history-atom))))
          (is (str/starts-with? (second (first @sent)) "id: 1\nevent: state\ndata: ")))

        (testing "replay-entry-for returns latest missed snapshot or nil when caught up"
          (let [hit (#'web/replay-entry-for 10)
                caught-up (#'web/replay-entry-for 20)
                no-id (#'web/replay-entry-for nil)]
            (is (= 20 (:id hit)))
            (is (nil? caught-up))
            (is (nil? no-id)))))
      (finally
        (reset! clients-atom orig-clients)
        (reset! history-atom orig-history)
        (reset! seq-atom orig-seq)))))

(deftest parse-last-event-id-test
  (is (= 42 (#'web/parse-last-event-id {:headers {"last-event-id" "42"}})))
  (is (= 7 (#'web/parse-last-event-id {:headers {"Last-Event-ID" " 7 "}})))
  (is (= 15 (#'web/parse-last-event-id {:query-string "token=abc&last_event_id=15"})))
  (is (nil? (#'web/parse-last-event-id {:headers {"last-event-id" "not-a-number"}})))
  (is (nil? (#'web/parse-last-event-id {}))))

(deftest dead-channel-eviction-and-graceful-shutdown-drain-test
  (let [clients-atom @#'web/sse-clients
        orig-clients @clients-atom
        written (atom [])
        closed (atom [])]
    (try
      (testing "failed sse-write! evicts dead channel from sse-clients"
        (reset! clients-atom {:alive {:token "t1" :fp-sent nil}
                              :dead {:token "t2" :fp-sent nil}})
        (with-redefs [auth/session-live? (constantly true)
                      web/sse-write! (fn [ch chunk]
                                       (if (= ch :dead)
                                         false
                                         (do (swap! written conj [ch chunk]) true)))]
          (#'web/push-snapshot! {:status {:now 1} :turns [:a]})
          (is (contains? @clients-atom :alive))
          (is (not (contains? @clients-atom :dead)))))

      (testing "close-all-sse-clients! broadcasts server_shutdown before closing"
        (reset! written [])
        (reset! closed [])
        (reset! clients-atom {:c1 {:token "t1" :fp-sent nil}
                              :c2 {:token "t2" :fp-sent nil}})
        (with-redefs [web/sse-write! (fn [ch chunk] (swap! written conj [ch chunk]) true)
                      web/sse-close! (fn [ch] (swap! closed conj ch) nil)]
          (#'web/close-all-sse-clients! "restarting")
          (is (= 2 (count @written)))
          (is (every? #(str/includes? (second %) "event: server_shutdown") @written))
          (is (every? #(str/includes? (second %) "\"reason\":\"restarting\"") @written))
          (is (= #{:c1 :c2} (set @closed)))
          (is (empty? @clients-atom))))
      (finally
        (reset! clients-atom orig-clients)))))
