(ns bb-agent.v179-tilde-expansion-and-schedule-lock-isolation-test
  "ADR 0095 (v1.79.0): Tilde (~) expansion in tool/path.clj and cross-process
   schedule overlap lock + per-schedule fault isolation in schedule.clj."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.schedule :as sched]
            [bb-agent.tool.path :as tpath]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest tilde-expansion-across-path-tools-and-secret-guards-test
  (let [user-home (System/getProperty "user.home")]
    (testing "checked-write-path expands ~/ to user.home instead of literal ./~"
      (let [p (tpath/checked-write-path "write_file" "~/theseus/demo.txt")]
        (is (= (str (fs/path user-home "theseus" "demo.txt")) (str p)))
        (is (not (str/includes? (str p) "/~/")))))

    (testing "checked-read-path expands ~ to user.home"
      (let [p (tpath/checked-read-path "list_files" "~")]
        (is (= (str (fs/path user-home)) (str p)))))

    (testing "protected-secret-path? and protected-write-path? expand ~/.ssh/*"
      (is (true? (tpath/protected-secret-path? "~/.ssh/id_ed25519")))
      (is (true? (tpath/protected-write-path? "~/.ssh/authorized_keys"))))

    (testing "non-leading tilde filenames are left untouched"
      (let [p (tpath/checked-write-path "write_file" "notes/backup~.txt")]
        (is (= "notes/backup~.txt" (str/replace (str p) "\\" "/")))))))

(deftest schedule-cross-process-lock-and-stale-reclaim-test
  (let [home (fs/create-temp-dir {:prefix "theseus-v179-sched-"})]
    (try
      (with-redefs [config/home (constantly (str home))]
        (sched/save-schedules! [{:schedule/id "job-a"
                                 :schedule/command "echo ok"}])
        (let [lock-dir (fs/path home "state" "schedule-locks")
              lock-file (fs/path lock-dir "job-a.lock")
              live-pid (.pid (java.lang.ProcessHandle/current))]
          (fs/create-dirs lock-dir)

          (testing "live PID lockfile prevents cross-process overlap"
            (spit (str lock-file) (pr-str {:pid live-pid :schedule/id "job-a" :at "2026-12-07T00:00:00Z"}))
            (let [res (sched/run-schedule! {} "job-a" "2026-12-07T00:01:00Z")]
              (is (= :locked (:status res)))
              (is (fs/exists? lock-file) "must not delete another live process's lock")))

          (testing "dead PID lockfile is auto-reclaimed and cleaned up after run"
            (spit (str lock-file) (pr-str {:pid 99999999 :schedule/id "job-a" :at "2026-12-07T00:00:00Z"}))
            (let [res (sched/run-schedule! {} "job-a" "2026-12-07T00:02:00Z")]
              (is (= :ok (:status res)))
              (is (= "ok" (:assistant/final res)))
              (is (not (fs/exists? lock-file)) "lockfile must be released in finally")))))
      (finally
        (fs/delete-tree home)))))

(deftest run-all-schedules-isolates-exceptions-per-schedule-test
  (let [home (fs/create-temp-dir {:prefix "theseus-v179-iso-"})]
    (try
      (with-redefs [config/home (constantly (str home))
                    core/run-turn! (fn [_ prompt]
                                     (if (= prompt "boom")
                                       (throw (ex-info "provider exploded" {}))
                                       {:assistant/final "survived"}))]
        (sched/add-schedule! "bad-job" "boom")
        (sched/add-schedule! "good-job" "ok")
        (let [results (sched/run-all-schedules! {} (java.time.ZonedDateTime/now))]
          (is (= 2 (count results)))
          (is (= :failed (:status (first results))))
          (is (= "bad-job" (:schedule/id (first results))))
          (is (= "survived" (:assistant/final (second results))))))
      (finally
        (fs/delete-tree home)))))
