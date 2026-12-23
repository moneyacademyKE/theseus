(ns bb-agent.graph-facts-core-test
  (:require [babashka.fs :as fs]
            [bb-agent.code-graph :as cg]
            [bb-agent.graph-store :as store]
            [clojure.test :refer [deftest is]]))

(deftest module-lexical-edge-kinds
  (fs/with-temp-dir [root {}]
    (binding [store/*directory* (fs/path root "cache")]
      (let [dir (fs/create-dirs (fs/path root "modules/demo/src"))]
        (spit (str (fs/path dir "demo.clj"))
              "(ns demo) (defn leaf [x] x) (def handlers {\"go\" leaf})
               (defn direct [] (leaf 1)) (defn shadow [leaf] (leaf 2))
               (defn cb [] (map leaf [])) (def alias leaf)")
        (let [g (cg/index root)]
          (is (= :demo (get-in g [:defs "demo/leaf" :module])))
          (is (= #{"demo/direct"} (get-in g [:callers "demo/leaf"])))
          (is (= #{:calls :registered-handler :references :callback}
                 (set (map :kind (filter #(= "demo/leaf" (:to %)) (:edges g))))))
          (is (not (contains? (:out g) "demo/shadow"))))))))

(deftest concurrent-build-and-content-freshness
  (fs/with-temp-dir [root {}]
    (binding [store/*directory* (fs/path root "cache")]
      (let [file (fs/path (fs/create-dirs (fs/path root "src")) "tiny.clj")
            calls (atom 0) analyze @#'cg/analyze]
        (spit (str file) "(ns tiny)(def a 1)")
        (with-redefs [cg/analyze (fn [files] (swap! calls inc) (analyze files))]
          (let [reads (vec (repeatedly 6 #(future (cg/index root))))
                initial @(first reads) stamp (fs/last-modified-time file)]
            (is (every? #(= initial @%) reads))
            (is (= 1 @calls))
            (swap! @#'cg/cache dissoc [(str (fs/real-path root)) cg/analysis-config])
            (is (= initial (cg/index root)))
            (is (= 1 @calls))
            (spit (str file) "(ns tiny)(def b 1)")
            (fs/set-last-modified-time file stamp)
            (is (= ["tiny/b"] (keys (:defs (cg/index root)))))
            (is (= 2 @calls))))))))
