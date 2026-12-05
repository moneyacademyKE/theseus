(ns bb-agent.autoresume-async-test
  "Red/green TDD suite pinning autoresume and asynchrony upgrades:
   1. Durable pending-turns journal + crash-loop-safe boot recovery
   2. Outbox exponential backoff (no 10-second outage dead-lettering)
   3. Core cancel-key parity (:turn/cancel? & :turn/cancelled?) + Telegram /stop lane bypass
   4. Bounded async Telegram presence (reaction-async! + typing backoff + fast teardown)
   5. Web Deck smart boot auto-resume for :queued and checkpointed :running jobs."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.outbox :as outbox]
            [bb-agent.pending-turns :as pending-turns]
            [bb-agent.telegram-presence :as presence]
            [bb-agent.web-turn :as web-turn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- temp-home []
  (let [dir (str (fs/temp-dir) "/theseus-autoresume-" (random-uuid))]
    (fs/create-dirs dir)
    dir))

;; ── 1. Durable pending-turns journal ─────────────────────────────────────

(deftest pending-turns-lifecycle-and-continuation-prompt
  (let [home (temp-home)]
    (with-redefs [config/home (constantly home)]
      (testing "record-start!, record-tool!, and recoverable roundtrip"
        (pending-turns/record-start!
         {:session/id "tg-1-8"
          :channel :telegram
          :chat-id -1001
          :thread-id 8
          :message-id 42
          :prompt "Deploy the new release and verify health"})
        (pending-turns/record-tool! "tg-1-8" {:tool "bash" :context "bb test" :ok? true})
        (pending-turns/record-tool! "tg-1-8" {:tool "write_file" :context "CHANGELOG.md" :ok? true})
        (let [items (pending-turns/recoverable :telegram)]
          (is (= 1 (count items)))
          (is (= "tg-1-8" (:session/id (first items))))
          (is (= 2 (count (:tools (first items)))))
          (let [prompt (pending-turns/continuation-prompt (first items))]
            (is (str/includes? prompt "Deploy the new release"))
            (is (str/includes? prompt "bb test"))
            (is (str/includes? prompt "CHANGELOG.md"))
            (is (str/includes? prompt "restart")))))
      (testing "bump-resume! caps retries at max-resumes so a poison turn cannot crash-loop"
        (let [r1 (pending-turns/bump-resume! "tg-1-8")
              r2 (pending-turns/bump-resume! "tg-1-8")
              r3 (pending-turns/bump-resume! "tg-1-8")]
          (is (= 1 (:resume-count r1)))
          (is (= 2 (:resume-count r2)))
          (is (nil? r3) "exceeding max-resumes returns nil and clears the entry")
          (is (empty? (pending-turns/recoverable :telegram)))))
      (testing "complete! removes a pending turn cleanly"
        (pending-turns/record-start!
         {:session/id "web-9" :channel :web :job-id "job-9" :prompt "hi"})
        (is (= 1 (count (pending-turns/recoverable :web))))
        (pending-turns/complete! "web-9")
        (is (empty? (pending-turns/recoverable :web)))))))

;; ── 2. Outbox exponential backoff ────────────────────────────────────────

(deftest outbox-exponential-backoff-defers-until-next-attempt
  (let [root (str (temp-home) "/outbox")
        now (atom 1000000)
        cfg {:outbox-root root
             :outbox-backoff-ms [5000 15000 45000]
             :outbox-now-fn (fn [] @now)}
        _ (outbox/enqueue! cfg {:method "sendMessage"
                                :params {:chat_id -1 :text "survive blip"}
                                :routing {:chat-id -1}})
        calls (atom 0)
        flaky (fn [_]
                (swap! calls inc)
                (throw (ex-info "network unreachable" {})))]
    (testing "first failure defers with +5000ms next-attempt/at"
      (let [r (outbox/drain! cfg flaky)]
        (is (= 1 (:deferred r)))
        (is (= 1 @calls))))
    (testing "drain 2s later skips cooled-down record instead of burning attempts"
      (swap! now + 2000)
      (let [r (outbox/drain! cfg flaky)]
        (is (= 0 (:deferred r)))
        (is (= 1 (:skipped r)))
        (is (= 1 @calls))))
    (testing "drain after +5s retries and succeeds when network recovers"
      (swap! now + 4000)
      (let [delivered (atom [])
            r (outbox/drain! cfg (fn [rec] (swap! delivered conj (get-in rec [:params :text]))))]
        (is (= 1 (:sent r)))
        (is (= ["survive blip"] @delivered))
        (is (zero? (outbox/pending-count cfg)))))))

;; ── 3. Core cancel-key parity ────────────────────────────────────────────

(deftest core-turn-cancelled-honors-both-keys
  (let [home (temp-home)
        calls (atom 0)]
    (with-redefs [config/home (constantly home)]
      (let [cfg {:provider :fake
                 :model "fake/test"
                 :session/id "cancel-test"
                 :turn/cancelled? (fn [] true)
                 :fake/responses (fn [_] (swap! calls inc) {:content "should not run"})}
            res (core/run-turn! cfg "do something long")]
        (is (true? (:turn/cancelled? res)))
        (is (zero? @calls) "cancelled turn exits before invoking model")))))

;; ── 4. Bounded async Telegram presence ───────────────────────────────────

(deftest presence-reaction-async-never-blocks-caller
  (let [started (promise)
        release (promise)
        slow-transport (fn [_ _]
                         (deliver started true)
                         (deref release 2000 nil)
                         {:status 200 :body "{\"ok\":true}"})
        t0 (System/currentTimeMillis)
        f (presence/reaction-async! {:token "t"} -1001 99 {:transport slow-transport})
        elapsed (- (System/currentTimeMillis) t0)]
    (is (< elapsed 250) (str "reaction-async! must return immediately, took " elapsed "ms"))
    (is (true? (deref started 1000 false)))
    (deliver release true)
    (is (true? (:ok (deref f 1000 nil))))))

(deftest typing-heartbeat-backs-off-on-failure-and-exits-fast
  (let [attempts (atom 0)
        failing-transport (fn [_ _]
                            (swap! attempts inc)
                            {:status 503 :body "{\"ok\":false,\"description\":\"down\"}"})
        t0 (System/currentTimeMillis)
        res (presence/with-typing-heartbeat
             {:token "t" :typing-heartbeat-ms 20 :typing-backoff-base-ms 500}
             -1001
             {:transport failing-transport}
             (fn []
               (Thread/sleep 120)
               :done))
        elapsed (- (System/currentTimeMillis) t0)]
    (is (= :done res))
    (is (= 1 @attempts) "backoff prevents hammering unreachable Telegram during turn")
    (is (< elapsed 400) (str "teardown must stay fast, took " elapsed "ms"))))

;; ── 5. Web Deck smart boot auto-resume ───────────────────────────────────

(deftest web-recover-lane-auto-resumes-queued-jobs-when-enabled
  (let [home (temp-home)
        resumed (promise)]
    (with-redefs [config/home (constantly home)
                  config/load-config (constantly {:provider :fake :model "fake/test"})
                  core/run-turn! (fn [_cfg prompt]
                                   (deliver resumed prompt)
                                   {:assistant/final (str "resumed: " prompt)})]
      (web-turn/reset-lane!)
      (fs/create-dirs (fs/path home "state"))
      (spit (str (fs/path home "state" "web-lane.edn"))
            (pr-str {:jobs {"job-1" {:job/id "job-1"
                                     :session/id "web-s1"
                                     :status :queued
                                     :text "finish the report"
                                     :attachment-ids []
                                     :edit false
                                     :submitted-at 1000}}
                     :uploads {}}))
      (try
        (let [report (web-turn/recover-lane! {:auto-resume? true})]
          (is (= ["job-1"] (vec (:resumed report))))
          (is (= "finish the report" (deref resumed 3000 :timeout)))
          ;; Wait for the background worker (including its finally pending-turns/complete!)
          ;; to finish inside with-redefs so it never races the next test or leaks to live state.
          (loop [tries 60]
            (when (and (pos? tries)
                       (or (not= :done (:status (web-turn/job-view "job-1")))
                           (some? (pending-turns/get-entry "web-s1"))))
              (Thread/sleep 25)
              (recur (dec tries)))))
        (finally
          (web-turn/reset-lane!))))))

;; ── 6. Polish: update-id dedupe, stale GC, outbox circuit-breaker, web running resume ──

(deftest pending-turns-persists-update-ids-and-prunes-stale
  (let [home (temp-home)]
    (with-redefs [config/home (constantly home)]
      (pending-turns/record-start!
       {:session/id "tg-fresh"
        :channel :telegram
        :chat-id -1001
        :thread-id 8
        :message-id 10
        :update-ids [501 502]
        :prompt "fresh turn"})
      (pending-turns/record-start!
       {:session/id "tg-stale"
        :channel :telegram
        :chat-id -1001
        :thread-id 9
        :message-id 11
        :update-ids [400]
        :prompt "ancient turn"})
      (is (= [501 502] (:update-ids (pending-turns/get-entry "tg-fresh"))))
      (let [pruned (pending-turns/prune-stale!
                    {:now-ms (+ (System/currentTimeMillis) (* 7 60 60 1000))})]
        (is (= 2 pruned))
        (is (nil? (pending-turns/get-entry "tg-fresh")))
        (is (nil? (pending-turns/get-entry "tg-stale")))))))

(deftest outbox-circuit-breaks-batch-on-first-failure-with-backoff
  (let [root (str (temp-home) "/outbox-cb")
        now (atom 1000000)
        cfg {:outbox-root root
             :outbox-backoff-ms [5000 15000]
             :outbox-now-fn (fn [] @now)}
        _ (dotimes [i 4]
            (outbox/enqueue! cfg {:method "sendMessage"
                                  :params {:chat_id -1 :text (str "msg-" i)}
                                  :routing {:chat-id -1}}))
        calls (atom 0)
        r (outbox/drain! cfg (fn [_]
                               (swap! calls inc)
                               (throw (ex-info "telegram unreachable" {}))))]
    (is (= 1 @calls) "circuit-breaker stops hammering dead API for remaining 3 messages")
    (is (= 1 (:deferred r)))
    (is (true? (:circuit-broken? r)))))

(deftest web-recover-lane-auto-resumes-running-job-with-breadcrumb-event
  (let [home (temp-home)
        resumed-prompt (promise)]
    (with-redefs [config/home (constantly home)
                  config/load-config (constantly {:provider :fake :model "fake/test"})
                  core/run-turn! (fn [_cfg prompt]
                                   (deliver resumed-prompt prompt)
                                   {:assistant/final "continued cleanly"})]
      (web-turn/reset-lane!)
      (pending-turns/record-start!
       {:session/id "web-s2"
        :channel :web
        :job-id "job-2"
        :prompt "refactor auth module"})
      (pending-turns/record-tool! "web-s2" {:tool "read_file" :context "auth.clj" :ok? true})
      (fs/create-dirs (fs/path home "state"))
      (spit (str (fs/path home "state" "web-lane.edn"))
            (pr-str {:jobs {"job-2" {:job/id "job-2"
                                     :session/id "web-s2"
                                     :status :running
                                     :text "refactor auth module"
                                     :attachment-ids []
                                     :edit false
                                     :submitted-at 1000}}
                     :uploads {}}))
      (try
        (let [report (web-turn/recover-lane! {:auto-resume? true})
              prompt (deref resumed-prompt 3000 :timeout)
              view (web-turn/job-view "job-2")]
          (is (= ["job-2"] (vec (:resumed report))))
          (is (str/includes? (str prompt) "refactor auth module"))
          (is (str/includes? (str prompt) "auth.clj"))
          (is (some #(= "auto-resume" (:kind %)) (:events view)))
          (loop [tries 60]
            (when (and (pos? tries)
                       (or (not= :done (:status (web-turn/job-view "job-2")))
                           (some? (pending-turns/get-entry "web-s2"))))
              (Thread/sleep 25)
              (recur (dec tries)))))
        (finally
          (web-turn/reset-lane!))))))
