(ns bb-agent.blood-rivals-test
  "The rival bench: two engines, one corpus, identical answers or it fails."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [bb-agent.blood-rivals :as rivals]
            [bb-agent.blood-session-scan :as scan]
            [bb-agent.test-support :refer [live]]))

(def ^:private sample-line
  (str "{:turn/id 1 :turn/started-at-ms 0 :tool/name \"bash\" "
       ":status :ok :status :error :turn/progress-halted? true}\n"))

(defn- corpus []
  (let [dir (str (fs/create-temp-dir {:prefix "blood-rivals-"}))]
    (spit (str (fs/path dir "a.edn")) (apply str (repeat 4 sample-line)))
    (spit (str (fs/path dir "b.edn")) (apply str (repeat 9 sample-line)))
    dir))

(deftest sample-files-is-bounded
  (let [dir (corpus)]
    (testing "cap, and one file when handed a file"
      (is (= 1 (count (rivals/sample-files {:path dir :files 1}))))
      (is (= 2 (count (rivals/sample-files {:path dir :files 9}))))
      (is (= 1 (count (rivals/sample-files {:path (str (fs/path dir "a.edn"))})))))))

(deftest the-two-engines-agree-on-the-same-corpus
  (let [dir (corpus)
        r (rivals/rivals! {:path dir :files 4 :n 2})]
    (is (= 2 (:corpus r)))
    (is (= [:babashka] (get-in r [:babashka :engines])))
    (is (= 13 (get-in r [:babashka :data :turns])))
    (is (= 13 (get-in r [:babashka :data :tool_results])))
    (is (:agree? r) "both engines count the same markers")
    (is (pos? (:ms (:babashka r))))
    (live (scan/available?)
      (is (= [:blood] (get-in r [:blood :engines]))
          "the native kernel answered as itself, not as a silent fallback"))))

(deftest report-states-both-numbers
  (let [s (rivals/format-report (rivals/rivals! {:path (corpus) :files 4 :n 1}))]
    (is (re-find #"engine\s+ms\s+files" s))
    (is (re-find #"blood\s+[0-9.]+\s+2" s))
    (is (re-find #"answers\s+identical" s))))
