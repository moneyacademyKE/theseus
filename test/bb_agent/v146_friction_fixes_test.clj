(ns bb-agent.v146-friction-fixes-test
  "v1.46.0 (ADR 0062) Red/Green TDD tests:
   1. Outbox terminal errors dead-letter immediately on attempt 1 and do NOT
      circuit-break healthy records in the same drain batch.
   2. Self-heal diagnoses :oversized-logs (> max-log-bytes) and trims them
      to keep-log-bytes on --apply while preserving the tail lines.
   3. Auto-resume synthetic messages do not get double-wrapped with
      [Telegram group \"unknown\" — from unknown, ID ]."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.outbox :as outbox]
            [bb-agent.self-heal :as self-heal]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [prefix]
  (str (fs/create-temp-dir {:prefix (str "theseus-v146-" prefix "-")})))

(deftest outbox-terminal-error-dead-letters-immediately-without-blocking-batch
  (testing "terminal error dead-letters on attempt 1 and healthy next record still sends"
    (let [dir (tmp-dir "ob-term")
          cfg {:outbox-root dir :outbox-backoff-ms [5000 15000]}
          _ (outbox/enqueue! cfg {:method "sendMessage" :params {:chat_id 123 :text "bad"} :routing {:chat-id 123}})
          _ (outbox/enqueue! cfg {:method "sendMessage" :params {:chat_id 999 :text "good"} :routing {:chat-id 999}})
          sent (atom [])
          res (outbox/drain! cfg
                             (fn [rec]
                               (if (= 123 (get-in rec [:params :chat_id]))
                                 (throw (ex-info "Telegram delivery failed: terminal" {:kind :terminal}))
                                 (swap! sent conj (get-in rec [:params :chat_id])))))]
      (is (= 1 (:dead res)) "terminal record dead-lettered immediately on attempt 1")
      (is (= 0 (:deferred res)) "terminal record must not be deferred for retry")
      (is (= 1 (:sent res)) "subsequent healthy record still delivered in same tick")
      (is (not (:circuit-broken? res)) "terminal error on one chat must not circuit-break batch")
      (is (= [999] @sent))
      (fs/delete-tree dir))))

(deftest self-heal-diagnoses-and-trims-oversized-logs
  (testing "diagnose detects oversized state/*.log and heal! {:apply? true} trims to tail"
    (let [home (tmp-dir "sh-log")
          state-dir (fs/path home "state")
          log-path (str (fs/path state-dir "schedule-tick.log"))
          big-content (apply str (for [i (range 400)] (str "line-" i " daemon-cycles=1 daemon-ran=0\n")))]
      (try
        (fs/create-dirs state-dir)
        (spit log-path big-content)
        (with-redefs [config/home (constantly home)]
          (let [diag (self-heal/diagnose {:max-log-bytes 1024})]
            (is (= [log-path] (:oversized-logs diag))))
          (let [res (self-heal/heal! {:apply? true :max-log-bytes 1024 :keep-log-bytes 256})
                trimmed (slurp log-path)]
            (is (= 1 (:trimmed-logs res)))
            (is (<= (count (.getBytes trimmed "UTF-8")) 256))
            (is (str/includes? trimmed "line-399") "tail of log is preserved")))
        (finally
          (fs/delete-tree home))))))
