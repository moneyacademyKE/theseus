(ns bb-agent.state-hygiene-lock-test
  "Unit tests for the stale CLI thread lock pruner in bb-agent.state-hygiene.
   Every fixture is built in a throwaway temp directory; the real
   state/sessions/ tree is never read or written by this suite."
  (:require [babashka.fs :as fs]
            [bb-agent.state-hygiene :as hygiene]
            [clojure.test :refer [deftest is]]))

(def ^:private hour-ms 3600000)
(def ^:private base-now 1767225600000) ;; 2026-01-01T00:00:00Z

(defn- with-sessions
  "Create a temp home holding a state/sessions dir, then call
   (f sessions-dir home). The tree is deleted afterwards."
  [f]
  (let [home (fs/create-temp-dir {:prefix "state-hygiene-lock-"})]
    (try
      (fs/create-dirs (fs/path home "state" "sessions"))
      (f (fs/path home "state" "sessions") home)
      (finally (fs/delete-tree home)))))

(defn- touch-lock!
  "Create a lock-ish file with the given mtime and byte size.
   Size 0 is the shape a real advisory lock file has."
  [sessions nm mtime-ms size]
  (let [p (fs/path sessions nm)]
    (spit (str p) (if (zero? size) "" (apply str (repeat size \x))))
    (java.nio.file.Files/setLastModifiedTime
     p (java.nio.file.attribute.FileTime/fromMillis (long mtime-ms)))
    p))

(deftest stale-zero-byte-lock-is-removed
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            p (touch-lock! sessions ".cli-thread-old.lock" (- now (* 2 hour-ms)) 0)
            r (hygiene/prune-stale-session-locks! sessions {:now-ms now})]
        (is (= [".cli-thread-old.lock"] (:removed r)))
        (is (= [] (:kept r)))
        (is (false? (:dry-run? r)))
        (is (not (fs/exists? p)) "stale lock file must be gone")))))

(deftest default-ttl-is-one-hour
  (is (= 3600000 hygiene/default-stale-lock-ttl-ms))
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            stale (touch-lock! sessions ".cli-thread-just-stale.lock" (- now 3600001) 0)
            fresh (touch-lock! sessions ".cli-thread-just-fresh.lock" (- now 3599999) 0)
            r (hygiene/prune-stale-session-locks! sessions {:now-ms now})]
        (is (= [".cli-thread-just-stale.lock"] (:removed r)))
        (is (= [".cli-thread-just-fresh.lock"] (:kept r)))
        (is (not (fs/exists? stale)))
        (is (fs/exists? fresh) "a lock younger than the TTL must survive")))))

(deftest recent-lock-is-kept
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            p (touch-lock! sessions ".cli-thread-live.lock" (- now (* 30 60 1000)) 0)
            r (hygiene/prune-stale-session-locks! sessions {:now-ms now})]
        (is (= [] (:removed r)))
        (is (= [".cli-thread-live.lock"] (:kept r)))
        (is (= :recent (get-in r [:reasons ".cli-thread-live.lock"])))
        (is (fs/exists? p))))))

(deftest lock-exactly-at-the-ttl-is-kept
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            p (touch-lock! sessions ".cli-thread-boundary.lock" (- now hour-ms) 0)
            r (hygiene/prune-stale-session-locks! sessions {:now-ms now})]
        (is (= [] (:removed r)) "age == ttl is not yet stale")
        (is (fs/exists? p))))))

(deftest dry-run-reports-without-deleting
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            p (touch-lock! sessions ".cli-thread-dry.lock" (- now (* 2 hour-ms)) 0)
            r (hygiene/prune-stale-session-locks! sessions {:now-ms now :dry-run? true})]
        (is (true? (:dry-run? r)))
        (is (= [".cli-thread-dry.lock"] (:removed r)))
        (is (= [] (:kept r)))
        (is (fs/exists? p) "dry run must not touch the disk")))))

(deftest non-empty-lock-is-kept
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            p (touch-lock! sessions ".cli-thread-payload.lock" (- now (* 5 hour-ms)) 7)
            r (hygiene/prune-stale-session-locks! sessions {:now-ms now})]
        (is (= [] (:removed r)))
        (is (= [".cli-thread-payload.lock"] (:kept r)))
        (is (= :non-empty (get-in r [:reasons ".cli-thread-payload.lock"])))
        (is (fs/exists? p))))))

(deftest live-locked-file-is-kept
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            p (touch-lock! sessions ".cli-thread-busy.lock" (- now (* 2 hour-ms)) 0)]
        (with-open [raf (java.io.RandomAccessFile. (str p) "rw")
                    ch (.getChannel raf)]
          (let [fl (.tryLock ch)]
            (is (some? fl) "the test holds the OS lock")
            (let [r (hygiene/prune-stale-session-locks! sessions {:now-ms now})]
              (is (= [] (:removed r)))
              (is (= [".cli-thread-busy.lock"] (:kept r)))
              (is (= :locked (get-in r [:reasons ".cli-thread-busy.lock"])))
              (is (fs/exists? p)))))))))

(deftest symlink-locks-are-not-followed
  (with-sessions
    (fn [sessions home]
      (let [target (fs/path home "outside.txt")
            _ (spit (str target) "keep me")
            link (fs/path sessions ".cli-thread-link.lock")
            _ (fs/create-sym-link link target)
            r (hygiene/prune-stale-session-locks! sessions {:now-ms base-now})]
        (is (= [] (:removed r)))
        (is (= :symlink (get-in r [:reasons ".cli-thread-link.lock"])))
        (is (fs/exists? target) "a symlink target must never be deleted")
        (is (fs/exists? link))))))

(deftest non-cli-thread-files-are-ignored
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            other (touch-lock! sessions ".capture-probe.lock" (- now (* 5 hour-ms)) 0)
            edn (touch-lock! sessions "cli-thread-x.edn" (- now (* 5 hour-ms)) 0)
            r (hygiene/prune-stale-session-locks! sessions {:now-ms now})]
        (is (= [] (:removed r)))
        (is (= [] (:kept r)))
        (is (fs/exists? other))
        (is (fs/exists? edn))))))

(deftest explicit-ttl-is-honoured
  (with-sessions
    (fn [sessions _]
      (let [now base-now
            p (touch-lock! sessions ".cli-thread-mid.lock" (- now (* 30 60 1000)) 0)]
        (let [kept (hygiene/prune-stale-session-locks! sessions {:now-ms now :ttl-ms (* 2 hour-ms)})]
          (is (= [] (:removed kept)))
          (is (fs/exists? p)))
        (let [gone (hygiene/prune-stale-session-locks! sessions {:now-ms now :ttl-ms 60000})]
          (is (= [".cli-thread-mid.lock"] (:removed gone)))
          (is (not (fs/exists? p))))))))

(deftest missing-sessions-dir-is-a-no-op
  (let [home (fs/create-temp-dir {:prefix "state-hygiene-absent-"})]
    (try
      (let [r (hygiene/prune-stale-session-locks! (fs/path home "sessions") {:now-ms base-now})]
        (is (= [] (:removed r)))
        (is (= [] (:kept r)))
        (is (false? (:dry-run? r))))
      (finally (fs/delete-tree home)))))

(deftest home-wrapper-prunes-under-state-sessions
  (with-sessions
    (fn [sessions home]
      (let [now base-now
            p (touch-lock! sessions ".cli-thread-home.lock" (- now (* 2 hour-ms)) 0)
            r (hygiene/prune-stale-home-session-locks! home {:now-ms now})]
        (is (= [".cli-thread-home.lock"] (:removed r)))
        (is (not (fs/exists? p)))))))