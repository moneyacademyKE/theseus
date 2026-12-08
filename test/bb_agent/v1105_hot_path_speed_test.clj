(ns bb-agent.v1105-hot-path-speed-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.tool.file :as tf]
            [bb-agent.web-data :as wd]
            [clojure.test :refer [deftest is testing]]))

(deftest search-text-cache-hits-and-invalidates-on-edit-write-and-binary
  (let [tmp (fs/create-temp-dir {:prefix "v1105-search-cache-"})
        f1 (fs/path tmp "alpha.clj")
        bin (fs/path tmp "blob.bin")
        search-fn (get tf/handlers "search")
        write-fn (get tf/handlers "write_file")
        edit-fn (get tf/handlers "edit_file")]
    (try
      (tf/clear-search-text-cache!)
      (spit (str f1) "(ns alpha)\n(def needle-one 1)\n")
      (java.nio.file.Files/write bin (byte-array [0 1 2 3 65 66 67]) (into-array java.nio.file.OpenOption []))

      (testing "First search populates cache (including :binary sentinel), second search hits cache"
        (let [r1 (search-fn {:path (str tmp) :query "needle-one"})
              s1 (tf/search-text-cache-stats)
              r2 (search-fn {:path (str tmp) :query "needle-one"})
              s2 (tf/search-text-cache-stats)]
          (is (= :ok (:status r1)))
          (is (= 1 (count (:matches r1))))
          (is (= :ok (:status r2)))
          (is (= 1 (count (:matches r2))))
          (is (>= (:entries s1) 2))
          (is (> (:hits s2) (:hits s1)))))

      (testing "In-process write_file & edit_file immediately evict cache even within same millisecond"
        (let [w (write-fn {:path (str f1) :content "(ns alpha)\n(def needle-two 2)\n"})]
          (is (= :ok (:status w)))
          (is (= 0 (count (:matches (search-fn {:path (str tmp) :query "needle-one"})))))
          (is (= 1 (count (:matches (search-fn {:path (str tmp) :query "needle-two"}))))))
        (let [e (edit-fn {:path (str f1) :old_text "needle-two" :new_text "needle-three"})]
          (is (= :ok (:status e)))
          (is (= 1 (count (:matches (search-fn {:path (str tmp) :query "needle-three"})))))))

      (testing "External file edit with different size/content invalidates cleanly"
        (spit (str f1) "(ns alpha)\n(def needle-four-longer 4)\n")
        (is (= 1 (count (:matches (search-fn {:path (str tmp) :query "needle-four-longer"}))))))
      (finally
        (tf/clear-search-text-cache!)
        (fs/delete-tree tmp)))))

(deftest web-data-status-usage-series-and-goal-rows-cache-soundness
  (let [tmp (fs/create-temp-dir {:prefix "v1105-web-data-"})
        state-dir (fs/path tmp "state")
        goals-dir (fs/path tmp "goals")
        g1 (fs/path goals-dir "alpha-goal")
        usage-file (fs/path state-dir "usage.edn")]
    (try
      (fs/create-dirs state-dir)
      (fs/create-dirs g1)
      (spit (str (fs/path g1 "project.edn")) (pr-str {:name "Alpha Goal"}))
      ;; Create >16KB run.log to verify bounded tail read finds the true last non-blank line
      (let [filler (apply str (repeat 400 "2026-12-08T01:00:00Z INFO filler log line padding 0123456789\n"))
            tail-line "2026-12-08T02:00:00Z INFO GOAL FULFILLED final-marker"]
        (spit (str (fs/path g1 "run.log")) (str filler tail-line "\n\n")))
      (spit (str usage-file)
            (pr-str [{:usage/event :turn :created/at "2026-12-08T01:00:00Z"
                      :tokens/total 100 :cost/estimate-usd 0.01}
                     {:usage/event :tool :created/at "2026-12-08T01:05:00Z"}]))

      (with-redefs [config/home (constantly (str tmp))]
        (let [st1 (wd/status)
              rows1 (wd/goal-rows)
              us1 (wd/usage-series 7)]
          (is (= 2 (:events st1)))
          (is (= 1 (:tool-events st1)))
          (is (= "2026-12-08T01:05:00Z" (:last-event st1)))
          (is (= 1 (:goal-count st1)))
          (is (= 1 (count rows1)))
          (is (= "Alpha Goal" (:name (first rows1))))
          (is (= "2026-12-08T02:00:00Z INFO GOAL FULFILLED final-marker" (:last (first rows1))))
          (is (= 7 (count us1))))

        (testing "Updating usage.edn and adding a second goal invalidates status + usage-series + goal-rows"
          (spit (str usage-file)
                (pr-str [{:usage/event :turn :created/at "2026-12-08T01:00:00Z"
                          :tokens/total 100 :cost/estimate-usd 0.01}
                         {:usage/event :tool :created/at "2026-12-08T01:05:00Z"}
                         {:usage/event :tool :created/at "2026-12-08T03:00:00Z"}]))
          (let [g2 (fs/path goals-dir "beta-goal")]
            (fs/create-dirs g2)
            (spit (str (fs/path g2 "project.edn")) (pr-str {:name "Beta Goal"}))
            (spit (str (fs/path g2 "run.log")) "beta-latest-line\n"))
          (let [st2 (wd/status)
                rows2 (wd/goal-rows)]
            (is (= 3 (:events st2)))
            (is (= 2 (:tool-events st2)))
            (is (= "2026-12-08T03:00:00Z" (:last-event st2)))
            (is (= 2 (:goal-count st2)))
            (is (= #{"Alpha Goal" "Beta Goal"} (set (map :name rows2)))))))
      (finally
        (fs/delete-tree tmp)))))
