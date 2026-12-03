(ns bb-agent.eval-harness-test
  "Red/green TDD tests for v1.24.0 Trajectory Recorder, Offline Replay & Eval Harness."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.eval-harness :as eh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-eval-test-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest records-scrubbed-trajectories-and-persists-cleanly
  (let [home (tmp-dir "traj")
        fake-gh (str "ghp_" (apply str (repeat 24 "b")))]
    (with-redefs [config/home (constantly home)]
      (let [t0 (eh/new-trajectory "case-auth" {:model "sonnet"})
            t1 (-> t0
                   (eh/record-step! {:tool "read_file" :args {:path "a.clj"}
                                     :output (str "TOKEN=" fake-gh) :tokens 120 :duration-ms 15})
                   (eh/record-step! {:tool "edit_file" :args {:path "a.clj"}
                                     :output "ok" :tokens 80 :duration-ms 25})
                   (eh/finalize-trajectory! {:status :ok}))
            saved (eh/save-trajectory! t1)
            reloaded (eh/load-trajectory (:path saved))]
        (is (true? (:ok? saved)))
        (is (= 2 (count (:steps reloaded))))
        (is (= 200 (:total-tokens reloaded)))
        (is (not (str/includes? (get-in reloaded [:steps 0 :output]) fake-gh)))
        (is (str/includes? (get-in reloaded [:steps 0 :output]) "[REDACTED:"))))))

(deftest replays-offline-deterministically-and-detects-drift
  (let [traj {:id "t-replay"
              :steps [{:tool "read_file" :args {:path "x.clj"} :output "alpha"}
                      {:tool "shell" :args {:command "bb lint"} :output "0 errors"}]}
        exact (eh/replay-trajectory traj {"read_file" (fn [_] "alpha")
                                          "shell" (fn [_] "0 errors")})
        drifted (eh/replay-trajectory traj {"read_file" (fn [_] "changed!")
                                            "shell" (fn [_] "0 errors")})]
    (is (true? (:matched? exact)))
    (is (= 0 (count (:divergences exact))))
    (is (false? (:matched? drifted)))
    (is (= 1 (count (:divergences drifted))))))

(deftest runs-declarative-eval-suite-and-detects-regressions
  (let [home (tmp-dir "suite")]
    (with-redefs [config/home (constantly home)]
      (let [cases [{:id "c1"
                    :assertions {:max-steps 3 :max-tokens 500 :required-tools #{"read_file"}
                                 :forbidden-tools #{"shell"} :anti-slop-clean? true}
                    :trajectory {:id "c1"
                                 :status :ok
                                 :total-tokens 220
                                 :steps [{:tool "read_file" :args {} :output "clean" :duration-ms 10}
                                         {:tool "edit_file" :args {} :output "(defn f [x] x)" :duration-ms 12}]}}
                   {:id "c2"
                    :assertions {:max-steps 2 :max-tokens 300}
                    :trajectory {:id "c2"
                                 :status :ok
                                 :total-tokens 150
                                 :steps [{:tool "read_file" :args {} :output "ok" :duration-ms 8}]}}]
            baseline (eh/run-eval-suite "smoke" cases {:save? true})
            regressed-cases (assoc-in cases [0 :trajectory :total-tokens] 950)
            candidate (eh/run-eval-suite "smoke" regressed-cases {:save? true})
            diff (eh/compare-runs baseline candidate {:max-token-inflation-pct 20.0})]
        (is (= 1.0 (:pass-rate baseline)))
        (is (= 0.5 (:pass-rate candidate)))
        (is (true? (:regression? diff)))
        (is (= ["c1"] (:newly-failing diff)))
        (is (seq (:token-inflations diff)))
        (is (string? (eh/format-eval-report candidate)))))))
