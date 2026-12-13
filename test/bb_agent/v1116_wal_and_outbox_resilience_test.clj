(ns bb-agent.v1116-wal-and-outbox-resilience-test
  "Red/Green TDD suite for v1.116.0 (ADR 0127 — Pillar C reliability):
   1. web-turn/terminal! persists to web-lane.edn BEFORE publishing :done into @jobs (WAL invariant)
   2. outbox/enqueue! deduplicates pending intents carrying the same :idempotency-key
   3. outbox/purge-dead! (dry-run, reason-substring filter, apply) + self-heal/heal! :purge-dead?"
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.outbox :as outbox]
            [bb-agent.self-heal :as heal]
            [bb-agent.web-lane :as lane]
            [bb-agent.web-turn :as turn]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp [prefix f]
  (let [d (str (fs/create-temp-dir {:prefix prefix}))]
    (try (f d)
         (finally (fs/delete-tree (fs/path d))))))

(deftest web-turn-terminal-persists-before-publishing-status-test
  (testing "when lane/persist! runs inside terminal!, @turn/jobs has NOT yet transitioned to :done (WAL ordering)"
    (with-tmp "theseus-v1116-wal-"
      (fn [home]
        (turn/reset-lane!)
        (let [observed-at-persist (atom nil)]
          (with-redefs [config/home (constantly home)
                        lane/persist! (fn [jobs-snap _uploads]
                                        (reset! observed-at-persist
                                                {:in-atom (get-in @turn/jobs ["job-wal" :status])
                                                 :in-snap (get-in jobs-snap ["job-wal" :status])}))]
            (swap! turn/jobs assoc "job-wal" {:job/id "job-wal" :status :running})
            (@#'turn/terminal! "job-wal" :status :done :final "ok")
            (is (= :running (:in-atom @observed-at-persist))
                "disk write must happen BEFORE :done is published to @turn/jobs")
            (is (= :done (:in-snap @observed-at-persist))
                "persisted snapshot must carry the terminal :done status")
            (is (= :done (get-in @turn/jobs ["job-wal" :status])))))))))

(deftest outbox-enqueue-idempotency-key-dedup-test
  (testing "repeated enqueue! with the same :idempotency-key returns the existing id without duplicating files"
    (with-tmp "theseus-v1116-idem-"
      (fn [dir]
        (let [cfg {:outbox-root dir}
              id1 (outbox/enqueue! cfg {:method "sendMessage"
                                        :params {:chat_id 1 :text "hello"}
                                        :idempotency-key "turn-42-final"})
              id2 (outbox/enqueue! cfg {:method "sendMessage"
                                        :params {:chat_id 1 :text "hello"}
                                        :idempotency-key "turn-42-final"})
              id3 (outbox/enqueue! cfg {:method "sendMessage"
                                        :params {:chat_id 1 :text "other"}
                                        :idempotency-key "turn-43-final"})]
          (is (= id1 id2))
          (is (not= id1 id3))
          (is (= 2 (outbox/pending-count cfg))))))))

(deftest outbox-purge-dead-and-self-heal-integration-test
  (testing "purge-dead! supports dry-run, reason-substring filtering, and full purge via self-heal"
    (with-tmp "theseus-v1116-dlq-"
      (fn [home]
        (with-redefs [config/home (constantly home)]
          (let [cfg {}
                dead (outbox/dead-dir cfg)]
            (fs/create-dirs dead)
            (spit (str dead "/d1.edn")
                  (pr-str {:id "d1" :method "sendMessage" :dead/reason "terminal error: chat 123"}))
            (spit (str dead "/d2.edn")
                  (pr-str {:id "d2" :method "sendMessage" :dead/reason "exhausted retries"}))
            ;; Dry-run touches nothing
            (let [dry (outbox/purge-dead! cfg {:apply? false})]
              (is (= 2 (:matched dry)))
              (is (= 0 (:purged dry)))
              (is (= 2 (outbox/dead-count cfg))))
            ;; Substring filter purges only matching dead-letter
            (let [part (outbox/purge-dead! cfg {:apply? true :reason-substring "chat 123"})]
              (is (= 1 (:matched part)))
              (is (= 1 (:purged part)))
              (is (= 1 (:remaining part)))
              (is (= 1 (outbox/dead-count cfg))))
            ;; self-heal :purge-dead? clears the rest
            (let [res (heal/heal! {:apply? true :purge-dead? true})]
              (is (= 1 (:purged-dead-letters res)))
              (is (= 0 (outbox/dead-count cfg))))))))))
