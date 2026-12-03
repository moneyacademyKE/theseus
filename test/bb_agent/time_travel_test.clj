(ns bb-agent.time-travel-test
  "Red/green TDD suite for v1.15.0 Plandex Cumulative Diff Sandbox & Time-Travel Checkpoints (28 features)."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.time-travel :as tt]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- temp-workspace []
  (let [root (str (fs/temp-dir) "/theseus-tt-" (random-uuid))
        home (str root "/home")
        ws (str root "/work")]
    (fs/create-dirs home)
    (fs/create-dirs ws)
    {:home home :ws ws}))

(deftest timeline-snapshot-cumulative-diff-selective-and-safety-undo
  (let [{:keys [home ws]} (temp-workspace)]
    (with-redefs [config/home (constantly home)]
      (spit (str ws "/a.clj") "(def v 1)\n")
      (spit (str ws "/b.clj") "(def b 1)\n")
      (let [s1 (tt/record-checkpoint! "s-tt" ws "initial baseline")]
        (is (true? (:ok? s1)))
        (is (= "step-1" (:step-id s1)))
        (spit (str ws "/a.clj") "(def v 2)\n(def extra true)\n")
        (spit (str ws "/b.clj") "(def b 999)\n")
        (spit (str ws "/.env") "SECRET=123\n")
        (let [s2 (tt/record-checkpoint! "s-tt" ws "edited a and b")]
          (is (= "step-2" (:step-id s2)))
          (is (= ["step-2" "step-1"] (mapv :step-id (tt/list-checkpoints "s-tt"))))
          (testing "cumulative diff forensics & risk scoring"
            (let [diff-res (tt/cumulative-diff "s-tt" ws "step-1")]
              (is (str/includes? (:diff diff-res) "def v 2"))
              (is (>= (get-in diff-res [:stats :files-changed]) 2))
              (is (#{:medium :high} (get-in diff-res [:risk :level]))))
            (testing "file-diff extracts single-file hunk cleanly"
              (is (str/includes? (tt/file-diff "s-tt" ws "step-1" "a.clj") "def v 2"))))
          (testing "selective file restore rejects traversal & restores only requested file"
            (is (false? (:ok? (tt/restore-file! "s-tt" ws "step-1" "../etc/passwd"))))
            (let [r-file (tt/restore-file! "s-tt" ws "step-1" "a.clj")]
              (is (true? (:ok? r-file)))
              (is (= "(def v 1)\n" (slurp (str ws "/a.clj"))))
              (is (= "(def b 999)\n" (slurp (str ws "/b.clj"))) "unrelated b.clj stays intact")))
          (testing "full restore creates an auto-safety snapshot before rolling back"
            (let [r-full (tt/restore-step! "s-tt" ws "step-1")]
              (is (true? (:ok? r-full)))
              (is (some? (:safety-step-id r-full)))
              (is (= "(def b 1)\n" (slurp (str ws "/b.clj")))))))))))

(deftest timeline-retention-gc-and-chat-commands
  (let [{:keys [home ws]} (temp-workspace)]
    (with-redefs [config/home (constantly home)]
      (spit (str ws "/f.txt") "0\n")
      (dotimes [i 5]
        (spit (str ws "/f.txt") (str i "\n"))
        (tt/record-checkpoint! "s-gc" ws (str "snap-" i)))
      (is (= 5 (count (tt/list-checkpoints "s-gc"))))
      (is (= 3 (:kept (tt/prune-checkpoints! "s-gc" 3))))
      (is (= 3 (count (tt/list-checkpoints "s-gc"))))
      (is (= :checkpoints (intake/chat-command "/checkpoints")))
      (is (= :diff (intake/chat-command "/diff step-1")))
      (is (= :undo (intake/chat-command "/undo step-1"))))))
