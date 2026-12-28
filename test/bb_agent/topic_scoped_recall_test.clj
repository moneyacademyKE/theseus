(ns bb-agent.topic-scoped-recall-test
  "Owner directive: enforce Telegram topic discipline. One topic, one concern is
   a prose rule in 20-owner.md with no mechanical check, so this guards the two
   seams that make it real: a topic session's prompt names its own topic, and
   session_search defaults to that topic rather than the whole transcript dir."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.session-search :as ss]
            [bb-agent.topic-context :as tc]
            [bb-agent.autonomy-wiring :as aw]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private topic-sid "telegram--1003995594829-topic-5")
(def ^:private other-topic-sid "telegram--1003995594829-topic-1108")
(def ^:private dm-sid "telegram--1608111860")

(deftest topic-prefix-is-derived-from-the-session-id-only
  (testing "a topic session yields its own prefix"
    (is (= "telegram--1003995594829-topic-5" (tc/topic-prefix topic-sid)))
    (is (= "telegram--1004253270604-topic-1018"
           (tc/topic-prefix "telegram--1004253270604-topic-1018-wf-48f091cc"))))
  (testing "non-topic sessions have no topic prefix"
    (is (nil? (tc/topic-prefix dm-sid)))
    (is (nil? (tc/topic-prefix "telegram--1003995594829")))
    (is (nil? (tc/topic-prefix "cli-abc")))
    (is (nil? (tc/topic-prefix nil)))))

(deftest topic-block-names-the-boundary-only-in-a-topic-session
  (let [b (tc/topic-block topic-sid)]
    (is (str/includes? b "## TELEGRAM TOPIC (harness)"))
    (is (str/includes? b "Chat 1003995594829, topic 5"))
    (is (str/includes? b "One topic, one concern"))
    (is (str/includes? b "do not pull another project's"))
    (is (str/includes? b "session_search defaults to prefix telegram--1003995594829-topic-5")))
  (testing "no topic session, no block - the cost is zero elsewhere"
    (is (nil? (tc/topic-block dm-sid)))
    (is (nil? (tc/topic-block "cli-abc")))
    (is (nil? (tc/topic-block nil)))))

(deftest session-search-defaults-to-the-calling-topic-and-an-explicit-prefix-widens
  (let [home (str (fs/create-temp-dir {:prefix "theseus-topic-scope-"}))
        sdir (fs/path home "state" "sessions")]
    (try
      (fs/create-dirs sdir)
      (doseq [[sid text] [[topic-sid "the alpha deploy"]]
              :let [f (fs/path sdir (str sid ".edn"))]]
        (spit (str f) (pr-str [{:user/input text :assistant/final "ack"}])))
      ;; other topic + dm both mention the same word
      (doseq [[sid text] [[other-topic-sid "the alpha deploy"]
                          [dm-sid "the alpha deploy"]]]
        (spit (str (fs/path sdir (str sid ".edn")))
              (pr-str [{:user/input text :assistant/final "ack"}])))
      (with-redefs [config/home (constantly home)]
        (testing "a topic session sees only its own topic"
          (let [res (ss/handle-tool {:query "alpha deploy" :session/id topic-sid})]
            (is (= :ok (:status res)))
            (is (= 1 (:count res)))
            (is (= topic-sid (:session/id (first (:hits res)))))
            (is (= "telegram--1003995594829-topic-5" (:scoped/to res)))))
        (testing "another topic sees its own transcripts, not the first topic's"
          (let [res (ss/handle-tool {:query "alpha deploy" :session/id other-topic-sid})]
            (is (= 1 (:count res)))
            (is (= other-topic-sid (:session/id (first (:hits res)))))))
        (testing "widening is explicit: :session_prefix overrides the topic default"
          (let [res (ss/handle-tool {:query "alpha deploy" :session/id topic-sid
                                     :session_prefix "telegram--1003995594829-topic-"})]
            (is (= 2 (:count res)))
            (is (nil? (:scoped/to res)))))
        (testing "no session id (CLI, subagent) keeps the old unscoped behaviour"
          (let [res (ss/handle-tool {:query "alpha deploy"})]
            (is (= 3 (:count res)))
            (is (nil? (:scoped/to res))))))
      (finally (fs/delete-tree (fs/path home))))))

(def ^:private mechanism-clause
  "Mechanically enforced: the harness injects `## TELEGRAM TOPIC (harness)` naming the topic each turn, and `session_search` defaults to this topic's own prefix (pass :session_prefix to widen).")

(defn- owner-carries-topic-rule? [text]
  (let [t (str/replace text #"\s+" " ")]
    (and (str/includes? t "one topic, one concern")
         (str/includes? t mechanism-clause))))

(deftest owner-agreement-names-the-mechanism-not-just-the-rule
  (let [p (str (fs/path (config/home) "brain" "20-owner.md"))]
    (when (fs/exists? p)
      (let [text (slurp p)]
        (is (owner-carries-topic-rule? text))
        (testing "absence gate: dropping the mechanism clause turns the check red"
          (is (not (owner-carries-topic-rule?
                     (str/replace text
                                  #"(?s)Mechanically enforced:.*?to widen\)\."
                                  "")))))))))

(deftest topic-block-is-wired-into-the-turn-extra-system
  (testing "enrich-turn-context injects the topic block for a topic session"
    (let [res (aw/enrich-turn-context {:session/id topic-sid :mode :code :cwd nil}
                                      "hello" ["read_file"] {:skip-telemetry? true})]
      (is (str/includes? (str (:extra-system res)) "## TELEGRAM TOPIC (harness)"))
      (is (str/includes? (str (:extra-system res)) "topic 5"))))
  (testing "a DM session pays nothing for the topic block"
    (let [res (aw/enrich-turn-context {:session/id dm-sid :mode :code :cwd nil}
                                      "hello" ["read_file"] {:skip-telemetry? true})]
      (is (not (str/includes? (str (:extra-system res)) "TELEGRAM TOPIC"))))))
