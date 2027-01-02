(ns bb-agent.armed-restart
  "Durable armed restart (bd-78cb). Kick the poller ONLY once the
   pending-turns journal no longer names the session, then require a NEW
   boot line strictly after the pre-kick log line count.

   Three deploys in a row hand-rolled this as a throwaway shell script.
   This is the one seam: the decision is pure and every side effect is
   injected, so the whole thing is exercisable on fixtures with no real
   launchctl anywhere near the tests."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.config :as config]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def default-grace-ms 30000)
(def default-poll-ms 2000)
(def default-timeout-ms 300000)

(def usage-note
  (str "Usage: bb armed-restart --session <pending-id> [--log <path>] "
       "[--pending <path>] [--receipt <path>] [--tag <tag>] "
       "[--grace-sec N] [--poll-sec N] [--timeout-sec N] "
       "[--kick <cmd>] [--deliver <cmd>]"))

(defn parse-flags
  "Parse the armed-restart flags. A malformed flag is an error, never a
   guess -- a helper that guesses will kick the wrong thing."
  [flags]
  (loop [xs (vec flags) acc {}]
    (if (empty? xs)
      acc
      (let [x (first xs) more (rest xs)]
        (cond
          (= x "--session") (if (seq more) (recur (rest more) (assoc acc :session (first more))) (assoc acc :error "--session needs a pending id"))
          (= x "--log") (if (seq more) (recur (rest more) (assoc acc :log (first more))) (assoc acc :error "--log needs a path"))
          (= x "--pending") (if (seq more) (recur (rest more) (assoc acc :pending (first more))) (assoc acc :error "--pending needs a path"))
          (= x "--receipt") (if (seq more) (recur (rest more) (assoc acc :receipt (first more))) (assoc acc :error "--receipt needs a path"))
          (= x "--tag") (if (seq more) (recur (rest more) (assoc acc :tag (first more))) (assoc acc :error "--tag needs a tag name"))
          (= x "--grace-sec") (if (seq more) (recur (rest more) (assoc acc :grace-sec (parse-long (first more)))) (assoc acc :error "--grace-sec needs a number"))
          (= x "--poll-sec") (if (seq more) (recur (rest more) (assoc acc :poll-sec (parse-long (first more)))) (assoc acc :error "--poll-sec needs a number"))
          (= x "--timeout-sec") (if (seq more) (recur (rest more) (assoc acc :timeout-sec (parse-long (first more)))) (assoc acc :error "--timeout-sec needs a number"))
          (= x "--kick") (if (seq more) (recur (rest more) (assoc acc :kick (first more))) (assoc acc :error "--kick needs a command"))
          (= x "--deliver") (if (seq more) (recur (rest more) (assoc acc :deliver (first more))) (assoc acc :error "--deliver needs a command"))
          :else (recur more (assoc acc :error (str "unknown flag " x))))))))

(defn booting-line-indices
  "Indexes of boot lines in a log vector, e.g. \"theseus v2.184.0 booting\"."
  [lines]
  (keep-indexed (fn [i l] (when (re-find #"theseus v\S+ booting" l) i)) lines))

(defn wait-until-clear
  "Wait until pending? is false. Returns true when clear, false on timeout."
  [{:keys [pending? sleep-ms now-ms poll-ms timeout-ms]} start]
  (loop []
    (cond
      (not (pending?)) true
      (> (- (long (now-ms)) (long start)) (long timeout-ms)) false
      :else (do (sleep-ms poll-ms) (recur)))))

(defn wait-for-new-boot
  "After the kick, wait for a boot line at a 0-based index at or after the
   pre-kick line count. A boot line that was already in the log never
   satisfies this: the new one is strictly later in the file."
  [{:keys [log-lines sleep-ms now-ms poll-ms timeout-ms]} start pre-count]
  (loop []
    (let [lines (log-lines)
          idx (last (filter #(>= (long %) (long pre-count))
                            (booting-line-indices lines)))]
      (cond
        idx {:boot-line-index idx :boot-line (nth lines idx) :pre-count pre-count}
        (> (- (long (now-ms)) (long start)) (long timeout-ms))
        {:error (str "NO-NEW-BOOT-LINE pre=" pre-count)}
        :else (do (sleep-ms poll-ms) (recur))))))

(defn run-armed-restart
  "The whole decision, with every side effect injected.

   opts: :pending? (fn -> bool)  :log-lines (fn -> [string])
         :kick (fn)  :sleep-ms (fn n)  :now-ms (fn -> ms)
         :poll-ms :grace-ms :timeout-ms

   Returns {:status :ok|:error ...}. Success carries :boot-line-index,
   :boot-line and :pre-count. Failure carries :error, which is
   NO-NEW-BOOT-LINE pre=<n> when the daemon wrote no fresh boot line."
  [{:keys [pending? log-lines kick sleep-ms now-ms poll-ms grace-ms timeout-ms]
    :or {poll-ms default-poll-ms
         grace-ms default-grace-ms
         timeout-ms default-timeout-ms}}]
  (let [start (now-ms)
        deps {:pending? pending? :log-lines log-lines :sleep-ms sleep-ms
              :now-ms now-ms :poll-ms poll-ms :timeout-ms timeout-ms}]
    (loop []
      (if-not (wait-until-clear deps start)
        {:status :error
         :error (str "TIMEOUT: pending still names the session after " timeout-ms "ms")}
        (do
          (sleep-ms grace-ms)
          (if (pending?)
            (recur)
            (let [pre-count (count (log-lines))]
              (kick)
              (let [r (wait-for-new-boot deps start pre-count)]
                (if (:error r)
                  {:status :error :error (:error r)}
                  (assoc r :status :ok))))))))))

(defn pending-names?
  "True when the pending-turns journal names this session id."
  [path session]
  (try
    (let [data (edn/read-string (slurp path))]
      (boolean (and (map? data) (contains? data (str session)))))
    (catch Exception _ false)))

(defn log-lines-of
  "The log file as a vector of lines (empty when absent)."
  [path]
  (if (and path (.exists (java.io.File. path)))
    (vec (str/split-lines (slurp path)))
    []))

(defn shell-out
  "Run a shell command string, capturing out/err/exit."
  [cmd]
  (let [res (p/shell {:out :string :err :string :continue true} "bash" "-lc" cmd)]
    {:out (str/trim (or (:out res) ""))
     :err (str/trim (or (:err res) ""))
     :exit (:exit res)}))

(defn receipt-dir []
  (str (fs/path (config/home) "state" "release-witnesses")))

(defn default-receipt-path [tag]
  (str (fs/path (receipt-dir)
                (str "armed-restart-" (or tag "untagged") "-"
                     (str/replace (str (java.time.Instant/now)) ":" "-") ".txt"))))

(defn write-receipt!
  "Write the receipt under state/release-witnesses/ -- never a reused
   state/tmp file the next deploy would overwrite."
  [path lines]
  (fs/create-dirs (fs/path (fs/parent path)))
  (spit path (str (str/join "\n" lines) "\n"))
  path)

(defn build-receipt
  "The receipt body: the new boot line, the live PID and its start time,
   the running version, HEAD sha, tag sha, and the ancestor check exit."
  [{:keys [boot-line boot-line-index pre-count session tag pid-file repo]}]
  (let [ancestor (when tag
                   (shell-out (str "git -C " (or repo ".") " merge-base --is-ancestor "
                                   tag "^{} HEAD")))
        head (shell-out "git rev-parse HEAD")
        tag-sha (when tag (shell-out (str "git rev-parse " tag "^{}")))]
    (concat
     [(str "armed-restart receipt " (str (java.time.Instant/now)))
      (str "session:      " session)
      (str "pre-count:    " pre-count)
      (str "boot line:    " boot-line-index " " boot-line)
      (str "live pid:     " (or (when pid-file (when (.exists (java.io.File. pid-file))
                                                      (str/trim (slurp pid-file))))
                                "unknown"))
      (str "pid start:    " (:out (shell-out (str "ps -o lstart= -p "
                                                  (or (when pid-file (when (.exists (java.io.File. pid-file))
                                                                (str/trim (slurp pid-file))))
                                                      "")))))
      (str "version:      " (:out (shell-out "theseus --version")))
      (str "HEAD:         " (:out head))
      (str "tag sha:      " (:out tag-sha))
      (str "ancestor exit:" (when ancestor (:exit ancestor)))]
     (when (and ancestor (not= 0 (:exit ancestor)))
       [(str "ancestor stderr:" (:err ancestor))]))))

(defn -main
  "CLI entry. Exit 0 only when a NEW boot line was observed."
  [args]
  (let [{:keys [session log pending receipt tag kick deliver grace-sec poll-sec timeout-sec error]}
        (parse-flags args)]
    (if (or error (str/blank? (str session)))
      (do (binding [*out* *err*]
            (println (or error usage-note)))
          (System/exit 2))
      (let [log-path (or log (str (fs/path (config/home) "state" "telegram-poll.log")))
            pending-path (or pending (str (fs/path (config/home) "state" "pending-turns.edn")))
            grace-ms (* 1000 (long (or grace-sec 30)))
            poll-ms (* 1000 (long (or poll-sec 2)))
            timeout-ms (* 1000 (long (or timeout-sec 300)))
            kick-cmd (or kick "launchctl kickstart -k gui/$(id -u)/com.theseus.telegram")
            res (run-armed-restart
                 {:pending? #(pending-names? pending-path session)
                  :log-lines #(log-lines-of log-path)
                  :kick #(shell-out kick-cmd)
                  :sleep-ms #(Thread/sleep %)
                  :now-ms #(System/currentTimeMillis)
                  :poll-ms poll-ms
                  :grace-ms grace-ms
                  :timeout-ms timeout-ms})]
        (if (= :error (:status res))
          (do (binding [*out* *err*] (println (:error res)))
              (System/exit 1))
          (let [rpath (or receipt (default-receipt-path tag))
                body (build-receipt {:boot-line (:boot-line res)
                                     :boot-line-index (:boot-line-index res)
                                     :pre-count (:pre-count res)
                                     :session session
                                     :tag tag
                                     :pid-file (get (parse-flags args) :pid-file)
                                     :repo "."})]
            (write-receipt! rpath body)
            (when deliver
              (shell-out (str deliver " " rpath)))
            (println (str "armed-restart ok: boot line " (:boot-line-index res)
                          " receipt " rpath))
            (System/exit 0)))))))
