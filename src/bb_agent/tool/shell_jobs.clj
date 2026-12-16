(ns bb-agent.tool.shell-jobs
  "Start, inspect, and stop background shell jobs."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.config :as config]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.subprocess :as child]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private job-tail-chars 8000)
(def ^:private job-retention-ms (* 7 24 60 60 1000))

(defn- jobs-dir []
  (fs/path (config/home) "state" "shell-jobs"))

(defn- report-failure! [operation ^Exception e]
  ;; Neither the command nor exception messages belong in the daemon log.
  (binding [*out* *err*]
    (println (str "shell-job " operation " failed: " (.getSimpleName (class e)))))
  nil)

(defn- tail-file
  "Read a bounded suffix even if a job wrote gigabytes."
  [path max-chars]
  (let [f (fs/file path)]
    (if-not (fs/exists? f)
      ""
      (try
        (with-open [raf (java.io.RandomAccessFile. f "r")]
          (let [len (.length raf)
                want (long (min len (* 8 (long max-chars))))]
            (if (zero? len)
              ""
              (do
                (.seek raf (- len want))
                (let [buf (byte-array want)]
                  (.readFully raf buf)
                  (let [s (String. buf "UTF-8")]
                    (if (> (count s) max-chars)
                      (str "...[truncated]\n" (subs s (- (count s) max-chars)))
                      s)))))))
        (catch Exception e
          (str "[unreadable log: " (or (ex-message e) (.getName (class e))) "]"))))))

(defn- process-handle [pid]
  (when pid (.orElse (java.lang.ProcessHandle/of (long pid)) nil)))

(defn- process-alive? [pid]
  (try
    (boolean (some-> (process-handle pid) .isAlive))
    (catch Exception e (report-failure! "status" e) false)))

(defn- read-job-file [dir filename parse]
  (let [f (fs/path dir filename)]
    (when (fs/exists? f)
      (try
        (parse (slurp (fs/file f)))
        (catch Exception e (report-failure! filename e))))))

(defn- read-exit-code [dir]
  (read-job-file dir "exit" #(parse-long (str/trim %))))

(defn- job-dir-for [id]
  (let [s (str (or id ""))]
    (when (re-matches #"[A-Za-z0-9_-]+" s)
      (fs/path (jobs-dir) s))))

(defn- job-record [dir]
  (read-job-file dir "meta.edn" edn/read-string))

(defn- prune-old-jobs!
  "Best-effort housekeeping; an inaccessible job log must not block a start."
  []
  (try
    (let [dir (jobs-dir)
          cutoff (- (System/currentTimeMillis) job-retention-ms)]
      (when (fs/exists? dir)
        (doseq [p (fs/list-dir dir)]
          (try
            (when (and (fs/directory? p)
                       (< (fs/file-time->millis (fs/last-modified-time p)) cutoff))
              (fs/delete-tree p))
            (catch Exception e (report-failure! "prune entry" e))))))
    (catch Exception e (report-failure! "prune list" e))))

(defn start!
  "Run a detached command from a script, preserving its original quoting."
  [cmd cwd]
  (try
    (prune-old-jobs!)
    (let [id (str "sh-" (System/currentTimeMillis) "-" (format "%04d" (rand-int 10000)))
          dir (fs/path (jobs-dir) id)
          _ (fs/create-dirs dir)
          out-path (str (fs/path dir "stdout.log"))
          err-path (str (fs/path dir "stderr.log"))
          exit-path (str (fs/path dir "exit"))
          run-path (str (fs/path dir "run.sh"))
          script (str "#!/bin/sh\n" cmd "\n"
                      "__theseus_rc=$?\n"
                      "printf '%s' \"$__theseus_rc\" > '" exit-path "'\n"
                      "exit \"$__theseus_rc\"\n")
          _ (spit run-path script)
          proc (p/process ["sh" run-path]
                          {:in "" :out (fs/file out-path) :err (fs/file err-path)
                           :dir (str cwd) :continue true
                           :env (child/sanitized-env (System/getenv))})
          pid (try (some-> proc :proc .pid)
                   (catch Exception e (report-failure! "read pid" e)))
          record {:job/id id :cmd cmd :cwd (str cwd) :pid pid
                  :started (str (java.time.Instant/now)) :stdout out-path :stderr err-path}]
      (spit (str (fs/path dir "meta.edn")) (pr-str record))
      (common/ok-result "shell"
                        (assoc (dissoc record :started) :status :running
                               :note "poll with job_output {id, wait_ms: 5000}, stop with job_kill {id}")))
    (catch Exception e
      (common/error-result "shell"
                           (str "Could not start background job: "
                                (or (ex-message e) (.getName (class e))))
                           {:executed? false}))))

(defn- job-status [dir]
  (let [code (read-exit-code dir)
        pid (:pid (job-record dir))]
    (cond
      (fs/exists? (fs/path dir "killed")) {:status :killed}
      (some? code) {:status :done :exit/code code}
      (process-alive? pid) {:status :running}
      :else {:status :finished-no-exit-code})))

(defn- number-arg [n fallback]
  (or (when (integer? n) n) (when (string? n) (parse-long n)) fallback))

(defn output! [{:keys [id max_chars wait_ms]}]
  (if-let [dir (job-dir-for id)]
    (if-not (fs/exists? dir)
      (common/error-result "job_output" (str "No such job: " id) {:job/id id})
      (let [cap (max 500 (min 64000 (long (number-arg max_chars job-tail-chars))))
            wait-budget (max 0 (min 30000 (long (number-arg wait_ms 0))))
            t0 (System/currentTimeMillis)
            deadline (+ t0 wait-budget)
            st (loop [cur (job-status dir)]
                 (if (and (= :running (:status cur)) (< (System/currentTimeMillis) deadline))
                   (do (Thread/sleep (min 150 (max 10 (- deadline (System/currentTimeMillis)))))
                       (recur (job-status dir)))
                   cur))
            waited (- (System/currentTimeMillis) t0)]
        (common/ok-result "job_output"
                          (cond-> (merge {:job/id (str id)
                                          :stdout (tail-file (fs/path dir "stdout.log") cap)
                                          :stderr (tail-file (fs/path dir "stderr.log") cap)} st)
                            (pos? wait-budget) (assoc :waited_ms waited)))))
    (common/error-result "job_output" "job_output requires a valid :id" {:executed? false})))

(defn- kill-tree! [pid]
  (try
    (if-let [ph (process-handle pid)]
      (do (with-open [children (.descendants ph)]
            (doseq [d (iterator-seq (.iterator children))]
              (try (.destroyForcibly d)
                   (catch Exception e (report-failure! "stop descendant" e)))))
          (.destroyForcibly ph))
      false)
    (catch Exception e (report-failure! "stop job" e) false)))

(defn kill! [{:keys [id]}]
  (if-let [dir (job-dir-for id)]
    (if-not (fs/exists? dir)
      (common/error-result "job_kill" (str "No such job: " id) {:job/id id})
      (let [killed? (kill-tree! (:pid (job-record dir)))]
        (when killed?
          (try (spit (str (fs/path dir "killed")) (str (java.time.Instant/now)))
               (catch Exception e (report-failure! "record cancellation" e))))
        (common/ok-result "job_kill" {:job/id (str id) :killed? killed?
                                     :status (if killed? :killed :not-running)})))
    (common/error-result "job_kill" "job_kill requires a valid :id" {:executed? false})))
