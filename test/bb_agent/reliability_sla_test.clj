(ns bb-agent.reliability-sla-test
  "Regression guards for the v2.108.0 reliability & accuracy SLA push:
   - Progress guard ignores policy denials and loop-guard notices in error-ratio
   - Progress guard resets stagnant-plan counter on passing verification
   - blood-session-scan recurses into nested archive directories (native + fallback)
   - blood-brain-search boosts exact multi-word phrases and pins the exact-phrase line
   - Turn-0 prompt blocks surface all 3 native Blood fast-path kernels"
  (:require [babashka.fs :as fs]
            [bb-agent.blood-brain-search :as bbs]
            [bb-agent.blood-codegraph :as bcg]
            [bb-agent.blood-session-scan :as bscan]
            [bb-agent.progress-guard :as pg]
            [bb-agent.tool.common :as common]
            [bb-agent.workflow-helpers :as wf]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest progress-guard-ignores-denials-and-loop-notices-in-error-ratio-test
  (testing "policy denials and loop-guard notices never poison error-thrash"
    (let [req {:tool/name "shell" :tool/args {:cmd "bb test"}}
          denied {:tool/name "shell" :status :denied :denial/source :shell-batch-gate}
          nudged {:tool/name "read_file" :status :error :loop-guard :nudged}
          after-12 (nth (iterate #(pg/observe-round (:tracker %) [req req] [denied nudged])
                                 {:tracker (pg/new-tracker)})
                        12)]
      (is (= :ok (:verdict after-12)))
      (is (empty? (:recent-outcomes (:tracker after-12)))))))

(deftest progress-guard-resets-stagnant-plan-on-verification-test
  (testing "passing bb doctor / bb blood:scan / bb test resets stagnant-plan rounds"
    (let [read-req {:tool/name "read_file" :tool/args {:path "src/a.clj"}}
          read-res {:tool/name "read_file" :status :ok}
          after-20 (nth (iterate #(pg/observe-round (:tracker %) [read-req] [read-res] {:plan-active? true})
                                 {:tracker (pg/new-tracker)})
                        20)
          after-verify (pg/observe-round (:tracker after-20)
                                         [{:tool/name "shell" :tool/args {:cmd "bb blood:scan"}}]
                                         [{:tool/name "shell" :status :ok}]
                                         {:plan-active? true})]
      (is (= 20 (:rounds-since-plan-progress (:tracker after-20))))
      (is (= 0 (:rounds-since-plan-progress (:tracker after-verify)))))))

(deftest blood-session-scan-recurses-into-archive-subdirs-test
  (let [root (str (fs/create-temp-dir {:prefix "theseus-scan-rec-"}))
        arch (str (fs/path root "archive"))]
    (try
      (fs/create-dirs arch)
      (spit (str (fs/path root "top.edn"))
            "[{:turn/started-at-ms 1 :tool/name \"shell\" :status :error}]")
      (spit (str (fs/path arch "nested.edn"))
            "[{:turn/started-at-ms 2 :tool/name \"edit_file\" :status :denied}]")
      (testing "Babashka fallback recurses into nested directories"
        (let [r (bscan/scan! root {:bin "/nonexistent/blood-session-scan"})]
          (is (true? (:ok? r)))
          (is (= :babashka (:engine r)))
          (is (= 2 (get-in r [:data :files])))
          (is (= 1 (get-in r [:data :errors])))
          (is (= 1 (get-in r [:data :denied])))))
      (when (bscan/available?)
        (testing "Native Blood binary recurses into nested directories"
          (let [r (bscan/scan! root)]
            (is (true? (:ok? r)))
            (is (= :blood (:engine r)))
            (is (= 2 (get-in r [:data :files])))
            (is (= 1 (get-in r [:data :errors])))
            (is (= 1 (get-in r [:data :denied]))))))
      (finally
        (fs/delete-tree root)))))

(deftest blood-brain-search-boosts-exact-phrase-and-pins-line-test
  (when (bbs/available?)
    (let [root (str (fs/create-temp-dir {:prefix "corpus-phrase-test-"}))]
      (try
        (spit (str (fs/path root "scattered.md"))
              "This file talks about class here.\nMany words of unrelated text.\nLater it mentions defect.\n")
        (spit (str (fs/path root "exact.md"))
              "# Intro\nLine 2\nFix the whole class of defect in one seam.\n")
        (let [r (bbs/search! root "class of defect" {:limit 5})
              hits (get-in r [:data :hits])]
          (is (true? (:ok? r)))
          (is (= 2 (count hits)))
          (is (str/ends-with? (:path (first hits)) "exact.md"))
          (is (= 3 (:line (first hits))))
          (is (> (:score (first hits)) (:score (second hits)))))
        (finally
          (fs/delete-tree root))))))

(deftest turn0-prompt-surfaces-blood-kernels-test
  (doseq [mode [:hybrid :codemode]]
    (let [blk (wf/codemode-prompt-block {:tools/mode mode :cwd "/tmp/repo"})]
      (is (str/includes? blk "bb blood:scan"))
      (is (str/includes? blk "bb blood:brain"))
      (is (str/includes? blk "bb blood:graph")))))

(deftest shell-default-timeout-and-codegraph-caller-paths-test
  (is (>= common/default-shell-timeout-ms 30000)
      "default shell timeout must be >=30s to prevent 5s false timeouts")
  (let [s (bcg/format-summary {:ok? true :engine :blood
                               :data {:files 10 :lines 500 :defs 20 :tests 5 :edges 12
                                      :caller_hits 2 :callers ["src/a.clj" "src/b.clj"]}})]
    (is (str/includes? s "caller_hits=2"))
    (is (str/includes? s "src/a.clj"))
    (is (str/includes? s "src/b.clj"))))
