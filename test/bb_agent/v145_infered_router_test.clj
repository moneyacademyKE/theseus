(ns bb-agent.v145-infered-router-test
  "v1.45.0 (ADR 0061) Red/Green TDD tests:
   1. provider/infered-request-headers (X-Session-ID, X-Infered-Tier, weights, max-price)
   2. provider/extract-infered-meta (x-infered-* response telemetry headers)
   3. core/run-turn! passes :session/id, propagates :infered/* telemetry, and
      auto-escalates :infered/tier -> \"strong\" after a doom-loop nudge
   4. tool/handle-tool-request resolves relative :path against :cwd for file tools"
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.provider :as provider]
            [bb-agent.tool :as tool]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [prefix]
  (str (fs/create-temp-dir {:prefix (str "theseus-v145-inf-" prefix "-")})))

(deftest infered-request-headers-and-response-meta-test
  (testing "infered-request-headers emits session affinity and tier headers only for infered providers"
    (let [req {:session/id "sess-42"
               :infered/tier "strong"
               :provider/config {:infered/weights "quality" :infered/max-price 0.5}}
          h-local (provider/infered-request-headers :infered-local req)
          h-router (provider/infered-request-headers :infered-router req)
          h-openai (provider/infered-request-headers :openai-compatible req)]
      (is (= "sess-42" (get h-local "x-session-id")))
      (is (= "strong" (get h-local "x-infered-tier")))
      (is (= "quality" (get h-local "x-infered-weights")))
      (is (= "0.5" (get h-local "x-infered-max-price")))
      (is (= h-local h-router))
      (is (empty? h-openai) "non-infered providers must not receive X-Infered-* headers")))

  (testing "extract-infered-meta parses x-infered-* headers case-insensitively"
    (let [m (provider/extract-infered-meta
             {"X-Infered-Selected-Model" "mm/MiniMax-M2.7"
              "x-infered-provider" "mm"
              "x-infered-savings-pct" "94.2"
              "x-infered-latency-ms" "1420"
              "x-infered-ttft-ms" "310"
              "x-infered-cache" "MISS"
              "x-infered-budget-tier" "0.5"
              "x-infered-escalation-level" "1"
              "x-infered-attempts" "2"})]
      (is (= "mm/MiniMax-M2.7" (:selected-model m)))
      (is (= "mm" (:provider m)))
      (is (= "94.2" (:savings-pct m)))
      (is (= "1" (:escalation-level m)))
      (is (= "2" (:attempts m)))
      (is (nil? (provider/extract-infered-meta {"content-type" "application/json"}))))))

(deftest core-turn-propagates-infered-affinity-telemetry-and-auto-escalates-tier
  (testing "run-turn! sends :session/id, captures :infered/meta, and escalates :infered/tier to strong on doom-loop nudge"
    (let [home (tmp-dir "core")
          ws (tmp-dir "core-ws")
          seen-reqs (atom [])
          round (atom 0)]
      (try
        (with-redefs [config/home (constantly home)
                      provider/complete
                      (fn [_ req]
                        (let [n (swap! round inc)]
                          (swap! seen-reqs conj (select-keys req [:session/id :infered/tier]))
                          (case n
                            1 {:role :assistant :content ""
                               :infered/meta {:selected-model "cb/deepseek-v4.1-flash" :provider "cb" :savings-pct "95.0"}
                               :tool/requests [{:tool/id "t1" :tool/name "shell"
                                                :tool/args {:cmd "echo 'err /tmp/a.clj' >&2; exit 1"}}]}
                            2 {:role :assistant :content ""
                               :infered/meta {:selected-model "cb/deepseek-v4.1-flash" :provider "cb" :savings-pct "95.0"}
                               :tool/requests [{:tool/id "t2" :tool/name "shell"
                                                :tool/args {:cmd "echo 'err /tmp/b.clj' >&2; exit 1"}}]}
                            {:role :assistant :content "fixed on strong tier"
                             :infered/meta {:selected-model "az/claude-sonnet-5" :provider "az" :savings-pct "60.0" :escalation-level "1"}
                             :tool/requests []})))]
          (let [turn (core/run-turn! {:provider :fake :model "infered/auto"
                                      :session/id "sess-long-horizon"
                                      :cwd ws :approval/mode :auto-all}
                                     "fix build")]
            (is (= "fixed on strong tier" (:assistant/final turn)))
            (is (every? #(= "sess-long-horizon" (:session/id %)) @seen-reqs)
                "every provider call carries :session/id for KV cache affinity")
            (is (nil? (:infered/tier (nth @seen-reqs 0))))
            (is (nil? (:infered/tier (nth @seen-reqs 1))))
            (is (= "strong" (:infered/tier (nth @seen-reqs 2)))
                "round 3 auto-escalates to strong tier after round 2 doom-loop nudge")
            (is (= "az/claude-sonnet-5" (:infered/selected-model turn)))
            (is (= ["cb/deepseek-v4.1-flash" "az/claude-sonnet-5"]
                   (:infered/models-seen turn)))))
        (finally
          (fs/delete-tree home)
          (fs/delete-tree ws))))))

(deftest file-tools-resolve-relative-paths-against-cwd
  (testing "read_file and write_file resolve relative :path against (:cwd cfg)"
    (let [ws (tmp-dir "relpath")]
      (try
        (spit (str ws "/hello.txt") "from-cwd\n")
        (let [r (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path "hello.txt"}}
                                          {:cwd ws :approval/mode :auto-all})
              w (tool/handle-tool-request {:tool/name "write_file" :tool/args {:path "out.txt" :content "written\n"}}
                                          {:cwd ws :approval/mode :auto-all :repl/enforce false})]
          (is (= :ok (:status r)))
          (is (= "from-cwd\n" (:content r)))
          (is (= :ok (:status w)))
          (is (= "written\n" (slurp (str ws "/out.txt")))))
        (finally
          (fs/delete-tree ws))))))
