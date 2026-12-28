(ns bb-agent.round-budget-cliff-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.provider :as provider]
            [bb-agent.tool :as tool]
            [bb-agent.truncation :as trunc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [home (str (fs/create-temp-dir {:prefix "budget-cliff-"}))]
    (try
      (with-redefs [config/home (fn [] home)]
        (f))
      (finally
        (fs/delete-tree home)))))

(defn- drive-sequence!
  "Drive `core/run-turn!` through a scripted vector of per-round tool-request
   vectors, ending with a final text answer. Returns [turn captured-request-messages]."
  [max-rounds round-script]
  (let [requests (atom [])
        idx (atom 0)]
    (with-redefs [provider/complete
                  (fn [_provider request]
                    (swap! requests conj (:messages request))
                    (let [i (dec (swap! idx inc))]
                      (if (< i (count round-script))
                        {:content nil
                         :tool/requests (nth round-script i)}
                        {:content "done"})))
                  tool/handle-tool-request
                  (fn [_req _cfg] {:status :ok :tool/result "ok"})]
      (let [cfg {:provider :fake
                 :model "m"
                 :session/id (str "cliff-test-" (rand-int 1000000))
                 :max-tool-rounds max-rounds
                 :react-ack false}
            turn (core/run-turn! cfg "implement the fix")]
        [turn @requests]))))

(defn- cliff-system-messages [requests]
  (for [msgs requests
        m msgs
        :when (and (= :system (:role m))
                   (string? (:content m))
                   (str/includes? (:content m) "Round budget cliff"))]
    (:content m)))

(deftest round-budget-cliff-pure-function-test
  (testing "silent below 65% of max-rounds"
    ;; ceil(0.65 * 20) = 13 -> round 12 must be silent
    (is (nil? (trunc/round-budget-cliff-nudge
               {:round 12 :max-rounds 20 :edits-count 0 :tests-run-count 0 :read-count 10})))
    (is (nil? (trunc/round-budget-cliff-nudge
               {:round 12 :max-rounds 20 :edits-count 2 :tests-run-count 0 :read-count 4}))))

  (testing "silent when max-rounds < 6"
    (is (nil? (trunc/round-budget-cliff-nudge
               {:round 5 :max-rounds 5 :edits-count 0 :tests-run-count 0 :read-count 8})))
    (is (nil? (trunc/round-budget-cliff-nudge
               {:round 4 :max-rounds 4 :edits-count 1 :tests-run-count 0 :read-count 2}))))

  (testing "Case A: fires at >= 65% with 0 edits and >= 6 reads"
    (let [nudge (trunc/round-budget-cliff-nudge
                 {:round 13 :max-rounds 20 :edits-count 0 :tests-run-count 0 :read-count 6})]
      (is (string? nudge))
      (is (str/includes? nudge "7 of 20"))
      (is (str/includes? (str/lower-case nudge) "stop recon"))
      (is (str/includes? (str/lower-case nudge) "blocker")))
    ;; Silent when read-count < 6
    (is (nil? (trunc/round-budget-cliff-nudge
               {:round 13 :max-rounds 20 :edits-count 0 :tests-run-count 0 :read-count 5}))))

  (testing "Case B: fires at >= 65% with >= 1 edit and 0 tests"
    (let [nudge (trunc/round-budget-cliff-nudge
                 {:round 7 :max-rounds 10 :edits-count 2 :tests-run-count 0 :read-count 3})]
      (is (string? nudge))
      (is (str/includes? nudge "3 of 10"))
      (is (str/includes? (str/lower-case nudge) "targeted test"))
      (is (str/includes? (str/lower-case nudge) "60s"))))

  (testing "silent when edits are already tested"
    (is (nil? (trunc/round-budget-cliff-nudge
               {:round 15 :max-rounds 20 :edits-count 2 :tests-run-count 1 :read-count 8})))))

(deftest turn-budget-cliff-counts-test
  (testing "counts edits, reads, and test/verify runs across tool shapes"
    (let [reqs [{:tool/name "read_file" :tool/args {:path "a.clj"}}
                {:tool/name "search" :tool/args {:query "foo"}}
                {:tool/name "list_files" :tool/args {:path "."}}
                {:tool/name "git_diff" :tool/args {}}
                {:tool/name "git_log" :tool/args {}}
                {:tool/name "run_workflow" :tool/args {:code "1"}}
                {:tool/name "write_file" :tool/args {:path "b.clj"}}
                {:tool/name "edit_file" :tool/args {:path "a.clj"}}
                {:tool/name "clj_edit" :tool/args {:path "a.clj"}}
                {:tool/name "apply_patch" :tool/args {:patch "..."}}
                {:tool/name "shell" :tool/args {:command "ls -la"}}
                {:tool/name "shell" :tool/args {:command "bb -m bb-agent.core-test"}}
                {:tool/name "shell" :tool/args {:cmd "bb lint"}}
                {:tool/name "repl_eval" :tool/args {:code "(+ 1 1)"}}]]
      (is (= {:edits-count 4 :read-count 6 :tests-run-count 3}
             (core/turn-budget-cliff-counts reqs))))))

(deftest core-wiring-fires-once-per-case-test
  (with-temp-home
    (fn []
      (testing "Case A fires once on recon-heavy turn and does not spam subsequent rounds"
        ;; max-rounds 10 -> threshold ceil(6.5) = 7
        (let [script (vec (for [i (range 9)]
                            [{:tool/name "read_file"
                              :approval/policy :auto-all
                              :tool/args {:path (str "file-" i ".clj")}}]))
              [turn requests] (drive-sequence! 10 script)
              nudges (vec (cliff-system-messages requests))]
          (is (= "done" (:assistant/final turn)))
          (is (= 1 (count nudges))
              (str "Case A must fire at most once, got: " (pr-str nudges)))
          (is (str/includes? (first nudges) "3 of 10"))
          (is (str/includes? (str/lower-case (first nudges)) "stop recon"))))

      (testing "Case B fires once when edits exist with 0 tests, silent if already tested"
        (let [untested-script (conj (vec (for [i (range 6)]
                                           [{:tool/name "read_file"
                                             :approval/policy :auto-all
                                             :tool/args {:path (str "r-" i ".clj")}}]))
                                    [{:tool/name "edit_file"
                                      :approval/policy :auto-all
                                      :tool/args {:path "x.clj"}}]
                                    [{:tool/name "read_file"
                                      :approval/policy :auto-all
                                      :tool/args {:path "after-edit.clj"}}])
              [_ requests] (drive-sequence! 10 untested-script)
              nudges (vec (cliff-system-messages requests))]
          (is (= 1 (count nudges))
              (str "Case B must fire at most once, got: " (pr-str nudges)))
          (is (str/includes? (str/lower-case (first nudges)) "targeted test")))

        (let [tested-script (conj (vec (for [i (range 5)]
                                         [{:tool/name "read_file"
                                           :approval/policy :auto-all
                                           :tool/args {:path (str "t-" i ".clj")}}]))
                                  [{:tool/name "edit_file"
                                    :approval/policy :auto-all
                                    :tool/args {:path "y.clj"}}]
                                  [{:tool/name "shell"
                                    :approval/policy :auto-all
                                    :tool/args {:command "bb -m bb-agent.core-test"}}]
                                  [{:tool/name "read_file"
                                    :approval/policy :auto-all
                                    :tool/args {:path "after-test.clj"}}])
              [_ requests] (drive-sequence! 10 tested-script)
              nudges (vec (cliff-system-messages requests))]
          (is (empty? nudges)
              (str "Must stay silent when edits are already tested via shell, got: " (pr-str nudges))))

        (let [repl-tested-script (conj (vec (for [i (range 5)]
                                              [{:tool/name "read_file"
                                                :approval/policy :auto-all
                                                :tool/args {:path (str "rp-" i ".clj")}}]))
                                       [{:tool/name "clj_edit"
                                         :approval/policy :auto-all
                                         :tool/args {:path "z.clj"}}]
                                       [{:tool/name "repl_eval"
                                         :approval/policy :auto-all
                                         :tool/args {:code "(+ 1 1)"}}]
                                       [{:tool/name "read_file"
                                         :approval/policy :auto-all
                                         :tool/args {:path "after-repl.clj"}}])
              [_ requests] (drive-sequence! 10 repl-tested-script)
              nudges (vec (cliff-system-messages requests))]
          (is (empty? nudges)
              (str "Must stay silent when edits are verified via repl_eval, got: " (pr-str nudges)))))

      (testing "Case A -> edit -> Case B fires once per case and never spams"
        ;; 7 reads (Case A fires at round 7), then edit on round 8 (Case B fires at round 8),
        ;; then another read on round 9 (silent: both cases already fired).
        (let [script (into (vec (for [i (range 7)]
                                  [{:tool/name "read_file"
                                    :approval/policy :auto-all
                                    :tool/args {:path (str "p-" i ".clj")}}]))
                           [[{:tool/name "edit_file"
                              :approval/policy :auto-all
                              :tool/args {:path "fix.clj"}}]
                            [{:tool/name "read_file"
                              :approval/policy :auto-all
                              :tool/args {:path "check.clj"}}]])
              [_ requests] (drive-sequence! 10 script)
              nudges (vec (cliff-system-messages requests))]
          (is (= 2 (count nudges))
              (str "Expected 1 Case A + 1 Case B nudge, got: " (pr-str nudges)))
          (is (str/includes? (str/lower-case (first nudges)) "stop recon"))
          (is (str/includes? (str/lower-case (second nudges)) "targeted test")))))))
