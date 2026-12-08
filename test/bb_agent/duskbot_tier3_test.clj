(ns bb-agent.duskbot-tier3-test
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [bb-agent.checkpoints :as ckpt]
            [bb-agent.config :as config]
            [bb-agent.state-hygiene :as hygiene]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest shadow-git-checkpoints-snapshot-diff-and-restore-without-touching-repo
  (let [home (fs/create-temp-dir {:prefix "theseus-ckpt-home-"})
        work (fs/create-temp-dir {:prefix "theseus-ckpt-work-"})]
    (try
      (with-redefs [config/home (constantly (str home))]
        (testing "refuses dangerous root/home directories"
          (is (some? (ckpt/refusal-reason "/")))
          (is (some? (ckpt/refusal-reason (System/getProperty "user.home")))))
        (testing "snapshots, diffs, and restores a plain non-git workspace"
          (spit (str (fs/path work "note.txt")) "v1\n")
          (let [s1 (ckpt/snapshot! (str work) "before turn 1")]
            (is (true? (:ok? s1)))
            (is (not (fs/exists? (fs/path work ".git"))) "never creates .git inside workspace")
            (spit (str (fs/path work "note.txt")) "v2-broken\n")
            (let [d (ckpt/diff-since (str work) (:commit s1))]
              (is (str/includes? d "v2-broken")))
            (let [r (ckpt/restore! (str work) (:commit s1))]
              (is (true? (:ok? r)))
              (is (= "v1\n" (slurp (str (fs/path work "note.txt")))))
              (is (empty? (hygiene/violations (fs/path home "state"))))))))
      (finally
        (platform/delete-tree-safe! home)
        (platform/delete-tree-safe! work)))))
