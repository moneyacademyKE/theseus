(ns bb-agent.workflow-ergonomics-test
  (:require [babashka.fs :as fs]
            [bb-agent.workflow :as wf]
            [bb-agent.workflow-helpers :as wf-helpers]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- hybrid-bullet-9-scoped? [blk]
  (let [line (some #(when (str/starts-with? % "9. ") %) (str/split-lines (str blk)))]
    (boolean
     (and line
          (str/includes? line "telegram_send_file")
          (str/includes? line "ONLY available inside a live Telegram chat/topic")
          (str/includes? line "CLI/RSI/scheduled")
          (str/includes? line "t/write-file")))))

(deftest run-ns-tests-loads-unloaded-test-and-src-dirs
  (testing "run-ns-tests adds cwd src/ and test/ to classpath and runs unloaded test namespaces"
    (let [suffix (System/nanoTime)
          tmp (str (fs/create-temp-dir {:prefix "theseus-wf-ns-"}))
          src-ns (str "ergo-helper-" suffix)
          src-file (str/replace src-ns "-" "_")
          test-ns (str "demo-unloaded-" suffix "-test")
          test-file (str/replace test-ns "-" "_")]
      (try
        (fs/create-dirs (str (fs/path tmp "src")))
        (fs/create-dirs (str (fs/path tmp "test")))
        (spit (str (fs/path tmp "src" (str src-file ".clj")))
              (str "(ns " src-ns ")\n"
                   "(defn double-it [x] (* 2 x))\n"))
        (spit (str (fs/path tmp "test" (str test-file ".clj")))
              (str "(ns " test-ns "\n"
                   "  (:require [clojure.test :refer [deftest is]]\n"
                   "            [" src-ns " :as h]))\n"
                   "(deftest ok-test\n"
                   "  (is (= 8 (h/double-it 4))))\n"))
        (let [res (wf/run-workflow!
                   {:script (str "(run-ns-tests ['" test-ns "])")}
                   {:cwd tmp})]
          (is (= :ok (:status res)) (:error/message res))
          (is (= :ok (get-in res [:result :status])))
          (is (= 1 (get-in res [:result :test])))
          (is (= 1 (get-in res [:result :pass])))
          (is (= 0 (get-in res [:result :fail])))
          (is (= 0 (get-in res [:result :error]))))
        (finally
          (try (remove-ns (symbol test-ns)) (catch Throwable _ nil))
          (try (remove-ns (symbol src-ns)) (catch Throwable _ nil))
          (fs/delete-tree tmp)))))
  (testing "require-test-ns! falls back to load-file when namespace is not on classpath"
    (let [suffix (System/nanoTime)
          tmp (str (fs/create-temp-dir {:prefix "theseus-wf-fallback-"}))
          ns-str (str "ergo-sub.fallback-load-" suffix "-test")
          rel-file (str (str/replace (str/replace ns-str "." "/") "-" "_") ".clj")
          test-sym (symbol ns-str)
          require-fn @(resolve 'bb-agent.workflow-helpers/require-test-ns!)]
      (try
        (fs/create-dirs (str (fs/path tmp "test" "ergo_sub")))
        (spit (str (fs/path tmp "test" rel-file))
              (str "(ns " ns-str "\n"
                   "  (:require [clojure.test :refer [deftest is]]))\n"
                   "(deftest fallback-ok (is (= 42 42)))\n"))
        ;; Do NOT add tmp/test to classpath: forces the load-file fallback.
        (require-fn tmp test-sym)
        (is (some? (find-ns test-sym)))
        (let [summary (clojure.test/run-tests test-sym)]
          (is (= 1 (:test summary)))
          (is (= 1 (:pass summary))))
        (finally
          (try (remove-ns test-sym) (catch Throwable _ nil))
          (fs/delete-tree tmp))))))

(deftest sleep-ms-clamps-and-sleeps-bounded
  (testing "clamp-sleep-ms enforces [0, 5000] bounds without sleeping"
    (is (= 0 (wf-helpers/clamp-sleep-ms -100)))
    (is (= 0 (wf-helpers/clamp-sleep-ms 0)))
    (is (= 5 (wf-helpers/clamp-sleep-ms 5)))
    (is (= 250 (wf-helpers/clamp-sleep-ms "250")))
    (is (= 0 (wf-helpers/clamp-sleep-ms nil)))
    (is (= 0 (wf-helpers/clamp-sleep-ms "not-a-number")))
    (is (= 5000 (wf-helpers/clamp-sleep-ms 5000)))
    (is (= 5000 (wf-helpers/clamp-sleep-ms 999999))))
  (testing "sleep-ms is bound in workflow SCI sandbox and clamps negative/small values"
    (let [r-neg (wf/run-workflow! {:script "(sleep-ms -25)"} {})
          r-zero (wf/run-workflow! {:script "(sleep-ms 0)"} {})
          r-small (wf/run-workflow! {:script "(sleep-ms 5)"} {})
          r-cancel (wf/run-workflow! {:script "(sleep-ms 5)"}
                                     {:turn/cancelled? (constantly true)})]
      (is (= :ok (:status r-neg)) (:error/message r-neg))
      (is (= {:slept-ms 0} (:result r-neg)))
      (is (= :ok (:status r-zero)) (:error/message r-zero))
      (is (= {:slept-ms 0} (:result r-zero)))
      (is (= :ok (:status r-small)) (:error/message r-small))
      (is (= {:slept-ms 5} (:result r-small)))
      (is (= :error (:status r-cancel)))
      (is (str/includes? (str/lower-case (str (:error/message r-cancel))) "cancel")))))

(deftest thread-sleep-errors-hint-sleep-ms-and-job-output
  (testing "explain-eval-error hints sleep-ms and t/job-output for Thread/sleep"
    (let [expl (wf/explain-eval-error "Unable to resolve symbol: Thread/sleep")]
      (is (= :eval/unbound-symbol (:error/kind expl)))
      (is (str/includes? (:hint expl) "sleep-ms"))
      (is (str/includes? (:hint expl) "t/job-output"))))
  (testing "preflight rejection of Thread/sleep hints sleep-ms and t/job-output"
    (let [res (wf/run-workflow! {:script "(Thread/sleep 10)"} {})]
      (is (= :error (:status res)))
      (is (= :forbidden (:error/kind res)))
      (is (str/includes? (str (:error/message res)) "sleep-ms"))
      (is (str/includes? (str (:error/message res)) "t/job-output"))))
  (testing "runtime eval error mentioning Unable to resolve symbol: Thread/sleep hints once"
    (let [res (wf/run-workflow!
               {:script "(throw (ex-info \"Unable to resolve symbol: Thread/sleep\" {}))"}
               {})
          msg (str (:error/message res))]
      (is (= :error (:status res)))
      (is (str/includes? msg "sleep-ms"))
      (is (str/includes? msg "t/job-output"))
      (is (= 1 (count (re-seq #"sleep-ms" msg)))
          "hint should appear once, not duplicated"))))

(deftest codemode-prompt-block-scopes-telegram-send-file-and-documents-sleep-ms
  (let [hybrid (wf-helpers/codemode-prompt-block {:tools/mode :hybrid})
        codemode (wf-helpers/codemode-prompt-block {:tools/mode :codemode})]
    (testing "hybrid bullet #9 restricts telegram_send_file to live Telegram chat/topic with t/write-file fallback"
      (is (hybrid-bullet-9-scoped? hybrid))
      (is (not (hybrid-bullet-9-scoped?
                (str/replace hybrid "CLI/RSI/scheduled" "other"))))
      (is (not (hybrid-bullet-9-scoped?
                (str/replace hybrid "ONLY available inside a live Telegram chat/topic"
                             "available everywhere")))))
    (testing "both prompt blocks document sleep-ms and codemode stays within size budget"
      (is (str/includes? hybrid "sleep-ms"))
      (is (str/includes? codemode "sleep-ms"))
      (is (str/includes? codemode "live Telegram chat/topic only"))
      (is (< (count codemode) 6500)))))

(deftest workflow-tools-ns-gates-chat-unbound-telegram-send-file
  (testing "unbound turn omits telegram_send_file from t/list, t/search, t/help, and t/telegram-send-file"
    (let [res (wf/run-workflow!
               {:script "{:listed (boolean (some #(= \"telegram_send_file\" (:name %)) (t/list)))
                          :searched (boolean (some #(= \"telegram_send_file\" (:name %)) (t/search \"telegram\")))
                          :help (t/help \"telegram_send_file\")}"}
               {})]
      (is (= :ok (:status res)) (:error/message res))
      (is (= {:listed false :searched false :help nil} (:result res))))
    (let [call-res (wf/run-workflow!
                    {:script "(t/telegram-send-file {:path \"x.md\"})"}
                    {})]
      (is (= :error (:status call-res)))
      (is (str/includes? (str (:error/message call-res)) "telegram-send-file"))))
  (testing "bound Telegram turn keeps telegram_send_file available in t/*"
    (let [res (wf/run-workflow!
               {:script "{:listed (boolean (some #(= \"telegram_send_file\" (:name %)) (t/list)))
                          :help-name (:name (t/help \"telegram_send_file\"))}"}
               {:telegram/send-context {:chat-id "12345"}})]
      (is (= :ok (:status res)) (:error/message res))
      (is (= {:listed true :help-name "telegram_send_file"} (:result res))))))
