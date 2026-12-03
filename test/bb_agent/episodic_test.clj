(ns bb-agent.episodic-test
  "Red/green TDD suite for v1.16.0 Letta/MemGPT Tiered Episodic Memory & Decay Recall (28 features)."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.episodic :as ep]
            [bb-agent.telegram-intake :as intake]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- temp-home []
  (let [d (str (fs/temp-dir) "/theseus-episodic-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest tiered-storage-dedupe-pins-supersede-and-forget
  (let [home (temp-home)]
    (with-redefs [config/home (constantly home)]
      (let [m1 (ep/remember! "Never use npm in this workspace" {:tier :core :pinned? true :tags [:rules]})
            m1-dup (ep/remember! "Never use npm in this workspace" {:tier :core})
            m2 (ep/remember! "Primary API timeout is 60s" {:tier :working :tags [:config :timeout]})
            m3 (ep/supersede! (:id m2) "Primary API timeout is 120s" {:tier :working})]
        (is (= (:id m1) (:id m1-dup)) "content-hash deduplication merges duplicates")
        (is (= 2 (:access-count m1-dup)))
        (is (= (:id m3) (:superseded-by (ep/get-memory (:id m2)))))
        (let [hits (ep/recall "Primary API timeout" {:touch? false})]
          (is (= [(:id m3)] (mapv :id hits)) "superseded memory hidden by default"))
        (is (false? (:deleted? (ep/forget! (:id m1)))) "pinned :core memory refuses unforced delete")
        (is (true? (:deleted? (ep/forget! (:id m3)))))))))

(deftest ebbinghaus-decay-pack-context-tier-migration-and-distill
  (let [home (temp-home)
        t0 1000000000]
    (with-redefs [config/home (constantly home)]
      (ep/remember! "Always verify pushes with git ls-remote" {:tier :core :pinned? true :now-ms t0 :importance 0.9})
      (let [fresh (ep/remember! "Fixed telegram flow stall bug today" {:tier :working :now-ms (+ t0 (* 20 86400000)) :importance 0.8})
            old (ep/remember! "Fixed telegram flow stall long ago" {:tier :working :now-ms t0 :importance 0.8})
            ranked (ep/recall "telegram flow stall" {:now-ms (+ t0 (* 20 86400000)) :touch? false})]
        (is (= (:id fresh) (:id (first ranked))) "recent memory outranks decayed 20-day-old working memory")
        (is (str/includes? (ep/pack-context "telegram" {:budget-chars 300 :now-ms (+ t0 (* 20 86400000))})
                           "git ls-remote")
            ":core invariant is packed first")
        (is (= 1 (:archived (ep/archive-stale! {:now-ms (+ t0 (* 20 86400000)) :max-age-days 14}))))
        (is (= :archival (:tier (ep/get-memory (:id old)))))
        (ep/promote! (:id old) :working)
        (is (= :working (:tier (ep/get-memory (:id old)))))))
    (testing "distill-turn extracts key decisions and chat commands wire cleanly"
      (let [facts (ep/distill-turn {:user/input "Remember: always rebuild binary atomically"
                                    :assistant/final "Decided: use mv swap after cp."})]
        (is (seq facts)))
      (is (= :remember (intake/chat-command "/remember use bb")))
      (is (= :recall (intake/chat-command "/recall binary")))
      (is (= :forget (intake/chat-command "/forget ep-1"))))))
