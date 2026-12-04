(ns bb-agent.v145-session-stability-test
  "Red/Green TDD tests for session stability fixes:
   1. Mutating file tools (edit_file/write_file) clear stale read/eval/shell
      seen-calls counts so normal edit -> read -> test TDD cycles do not get
      false-killed by the 3-call loop guard.
   2. Unedited repeated identical calls still trip the loop guard cleanly."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.provider :as provider]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [prefix]
  (str (fs/create-temp-dir {:prefix (str "theseus-v145-" prefix "-")})))

(deftest edit-file-resets-stale-read-and-eval-loop-guard-counts
  (testing "read_file -> write_file -> read_file -> write_file -> read_file succeeds without loop-guard kill"
    (let [home (tmp-dir "tdd-read")
          ws (tmp-dir "tdd-read-ws")
          f (str ws "/note.txt")
          _ (spit f "v0\n")
          round (atom 0)]
      (with-redefs [config/home (constantly home)
                    provider/complete
                    (fn [_ _req]
                      (let [n (swap! round inc)]
                        (case n
                          1 {:role :assistant :content "" :tool/requests [{:tool/id "r1" :tool/name "read_file" :tool/args {:path f}}]}
                          2 {:role :assistant :content "" :tool/requests [{:tool/id "w1" :tool/name "write_file" :tool/args {:path f :content "v1\n"}}]}
                          3 {:role :assistant :content "" :tool/requests [{:tool/id "r2" :tool/name "read_file" :tool/args {:path f}}]}
                          4 {:role :assistant :content "" :tool/requests [{:tool/id "w2" :tool/name "write_file" :tool/args {:path f :content "v2\n"}}]}
                          5 {:role :assistant :content "" :tool/requests [{:tool/id "r3" :tool/name "read_file" :tool/args {:path f}}]}
                          {:role :assistant :content "all edits verified" :tool/requests []})))]
        (let [turn (core/run-turn! {:provider :fake :model "m" :session/id "s-v145-read"
                                    :cwd ws :approval/mode :auto-all :repl/enforce false}
                                   "iterate on note.txt")]
          (is (= "all edits verified" (:assistant/final turn)))
          (is (not= false (:turn/ok turn)))
          (is (= 6 @round))))))

  (testing "unedited identical read_file x3 still trips the loop guard"
    (let [home (tmp-dir "tdd-loop")
          ws (tmp-dir "tdd-loop-ws")
          f (str ws "/note.txt")
          _ (spit f "v0\n")
          round (atom 0)]
      (with-redefs [config/home (constantly home)
                    provider/complete
                    (fn [_ _req]
                      (let [n (swap! round inc)]
                        {:role :assistant :content ""
                         :tool/requests [{:tool/id (str "r" n) :tool/name "read_file" :tool/args {:path f}}]}))]
        (let [turn (core/run-turn! {:provider :fake :model "m" :session/id "s-v145-loop"
                                    :cwd ws :approval/mode :auto-all}
                                   "stuck read")]
          (is (false? (:turn/ok turn)))
          (is (str/includes? (str (:assistant/final turn)) "Loop guard")))))))
