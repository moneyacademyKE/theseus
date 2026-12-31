(ns bb-agent.tool.shell-jobs
  "Start, inspect, and stop background shell jobs."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.config :as config]
            [bb-agent.platform :as platform]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.subprocess :as child]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private job-tail-chars 8000)
(def ^:private job-retention-ms (* 7 24 60 60 1000))
(def recent-job-cache-limit 64)

;; Bounded LRU cache of recently completed/killed/reaped jobs so polling a
;; finished or cleaned-up job returns its final state and output instead of
;; `No such job`.
(defonce ^:private recent-completed-jobs
  (atom {:order [] :entries {}}))

(defn clear-recent-cache!
  "Clear the in-memory recent-completed job cache (primarily for tests)."
  []
  (reset! recent-completed-jobs {:order [] :entries {}}))

(defn- terminal-status? [status]
  (contains? #{:done :killed :finished-no-exit-code} status))

(defn- truncate-tail [s max-chars]
  (let [text (str (or s ""))]
    (if (> (count text) max-chars)
      (str "...[truncated]\n" (subs text (- (count text) max-chars)))
      text)))

(defn- cache-completed-job! [id snapshot]
  (when (and (string? id) (seq id) (terminal-status? (:status snapshot)))
    (swap! recent-completed-jobs
           (fn [{:keys [order entries]}]
             (let [existing (get entries id)]
               ;; Never downgrade a recorded :killed state to :done if the
               ;; async Process.onExit callback races with kill!.
               (if (and (= :killed (:status existing))
                        (not= :killed (:status snapshot)))
                 {:order order :entries entries}
                 (let [order' (conj (into [] (remove #(= % id)) order) id)
                       overflow (- (count order') recent-job-cache-limit)
                       evicted (when (pos? overflow) (subvec order' 0 overflow))
                       kept-order (if (pos? overflow) (subvec order' overflow) order')
                       entry (assoc snapshot
                                    :job/id id
                                    :job/state (:status snapshot)
                                    :cached-at (System/currentTimeMillis))
                       entries' (-> (apply dissoc entries evicted)
                                    (assoc id entry))]
                   {:order kept-order :entries entries'}))))))
  snapshot)

(defn- cached-job [id]
  (get-in @recent-completed-jobs [:entries id]))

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
                  (truncate-tail (String. buf "UTF-8") max-chars))))))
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

(defn- extract-job-id [args]
  (let [raw (or (:id args) (:job_id args) (:job/id args) (:jobId args))
        s (some-> raw str str/trim)]
    (when (and (seq s) (re-matches #"[A-Za-z0-9_-]+" s))
      s)))

(defn- job-dir-for [id]
  (when (and (string? id) (re-matches #"[A-Za-z0-9_-]+" id))
    (fs/path (jobs-dir) id)))

(defn- job-record [dir]
  (read-job-file dir "meta.edn" edn/read-string))

(defn- job-status [dir]
  (let [code (read-exit-code dir)
        pid (:pid (job-record dir))]
    (cond
      (fs/exists? (fs/path dir "killed")) {:status :killed}
      (some? code) {:status :done :exit/code code}
      (process-alive? pid) {:status :running}
      :else {:status :finished-no-exit-code})))

(defn- snapshot-job-dir [id dir cap]
  (let [st (job-status dir)]
    (merge {:job/id (str id)
            :job/state (:status st)
            :stdout (tail-file (fs/path dir "stdout.log") cap)
            :stderr (tail-file (fs/path dir "stderr.log") cap)}
           st)))

(defn- has-job-artifacts? [dir]
  (boolean
   (some #(fs/exists? (fs/path dir %))
         ["meta.edn" "exit" "killed" "stdout.log" "stderr.log"])))

(defn- prune-old-jobs!
  "Best-effort housekeeping; an inaccessible job log must not block a start.
   Snapshots completed job directories into the bounded cache before deleting."
  []
  (try
    (let [dir (jobs-dir)
          cutoff (- (System/currentTimeMillis) job-retention-ms)]
      (when (fs/exists? dir)
        (doseq [p (fs/list-dir dir)]
          (try
            (when (and (fs/directory? p)
                       (< (fs/file-time->millis (fs/last-modified-time p)) cutoff))
              (when (has-job-artifacts? p)
                (let [job-id (fs/file-name p)]
                  (cache-completed-job! job-id (snapshot-job-dir job-id p job-tail-chars))))
              (fs/delete-tree p))
            (catch Exception e (report-failure! "prune entry" e))))))
    (catch Exception e (report-failure! "prune list" e))))

(defn- attach-exit-cache! [id dir proc]
  (when-let [^java.lang.Process p (:proc proc)]
    (try
      (.thenRun (.onExit p)
                ^Runnable
                (fn []
                  (try
                    (when (fs/exists? dir)
                      (let [exit-code (or (read-exit-code dir)
                                          (when-not (.isAlive p) (.exitValue p)))
                            st (cond
                                 (fs/exists? (fs/path dir "killed")) {:status :killed}
                                 (some? exit-code) {:status :done :exit/code exit-code}
                                 :else {:status :finished-no-exit-code})]
                        (cache-completed-job!
                         id
                         (merge {:job/id id
                                 :job/state (:status st)
                                 :stdout (tail-file (fs/path dir "stdout.log") job-tail-chars)
                                 :stderr (tail-file (fs/path dir "stderr.log") job-tail-chars)}
                                st))))
                    (catch Exception e
                      (binding [*out* *err*] (println "[shell-jobs] onExit cache error:" (ex-message e)))))))
      (catch Exception e
        (binding [*out* *err*] (println "[shell-jobs] attach onExit error:" (ex-message e)))))))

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
          script (str "#!/bin/sh\n"
                      "__theseus_write_rc() {\n"
                      "  __theseus_rc=$?\n"
                      "  printf '%s' \"$__theseus_rc\" > '" exit-path "'\n"
                      "}\n"
                      "trap __theseus_write_rc EXIT\n"
                      cmd "\n")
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
      (attach-exit-cache! id dir proc)
      (common/ok-result "shell"
                        (assoc (dissoc record :started) :status :running
                               :note "poll with job_output {id, wait_ms: 5000}, stop with job_kill {id}")))
    (catch Exception e
      (common/error-result "shell"
                           (str "Could not start background job: "
                                (or (ex-message e) (.getName (class e))))
                           {:executed? false}))))

(defn- number-arg [n fallback]
  (or (when (integer? n) n) (when (string? n) (parse-long n)) fallback))

(defn- file-byte-length [path]
  (try
    (let [f (fs/file path)]
      (if (.exists f) (long (.length f)) 0))
    (catch Exception _ 0)))

(defn- combined-log-bytes [dir]
  (+ (file-byte-length (fs/path dir "stdout.log"))
     (file-byte-length (fs/path dir "stderr.log"))))

(defn output! [{:keys [max_chars wait_ms] :as args}]
  (if-let [job-id (extract-job-id args)]
    (let [dir (job-dir-for job-id)
          cap (max 500 (min 64000 (long (number-arg max_chars job-tail-chars))))]
      (if-not (fs/exists? dir)
        (if-let [cached (cached-job job-id)]
          (common/ok-result "job_output"
                            (-> cached
                                (dissoc :cached-at)
                                (assoc :stdout (truncate-tail (:stdout cached) cap)
                                       :stderr (truncate-tail (:stderr cached) cap)
                                       :job/state (:status cached)
                                       :cached? true)))
          (common/error-result "job_output" (str "No such job: " job-id) {:job/id job-id}))
        (let [wait-budget (max 0 (min 30000 (long (number-arg wait_ms 0))))
              wait-for-exit? (boolean (or (:wait_for_exit args) (get args "wait_for_exit")))
              initial-bytes (when (and (pos? wait-budget) (not wait-for-exit?))
                              (combined-log-bytes dir))
              t0 (System/currentTimeMillis)
              deadline (+ t0 wait-budget)
              [st woke?] (loop [cur (job-status dir)]
                           (cond
                             (not= :running (:status cur))
                             [cur false]

                             (and (some? initial-bytes)
                                  (> (combined-log-bytes dir) initial-bytes))
                             (let [coalesce (min 250 (max 0 (- deadline (System/currentTimeMillis))))]
                               (when (pos? coalesce) (Thread/sleep coalesce))
                               (let [after (job-status dir)]
                                 [after (= :running (:status after))]))

                             (< (System/currentTimeMillis) deadline)
                             (do (Thread/sleep (min 150 (max 10 (- deadline (System/currentTimeMillis)))))
                                 (recur (job-status dir)))

                             :else
                             [cur false]))
              waited (- (System/currentTimeMillis) t0)
              body (merge {:job/id job-id
                           :job/state (:status st)
                           :stdout (tail-file (fs/path dir "stdout.log") cap)
                           :stderr (tail-file (fs/path dir "stderr.log") cap)}
                          st)]
          (when (terminal-status? (:status st))
            (cache-completed-job! job-id body))
          (common/ok-result "job_output"
                            (cond-> body
                              (pos? wait-budget) (assoc :waited_ms waited)
                              woke? (assoc :woke_on_output? true))))))
    (common/error-result "job_output" "job_output requires a valid :id" {:executed? false})))

(defn- kill-tree!
  "Terminate a job pid and its descendants — delegates to the single source
   (`platform/terminate-pid!`, same ProcessHandle mechanism)."
  [pid]
  (boolean (platform/terminate-pid! pid)))

(defn kill! [args]
  (if-let [job-id (extract-job-id args)]
    (let [dir (job-dir-for job-id)]
      (if-not (fs/exists? dir)
        (if-let [cached (cached-job job-id)]
          (common/ok-result "job_kill" {:job/id job-id :killed? false
                                        :status :not-running
                                        :job/state (:status cached)
                                        :cached? true})
          (common/error-result "job_kill" (str "No such job: " job-id) {:job/id job-id}))
        (let [killed? (kill-tree! (:pid (job-record dir)))]
          (when killed?
            (try (spit (str (fs/path dir "killed")) (str (java.time.Instant/now)))
                 (catch Exception e (report-failure! "record cancellation" e))))
          (let [snap (if killed?
                       {:job/id job-id
                        :status :killed
                        :job/state :killed
                        :stdout (tail-file (fs/path dir "stdout.log") job-tail-chars)
                        :stderr (tail-file (fs/path dir "stderr.log") job-tail-chars)}
                       (snapshot-job-dir job-id dir job-tail-chars))]
            (when (terminal-status? (:status snap))
              (cache-completed-job! job-id snap)))
          (common/ok-result "job_kill" {:job/id job-id :killed? killed?
                                       :status (if killed? :killed :not-running)}))))
    (common/error-result "job_kill" "job_kill requires a valid :id" {:executed? false})))
