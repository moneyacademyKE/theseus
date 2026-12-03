(ns bb-agent.ops-observability-test
  "Red/green TDD suite for v1.9.0 production observability & crash-proof ops:
   1. Outbox dead-letter inspection & atomic poison-safe replay
   2. Live runtime health diagnostics (/doctor & doctor/runtime-health)
   3. Web Deck graceful SIGTERM lane drain & flush
   4. Shared /doctor and /outbox chat command dispatch."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.doctor :as doctor]
            [bb-agent.outbox :as outbox]
            [bb-agent.pending-turns :as pending-turns]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.web-turn :as web-turn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- temp-home []
  (let [dir (str (fs/temp-dir) "/theseus-ops-" (random-uuid))]
    (fs/create-dirs dir)
    dir))

(deftest outbox-dead-letters-inspect-and-replay-atomically
  (let [home (temp-home)
        root (str home "/outbox")
        cfg {:outbox-root root}
        dead-dir (str root "/dead")]
    (fs/create-dirs dead-dir)
    ;; Seed one valid dead letter (exhausted + cooled-down) and one poison file
    (spit (str dead-dir "/msg-1.edn")
          (pr-str {:id "msg-1"
                   :method "sendMessage"
                   :attempts 5
                   :next-attempt/at 9999999999999
                   :created/at "2026-12-03T01:00:00Z"
                   :params {:chat_id -1001 :text "recovered reply"}
                   :routing {:chat-id -1001}}))
    (spit (str dead-dir "/corrupt.edn") "{bad edn")
    (testing "dead-count and dead-letters surface valid + poison honestly"
      (is (= 2 (outbox/dead-count cfg)))
      (is (= 2 (count (outbox/dead-letters cfg)))))
    (testing "replay-dead! moves valid records back to pending with reset attempts/backoff and skips poison"
      (let [res (outbox/replay-dead! cfg)]
        (is (= 1 (:replayed res)))
        (is (= 1 (:skipped-poison res)))
        (is (= 1 (outbox/pending-count cfg)))
        (is (= 1 (outbox/dead-count cfg)) "poison file remains in dead/ for inspection")
        (let [rec (:record (first (outbox/pending cfg)))]
          (is (= 0 (:attempts rec)))
          (is (nil? (:next-attempt/at rec)))))
      (testing "replayed record delivers cleanly on next drain"
        (let [delivered (atom [])]
          (outbox/drain! cfg (fn [r] (swap! delivered conj (get-in r [:params :text]))))
          (is (= ["recovered reply"] @delivered))
          (is (zero? (outbox/pending-count cfg))))))))

(deftest doctor-runtime-health-aggregates-live-telemetry
  (let [home (temp-home)]
    (with-redefs [config/home (constantly home)]
      (pending-turns/record-start!
       {:session/id "tg-live-1" :channel :telegram :chat-id -1 :prompt "working"})
      (let [dir (fs/path home "state" "orchestrator")]
        (fs/create-dirs dir)
        (spit (str (fs/path dir "r-active.edn"))
              (pr-str {:run-id "r-active" :goal "ship" :status :running :started/at "2026-12-03T01:00:00Z"})))
      (let [h (doctor/runtime-health)
            txt (doctor/format-runtime-health h)]
        (is (string? (:version h)))
        (is (= 1 (get-in h [:pending-turns :count])))
        (is (= 1 (get-in h [:orchestrator :running])))
        (is (= 0 (get-in h [:outbox :dead])))
        (is (str/includes? txt (:version h)))
        (is (str/includes? txt "pending turns: 1"))
        (is (str/includes? txt "orchestrator: 1 running"))))))

(deftest web-turn-drain-and-shutdown-flushes-lane-state
  (let [home (temp-home)]
    (with-redefs [config/home (constantly home)]
      (web-turn/reset-lane!)
      (let [receipt (web-turn/drain-and-shutdown! {:grace-ms 100 :shutdown-pool? false})]
        (is (true? (:flushed? receipt)))
        (is (zero? (:remaining-lanes receipt)))
        (is (fs/exists? (fs/path home "state" "web-lane.edn")))))))

(deftest shared-doctor-and-outbox-chat-commands-dispatch
  (let [home (temp-home)]
    (with-redefs [config/home (constantly home)]
      (is (= :doctor (intake/chat-command "/doctor")))
      (is (= :outbox (intake/chat-command "/outbox")))
      (is (= :outbox (intake/chat-command "/outbox replay")))
      (let [doc-reply (intake/handle-chat-command :doctor "s1" "/doctor" nil nil)
            ob-reply (intake/handle-chat-command :outbox "s1" "/outbox" nil nil)]
        (is (str/includes? doc-reply "Theseus"))
        (is (str/includes? ob-reply "Outbox"))))))
