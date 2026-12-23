(ns bb-agent.eval-harness-test
  "Red/green TDD tests for v1.24.0 Trajectory Recorder, Offline Replay & Eval Harness."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.eval-harness :as eh]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-eval-test-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest changed-scoring-is-not-an-improvement
  (let [run (fn [cap]
              (eh/run-eval-suite "fixed-trace"
                                [{:id "same" :assertions {:max-tokens cap}
                                  :trajectory {:steps [] :total-tokens 120}}]))
        baseline (run 100)
        relaxed (run 150)
        comparison (eh/compare-runs baseline relaxed)]
    (is (= 0.0 (:pass-rate baseline)))
    (is (= 1.0 (:pass-rate relaxed)))
    (is (false? (:comparable? comparison)))
    (is (= {"same" :changed} (:scoring-issues comparison)))
    (is (nil? (:pass-rate-delta comparison)))))

(deftest equivalent-checks-preserve-outcome-regressions
  (let [run (fn [tools tokens]
              (eh/run-eval-suite "same-checks"
                                [{:id "same"
                                  :assertions {:required-tools tools :max-tokens 100}
                                  :trajectory {:steps [{:tool "shell"} {:tool "read_file"}]
                                               :total-tokens tokens}}]))
        baseline (run ["shell" "read_file"] 95)
        candidate (run ["read_file" "shell" "shell"] 110)
        reloaded (edn/read-string (pr-str baseline))
        comparison (eh/compare-runs reloaded candidate)]
    (is (= baseline reloaded))
    (is (true? (:comparable? comparison)))
    (is (empty? (:scoring-issues comparison)))
    (is (= -1.0 (:pass-rate-delta comparison)))
    (is (= ["same"] (:newly-failing comparison)))
    (is (true? (:regression? comparison)))))

(deftest custom-and-legacy-scoring-are-unverified
  (let [run (fn [assertions]
              (eh/run-eval-suite "unverified"
                                [{:id "same" :assertions assertions :trajectory {:steps []}}]))
        baseline (run {})
        custom (run {:custom-pred (constantly true)})
        legacy (update baseline :cases (fn [cases] (mapv #(dissoc % :scoring-criteria) cases)))]
    (is (= custom (edn/read-string (pr-str custom))))
    (is (not (contains? (first (:cases custom)) :scoring-criteria)))
    (doseq [candidate [custom legacy]]
      (let [comparison (eh/compare-runs baseline candidate)]
        (is (false? (:comparable? comparison)))
        (is (= {"same" :unverified} (:scoring-issues comparison)))
        (is (nil? (:pass-rate-delta comparison)))))))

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
