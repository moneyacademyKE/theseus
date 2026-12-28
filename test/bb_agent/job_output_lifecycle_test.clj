(ns bb-agent.job-output-lifecycle-test
  "Lifecycle tests for `job_output`: running polls, idempotent repeated polls of
   completed jobs, recent-completed cache survival across directory reaping and
   pruning, cache size bounding, and unknown-ID error preservation."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.tool :as tool]
            [bb-agent.tool.shell-jobs :as shell-jobs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [tmp (fs/create-temp-dir {:prefix "theseus-job-lifecycle-"})]
    (try
      (shell-jobs/clear-recent-cache!)
      (with-redefs [config/home (fn [] tmp)]
        (f tmp))
      (finally
        (shell-jobs/clear-recent-cache!)
        (fs/delete-tree tmp)))))

(defn- cfg [dir]
  {:session/id "job-lifecycle-test"
   :cwd (str dir)
   :approval/mode :auto-all
   :repl/enforce false})

(defn- call [name args c]
  (tool/handle-tool-request {:tool/name name :tool/args args} c))

(deftest poll-running-then-completed-idempotently-test
  (with-temp-home
    (fn [home]
      (let [c (cfg home)
            start (call "shell" {:cmd "sleep 0.4; echo alpha-line; echo warn-line >&2" :background true} c)
            id (:job/id start)]
        (testing "polling while running reports :running state"
          (let [running (call "job_output" {:id id} c)]
            (is (= :running (:status running)))
            (is (= :running (:job/state running)))
            (is (true? (:executed? running)))))
        (testing "waiting reaches :done with exit code and both streams"
          (let [done1 (call "job_output" {:id id :wait_ms 4000} c)
                done2 (call "job_output" {:id id} c)
                done3 (call "job_output" {:id id} c)]
            (doseq [r [done1 done2 done3]]
              (is (= :done (:status r)))
              (is (= :done (:job/state r)))
              (is (= 0 (:exit/code r)))
              (is (true? (:executed? r)))
              (is (str/includes? (str (:stdout r)) "alpha-line"))
              (is (str/includes? (str (:stderr r)) "warn-line")))))))))

(deftest poll-reaped-completed-and-killed-jobs-return-cached-final-output-test
  (with-temp-home
    (fn [home]
      (let [c (cfg home)]
        (testing "completed job whose directory is deleted still returns final output from cache"
          (let [start (call "shell" {:cmd "echo survived-reap; exit 7" :background true} c)
                id (:job/id start)
                done (call "job_output" {:id id :wait_ms 4000} c)
                job-dir (fs/path home "state" "shell-jobs" id)]
            (is (= :done (:status done)))
            (is (= 7 (:exit/code done)))
            (fs/delete-tree job-dir)
            (is (not (fs/exists? job-dir)))
            (let [after-reap (call "job_output" {:id id} c)]
              (is (= :done (:status after-reap)))
              (is (= :done (:job/state after-reap)))
              (is (= 7 (:exit/code after-reap)))
              (is (true? (:cached? after-reap)))
              (is (str/includes? (str (:stdout after-reap)) "survived-reap")))))

        (testing "killed job whose directory is deleted still returns :killed from cache"
          (let [start (call "shell" {:cmd "echo before-kill; sleep 60" :background true} c)
                id (:job/id start)
                _ (Thread/sleep 200)
                k (call "job_kill" {:id id} c)
                job-dir (fs/path home "state" "shell-jobs" id)]
            (is (= :killed (:status k)))
            (fs/delete-tree job-dir)
            (is (not (fs/exists? job-dir)))
            (let [after-reap (call "job_output" {:id id} c)]
              (is (= :killed (:status after-reap)))
              (is (= :killed (:job/state after-reap)))
              (is (true? (:cached? after-reap)))
              (is (not= :error (:status after-reap))))))))))

(deftest pruned-expired-job-is-cached-before-deletion-test
  (with-temp-home
    (fn [home]
      (let [c (cfg home)
            jobs-root (fs/path home "state" "shell-jobs")
            old-id "sh-expired-cached-001"
            old-dir (fs/path jobs-root old-id)]
        (fs/create-dirs old-dir)
        (spit (str (fs/path old-dir "exit")) "0")
        (spit (str (fs/path old-dir "stdout.log")) "pruned-job-output\n")
        (fs/set-last-modified-time
         old-dir
         (java.nio.file.attribute.FileTime/from
          (.minus (java.time.Instant/now) 30 java.time.temporal.ChronoUnit/DAYS)))
        ;; Starting a new job triggers prune-old-jobs!
        (let [fresh (call "shell" {:cmd "echo trigger-prune" :background true} c)]
          (is (= :running (:status fresh)))
          (is (not (fs/exists? old-dir))
              "expired job directory is removed from disk")
          (let [polled (call "job_output" {:id old-id} c)]
            (is (= :done (:status polled)))
            (is (= :done (:job/state polled)))
            (is (= 0 (:exit/code polled)))
            (is (true? (:cached? polled)))
            (is (str/includes? (str (:stdout polled)) "pruned-job-output")))
          (call "job_output" {:id (:job/id fresh) :wait_ms 3000} c))))))

(deftest cache-is-bounded-and-unknown-ids-still-error-test
  (with-temp-home
    (fn [home]
      (let [c (cfg home)
            jobs-root (fs/path home "state" "shell-jobs")
            total (+ shell-jobs/recent-job-cache-limit 10)]
        (dotimes [i total]
          (let [id (str "sh-bound-" i)
                d (fs/path jobs-root id)]
            (fs/create-dirs d)
            (spit (str (fs/path d "exit")) "0")
            (spit (str (fs/path d "stdout.log")) (str "out-" i "\n"))
            (is (= :done (:status (call "job_output" {:id id} c))))
            (fs/delete-tree d)))
        (testing "oldest evicted entries beyond limit return :error No such job"
          (let [evicted (call "job_output" {:id "sh-bound-0"} c)]
            (is (= :error (:status evicted)))
            (is (re-find #"No such job" (str (:error/message evicted))))))
        (testing "most recent entries within limit are retained in cache"
          (let [latest-id (str "sh-bound-" (dec total))
                kept (call "job_output" {:id latest-id} c)]
            (is (= :done (:status kept)))
            (is (true? (:cached? kept)))
            (is (str/includes? (str (:stdout kept)) (str "out-" (dec total))))))
        (testing "truly unknown job id still returns :error"
          (let [unknown (call "job_output" {:id "sh-never-existed-999"} c)]
            (is (= :error (:status unknown)))
            (is (re-find #"No such job" (str (:error/message unknown))))))))))

(deftest job-id-aliases-and-whitespace-are-accepted-test
  (with-temp-home
    (fn [home]
      (let [c (cfg home)
            start (call "shell" {:cmd "echo alias-ok" :background true} c)
            id (:job/id start)
            _ (call "job_output" {:id id :wait_ms 3000} c)]
        (doseq [args [{:job_id id}
                      {:job/id id}
                      {:id (str "  " id "  ")}]]
          (let [r (shell-jobs/output! args)]
            (is (= :done (:status r)))
            (is (str/includes? (str (:stdout r)) "alias-ok"))))))))
