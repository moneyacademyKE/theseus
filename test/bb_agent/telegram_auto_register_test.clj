(ns bb-agent.telegram-auto-register-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.telegram-auto-register :as auto-reg]
            [bb-agent.telegram-group :as group]
            [bb-agent.telegram-guard :as guard]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private base-cfg
  {:provider :infered-local
   :model "infered/auto-budget"
   :telegram {:token "tok"
              :allowed-user-ids [1608111860 293040805]
              :allowed-chat-ids [1608111860 293040805]
              :respond-to :mention
              :groups {-1003995594829 {:allowed-user-ids [1608111860 293040805]
                                       :open true
                                       :respond-to :all}}}})

(deftest eligible-admin-promotion-predicate-test
  (testing "accepts group/supergroup/channel where an existing allowed user promotes bot to admin"
    (is (true? (auto-reg/eligible-admin-event?
                base-cfg
                {:chat {:id -100999888777 :type "supergroup" :title "Ops"}
                 :from {:id 1608111860 :is_bot false}
                 :new_chat_member {:status "administrator"}})))
    (is (true? (auto-reg/eligible-admin-event?
                base-cfg
                {:chat {:id -100111222333 :type "channel" :title "Alerts"}
                 :from {:id 293040805 :is_bot false}
                 :new_chat_member {:status "administrator"}}))))

  (testing "rejects stranger promotion, non-admin status, private chats, or bot actors"
    (is (false? (auto-reg/eligible-admin-event?
                 base-cfg
                 {:chat {:id -100999888777 :type "supergroup"}
                  :from {:id 999999999 :is_bot false}
                  :new_chat_member {:status "administrator"}}))
        "stranger adding bot as admin must be refused")
    (is (false? (auto-reg/eligible-admin-event?
                 base-cfg
                 {:chat {:id -100999888777 :type "supergroup"}
                  :from {:id 1608111860 :is_bot false}
                  :new_chat_member {:status "member"}}))
        "plain member (non-admin) must not auto-register")
    (is (false? (auto-reg/eligible-admin-event?
                 base-cfg
                 {:chat {:id 1608111860 :type "private"}
                  :from {:id 1608111860 :is_bot false}
                  :new_chat_member {:status "administrator"}})))
    (is (false? (auto-reg/eligible-admin-event?
                 base-cfg
                 {:chat {:id -100999888777 :type "group"}
                  :from {:id 1608111860 :is_bot true}
                  :new_chat_member {:status "administrator"}})))))

(deftest register-group-persists-to-config-idempotently-test
  (let [home (fs/create-temp-dir {:prefix "theseus-autoreg-"})]
    (try
      (with-redefs [config/home (constantly (str home))]
        (config/write-config! base-cfg)
        (let [res1 (auto-reg/handle-my-chat-member!
                    base-cfg
                    {:chat {:id -100777666555 :type "supergroup" :title "New HQ"}
                     :from {:id 1608111860 :is_bot false}
                     :new_chat_member {:status "administrator"}})
              reloaded (config/load-config)
              gcfg (group/group-config reloaded -100777666555)]
          (is (true? (:registered? res1)))
          (is (= -100777666555 (:chat-id res1)))
          (is (= [1608111860 293040805] (:allowed-user-ids gcfg)))
          (is (true? (:open gcfg)))
          (is (= :all (:respond-to gcfg)))
          ;; Second call is idempotent (already registered -> :already-registered? true)
          (let [res2 (auto-reg/handle-my-chat-member!
                      reloaded
                      {:chat {:id -100777666555 :type "supergroup" :title "New HQ"}
                       :from {:id 1608111860 :is_bot false}
                       :new_chat_member {:status "administrator"}})]
            (is (false? (:registered? res2)))
            (is (true? (:already-registered? res2))))))
      (finally
        (fs/delete-tree home)))))

(deftest maybe-register-existing-admin-group-on-message-test
  (let [home (fs/create-temp-dir {:prefix "theseus-autoreg-msg-"})]
    (try
      (with-redefs [config/home (constantly (str home))]
        (config/write-config! base-cfg)
        (let [msg {:chat {:id -100555444333 :type "supergroup" :title "Pre-Added"}
                   :from {:id 1608111860 :is_bot false}
                   :text "hello sly"}
              cfg* (auto-reg/maybe-register-on-message!
                    base-cfg
                    {:id 8511646577}
                    msg
                    (fn [_chat-id _bot-id] {:status "administrator"}))]
          (is (some? (group/group-config cfg* -100555444333)))
          (is (= :all (:respond-to (group/group-config cfg* -100555444333))))
          (is (some? (group/group-config (config/load-config) -100555444333)))))
      (finally
        (fs/delete-tree home)))))

(deftest channel-post-auto-registers-when-bot-and-operator-are-admins
  (let [home (fs/create-temp-dir {:prefix "theseus-autoreg-chan-"})]
    (try
      (with-redefs [config/home (constantly (str home))]
        (config/write-config! base-cfg)
        (let [chan-msg {:chat {:id -100444333222 :type "channel" :title "Ops Feed"}
                        :sender_chat {:id -100444333222 :type "channel" :title "Ops Feed"}
                        :text "status check"}
              res (auto-reg/maybe-register-on-message-detail!
                   base-cfg
                   {:id 8511646577 :username "sly_bot"}
                   chan-msg
                   (fn [_chat-id uid]
                     (if (contains? #{8511646577 1608111860} uid)
                       {:status "administrator"}
                       {:status "left"})))
              cfg* (:cfg res)]
          (is (true? (:registered? res)))
          (is (= "Ops Feed" (:chat-title res)))
          (is (str/includes? (auto-reg/welcome-message res) "Ops Feed"))
          (is (true? (guard/message-allowed? cfg* chan-msg))
              "registered channel post (no :from) must pass guard")
          (is (true? (group/should-respond? cfg* {:id 8511646577 :username "sly_bot"} chan-msg))
              "registered channel post must trigger response")
          (is (str/includes? (group/agent-input {:id 8511646577 :username "sly_bot"} chan-msg)
                             "[Telegram channel \"Ops Feed\" — from Ops Feed]")))
        ;; Stranger channel where bot is admin but NO configured operator is admin -> refused
        (let [stranger-msg {:chat {:id -100888777666 :type "channel" :title "Stranger"}
                            :sender_chat {:id -100888777666 :type "channel"}
                            :text "hijack"}
              res2 (auto-reg/maybe-register-on-message-detail!
                    base-cfg
                    {:id 8511646577}
                    stranger-msg
                    (fn [_chat-id uid]
                      (if (= 8511646577 uid)
                        {:status "administrator"}
                        {:status "left"})))]
          (is (false? (:registered? res2)))
          (is (nil? (group/group-config (:cfg res2) -100888777666)))))
      (finally
        (fs/delete-tree home)))))

(deftest anonymous-group-admin-passes-guard-and-should-respond
  (let [anon-msg {:chat {:id -1003995594829 :type "supergroup" :title "HQ"}
                  :sender_chat {:id -1003995594829 :type "supergroup" :title "HQ"}
                  :from {:id 1087968824 :is_bot true :username "GroupAnonymousBot"}
                  :text "hey sly"}
        rogue-bot-msg {:chat {:id -1003995594829 :type "supergroup" :title "HQ"}
                       :from {:id 777777 :is_bot true :username "other_bot"}
                       :text "spam"}]
    (is (true? (group/channel-or-anon-admin? anon-msg)))
    (is (true? (guard/message-allowed? base-cfg anon-msg)))
    (is (true? (group/should-respond? base-cfg {:id 8511646577 :username "sly_bot"} anon-msg)))
    (is (false? (group/channel-or-anon-admin? rogue-bot-msg)))
    (is (false? (guard/message-allowed? base-cfg rogue-bot-msg)))))
