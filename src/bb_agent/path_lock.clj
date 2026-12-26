(ns bb-agent.path-lock
  "Advisory per-path write lock (ported from OpenCrabs path_lock.rs).
   Serializes concurrent writers targeting the same file using a lockfile
   under <home>/locks/paths/<sha256-16>.lock (never littering repos).
   Deliberately weak: held for one write only, waits up to 750ms, and degrades
   gracefully to writing anyway so a crashed holder can never wedge work."
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.fs :as fs]
            [bb-agent.config :as config])
  (:import [java.io RandomAccessFile]
           [java.nio.channels FileChannel]
           [java.security MessageDigest]))

(def ^:private wait-ms 750)
(def ^:private poll-ms 25)

(defn- sha256-16 [s]
  (let [md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes ^String s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) (take 8 bs)))))

(defn lock-path
  "Resolve the lockfile path under <home>/locks/paths/ for `target`, or nil."
  [target]
  (try
    (let [abs (try (str (fs/canonicalize target))
                   (catch Exception _ (str (fs/absolutize target))))
          dir (fs/path (config/home) "locks" "paths")]
      (fs/create-dirs dir)
      (str (fs/path dir (str (sha256-16 abs) ".lock"))))
    (catch Exception e (recovered/report! :bb-agent.path-lock/lock-path e))))

(defn with-path-lock
  "Acquire an advisory OS file lock for `target` (waiting up to 750ms), call
   `(f {:held? bool})`, and always release the lock before returning."
  [target f]
  (if-let [lp (lock-path target)]
    (let [raf (try (RandomAccessFile. ^String lp "rw") (catch Exception e (recovered/report! :bb-agent.path-lock/open-path-lock e)))]
      (if-not raf
        (f {:held? false})
        (let [^FileChannel ch (.getChannel ^RandomAccessFile raf)
              deadline (+ (System/currentTimeMillis) wait-ms)
              lock (loop []
                     (let [lk (try (.tryLock ch)
                                   (catch Exception e (recovered/report! :bb-agent.path-lock/try-path-lock e)))]
                       (cond
                         lk lk
                         (>= (System/currentTimeMillis) deadline) nil
                         :else (do (Thread/sleep poll-ms) (recur)))))]
          (try
            (f {:held? (boolean lock)})
            (finally
              ;; FileLock is not exposed in Babashka's SCI class table (calling .release throws
              ;; NoSuchFieldException), and FileLock implements AutoCloseable whose .close
              ;; invokes .release; closing ch + raf also releases the OS lock cleanly (ADR 0268).
              (when lock (try (.close ^java.lang.AutoCloseable lock) (catch Exception e (recovered/report! :bb-agent.path-lock/release-path-lock e))))
              (try (.close ^FileChannel ch) (catch Exception e (recovered/report! :bb-agent.path-lock/close-lock-channel e)))
              (try (.close ^RandomAccessFile raf) (catch Exception e (recovered/report! :bb-agent.path-lock/close-lock-file e))))))))
    (f {:held? false})))
