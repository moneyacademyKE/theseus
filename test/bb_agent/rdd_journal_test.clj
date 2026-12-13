(ns bb-agent.rdd-journal-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.modes :as modes]
            [bb-agent.repl :as repl]
            [bb-agent.repl-ops :as repl-ops]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest repl-journal-record-and-history-test
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-repl-journal-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (repl-ops/record-journal! {:cwd tmp :ns "user" :action :eval :code "(+ 1 2)" :value "3" :ms 2})
        (repl-ops/record-journal! {:cwd tmp :ns "bb-agent.core" :action :test :code "ns=bb-agent.core-test" :value "pass=4" :ms 5})
        (repl-ops/record-journal! {:cwd tmp :ns "user" :action :eval :code "(map inc [1 2 3])" :value "(2 3 4)" :ms 1})
        (testing "read-journal returns recent entries in order"
          (let [res (repl-ops/read-journal {:limit 2})]
            (is (true? (:ok? res)))
            (is (= :history (:action res)))
            (is (= 2 (:count res)))
            (is (= "(map inc [1 2 3])" (:code (last (:entries res)))))))
        (testing "read-journal filters by case-insensitive :query"
          (let [res (repl-ops/read-journal {:query "MAP INC"})]
            (is (= 1 (:count res)))
            (is (= "(map inc [1 2 3])" (:code (first (:entries res)))))))
        (testing "run-repl-tool! supports action=history"
          (let [res (repl/run-repl-tool! {:action "history" :limit 5})]
            (is (= :ok (:status res)))
            (is (= 3 (:count res))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest inspect-last-error-returns-throwable-map-via-chain-test
  (let [cwd (System/getProperty "user.dir")
        sid (str "rdd-journal-err-" (System/nanoTime))]
    ;; Trigger a nested exception so *e is populated with a 2-level cause chain
    (repl/run-repl-tool! {:action "eval"
                          :code "(throw (ex-info \"outer-boom\" {:layer :outer} (ex-info \"inner-root\" {:layer :inner})))"
                          :cwd cwd
                          :session/id sid})
    (let [res (repl/run-repl-tool! {:action "inspect"
                                    :kind "last-error"
                                    :cwd cwd
                                    :session/id sid})]
      (is (= :ok (:status res)))
      (let [data (edn/read-string (:value res))]
        (is (map? data))
        (is (= "inner-root" (:cause data)))
        (is (>= (count (:via data)) 2))
        (is (some #(= "outer-boom" (:message %)) (:via data)))
        (is (some #(= {:layer :inner} (:data %)) (:via data)))))))

(deftest first-tap-auto-installs-collector-before-read-taps-test
  (let [cwd (System/getProperty "user.dir")
        sid (str "rdd-first-tap-" (System/nanoTime))
        eval-res (repl/run-repl-tool! {:action "eval"
                                       :code "(tap> {:first-tap-dogfood true})"
                                       :cwd cwd
                                       :session/id sid})
        taps-res (repl/run-repl-tool! {:action "taps"
                                       :limit 5
                                       :cwd cwd
                                       :session/id sid})]
    (is (= :ok (:status eval-res)))
    (is (= :ok (:status taps-res)))
    (is (some #(str/includes? (str (:val %)) "first-tap-dogfood") (:taps taps-res)))))

(deftest modes-encode-talk-grounded-rdd-overlays-test
  (testing "built-in modes encode Halloway RDD, Scientific Method, and Hickey Design/Spec-ulation"
    (is (str/includes? (str/lower-case (:overlay (:code modes/builtin-modes))) "repl_eval"))
    (is (str/includes? (str/lower-case (:overlay (:code modes/builtin-modes))) "clj_edit"))
    (is (str/includes? (str/lower-case (:overlay (:debug modes/builtin-modes))) "hypothesis"))
    (is (str/includes? (str/lower-case (:overlay (:debug modes/builtin-modes))) "repl_eval"))
    (is (str/includes? (str/lower-case (:overlay (:architect modes/builtin-modes))) "hammock"))
    (is (str/includes? (str/lower-case (:overlay (:review modes/builtin-modes))) "spec-ulation"))))
