(ns bb-agent.doctor-social-video-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.doctor :as doctor]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-social-video-home [jobs-data f]
  (let [home (str (fs/create-temp-dir {:prefix "theseus-doc-sv-"}))]
    (try
      (fs/create-dirs (fs/path home "state" "social-video"))
      (spit (str (fs/path home "state" "social-video" "creators.edn"))
            (pr-str {"c1" {}}))
      (when (some? jobs-data)
        (spit (str (fs/path home "state" "social-video" "jobs.edn"))
              (pr-str jobs-data)))
      (with-redefs [config/home (constantly home)]
        (f))
      (finally
        (fs/delete-tree home)))))

(deftest social-video-health-ok-when-no-queued-or-sending
  (testing "map-of-jobs with only terminal statuses returns :ok and reports all four counters"
    (with-social-video-home
      {:j1 {:status :sent}
       :j2 {:status :unconfirmed}
       :j3 {:status :failed}
       :j4 {:status :failed}}
      (fn []
        (let [res (doctor/check-social-video-health)
              msg (:message res)]
          (is (= :ok (:status res)))
          (is (= :social-video (:check res)))
          (is (str/includes? msg "queued=0"))
          (is (str/includes? msg "sending=0"))
          (is (str/includes? msg "unconfirmed=1"))
          (is (str/includes? msg "failed=2")))))))

(deftest social-video-health-warns-when-sending-present
  (testing "map-of-jobs with :sending > 0 returns :warning"
    (with-social-video-home
      {:j1 {:status :sending}
       :j2 {:status :unconfirmed}
       :j3 {:status :sent}}
      (fn []
        (let [res (doctor/check-social-video-health)
              msg (:message res)]
          (is (= :warning (:status res)))
          (is (str/includes? msg "queued=0"))
          (is (str/includes? msg "sending=1"))
          (is (str/includes? msg "unconfirmed=1"))
          (is (str/includes? msg "failed=0")))))))

(deftest social-video-health-warns-when-queued-present
  (testing "map-of-jobs with :queued > 0 returns :warning"
    (with-social-video-home
      {:j1 {:status :queued}
       :j2 {:status :queued}
       :j3 {:status :failed}}
      (fn []
        (let [res (doctor/check-social-video-health)
              msg (:message res)]
          (is (= :warning (:status res)))
          (is (str/includes? msg "queued=2"))
          (is (str/includes? msg "sending=0"))
          (is (str/includes? msg "unconfirmed=0"))
          (is (str/includes? msg "failed=1")))))))

(deftest social-video-health-supports-vector-of-jobs
  (testing "vector-of-jobs shape counts :queued, :sending, :unconfirmed, :failed and warns"
    (with-social-video-home
      [{:status :queued}
       {:status :sending}
       {:status :unconfirmed}
       {:status :unconfirmed}
       {:status :failed}]
      (fn []
        (let [res (doctor/check-social-video-health)
              msg (:message res)]
          (is (= :warning (:status res)))
          (is (str/includes? msg "queued=1"))
          (is (str/includes? msg "sending=1"))
          (is (str/includes? msg "unconfirmed=2"))
          (is (str/includes? msg "failed=1")))))))
