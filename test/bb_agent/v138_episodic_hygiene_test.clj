(ns bb-agent.v138-episodic-hygiene-test
  "Red/Green TDD tests for v1.38.0 (ADR 0054):
   1. Live episodic recall injection in autonomy_wiring/prepare-turn (string-vs-map bug fix)
   2. Jaccard near-duplicate consolidation + self_heal/heal! sleep-like hygiene"
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.config :as config]
            [bb-agent.episodic :as ep]
            [bb-agent.self-heal :as heal]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-v138-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest autonomy-enrich-turn-context-injects-episodic-recall-into-extra-system
  (let [home (tmp-dir "ep-inj")]
    (with-redefs [config/home (constantly home)]
      (testing "empty episodic store does not inject noisy bare header"
        (let [prep (aw/enrich-turn-context {:session/id "s-ep0" :hooks/enabled? false} "hello" [])]
          ;; The assertion is about episodic recall, not about :extra-system being
          ;; empty overall — the harness legitimately adds other blocks there
          ;; (canonical roots, task plane).
          (is (not (str/includes? (str (:extra-system prep)) "Episodic Recall")))))
      (testing "remembered fact is injected into :extra-system during enrich-turn-context"
        (ep/remember! "Always use Babashka for scripting instead of Python" {:tier :core :pinned? true})
        (let [prep (aw/enrich-turn-context {:session/id "s-ep1" :hooks/enabled? false} "write a script" [])]
          (is (string? (:extra-system prep)))
          (is (str/includes? (:extra-system prep) "Babashka"))
          (is (pos? (get-in prep [:telemetry :account :slots :memory :tokens]))))))))

(deftest episodic-jaccard-consolidation-and-self-heal-integration
  (let [home (tmp-dir "ep-cons")
        day-ms 86400000
        now (* 40 day-ms)]
    (with-redefs [config/home (constantly home)]
      (let [m1 (ep/remember! "Use Babashka for scripting instead of Python" {:tier :working :tags [:ops] :now-ms (- now (* 2 day-ms))})
            m2 (ep/remember! "Use Babashka for scripting instead of Python always" {:tier :working :tags [:tooling] :now-ms (- now (* 1 day-ms))})
            old (ep/remember! "Legacy deploy step from last month" {:tier :working :now-ms (- now (* 20 day-ms))})
            distinct-m (ep/remember! "Run clj-kondo before every commit" {:tier :working :now-ms (- now (* 1 day-ms))})]
        (testing "jaccard-similarity distinguishes near-duplicates from distinct facts"
          (is (>= (ep/jaccard-similarity (:text m1) (:text m2)) 0.8))
          (is (< (ep/jaccard-similarity (:text m1) (:text distinct-m)) 0.3)))
        (testing "self_heal/heal! runs episodic consolidation: archives stale and deduplicates near-dupes"
          (let [rep (heal/heal! {:apply? true :now-ms now})
                cons-res (:episodic-consolidated rep)]
            (is (= 1 (:archived cons-res)))
            (is (= 1 (:deduplicated cons-res)))
            (is (= (:id m2) (:superseded-by (ep/get-memory (:id m1)))))
            (is (= :archival (:tier (ep/get-memory (:id old)))))
            (is (nil? (:superseded-by (ep/get-memory (:id distinct-m)))))))))))
