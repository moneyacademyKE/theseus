(ns bb-agent.blood-usage-stats-test
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-usage-stats :as stats]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-dir [f]
  (let [dir (fs/create-temp-dir {:prefix "blood-usage-stats-"})]
    (try (f (str dir))
         (finally (fs/delete-tree dir)))))

(def ^:private sample-vector-edn
  "[{:usage/event :turn :provider :anthropic :model \"opus-4-6\" :tokens/input 1000 :tokens/output 250 :tokens/cache-read 500 :tokens/cache-write 100 :tokens/total 1850 :cost/estimate-usd 0.0125 :ok true :created/at \"2026-12-28T10:00:00Z\" :turn/signals [:a {:nested 999}]} {:usage/event :turn :provider :openai :model \"gpt-5\" :tokens/input 400 :tokens/output 100 :tokens/cache-read 0 :tokens/cache-write 0 :tokens/total 500 :cost/estimate-usd 0.0025 :ok true} {:usage/event :tool :tool/name \"shell\" :tool/ms 320 :ok true :tool/status :ok}]")

(def ^:private sample-lines-edn
  (str "{:provider :openai :model \"gpt-5\" :input-tokens 200 :output-tokens 50 :cache-read-tokens 10 :cache-write-tokens 5 :cost-usd 0.5 :elapsed-ms 120 :tool-calls 3}\n"
       "{:provider :openai :model \"gpt-5\" :input-tokens 300 :output-tokens 70 :cost-usd 0.25 :elapsed-ms 80 :tool-calls 2}\n"))

(deftest resolve-bin-precedence-test
  (is (= "/opt/custom"
         (stats/resolve-bin {:bin "/opt/custom"} {stats/bin-env-var "/opt/env"})))
  (is (= "/opt/env"
         (stats/resolve-bin {:bin "  "} {stats/bin-env-var "/opt/env"})))
  (is (= (stats/default-bin)
         (stats/resolve-bin {} {stats/bin-env-var "  "}))))

(deftest available-checks-executable-test
  (is (false? (stats/available? {:bin "/nonexistent/blood-usage-stats"})))
  (is (boolean? (stats/available?))))

(deftest fallback-aggregate-vector-schema-test
  (with-tmp-dir
    (fn [dir]
      (let [f (str (fs/path dir "usage.edn"))]
        (spit f sample-vector-edn)
        (let [r (stats/aggregate! f {:bin "/nonexistent/blood-usage-stats"})]
          (is (:ok? r))
          (is (= :babashka (:engine r)))
          (is (= 3 (get-in r [:data :records])))
          (is (= 2 (get-in r [:data :turn_records])))
          (is (= 1 (get-in r [:data :tool_records])))
          (is (= 1400 (get-in r [:data :total_input_tokens])))
          (is (= 350 (get-in r [:data :total_output_tokens])))
          (is (= 500 (get-in r [:data :total_cache_read_tokens])))
          (is (= 100 (get-in r [:data :total_cache_write_tokens])))
          (is (= 2350 (get-in r [:data :total_tokens])))
          (is (= 320 (get-in r [:data :total_elapsed_ms])))
          (is (= 1 (get-in r [:data :by_provider :anthropic :records])))
          (is (= 1850 (get-in r [:data :by_model :opus-4-6 :total_tokens])))
          (is (str/includes? (stats/format-summary r) "[babashka]")))))))

(deftest no-fallback-returns-binary-missing-test
  (let [r (stats/aggregate! "/tmp/usage.edn"
                            {:bin "/nonexistent/blood-usage-stats" :no-fallback? true})]
    (is (false? (:ok? r)))
    (is (= :binary-missing (:error r)))
    (is (str/includes? (stats/format-summary r) "failed"))))

(deftest zero-cost-never-prints-a-dollar-figure-test
  (with-tmp-dir
    (fn [dir]
      (let [f (str (fs/path dir "usage-zero.edn"))]
        (spit f (pr-str [{:usage/event :turn :provider :a :model "m"
                           :tokens/input 10 :tokens/output 5 :tokens/total 15
                           :cost/estimate-usd 0.0}]))
        (let [r (stats/aggregate! f {:bin "/nonexistent/blood-usage-stats"})
              s (stats/format-summary r)]
          (is (:ok? r))
          (is (zero? (double (get-in r [:data :total_cost_usd]))))
          (is (not (str/includes? s "$0.0000"))
              "a summed zero over unpriced events must not read as a measured zero")
          (is (str/includes? s "unpriced")))))))

(deftest native-and-fallback-agree-on-both-formats-test
  (live (stats/available?)
    (with-tmp-dir
      (fn [dir]
        (testing "real Theseus vector usage.edn schema"
          (let [f (str (fs/path dir "usage-vec.edn"))]
            (spit f sample-vector-edn)
            (let [native (stats/aggregate! f)
                  fallback (stats/aggregate! f {:bin "/nonexistent/blood-usage-stats"})]
              (is (:ok? native))
              (is (= :blood (:engine native)))
              (is (= (:data native) (:data fallback)))
              (is (str/includes? (stats/format-summary native) "[blood]")))))
        (testing "line-delimited flat-key EDN schema"
          (let [f (str (fs/path dir "usage-lines.edn"))]
            (spit f sample-lines-edn)
            (let [native (stats/aggregate! f)
                  fallback (stats/aggregate! f {:bin "/nonexistent/blood-usage-stats"})]
              (is (:ok? native))
              (is (= :blood (:engine native)))
              (is (= (:data native) (:data fallback)))
              (is (= 5 (get-in native [:data :total_tool_calls])))
              (is (= 200 (get-in native [:data :total_elapsed_ms]))))))))))
