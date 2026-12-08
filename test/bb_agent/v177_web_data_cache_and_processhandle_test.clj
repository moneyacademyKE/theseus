(ns bb-agent.v177-web-data-cache-and-processhandle-test
  "ADR 0093 (v1.77.0): Stat-keyed EDN & tool-rows caching in web-data,
   in-process ProcessHandle PID liveness, and stat-keyed checkout-identity."
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [babashka.process :as p]
            [bb-agent.config :as config]
            [bb-agent.web-data :as data]
            [clojure.test :refer [deftest is testing]]))

(deftest read-edn-cached-and-tool-rows-invalidation-test
  (let [h1 (fs/create-temp-dir {:prefix "theseus-v177-h1-"})
        h2 (fs/create-temp-dir {:prefix "theseus-v177-h2-"})]
    (try
      (fs/create-dirs (fs/path h1 "state"))
      (fs/create-dirs (fs/path h2 "state"))
      (let [u1 (fs/path h1 "state" "usage.edn")
            u2 (fs/path h2 "state" "usage.edn")
            e1 [{:usage/event :tool :tool/name "read_file" :ok true :created/at "2026-12-07T00:00:00Z"}]
            e2 (conj e1 {:usage/event :tool :tool/name "edit_file" :ok true :created/at "2026-12-07T00:00:01Z"})]
        (spit (str u1) (pr-str e1))
        (spit (str u2) (pr-str []))

        (testing "caches parsed EDN on unchanged file and invalidates immediately on append"
          (with-redefs [config/home (constantly (str h1))]
            (let [r1 (data/tool-rows)]
              (is (= 1 (count r1)))
              (is (= "read_file" (:tool (first r1))))
              (is (contains? @@#'data/edn-cache (str (fs/absolutize u1)))
                  "usage.edn must be cached in edn-cache"))
            (spit (str u1) (pr-str e2))
            (let [r2 (data/tool-rows)]
              (is (= 2 (count r2)) "appended event invalidates cache immediately"))))

        (testing "isolates rebound config/home cleanly"
          (with-redefs [config/home (constantly (str h2))]
            (is (empty? (data/tool-rows))))))
      (finally
        (fs/delete-tree h1)
        (fs/delete-tree h2)))))

(deftest pid-alive-uses-processhandle-without-shelling-out-test
  (let [shell-calls (atom 0)
        my-pid (str (.pid (java.lang.ProcessHandle/current)))]
    (with-redefs [p/shell (fn [& _] (swap! shell-calls inc) {:exit 1})]
      (is (true? (#'data/pid-alive my-pid)))
      (is (false? (#'data/pid-alive "99999999")))
      (is (false? (#'data/pid-alive "not-a-pid")))
      (is (false? (#'data/pid-alive nil)))
      (is (zero? @shell-calls) "pid-alive must use ProcessHandle/of without spawning kill -0"))))

(deftest checkout-identity-caches-steady-state-and-refreshes-on-commit-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v177-git-"})]
    (try
      (p/shell {:dir (str tmp) :out :string :err :string} "git" "init" "-q")
      (p/shell {:dir (str tmp) :out :string :err :string} "git" "config" "user.email" "t@example.com")
      (p/shell {:dir (str tmp) :out :string :err :string} "git" "config" "user.name" "Test")
      (spit (str (fs/path tmp "a.txt")) "one\n")
      (p/shell {:dir (str tmp) :out :string :err :string} "git" "add" "a.txt")
      (p/shell {:dir (str tmp) :out :string :err :string} "git" "commit" "-q" "-m" "first")
      (let [id1 (data/checkout-identity (str tmp))
            shell-calls (atom 0)]
        (is (some? (:root id1)))
        (is (some? (:git id1)))
        (with-redefs [p/shell (fn [& _] (swap! shell-calls inc) {:exit 1})]
          (is (= id1 (data/checkout-identity (str tmp))))
          (is (zero? @shell-calls) "steady-state checkout-identity must not fork git"))
        (spit (str (fs/path tmp "a.txt")) "two\n")
        (p/shell {:dir (str tmp) :out :string :err :string} "git" "add" "a.txt")
        (p/shell {:dir (str tmp) :out :string :err :string} "git" "commit" "-q" "-m" "second")
        (let [id2 (data/checkout-identity (str tmp))]
          (is (not= (:git id1) (:git id2))
              "new commit must invalidate checkout-identity cache immediately")))
      (finally
        (platform/delete-tree-safe! tmp)))))
