(ns bb-agent.self-heal-ephemeral-test
  "Wiring tests for the stale ephemeral CLI session pruner inside `bb heal`.

   `bb heal` reports by default and only deletes under `--apply`, so both
   halves are covered against a throwaway temp home:

   - the report seam — `self-heal/stale-ephemeral-session-files`, called by
     `diagnose`, which must never touch disk;
   - the effect seam — `plan-fs-directives` -> `directives/execute!`, which
     is what actually unlinks the file when `--apply` is passed.

   The real ~/theseus state/sessions tree is never read or written."
  (:require [babashka.fs :as fs]
            [bb-agent.directives :as directives]
            [bb-agent.self-heal :as self-heal]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private day-ms 86400000)
(def ^:private week-ms (* 7 day-ms))
(def ^:private base-now 1767225600000) ;; 2026-01-01T00:00:00Z

(defn- with-home
  "Create a temp Theseus home with state/sessions/ and call
   (f home sessions-dir). The tree is deleted afterwards."
  [f]
  (let [home (fs/create-temp-dir {:prefix "self-heal-ephemeral-"})]
    (try
      (fs/create-dirs (fs/path home "state" "sessions"))
      (f home (fs/path home "state" "sessions"))
      (finally (fs/delete-tree home)))))

(defn- set-mtime! [p mtime-ms]
  (java.nio.file.Files/setLastModifiedTime
   p (java.nio.file.attribute.FileTime/fromMillis (long mtime-ms)))
  p)

(defn- touch!
  "Create a state/sessions entry with the given mtime and body."
  ([sessions nm mtime-ms] (touch! sessions nm mtime-ms "{}"))
  ([sessions nm mtime-ms body]
   (let [p (fs/path sessions nm)]
     (spit (str p) body)
     (set-mtime! p mtime-ms))))

(defn- plan-for [home names]
  (self-heal/plan-fs-directives {:stale-ephemeral-sessions names} home base-now))

(deftest dry-run-reports-without-deleting
  (with-home
    (fn [_home sessions]
      (let [p (touch! sessions "cli-ephemeral-0123456789ab.edn" (- base-now (* 8 day-ms)))
            names (self-heal/stale-ephemeral-session-files sessions {:now-ms base-now})]
        (is (= ["cli-ephemeral-0123456789ab.edn"] names)
            "a stale ephemeral session is reported by name")
        (is (fs/exists? p)
            "diagnosis is a dry run: the file must still be on disk")))))

(deftest stale-ephemeral-becomes-a-delete-directive
  (with-home
    (fn [home sessions]
      (touch! sessions "cli-ephemeral-0123456789ab.edn" (- base-now (* 8 day-ms)))
      (let [names (self-heal/stale-ephemeral-session-files sessions {:now-ms base-now})
            eph (filter #(= :stale-ephemeral-session (:tag %)) (plan-for home names))]
        (is (= 1 (count eph)) "one directive per stale ephemeral session")
        (is (= :fs/delete (:directive/op (first eph))) "the directive is a delete")
        (is (= (str (fs/path sessions "cli-ephemeral-0123456789ab.edn"))
               (:path (first eph)))
            "the directive targets home/state/sessions/<name>")))))

(deftest apply-path-deletes-only-the-stale-file
  (with-home
    (fn [home sessions]
      (let [stale (touch! sessions "cli-ephemeral-0123456789ab.edn" (- base-now (* 8 day-ms)))
            fresh (touch! sessions "cli-ephemeral-freshfreshfr.edn" (- base-now (dec week-ms)))
            dflt (touch! sessions "default.edn" (- base-now (* 400 day-ms)))
            names (self-heal/stale-ephemeral-session-files sessions {:now-ms base-now})
            res (directives/execute! (plan-for home names)
                                     (directives/default-fs-handlers)
                                     {:dry-run? false})]
        (is (= 1 (count (:results res))) "exactly one directive executes")
        (is (not (fs/exists? stale)) "stale ephemeral session is deleted under --apply")
        (is (fs/exists? fresh) "a fresh ephemeral session is kept")
        (is (fs/exists? dflt) "default.edn is never in reach")))))

(deftest no-stale-sessions-means-no-directives
  (with-home
    (fn [home sessions]
      (touch! sessions "cli-ephemeral-freshfreshfr.edn" (- base-now 1000))
      (let [names (self-heal/stale-ephemeral-session-files sessions {:now-ms base-now})]
        (is (= [] names) "nothing stale, nothing reported")
        (is (= [] (plan-for home names)) "no directive without a stale session")))))

(deftest durable-session-shapes-are-out-of-reach
  (with-home
    (fn [home sessions]
      (touch! sessions "default.edn" 0)
      (touch! sessions ".cli-thread-main.lock" 0)
      (touch! sessions "cli-thread-worker.edn" 0)
      (touch! sessions "session-notes.edn" 0)
      (let [names (self-heal/stale-ephemeral-session-files sessions {:now-ms base-now})]
        (is (= [] names) "only cli-ephemeral-*.edn names are candidates")
        (is (= [] (plan-for home names)))))))

(deftest missing-sessions-dir-is-a-no-op
  (let [home (fs/create-temp-dir {:prefix "self-heal-nodir-"})]
    (try
      (let [names (self-heal/stale-ephemeral-session-files
                   (fs/path home "state" "sessions") {:now-ms base-now})]
        (is (= [] names) "a missing sessions dir reports nothing")
        (is (= [] (plan-for home names)) "and plans no deletions"))
      (finally (fs/delete-tree home)))))

(deftest explicit-ttl-overrides-the-seven-day-default
  (with-home
    (fn [_home sessions]
      (touch! sessions "cli-ephemeral-two-days-old.edn" (- base-now (* 2 day-ms)))
      (testing "two days old survives the default 7-day TTL"
        (is (= [] (self-heal/stale-ephemeral-session-files sessions {:now-ms base-now}))))
      (testing "but not a 1-day TTL"
        (is (= ["cli-ephemeral-two-days-old.edn"]
               (self-heal/stale-ephemeral-session-files
                sessions {:now-ms base-now :ttl-ms day-ms})))))))

(deftest dry-run-report-names-stale-ephemeral-sessions
  (with-home
    (fn [_home sessions]
      (touch! sessions "cli-ephemeral-0123456789ab.edn" (- base-now (* 8 day-ms)))
      (let [names (self-heal/stale-ephemeral-session-files sessions {:now-ms base-now})
            report (self-heal/format-heal-report {:stale-ephemeral-sessions names})]
        (is (str/includes? report "stale-ephemeral-sessions=`1`")
            "the dry-run line counts the stale ephemeral sessions")
        (is (str/includes? report "--apply") "and still advertises --apply")))))

(deftest applied-report-counts-pruned-ephemeral-sessions
  (let [report (self-heal/format-heal-report
                {:applied? true :quarantined [] :swept-leases 0 :removed-locks []
                 :created-dirs [] :pruned-ephemeral-sessions 2})]
    (is (str/includes? report "pruned-ephemeral-sessions=`2`")
        "the applied line counts what the directives deleted")))
