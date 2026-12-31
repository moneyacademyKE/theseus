(ns bb-agent.kv-cache-prefix-stability-test
  "Regression guards for KV-cache prefix stability across mid-turn auto-promotion
   and mid-turn nudges."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.provider :as provider]
            [bb-agent.tool :as tool]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-kv-prefix-"}))]
    (try
      (with-redefs [config/home (fn [] dir)]
        (f dir))
      (finally
        (fs/delete-tree dir)))))

(deftest classic-auto-promotion-and-budget-cliff-preserve-kv-prefix-test
  (with-temp-home
    (fn [dir]
      (let [round (atom 0)
            requests (atom [])
            tool-counts (atom [])
            events (atom [])]
        (with-redefs [provider/complete
                      (fn [_prov req]
                        (swap! requests conj req)
                        (swap! tool-counts conj (count (:provider/tools req)))
                        (let [r (swap! round inc)]
                          (if (<= r 7)
                            {:content nil
                             :tool/requests [{:tool/id (str "r-" r)
                                              :tool/name "read_file"
                                              :tool/args {:path (str "file-" r ".clj")}}]
                             :usage {:input 10 :output 5}}
                            {:content "All done." :usage {:input 10 :output 5}})))
                      tool/handle-tool-request
                      (fn [_req _cfg] {:status :ok :tool/result "ok"})]
          (let [turn (core/run-turn!
                      {:provider :fake
                       :model "m"
                       :cwd dir
                       :session/id (str "kv-prefix-" (rand-int 1000000))
                       :max-tool-rounds 10
                       :react-ack false
                       :tools/mode :classic
                       :tools/auto-hybrid-after-rounds 2
                       :approval/mode :auto-all
                       :status/emit #(swap! events conj %)}
                      "implement the fix")
                last-msgs (:messages (last @requests))
                post-promo-msgs (:messages (nth @requests 2))]
            (testing "auto-promotion still fires and records metadata + event"
              (is (= "All done." (:assistant/final turn)))
              (is (true? (:turn/auto-hybrid? turn)))
              (is (some #(and (= :codemode/auto-promoted (:status %))
                              (= :classic (:from %))
                              (= :codemode (:to %)))
                        @events)))
            (testing "budget-cliff-nudge actually fired on round 8 (consumed=7 of 10)"
              (is (some #(and (string? (:content %))
                              (str/includes? (:content %) "Round budget cliff"))
                        last-msgs)))
            (testing "mid-turn cm-block is delivered as trailing :user, not :system"
              (is (some #(and (= :user (:role %))
                              (string? (:content %))
                              (str/includes? (:content %) "run_workflow"))
                        post-promo-msgs))
              (is (not-any? #(and (= :system (:role %))
                                  (string? (:content %))
                                  (str/includes? (:content %) "run_workflow"))
                            post-promo-msgs)))
            (testing "tool schemas stay prefix-stable with zero KV-cache prefix changes"
              (is (= 0 (:cache/prefix-changes turn)))
              (is (= 1 (count (distinct @tool-counts)))
                  (str "tool schema count must stay constant across rounds, got: " (pr-str @tool-counts)))
              (is (> (first @tool-counts) 3)))))))))

(deftest opt-in-shrink-on-promote-recomputes-tool-schemas-test
  (with-temp-home
    (fn [dir]
      (let [round (atom 0)
            tool-counts (atom [])]
        (with-redefs [provider/complete
                      (fn [_prov req]
                        (swap! tool-counts conj (count (:provider/tools req)))
                        (let [r (swap! round inc)]
                          (if (<= r 2)
                            {:content nil
                             :tool/requests [{:tool/id (str "s-" r)
                                              :tool/name "read_file"
                                              :tool/args {:path (str "f-" r ".clj")}}]
                             :usage {:input 10 :output 5}}
                            {:content "Shrunk." :usage {:input 10 :output 5}})))
                      tool/handle-tool-request
                      (fn [_req _cfg] {:status :ok :tool/result "ok"})]
          (let [turn (core/run-turn!
                      {:provider :fake
                       :model "m"
                       :cwd dir
                       :session/id (str "kv-shrink-" (rand-int 1000000))
                       :max-tool-rounds 10
                       :react-ack false
                       :tools/mode :classic
                       :tools/auto-hybrid-after-rounds 2
                       :tools/shrink-on-promote? true
                       :approval/mode :auto-all}
                      "inspect files")]
            (is (true? (:turn/auto-hybrid? turn)))
            (is (= 3 (last @tool-counts))
                "explicit :tools/shrink-on-promote? true must still shrink to 3 :codemode tools")
            (is (= 1 (:cache/prefix-changes turn))
                "shrinking schemas mid-turn must be detected as 1 prefix change")))))))
