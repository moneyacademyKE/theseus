(ns bb-agent.reliability-sla-test
  "Regression guards for the v2.108.0 reliability & accuracy SLA push:
   - Progress guard ignores policy denials and loop-guard notices in error-ratio
   - Progress guard resets stagnant-plan counter on passing verification
   - blood-session-scan recurses into nested archive directories (native + fallback)
   - blood-brain-search boosts exact multi-word phrases and pins the exact-phrase line
   - Turn-0 prompt blocks surface all 3 native Blood fast-path kernels"
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-brain-search :as bbs]
            [bb-agent.blood-codegraph :as bcg]
            [bb-agent.blood-session-scan :as bscan]
            [bb-agent.core :as core]
            [bb-agent.progress-guard :as pg]
            [bb-agent.provider :as provider]
            [bb-agent.tool-efficiency :as eff]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.file-edit :as file-edit]
            [bb-agent.tools :as tools]
            [bb-agent.warm-eval :as warm-eval]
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
      (live (bscan/available?)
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
  (live (bbs/available?)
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

(deftest progress-guard-ignores-background-job-running-and-done-statuses-test
  (testing "background job :running, :done, and :finished-no-exit-code never poison error-thrash"
    (let [req {:tool/name "job_output" :tool/args {:id "sh-1"}}
          running {:tool/name "job_output" :status :running}
          done {:tool/name "job_output" :status :done}
          no-exit {:tool/name "job_output" :status :finished-no-exit-code}
          after-12 (nth (iterate #(pg/observe-round (:tracker %) [req req req] [running done no-exit])
                                 {:tracker (pg/new-tracker)})
                        12)]
      (is (= :ok (:verdict after-12)))
      (is (not-any? #(= :err %) (:recent-outcomes (:tracker after-12)))))))

(deftest shell-batch-gate-resets-on-successful-file-mutation-test
  (let [sid (str "eff-mut-reset-" (System/nanoTime))]
    (dotimes [_ 3]
      (eff/record-and-advise! sid "shell" {:cmd "bb test"} {:status :ok :executed? true}))
    (is (nil? (eff/shell-batch-block-reason sid "shell" {:cmd "bb test"} {})))
    ;; A successful file edit resets the unbatched single-shell streak
    (eff/record-and-advise! sid "edit_file" {:path "src/a.clj"} {:status :ok :executed? true})
    (dotimes [_ 3]
      (eff/record-and-advise! sid "shell" {:cmd "bb test"} {:status :ok :executed? true}))
    (is (nil? (eff/shell-batch-block-reason sid "shell" {:cmd "bb test"} {}))
        "healthy edit->verify loops must not trip shell-batch-gate")))

(deftest edit-file-batch-inherits-top-level-path-when-item-omits-it-test
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-batch-path-"}))
        f (str (fs/path dir "sample.txt"))]
    (try
      (spit f "alpha\nbeta\n")
      (let [r (file-edit/edit-file! {:path f
                                     :files [{:old_text "alpha" :new_text "ALPHA"}
                                             {:old_text "beta" :new_text "BETA"}]})]
        (is (= :ok (:status r)))
        (is (= "ALPHA\nBETA\n" (slurp f))))
      (finally
        (fs/delete-tree dir)))))

(deftest warm-eval-resolves-slurp-and-spit-test
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-warm-slurp-"}))
        f (str (fs/path dir "note.txt"))]
    (try
      (let [r (warm-eval/eval-warm!
               {:session-id (str "warm-slurp-" (System/nanoTime))
                :code (str "(spit " (pr-str f) " \"hello-warm\") (slurp " (pr-str f) ")")})]
        (is (true? (:ok? r)))
        (is (= "\"hello-warm\"" (:value r))))
      (finally
        (fs/delete-tree dir)))))

(deftest safe-emit-swallows-rejected-execution-during-shutdown-test
  (let [pool (java.util.concurrent.Executors/newSingleThreadExecutor)
        _ (.shutdownNow pool)
        err-out (with-out-str
                  (binding [*err* *out*]
                    (@#'core/safe-emit
                     {:status/emit (fn [_]
                                     (.submit pool ^Runnable (fn [] nil)))}
                     {:status :tool/call :tool "shell"})))]
    (is (str/blank? err-out) "RejectedExecutionException during shutdown must not spam stderr")))

(deftest hybrid-mode-auto-promotes-to-codemode-on-deep-turns-test
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-hybrid-promo-"}))
        f1 (str (fs/path dir "a.txt"))
        f2 (str (fs/path dir "b.txt"))
        _ (spit f1 "one\n")
        _ (spit f2 "two\n")
        round (atom 0)
        events (atom [])
        tool-counts (atom [])]
    (try
      (with-redefs [provider/complete
                    (fn [_ req]
                      (swap! tool-counts conj (count (:provider/tools req)))
                      (let [n (swap! round inc)]
                        (case n
                          1 {:content "" :tool/requests [{:tool/id "t1" :tool/name "read_file" :tool/args {:path f1}}]}
                          2 {:content "" :tool/requests [{:tool/id "t2" :tool/name "read_file" :tool/args {:path f2}}]}
                          {:content "Done."}))) ]
        (let [turn (core/run-turn!
                    {:provider :fake :model "m" :cwd dir :react-ack false
                     :tools/mode :hybrid
                     :tools/auto-hybrid-after-rounds 2
                     :approval/mode :auto-all
                     :status/emit #(swap! events conj %)}
                    "inspect files")]
          (is (true? (:turn/auto-hybrid? turn)))
          (is (some #(and (= :codemode/auto-promoted (:status %))
                          (= :hybrid (:from %))
                          (= :codemode (:to %)))
                    @events))
          (is (= (first @tool-counts) (last @tool-counts))
              "hybrid auto-promotion preserves tool schema prefix stability for KV cache")
          (is (= 0 (:cache/prefix-changes turn))
              "hybrid auto-promotion must not bust the prompt KV cache")))
      (finally
        (fs/delete-tree dir)))))

(deftest hybrid-mode-advertises-telegram-send-file-only-in-telegram-turns-test
  (let [names-for (fn [cfg] (set (map #(get-in % [:function :name]) (tools/active-definitions cfg))))
        cli-names (names-for {:tools/mode :hybrid})
        tg-names (names-for {:tools/mode :hybrid :telegram/send-context {:chat-id -1004253270604 :thread-id 2109}})]
    (is (not (contains? cli-names "telegram_send_file"))
        "headless CLI :hybrid must still strip chat-bound telegram_send_file")
    (is (contains? tg-names "telegram_send_file")
        "live Telegram :hybrid turn must advertise telegram_send_file directly on Turn 0")))

(deftest enable-optional-all-exposes-every-optional-tool-test
  (let [cfg {:tools/mode :classic
             :tools/enable-optional :all
             :telegram/send-context {:chat-id -1004253270604 :thread-id 2109}}
        names (set (map #(get-in % [:function :name]) (tools/active-definitions cfg)))]
    (doseq [opt tools/optional-tools]
      (is (contains? names opt) (str opt " must be advertised under :tools/enable-optional :all"))
      (is (false? (tools/dormant? cfg opt)) (str opt " must not be dormant under :all")))))
