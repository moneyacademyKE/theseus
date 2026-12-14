(ns bb-agent.v1105-hot-path-speed-test
  (:require [babashka.fs :as fs]
            [bb-agent.tool.file :as tf]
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
