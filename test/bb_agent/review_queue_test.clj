(ns bb-agent.review-queue-test
  "Red/green TDD tests for v1.25.0 Multi-Lens Review Packet & Async Review Queue."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.review-queue :as rq]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-rq-test-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest multi-lens-packet-scores-clean-vs-risky-diffs
  (let [clean-diff (str "diff --git a/src/bb_agent/foo.clj b/src/bb_agent/foo.clj\n"
                        "+++ b/src/bb_agent/foo.clj\n"
                        "+(defn add-one [x] (inc x))\n"
                        "diff --git a/test/bb_agent/foo_test.clj b/test/bb_agent/foo_test.clj\n"
                        "+++ b/test/bb_agent/foo_test.clj\n"
                        "+(deftest t (is (= 2 (add-one 1))))\n")
        clean-pkt (rq/build-review-packet {:title "Clean helper" :diff clean-diff})
        fake-token (str "ghp_" (apply str (repeat 24 "c")))
        risky-diff (str "diff --git a/src/bb_agent/bad.clj b/src/bb_agent/bad.clj\n"
                        "+++ b/src/bb_agent/bad.clj\n"
                        "+(def tok \"" fake-token "\")\n"
                        "+(" "prn tok)\n")
        risky-pkt (rq/build-review-packet {:title "Risky patch" :diff risky-diff})]
    (testing "clean paired diff approves cleanly"
      (is (= :approve (:verdict clean-pkt)))
      (is (< (:risk-score clean-pkt) 20))
      (is (= 5 (count (:lenses clean-pkt)))))
    (testing "secret leak + debug print + missing tests requests changes"
      (is (= :request-changes (:verdict risky-pkt)))
      (is (>= (:risk-score risky-pkt) 60))
      (is (pos? (get-in risky-pkt [:lenses :security :count])))
      (is (pos? (get-in risky-pkt [:lenses :anti-slop :count])))
      (is (pos? (get-in risky-pkt [:lenses :test-coverage :count]))))))

(deftest async-review-queue-persists-approvals-comments-and-rejections
  (let [home (tmp-dir "rq")]
    (with-redefs [config/home (constantly home)]
      (let [p1 (rq/enqueue! {:title "Refactor router"
                             :author "worker-1"
                             :diff "+++ b/src/a.clj\n+(defn ok [] true)\n+++ b/test/a_test.clj\n+(deftest ok-t)\n"})
            p2 (rq/enqueue! {:title "Needs work"
                             :author "worker-2"
                             :diff "+++ b/src/b.clj\n+(def x 1)\n"})]
        (is (= :pending (:status p1)))
        (is (= 2 (count (rq/list-queue :pending))))
        (rq/comment! (:id p1) "moe" "Looks crisp.")
        (let [app (rq/approve! (:id p1) "moe")
              rej (rq/reject! (:id p2) "moe" "Add unit tests first")
              stats (rq/queue-stats)]
          (is (= :approved (:status app)))
          (is (= 1 (count (:comments (rq/get-packet (:id p1))))))
          (is (= :changes-requested (:status rej)))
          (is (= 1 (:approved stats)))
          (is (= 1 (:changes-requested stats)))
          (is (str/includes? (rq/format-queue-report) "Review Queue")))))))
