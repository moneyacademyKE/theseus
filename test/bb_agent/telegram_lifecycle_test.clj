(ns bb-agent.telegram-lifecycle-test
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.digest :as digest]
            [bb-agent.platform :as platform]
            [bb-agent.telegram-lifecycle :as lifecycle]
            [bb-agent.session-lane :as lanes]
            [bb-agent.telegram-media :as media]
            [bb-agent.telegram-social-video :as social]
            [bb-agent.telegram-state :as state]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]])
  (:import (java.nio.file Files)))

(defn- tmp-home-fixture [f]
  (let [dir (str (Files/createTempDirectory "theseus-lifecycle-test"
                                            (into-array java.nio.file.attribute.FileAttribute [])))]
    (with-redefs [config/home (constantly dir)]
      (f))))

(use-fixtures :each tmp-home-fixture)

(deftest a-matching-media-update-is-acknowledged-without-starting-a-model-turn
  (let [u {:update_id 500 :message {:chat {:id -100123 :type "supergroup"}
                                   :message_id 99 :message_thread_id 705 :is_topic_message true
                                   :from {:id 33 :is_bot false} :date 1234567891
                                   :text "https://youtu.be/ThrQd_CHGAg"}}
        cfg {:telegram {:allowed-user-ids [33]}}
        kicks (atom 0)]
    (aio/write-private-file! (social/route-path)
                             (pr-str {:chat-id -100123 :topic-id 705 :user-id 33 :since 1234567890}))
    (with-redefs-fn {#'config/load-config (constantly cfg)
                    #'config/validate-telegram (constantly [])
                    #'lifecycle/get-bot (constantly {})
                    #'lifecycle/get-updates (constantly {:updates [u]})
                    #'social/kick! (fn [_] (swap! kicks inc))
                    #'lifecycle/drain-outbox! (constantly nil)
                    #'digest/maybe-digest! (constantly nil)
                    #'media/batches
                    (fn [& _] (throw (AssertionError. "Matching updates must not enter the model lane")))}
      (fn []
        (is (= 1 (:updates (lifecycle/poll-once!))))
        (is (contains? (state/load-seen) 500))
        (is (= 0 (:updates (lifecycle/poll-once!))))
        (is (= 2 @kicks))
        (is (= [:queued] (mapv :status (social/jobs))))))))

(deftest fresh-home-acquires-the-lock
  (is (true? (lifecycle/acquire-instance-lock!)))
  (is (= (str (.pid (java.lang.ProcessHandle/current)))
         (str/trim (slurp (str (fs/path (config/home) "state" "poller.pid")))))
      "the file carries the live pid"))

(deftest a-live-foreign-pid-refuses-the-boot
  (let [path (str (fs/path (config/home) "state" "poller.pid"))
        ;; a real live pid owned by this user (kill -0 on pid 1 fails with
        ;; EPERM for non-root — permission errors read as "dead")
        holder (.. (ProcessBuilder. ^java.util.List (platform/bash-argv "sleep 30")) start)
        live-pid (.pid holder)]
    (try
      (fs/create-dirs (fs/parent path))
      (spit path (str live-pid))
      (is (false? (lifecycle/acquire-instance-lock!))
          "a second poller must refuse to start")
      (is (= (str live-pid) (str/trim (slurp path)))
          "a refused boot never overwrites the holder")
      (finally
        (.destroy holder)))))

(deftest a-stale-pid-is-taken-over
  (let [path (str (fs/path (config/home) "state" "poller.pid"))]
    (fs/create-dirs (fs/parent path))
    ;; 99999999 is past any realistic pid ceiling — dead by construction
    (spit path "99999999")
    (is (true? (lifecycle/acquire-instance-lock!)) "a crashed poller's lock heals itself")
    (is (= (str (.pid (java.lang.ProcessHandle/current)))
           (str/trim (slurp path))))))

(deftest reacquiring-own-lock-is-idempotent
  (is (true? (lifecycle/acquire-instance-lock!)))
  (is (true? (lifecycle/acquire-instance-lock!)) "a kickstart mid-shutdown must not deadlock"))

(deftest a-shut-down-lane-pool-defers-the-update-instead-of-acking-it
  ;; 06:47:56Z shutdown: submit! met a Terminated pool and threw out of
  ;; poll-once!, leaving the update pinned in in-flight-updates forever (never
  ;; redelivered, never answered). A dead pool must DEFER, not drop or wedge.
  (let [u {:update_id 900
           :message {:chat {:id -100123 :type "supergroup"}
                     :message_id 4210 :message_thread_id 705
                     :is_topic_message true
                     :from {:id 293040805 :is_bot false}
                     :date 1234567890
                     :text "fix the drop class"}}
        cfg {:telegram {:allowed-user-ids [293040805]}}
        dead (lanes/make-lanes {:max-workers 1 :name-prefix "dead-pool"})]
    (lanes/shutdown! dead)
    (with-redefs-fn {#'config/load-config (constantly cfg)
                     #'config/validate-telegram (constantly [])
                     #'lifecycle/get-bot (constantly {})
                     #'lifecycle/get-updates (constantly {:updates [u]})
                     #'lifecycle/telegram-lanes dead
                     #'social/kick! (constantly nil)
                     #'lifecycle/drain-outbox! (constantly nil)
                     #'digest/maybe-digest! (constantly nil)}
      (fn []
        (let [before (state/load-offset)
              res (lifecycle/poll-once!)]
          (is (map? res) "a dead pool must not abort the whole poll cycle")
          (is (= before (state/load-offset))
              "the getUpdates offset stays un-advanced so Telegram redelivers")
          (is (not (contains? (state/load-seen) 900))
              "an update that never ran must not enter the seen ledger")
          (is (empty? @@#'lifecycle/in-flight-updates)
              "a rejected update must not stay pinned in-flight (silent permanent drop)"))))))
