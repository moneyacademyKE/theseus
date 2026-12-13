(ns bb-agent.delivery-target-test
  "Delivery targets are the difference between a lane that reports and one
   that fails silently. These tests pin the resolution order and — the whole
   point — that no lane can regress to a chat the bot cannot reach.

   Live incident 2026-12-11: every unattended lane carried its own literals
   pointing at a deleted group. Ten days of `chat not found`, 13 goals
   DELIVERY-BLIND, and the report that would have said so was itself a
   delivery."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.delivery-target :as dt]
            [bb-agent.doctor :as doctor]
            [clojure.test :refer [deftest is testing]]))

(deftest every-lane-resolves-to-the-verified-chat
  (doseq [lane [:briefs :rsi :goals]]
    (testing (str lane)
      (is (= -1004253270604 (:chat-id (dt/target lane {})))))))

(deftest global-config-overrides-every-lane
  (is (= 42 (:chat-id (dt/target :briefs {:delivery {:chat-id 42}})))))

(deftest lane-config-overrides-global
  (let [cfg {:delivery {:chat-id 42 :thread-id 7
                        :briefs {:thread-id 9}}}]
    (testing "lane thread wins over global thread"
      (is (= 9 (:thread-id (dt/target :briefs cfg)))))
    (testing "lanes without their own thread inherit the global one"
      (is (= 7 (:thread-id (dt/target :rsi cfg)))))
    (testing "lane inherits the global chat"
      (is (= 42 (:chat-id (dt/target :briefs cfg)))))))

(deftest absent-thread-is-general-topic-not-unset
  (testing "a lane default of nil addresses General and must survive merge"
    (is (nil? (:thread-id (dt/target :rsi {}))))
    (is (contains? (dt/target :rsi {}) :thread-id))))

(deftest explicit-nil-thread-is-respected
  (testing "an operator can force General even where a lane has a topic"
    (is (nil? (:thread-id (dt/target :briefs {:delivery {:thread-id nil}}))))))

(deftest dead-chat-ids-never-return
  (testing "the retired group and a neighbouring chat are not reachable by this bot"
    (doseq [lane [:briefs :rsi :goals]
            cfg [{} {:delivery {:chat-id nil}}]]
      (is (not= -1003995594829 (:chat-id (dt/target lane cfg))))
      (is (not= -1004427473737 (:chat-id (dt/target lane cfg)))))))

(deftest doctor-recognizes-delivery-config-key
  (testing ":delivery in config.edn is registered in doctor/known-config-keys"
    (let [tmp (str (fs/create-temp-dir {:prefix "theseus-delivery-doc-"}))]
      (try
        (spit (str (fs/path tmp "config.edn"))
              (pr-str {:delivery {:chat-id -1004253270604}}))
        (with-redefs [config/home (constantly tmp)]
          (let [chk (first (filter #(= :config-keys (:check %)) (doctor/run-checks)))]
            (is (= :ok (:status chk)) (pr-str chk))))
        (finally (fs/delete-tree tmp))))))
