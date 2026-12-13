(ns bb-agent.p1-background-jobs-test
  "Background shell jobs (audit P0-2): `shell {background: true}` returns a
   handle immediately, `job_output` tails the log and reports status, and
   `job_kill` terminates the tree with an honest status."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.tool :as tool]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [tmp (fs/create-temp-dir {:prefix "theseus-bgjobs-"})]
    (try
      (with-redefs [config/home (fn [] tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(defn- cfg [dir]
  {:session/id "bg-jobs-test"
   :cwd (str dir)
   :approval/mode :auto-all
   :repl/enforce false})

(defn- call [name args c]
  (tool/handle-tool-request {:tool/name name :tool/args args} c))

(defn- await-status
  "Poll until `status` is not :running, or `tries` is exhausted."
  [id c tries]
  (loop [n tries]
    (let [r (call "job_output" {:id id} c)
          st (:status r)]
      (if (or (= :running st) (zero? n))
        (if (zero? n) r (do (Thread/sleep 120) (recur (dec n))))
        r))))

(deftest background-shell-returns-handle-immediately-test
  (with-temp-home
    (fn [home]
      (let [c (cfg home)
            t0 (System/currentTimeMillis)
            start (call "shell" {:cmd "sleep 1; echo bg-done" :background true} c)
            elapsed (- (System/currentTimeMillis) t0)
            id (:job/id start)]
        (testing "the call returns a job id without waiting for the command"
          (is (= :running (:status start)))
          (is (string? id))
          (is (< elapsed 1500) (str "start took " elapsed "ms")))
        (testing "the job is recorded with a pid"
          (is (integer? (:pid start))))
        (testing "polling reaches :done with the real exit code and stdout"
          (let [done (await-status id c 40)]
            (is (= :done (:status done)))
            (is (= 0 (:exit/code done)))
            (is (re-find #"bg-done" (str (:stdout done))))))))))

(deftest job-kill-terminates-and-reports-killed-test
  (with-temp-home
    (fn [home]
      (let [c (cfg home)
            start (call "shell" {:cmd "sleep 120" :background true} c)
            id (:job/id start)]
        (Thread/sleep 250)
        (let [k (call "job_kill" {:id id} c)]
          (is (= :killed (:status k)))
          (is (true? (:killed? k))))
        (let [after (call "job_output" {:id id} c)]
          (is (= :killed (:status after))
              "a killed job must not report as running or as a clean exit"))))))

(deftest job-output-unknown-id-is-an-error-not-a-crash-test
  (with-temp-home
    (fn [home]
      (let [r (call "job_output" {:id "sh-does-not-exist"} (cfg home))]
        (is (= :error (:status r)))
        (is (re-find #"No such job" (str (:error/message r))))))))

(deftest background-command-quoting-survives-test
  (with-temp-home
    (fn [home]
      (let [c (cfg home)
            start (call "shell" {:cmd "echo \"double 'single' $HOME\" | tr a-z A-Z"
                                 :background true} c)
            done (await-status (:job/id start) c 40)]
        (testing "the command runs from a script file, so nested quotes are not re-parsed"
          (is (= :done (:status done)))
          (is (re-find #"DOUBLE 'SINGLE'" (str (:stdout done)))))))))

(deftest starting-a-job-prunes-expired-job-directories-test
  (with-temp-home
    (fn [home]
      (let [jobs (fs/path home "state" "shell-jobs")
            stale (fs/path jobs "sh-ancient-0001")
            fresh (fs/path jobs "sh-recent-0002")]
        (fs/create-dirs stale)
        (fs/create-dirs fresh)
        (fs/set-last-modified-time stale
                                   (java.nio.file.attribute.FileTime/from
                                    (.minus (java.time.Instant/now)
                                            30
                                            java.time.temporal.ChronoUnit/DAYS)))
        (let [c (cfg home)
              start (call "shell" {:cmd "echo pruned" :background true} c)]
          (is (= :running (:status start)))
          (is (not (fs/exists? stale))
              "a job directory older than the retention window is swept")
          (is (fs/exists? fresh)
              "a recent job directory survives the sweep")
          (await-status (:job/id start) c 40))))))

;; ---------------------------------------------------------------------------
;; The timeout error must name the escape hatch (session audit round 2): 235
;; "timed out shell command" errors, and the fix (background jobs) existed but
;; the message never mentioned it, so the model kept retrying in the foreground
;; and sleep-polling.
;; ---------------------------------------------------------------------------

(deftest timeout-error-names-the-background-mode-test
  (with-temp-home
    (fn [_tmp]
      (let [r (tool/handle-tool-request
               {:tool/name "shell" :approval/policy :auto-all
                :tool/args {:cmd "sleep 5" :timeout-ms 300}}
               {:session/id "s-timeout" :cwd (str (fs/cwd))})]
        (is (= :error (:status r)))
        (is (true? (:timed-out? r)))
        (let [msg (str (:error/message r))]
          (is (str/includes? msg "Timed out"))
          (is (str/includes? msg ":background")
              "the message must name the parameter that fixes it")
          (is (str/includes? msg "job_output")
              "and the tool that reads the job"))))))
