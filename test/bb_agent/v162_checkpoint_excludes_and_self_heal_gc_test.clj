(ns bb-agent.v162-checkpoint-excludes-and-self-heal-gc-test
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [bb-agent.checkpoints :as checkpoints]
            [bb-agent.config :as config]
            [bb-agent.self-heal :as self-heal]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest shadow-git-excludes-build-venv-and-cache-artifacts-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v162-excl-"})
        home-dir (fs/path tmp "home")
        ws-dir (fs/path tmp "ws")]
    (try
      (fs/create-dirs home-dir)
      (fs/create-dirs (fs/path ws-dir "src"))
      (fs/create-dirs (fs/path ws-dir "build"))
      (fs/create-dirs (fs/path ws-dir ".venv" "lib"))
      (fs/create-dirs (fs/path ws-dir ".cpcache"))
      (spit (str (fs/path ws-dir "src" "app.clj")) "(ns app)\n")
      (spit (str (fs/path ws-dir "build" "artifact.bin")) "BIG-BUILD-DATA")
      (spit (str (fs/path ws-dir ".venv" "lib" "pkg.py")) "VENV-DATA")
      (spit (str (fs/path ws-dir ".cpcache" "cached.cp")) "CACHE-DATA")
      (with-redefs [config/home (fn [] home-dir)]
        (let [snap (checkpoints/snapshot! (str ws-dir) "v162-excl")
              _ (spit (str (fs/path ws-dir "src" "app.clj")) "(ns app) ; changed\n")
              _ (spit (str (fs/path ws-dir "build" "artifact.bin")) "MUTATED-BUILD-DATA")
              _ (spit (str (fs/path ws-dir ".venv" "lib" "pkg.py")) "MUTATED-VENV-DATA")
              diff (checkpoints/diff-since (str ws-dir) (:commit snap))]
          (is (true? (:ok? snap)))
          (is (str/includes? diff "app.clj"))
          (is (not (str/includes? diff "artifact.bin")) "build/ artifacts must be excluded from shadow-git")
          (is (not (str/includes? diff "pkg.py")) ".venv/ must be excluded from shadow-git")))
      (finally
        (platform/delete-tree-safe! tmp)))))

(deftest self-heal-prunes-stale-checkpoints-recipe-runs-and-timelines-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v162-gc-"})
        home-dir (fs/path tmp "home")
        now-ms (System/currentTimeMillis)
        old-ms (- now-ms (* 35 24 3600 1000))
        fresh-ms (- now-ms (* 1 3600 1000))]
    (try
      (let [old-cp (fs/path home-dir "state" "checkpoints" "deadbeef" ".git")
            fresh-cp (fs/path home-dir "state" "checkpoints" "cafebabe" ".git")
            old-rr (fs/path home-dir "state" "recipe-runs" "old-run.edn")
            fresh-rr (fs/path home-dir "state" "recipe-runs" "fresh-run.edn")
            old-tl (fs/path home-dir "state" "timelines" "old-sess.edn")
            fresh-tl (fs/path home-dir "state" "timelines" "fresh-sess.edn")]
        (fs/create-dirs old-cp)
        (fs/create-dirs fresh-cp)
        (fs/create-dirs (fs/parent old-rr))
        (fs/create-dirs (fs/parent old-tl))
        (spit (str (fs/path old-cp "HEAD")) "ref: refs/heads/main\n")
        (spit (str (fs/path fresh-cp "HEAD")) "ref: refs/heads/main\n")
        (spit (str old-rr) "{:ok? true}")
        (spit (str fresh-rr) "{:ok? true}")
        (spit (str old-tl) "{:steps [] :next-seq 0}")
        (spit (str fresh-tl) "{:steps [] :next-seq 0}")
        (doseq [p [(fs/path old-cp "HEAD") old-cp (fs/parent old-cp) old-rr old-tl]]
          (fs/set-last-modified-time p old-ms))
        (doseq [p [(fs/path fresh-cp "HEAD") fresh-cp (fs/parent fresh-cp) fresh-rr fresh-tl]]
          (fs/set-last-modified-time p fresh-ms))
        (with-redefs [config/home (fn [] home-dir)]
          (testing "Dry-run diagnose reports stale checkpoints, recipe-runs, and timelines without deleting"
            (let [diag (self-heal/diagnose {:now-ms now-ms})]
              (is (= 1 (:stale-checkpoints diag)))
              (is (= 1 (count (:stale-recipe-runs diag))))
              (is (= 1 (count (:stale-timelines diag))))
              (is (fs/exists? (fs/parent old-cp)))
              (is (fs/exists? old-rr))
              (is (fs/exists? old-tl))))
          (testing "Apply heal! prunes expired checkpoints, recipe-runs, and timelines while keeping fresh ones"
            (let [res (self-heal/heal! {:apply? true :now-ms now-ms})]
              (is (= 1 (:pruned-checkpoints res)))
              (is (= 1 (:pruned-recipe-runs res)))
              (is (= 1 (:pruned-timelines res)))
              (is (not (fs/exists? (fs/parent old-cp))))
              (is (not (fs/exists? old-rr)))
              (is (not (fs/exists? old-tl)))
              (is (fs/exists? (fs/parent fresh-cp)))
              (is (fs/exists? fresh-rr))
              (is (fs/exists? fresh-tl))))))
      (finally
        (platform/delete-tree-safe! tmp)))))
