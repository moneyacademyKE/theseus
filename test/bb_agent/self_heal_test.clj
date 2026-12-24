(ns bb-agent.self-heal-test
  "Red/green TDD tests for v1.29.0 Self-Healing Doctor Auto-Repair."
  (:require [babashka.fs :as fs]
            [bb-agent.blackboard :as bb]
            [bb-agent.config :as config]
            [bb-agent.self-heal :as heal]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-heal-test-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest healing-never-requeues-a-possibly-delivered-social-upload
  (let [home (tmp-dir "social-upload")
        ledger (fs/path home "state" "social-video" "jobs.edn")
        jobs {:waiting {:status :queued}
              :interrupted {:status :sending}
              :uncertain {:status :unconfirmed :reason :upload-unconfirmed}
              :delivered {:status :sent :sent-id 42}}]
    (try
      (fs/create-dirs (fs/parent ledger))
      (with-redefs [config/home (constantly home)]
        (doseq [boot? [false true]]
          (spit (str ledger) (pr-str jobs))
          (is (:applied? (heal/heal! {:apply? true :boot? boot?})))
          (is (= jobs (edn/read-string (slurp (str ledger)))))))
      (finally (fs/delete-tree home)))))

(deftest stuck-social-video-counts-only-the-status-that-can-strand
  ;; :sending is the only status the upload worker can strand. :unconfirmed/
  ;; :cancelled/:failed/:sent are terminal — healing deliberately never requeues
  ;; a possibly delivered upload — so they are backlog, not stuckness, and must
  ;; not red the health line forever.
  (let [home (tmp-dir "sv-status")
        ledger (fs/path home "state" "social-video" "jobs.edn")
        jobs {:a {:status :queued}
              :b {:status :sending}
              :c {:status :sending}
              :d {:status :unconfirmed :reason :upload-unconfirmed}
              :e {:status :unconfirmed :reason :upload-unconfirmed}
              :f {:status :unconfirmed :reason :upload-unconfirmed}
              :g {:status :cancelled}
              :h {:status :failed}
              :i {:status :sent :sent-id 42}}]
    (try
      (fs/create-dirs (fs/parent ledger))
      (spit (str ledger) (pr-str jobs))
      (with-redefs [config/home (constantly home)]
        (let [diag (heal/diagnose {})
              dry (heal/heal! {})
              report (heal/format-heal-report dry)]
          (is (= 2 (:stuck-social-video-jobs diag)))
          (is (= 3 (:unconfirmed-social-video-jobs diag)))
          (is (false? (:healthy? diag)))
          (is (str/includes? report "stuck-social-video-jobs=`2`"))
          (is (str/includes? report "unconfirmed-social-video-jobs=`3`"))))
      (finally (fs/delete-tree home)))))

(deftest dry-run-diagnoses-without-mutating-corrupt-edn-or-locks
  (let [home (tmp-dir "dry")]
    (with-redefs [config/home (constantly home)]
      (fs/create-dirs (fs/path home "state"))
      (let [corrupt-file (str (fs/path home "state" "review-queue.edn"))
            stale-lock (str (fs/path home "state" "old.lock"))]
        (spit corrupt-file "{unterminated")
        (spit stale-lock "12345")
        (fs/set-last-modified-time stale-lock 1000)
        (let [diag (heal/diagnose {:stale-lock-ms 60000 :now-ms 10000000})
              dry (heal/heal! {:stale-lock-ms 60000 :now-ms 10000000})]
          (is (= [corrupt-file] (:corrupt-edn diag)))
          (is (= [stale-lock] (:stale-locks diag)))
          (is (false? (:applied? dry)))
          (is (fs/regular-file? corrupt-file))
          (is (= "{unterminated" (slurp corrupt-file)))
          (is (fs/regular-file? stale-lock)))))))

(deftest apply-quarantines-corrupt-edn-sweeps-leases-and-cleans-stale-locks
  (let [home (tmp-dir "apply")]
    (with-redefs [config/home (constantly home)]
      (fs/create-dirs (fs/path home "state"))
      (bb/acquire-lease! "src/a.clj" "dead" {:ttl-ms 10 :now-ms 1000})
      (let [bad-file (str (fs/path home "state" "episodic.edn"))
            stale-lock (str (fs/path home "state" "stale.lock"))
            fresh-lock (str (fs/path home "state" "fresh.lock"))
            now (System/currentTimeMillis)]
        (spit bad-file "::corrupt")
        (spit stale-lock "pid")
        (spit fresh-lock "pid")
        (fs/set-last-modified-time stale-lock (- now 900000))
        (let [rep (heal/heal! {:apply? true :stale-lock-ms 60000 :now-ms now})]
          (is (true? (:applied? rep)))
          (is (= 1 (count (:quarantined rep))))
          (is (= [] (edn/read-string (slurp bad-file))))
          (is (not (fs/exists? stale-lock)))
          (is (fs/exists? fresh-lock))
          (is (>= (:swept-leases rep) 1))
          (is (fs/directory? (fs/path home "state" "recipe-runs")))
          (is (str/includes? (heal/format-heal-report rep) "Self-Heal")))))))

(deftest self-heal-retention-reclaims-expired-policy-audit-rows
  (let [home (tmp-dir "ret")
        day-ms (* 24 3600 1000)
        now (* 300 day-ms)]
    (with-redefs [config/home (constantly home)]
      (fs/create-dirs (fs/path home "state"))
      (spit (str (fs/path home "state" "policy-audit.edn"))
            (pr-str [{:ts-ms (- now (* 200 day-ms)) :tool "shell" :body "old-200d"}
                     {:ts-ms (- now (* 100 day-ms)) :tool "shell" :body "mid-100d"}
                     {:ts-ms (- now (* 10 day-ms)) :tool "shell" :body "fresh-10d"}]))
      (let [diag (heal/diagnose {:now-ms now})
            rep (heal/heal! {:apply? true :now-ms now})
            kept (edn/read-string (slurp (str (fs/path home "state" "policy-audit.edn"))))]
        (is (= 2 (:retention-reclaimable diag)))
        (is (= {:bodies-stripped 1 :records-dropped 1} (:retention rep)))
        (is (= 2 (count kept)))
        (is (not (contains? (first kept) :body)))
        (is (= "fresh-10d" (:body (second kept))))))))
