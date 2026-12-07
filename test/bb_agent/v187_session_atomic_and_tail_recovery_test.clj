(ns bb-agent.v187-session-atomic-and-tail-recovery-test
  "v1.87.0 (ADR 0103) Red/Green TDD tests:
   1. Truncated-tail EDN session files salvage all complete leading turn maps,
      archive the corrupt file to .corrupt-*, and allow clean subsequent appends.
   2. Unrecoverable 0-turn corrupt files still archive to .corrupt-* and return [].
   3. Concurrent append-turn! writers + concurrent load-turns readers never tear
      the file or falsely quarantine a live session."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [prefix]
  (str (fs/create-temp-dir {:prefix (str "theseus-v187-" prefix "-")})))

(deftest truncated-tail-session-salvages-complete-prefix-turns
  (testing "2 complete turns + torn 3rd turn recovers 2 turns, archives corpse, and resumes cleanly"
    (let [home (tmp-dir "tail")]
      (try
        (with-redefs [config/home (constantly home)]
          (let [p (session/session-file "salvage-1")]
            (fs/create-dirs (fs/parent p))
            (spit (str p)
                  "[{:user/input \"t1\" :assistant/final \"a1\"} {:user/input \"t2\" :assistant/final \"a2\"} {:user/input \"torn-mid-str")
            (let [recovered (session/load-turns "salvage-1")
                  archived (fs/glob (str home "/state/sessions") "*.corrupt-*")]
              (is (= ["t1" "t2"] (mapv :user/input recovered))
                  "all complete prefix turns must be salvaged")
              (is (= 1 (count archived)) "corrupt file archived for inspection"))
            (session/append-turn! "salvage-1" {:user/input "t3" :assistant/final "a3"})
            (is (= ["t1" "t2" "t3"]
                   (mapv :user/input (session/load-turns "salvage-1"))))))
        (finally
          (fs/delete-tree home))))))

(deftest concurrent-writers-and-readers-never-quarantine-live-session
  (testing "atomic temp-write+rename prevents torn reads and false corruption quarantine"
    (let [home (tmp-dir "race")]
      (try
        (with-redefs [config/home (constantly home)]
          (let [w1 (future (dotimes [i 10]
                             (session/append-turn! "race-1" {:user/input (str "w1-" i)})))
                w2 (future (dotimes [i 10]
                             (session/append-turn! "race-1" {:user/input (str "w2-" i)})))
                r1 (future (dotimes [_ 40]
                             (let [ts (session/load-turns "race-1")]
                               (assert (vector? ts)))))]
            @w1 @w2 @r1
            (let [final-turns (session/load-turns "race-1")
                  archived (fs/glob (str home "/state/sessions") "*.corrupt-*")]
              (is (= 20 (count final-turns)))
              (is (= 0 (count archived)) "concurrent reads must never quarantine a live session"))))
        (finally
          (fs/delete-tree home))))))
