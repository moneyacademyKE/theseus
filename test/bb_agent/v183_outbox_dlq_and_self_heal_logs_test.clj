(ns bb-agent.v183-outbox-dlq-and-self-heal-logs-test
  "v1.83.0 (ADR 0099) Red/Green TDD tests:
   1. outbox/dead! persists :dead/reason and :dead/at inside valid dead-letter EDN
      records (terminal + exhausted retries) while leaving ::poison raw bytes intact.
   2. outbox/replay-dead! strips :dead/reason and :dead/at when requeuing records.
   3. outbox/dead-summary groups dead letters by :dead/reason and counts :poison.
   4. self-heal/diagnose detects oversized logs/*.log alongside state/*.log,
      heal! {:apply? true} trims them preserving tail, and format-heal-report
      surfaces oversized-logs / stale-dead-letters / trimmed-logs / pruned-dead-letters."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.outbox :as outbox]
            [bb-agent.self-heal :as self-heal]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [prefix]
  (str (fs/create-temp-dir {:prefix (str "theseus-v183-" prefix "-")})))

(deftest outbox-dead-letter-persists-reason-and-timestamp-and-summarizes
  (testing "terminal error persists :dead/reason and :dead/at, poison preserves raw bytes, replay strips :dead/*"
    (let [dir (tmp-dir "ob-dlq")
          cfg {:outbox-root dir}]
      (try
        (outbox/enqueue! cfg {:method "sendMessage"
                              :params {:chat_id 111 :text "bad thread"}
                              :routing {:chat-id 111 :thread-id 999}})
        (outbox/enqueue! cfg {:method "sendMessage"
                              :params {:chat_id 222 :text "also bad"}
                              :routing {:chat-id 222 :thread-id 999}})
        ;; Drop a poison file with corrupt bytes
        (spit (str dir "/corrupt-poison.edn") "{:broken [unclosed")
        (let [res (outbox/drain! cfg
                                 (fn [_]
                                   (throw (ex-info "400 message thread not found"
                                                   {:kind :terminal}))))]
          (is (= 2 (:dead res)))
          (is (= 1 (:poison res))))
        (let [dead (outbox/dead-letters cfg)
              valid-recs (keep #(when (map? (:record %)) (:record %)) dead)
              poison-items (filter #(= ::outbox/poison (:record %)) dead)]
          (is (= 2 (count valid-recs)))
          (is (= 1 (count poison-items)))
          (is (every? #(= "terminal error: 400 message thread not found" (:dead/reason %)) valid-recs))
          (is (every? #(string? (:dead/at %)) valid-recs))
          ;; Poison raw bytes remain untouched
          (is (= "{:broken [unclosed" (slurp (str (:file (first poison-items)))))))
        ;; dead-summary groups by reason and counts poison
        (let [summary (outbox/dead-summary cfg)]
          (is (= 3 (:total summary)))
          (is (= 1 (:poison summary)))
          (is (= {"terminal error: 400 message thread not found" 2}
                 (:by-reason summary))))
        ;; replay-dead! strips :dead/reason and :dead/at and leaves poison in dead/
        (let [rep (outbox/replay-dead! cfg)
              pend (outbox/pending cfg)]
          (is (= 2 (:replayed rep)))
          (is (= 1 (:skipped-poison rep)))
          (is (= 2 (count pend)))
          (is (every? #(nil? (:dead/reason (:record %))) pend))
          (is (every? #(nil? (:dead/at (:record %))) pend)))
        (finally
          (fs/delete-tree dir))))))

(deftest self-heal-covers-logs-dir-and-surfaces-in-report
  (testing "diagnose detects oversized logs/*.log alongside state/*.log and heal! trims both"
    (let [home (tmp-dir "sh-logs")
          state-dir (fs/path home "state")
          logs-dir (fs/path home "logs")
          state-log (str (fs/path state-dir "daemon.log"))
          tunnel-log (str (fs/path logs-dir "tunnel.log"))
          big (apply str (for [i (range 300)] (str "entry-" i " payload=ok\n")))]
      (try
        (fs/create-dirs state-dir)
        (fs/create-dirs logs-dir)
        (spit state-log big)
        (spit tunnel-log big)
        (with-redefs [config/home (constantly home)]
          (let [diag (self-heal/diagnose {:max-log-bytes 1024})
                dry-report (self-heal/format-heal-report diag)]
            (is (= (sort [state-log tunnel-log]) (:oversized-logs diag)))
            (is (str/includes? dry-report "oversized-logs=`2`")))
          (let [res (self-heal/heal! {:apply? true :max-log-bytes 1024 :keep-log-bytes 256})
                app-report (self-heal/format-heal-report res)]
            (is (= 2 (:trimmed-logs res)))
            (is (<= (count (.getBytes (slurp tunnel-log) "UTF-8")) 256))
            (is (str/includes? (slurp tunnel-log) "entry-299"))
            (is (str/includes? app-report "trimmed-logs=`2`"))))
        (finally
          (fs/delete-tree home))))))
