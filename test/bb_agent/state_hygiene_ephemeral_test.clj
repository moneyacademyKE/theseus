(ns bb-agent.state-hygiene-ephemeral-test
  "Unit tests for the stale ephemeral CLI session pruner in
   bb-agent.state-hygiene. Every fixture lives in a throwaway temp
   directory; the real state/sessions/ tree is never read or written."
  (:require [babashka.fs :as fs]
            [bb-agent.state-hygiene :as hygiene]
            [clojure.test :refer [deftest is]]))

(def ^:private day-ms 86400000)
(def ^:private week-ms (* 7 day-ms))
(def ^:private base-now 1767225600000) ;; 2026-01-01T00:00:00Z

(defn- with-sessions
  "Create a temp home holding a state/sessions dir, then call
   (f sessions-dir home). The tree is deleted afterwards."
  [f]
  (let [home (fs/create-temp-dir {:prefix "state-hygiene-ephemeral-"})]
    (try
      (fs/create-dirs (fs/path home "state" "sessions"))
      (f (fs/path home "state" "sessions") home)
      (finally (fs/delete-tree home)))))

(defn- set-mtime!
  "Stamp `p` (file or directory) with `mtime-ms` since the epoch."
  [p mtime-ms]
  (java.nio.file.Files/setLastModifiedTime
   p (java.nio.file.attribute.FileTime/fromMillis (long mtime-ms)))
  p)

(defn- touch!
  "Create a session-ish file with the given mtime and body."
  ([sessions nm mtime-ms] (touch! sessions nm mtime-ms "{}"))
  ([sessions nm mtime-ms body]
   (let [p (fs/path sessions nm)]
     (spit (str p) body)
     (set-mtime! p mtime-ms))))

(deftest stale-ephemeral-session-is-pruned
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            p (touch! sessions "cli-ephemeral-0123456789ab.edn" (- now (* 8 day-ms)))
            r (hygiene/prune-stale-ephemeral-sessions! sessions {:now-ms now})]
        (is (= 1 (:scanned r)))
        (is (= ["cli-ephemeral-0123456789ab.edn"] (:pruned r)))
        (is (= [] (:kept r)))
        (is (false? (:dry-run? r)))
        (is (not (fs/exists? p)) "stale ephemeral session file must be gone")))))

(deftest default-ttl-is-seven-days
  (is (= (* 7 86400 1000) hygiene/default-stale-ephemeral-ttl-ms))
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            stale (touch! sessions "cli-ephemeral-just-stale.edn" (- now week-ms 1))
            fresh (touch! sessions "cli-ephemeral-just-fresh.edn" (- now (dec week-ms)))
            r (hygiene/prune-stale-ephemeral-sessions! sessions {:now-ms now})]
        (is (= 2 (:scanned r)))
        (is (= ["cli-ephemeral-just-stale.edn"] (:pruned r)))
        (is (= ["cli-ephemeral-just-fresh.edn"] (:kept r)))
        (is (not (fs/exists? stale)))
        (is (fs/exists? fresh) "an ephemeral file younger than the TTL must survive")))))

(deftest boundary-age-equal-to-ttl-is-kept
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            p (touch! sessions "cli-ephemeral-boundary.edn" (- now week-ms))
            r (hygiene/prune-stale-ephemeral-sessions! sessions {:now-ms now})]
        (is (= [] (:pruned r)) "age == ttl is not yet stale")
        (is (= ["cli-ephemeral-boundary.edn"] (:kept r)))
        (is (= :recent (get-in r [:reasons "cli-ephemeral-boundary.edn"])))
        (is (fs/exists? p))))))

(deftest fresh-ephemeral-session-is-kept
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            p (touch! sessions "cli-ephemeral-live.edn" (- now (* 30 60 1000)))
            r (hygiene/prune-stale-ephemeral-sessions! sessions {:now-ms now})]
        (is (= [] (:pruned r)))
        (is (= ["cli-ephemeral-live.edn"] (:kept r)))
        (is (= :recent (get-in r [:reasons "cli-ephemeral-live.edn"])))
        (is (fs/exists? p))))))

(deftest future-dated-ephemeral-session-is-kept
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            p (touch! sessions "cli-ephemeral-future.edn" (+ now (* 2 day-ms)))
            r (hygiene/prune-stale-ephemeral-sessions! sessions {:now-ms now})]
        (is (= [] (:pruned r)))
        (is (= ["cli-ephemeral-future.edn"] (:kept r)))
        (is (fs/exists? p))))))

(deftest default-edn-is-never-touched
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            p (touch! sessions "default.edn" (- now (* 400 day-ms)) "{:turns []}")
            r (hygiene/prune-stale-ephemeral-sessions! sessions {:now-ms now})]
        (is (= 0 (:scanned r)) "default.edn is not even a candidate")
        (is (= [] (:pruned r)))
        (is (= [] (:kept r)))
        (is (fs/exists? p) "the default session must survive any age")))))

(deftest cli-thread-sessions-are-never-touched
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            a (touch! sessions "cli-thread-x.edn" (- now (* 400 day-ms)) "{:turns []}")
            b (touch! sessions "cli-ephemeral-thread.edn" (- now (* 400 day-ms)))
            r (hygiene/prune-stale-ephemeral-sessions! sessions {:now-ms now})]
        (is (= ["cli-ephemeral-thread.edn"] (:pruned r)))
        (is (= [] (:kept r)))
        (is (= 1 (:scanned r)))
        (is (fs/exists? a) "cli-thread-*.edn is durable and never pruned")
        (is (not (fs/exists? b)))))))

(deftest unrelated-files-are-ignored
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            keepers [(touch! sessions "notes.edn" (- now (* 400 day-ms)))
                     (touch! sessions "cli-ephemeral-x.txt" (- now (* 400 day-ms)))
                     (touch! sessions ".cli-thread-old.lock" (- now (* 400 day-ms)) "")
                     (touch! sessions "my-cli-ephemeral-x.edn" (- now (* 400 day-ms)))
                     (touch! sessions "cli-ephemeral-.edn" (- now (* 400 day-ms)))
                     (touch! sessions "cli-ephemeral-x.edn.bak" (- now (* 400 day-ms)))]
            r (hygiene/prune-stale-ephemeral-sessions! sessions {:now-ms now})]
        (is (= 0 (:scanned r)))
        (is (= [] (:pruned r)))
        (is (= [] (:kept r)))
        (is (every? fs/exists? keepers))))))

(deftest dry-run-reports-without-deleting
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            p (touch! sessions "cli-ephemeral-dry.edn" (- now (* 9 day-ms)))
            r (hygiene/prune-stale-ephemeral-sessions! sessions {:now-ms now :dry-run? true})]
        (is (true? (:dry-run? r)))
        (is (= 1 (:scanned r)))
        (is (= ["cli-ephemeral-dry.edn"] (:pruned r)))
        (is (= [] (:kept r)))
        (is (fs/exists? p) "dry run must not touch the disk")))))

(deftest symlink-ephemeral-file-is-kept
  (with-sessions
    (fn [sessions home]
      (let [target (fs/path home "outside.edn")
            _ (spit (str target) "keep me")
            link (fs/path sessions "cli-ephemeral-link.edn")
            _ (fs/create-sym-link link target)
            r (hygiene/prune-stale-ephemeral-sessions! sessions {:now-ms (+ base-now (* 400 day-ms))})]
        (is (= [] (:pruned r)))
        (is (= ["cli-ephemeral-link.edn"] (:kept r)))
        (is (= :symlink (get-in r [:reasons "cli-ephemeral-link.edn"])))
        (is (fs/exists? target) "a symlink target must never be deleted")
        (is (fs/exists? link))))))

(deftest directory-named-like-ephemeral-session-is-kept
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            dir (fs/path sessions "cli-ephemeral-dir.edn")
            _ (fs/create-dirs dir)
            _ (set-mtime! dir (- now (* 400 day-ms)))
            r (hygiene/prune-stale-ephemeral-sessions! sessions {:now-ms now})]
        (is (= [] (:pruned r)))
        (is (= ["cli-ephemeral-dir.edn"] (:kept r)))
        (is (= :not-a-file (get-in r [:reasons "cli-ephemeral-dir.edn"])))
        (is (fs/directory? dir) "a directory must never be deleted")))))

(deftest missing-sessions-dir-is-a-no-op
  (let [home (fs/create-temp-dir {:prefix "state-hygiene-ephemeral-absent-"})]
    (try
      (let [r (hygiene/prune-stale-ephemeral-sessions! (fs/path home "sessions") {:now-ms base-now})]
        (is (= 0 (:scanned r)))
        (is (= [] (:pruned r)))
        (is (= [] (:kept r)))
        (is (false? (:dry-run? r))))
      (finally (fs/delete-tree home)))))

(deftest explicit-ttl-is-honoured
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            p (touch! sessions "cli-ephemeral-mid.edn" (- now (* 30 60 1000)))]
        (let [kept (hygiene/prune-stale-ephemeral-sessions! sessions {:now-ms now :ttl-ms (* 2 week-ms)})]
          (is (= [] (:pruned kept)))
          (is (fs/exists? p)))
        (let [gone (hygiene/prune-stale-ephemeral-sessions! sessions {:now-ms now :ttl-ms 60000})]
          (is (= ["cli-ephemeral-mid.edn"] (:pruned gone)))
          (is (not (fs/exists? p))))))))

(deftest mixed-directory-prunes-only-stale-ephemeral-sessions
  (with-sessions
    (fn [sessions home]
      (let [now base-now
            stale-a (touch! sessions "cli-ephemeral-aaaaaaaaaaaa.edn" (- now (* 10 day-ms)))
            stale-b (touch! sessions "cli-ephemeral-bbbbbbbbbbbb.edn" (- now (* 30 day-ms)))
            fresh (touch! sessions "cli-ephemeral-cccccccccccc.edn" (- now (* 2 day-ms)))
            _ (touch! sessions "default.edn" (- now (* 400 day-ms)) "{:turns []}")
            _ (touch! sessions "cli-thread-work.edn" (- now (* 400 day-ms)) "{:turns []}")
            _ (touch! sessions "notes.txt" (- now (* 400 day-ms)))
            target (fs/path home "outside.edn")
            _ (spit (str target) "keep me")
            _ (fs/create-sym-link (fs/path sessions "cli-ephemeral-link.edn") target)
            r (hygiene/prune-stale-ephemeral-sessions! sessions {:now-ms now})]
        (is (= ["cli-ephemeral-aaaaaaaaaaaa.edn" "cli-ephemeral-bbbbbbbbbbbb.edn"] (:pruned r)))
        (is (= ["cli-ephemeral-cccccccccccc.edn" "cli-ephemeral-link.edn"] (:kept r)))
        (is (= 4 (:scanned r)))
        (is (= (:scanned r) (+ (count (:pruned r)) (count (:kept r))))
            "scanned is exactly pruned + kept")
        (is (= :recent (get-in r [:reasons "cli-ephemeral-cccccccccccc.edn"])))
        (is (= :symlink (get-in r [:reasons "cli-ephemeral-link.edn"])))
        (is (not (fs/exists? stale-a)))
        (is (not (fs/exists? stale-b)))
        (is (fs/exists? fresh))
        (is (= #{"default.edn" "cli-thread-work.edn" "notes.txt"
                 "cli-ephemeral-cccccccccccc.edn" "cli-ephemeral-link.edn"}
               (set (map fs/file-name (fs/list-dir sessions))))
            "only the stale ephemeral sessions leave the directory")))))
