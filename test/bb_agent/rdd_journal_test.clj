(ns bb-agent.rdd-journal-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.modes :as modes]
            [bb-agent.repl :as repl]
            [bb-agent.repl-ops :as repl-ops]
            [bb-agent.repl-session :as repl-session]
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

(deftest completed-test-history-recovers-reruns-in-scope
  (let [tmp (fs/create-temp-dir {:prefix "theseus-test-history-"})
        a (str (fs/create-dir (fs/path tmp "a")))
        b (str (fs/create-dir (fs/path tmp "b")))
        run (fn [cwd sid opts]
              (repl/run-repl-tool! (merge {:cwd cwd :session/id sid :reload? false} opts)))
        selector {:action "test" :var "user/history-probe" :reload? false}
        history {:action "history" :kind "test"}]
    (try
      (with-redefs [config/home (constantly tmp)]
        (doseq [[cwd sid truth] [[a "mine" false] [a "mine" true] [a "other" true] [b "mine" true]]]
          (is (= :ok (:status (run cwd sid {:code (str "(require '[clojure.test :as t]) "
                                                       "(t/deftest history-probe (t/is " truth "))")}))))
          (is (= (if truth 0 1) (get-in (run cwd sid selector) [:test/summary :fail]))))
        (is (not= :ok (:status (run a "mine" (assoc selector :var "user/missing-probe")))))
        ;; Recover from disk without the original nREPL server or its session state.
        (repl-session/stop-server! a)
        (let [{:keys [entries total status]} (run (str a "/.") "mine" history)]
          (is (= :ok status))
          (is (= 2 total (count entries)))
          (is (= [1 0] (mapv #(get-in % [:test/summary :fail]) entries)))
          (is (= [selector nil] (mapv :test/rerun entries)))
          (is (= #{[(str (fs/canonicalize a)) "mine"]} (set (map (juxt :cwd :session/id) entries))))
          (is (= [(last entries)] (:entries (run a "mine" (assoc history :query "HISTORY-PROBE" :limit 1)))))
          (is (empty? (:entries (run a "missing" history)))))
        (let [legacy (:entries (run a "mine" {:action "history"}))]
          (is (= 7 (count legacy)))
          (is (not-any? #(or (:test/rerun %) (:test-run %)) legacy))))
      (finally
        (repl-session/stop-server! a)
        (repl-session/stop-server! b)
        (fs/delete-tree tmp)))))

(deftest retained-test-run-replays-exact-selection
  (let [tmp (fs/create-temp-dir {:prefix "theseus-test-replay-"})
        a (str (fs/create-dir (fs/path tmp "a")))
        b (str (fs/create-dir (fs/path tmp "b")))
        run (fn [cwd sid opts] (repl/run-repl-tool! (merge {:cwd cwd :session/id sid} opts)))
        seed {:code "(require '[clojure.test :as t]) (t/deftest z-failure (t/is false)) (t/deftest a-control (t/is true))"}
        mixed {:action "test" :vars ["user/z-failure" "user/a-control"] :reload? false}
        control {:action "test" :var "user/a-control" :reload? false}
        history {:action "history" :kind "test"}]
    (try
      (with-redefs [config/home (constantly tmp)]
        (is (= :ok (:status (run a "mine" seed))))
        (let [first-run (run a "mine" mixed)
              next-run (run a "mine" control)
              id (:test/run-id first-run)
              replay {:action "test" :run-id (or id "00000000-0000-0000-0000-000000000001")}
              rows (:entries (run a "mine" history))]
          (is (= {:test 2 :pass 1 :fail 1 :error 0} (:test/summary first-run)))
          (is (= {:test 1 :pass 1 :fail 0 :error 0} (:test/summary next-run)))
          (is (= 2 (count (set (keep :test/run-id rows)))))
          (is (= id (:test/run-id (first rows))))
          (is (= {:vars (:vars mixed) :reload? false} (:test/selection (first rows))))
          (is (= (assoc mixed :vars ["user/z-failure"]) (:test/rerun first-run)))
          (doseq [[cwd sid opts] [[a "other" replay]
                                  [b "mine" replay]
                                  [a "mine" (assoc replay :reload? false)]
                                  [a "mine" (assoc replay :run-id "invalid")]]]
            (let [result (run cwd sid opts)]
              (is (= :error (:status result)))
              (is (nil? (:test/summary result)))))
          (is (= rows (:entries (run a "mine" history))))
          ;; The selection lives on disk, not in the original nREPL process.
          ;; Recreate the transient test definitions in the fresh server.
          (repl-session/stop-server! a)
          (is (= :ok (:status (run a "mine" seed))))
          (let [result (run (str a "/.") "mine" replay)]
            (is (= (:test/summary first-run) (:test/summary result)))
            (is (= (:vars mixed) (:test/vars result)))
            (is (string? (:test/run-id result)))
            (is (not= id (:test/run-id result))))))
      (finally
        (repl-session/stop-server! a)
        (repl-session/stop-server! b)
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

(deftest inspect-spec-resolves-qualified-keyword-and-symbol-targets
  (let [home (fs/create-temp-dir {:prefix "spec-session-"})
        cwd (str home)
        run #(repl/run-repl-tool! (assoc % :cwd cwd :session/id "spec-lookup"))
        inspect #(run {:action "inspect" :kind "spec" :target %})]
    (try
      (with-redefs [config/home (constantly cwd)]
        (is (= :ok (:status (run {:action "eval"
                                  :code "(require '[clojure.spec.alpha :as s]) (s/def :theseus-rdd-regression/id pos-int?) :defined"}))))
        (doseq [target [":theseus-rdd-regression/id" "theseus-rdd-regression/id"]]
          (let [result (inspect target)]
            (is (= :ok (:status result)))
            (is (= [:spec target] ((juxt :inspect/kind :inspect/target) result)))
            (is (= {:spec/target :theseus-rdd-regression/id :spec/registered? true
                    :spec/value 'pos-int?} (:value result)))))
        (let [missing (inspect ":theseus-rdd-regression/absent")]
          (is (= :ok (:status missing)))
          (is (= {:spec/target :theseus-rdd-regression/absent :spec/registered? false}
                 (:value missing))))
        (testing "the ordinary sample still returns the original nREPL value and tags"
          (let [sample (run {:action "inspect" :kind "sample" :target "clojure.core/+"})]
            (is (= [:ok :sample "clojure.core/+"] ((juxt :status :inspect/kind :inspect/target) sample)))
            (is (= "clojure.core/+" (:var (edn/read-string (:value sample))))))))
      (finally
        (repl-session/stop-server! cwd)
        (fs/delete-tree home)))))

(deftest inspect-spec-rejects-malformed-targets-before-evaluation
  (let [calls (atom 0)]
    (with-redefs [repl-session/eval-in-session! (fn [_] (swap! calls inc) {:ok? false :error "unexpected eval"})]
      (doseq [target [nil "" "id" ":id" "a/" "/b" "a/b/c" "::a/b" "a /b" "a/ b" "a/(b)"]]
        (is (= :error (:status (repl/run-repl-tool! {:action "inspect" :kind "spec" :target target})))
            (pr-str target)))
      (is (zero? @calls)))))

(deftest inspect-spec-distinguishes-bad-replies-from-an-absent-spec
  (let [inspect (fn [reply]
                  (with-redefs [repl-session/eval-in-session! (constantly reply)]
                    (repl/run-repl-tool! {:action "inspect" :kind "spec" :target "probe/id"})))]
    (doseq [raw ["nil" "{:spec/target :other/id :spec/registered? false}"
                 "{:spec/target :probe/id :spec/registered? true}"
                 "{:spec/target :probe/id :spec/registered? false :spec/value pos-int?}"]]
      (let [result (inspect {:ok? true :value raw})]
        (is (= :error (:status result)))
        (is (not (contains? result :value)))))
    (let [truncated (inspect {:ok? true :value "{:spec/target"})]
      (is (= :error (:status truncated)))
      (is (seq (:decode-error truncated))))
    (let [failed (inspect {:ok? false :error "session closed"})]
      (is (= [:error "session closed" :spec]
             ((juxt :status :error/message :inspect/kind) failed))))))

(deftest modes-encode-talk-grounded-rdd-overlays-test
  (testing "built-in modes encode Halloway RDD, Scientific Method, and Hickey Design/Spec-ulation"
    (is (str/includes? (str/lower-case (:overlay (:code modes/builtin-modes))) "repl_eval"))
    (is (str/includes? (str/lower-case (:overlay (:code modes/builtin-modes))) "clj_edit"))
    (is (str/includes? (str/lower-case (:overlay (:debug modes/builtin-modes))) "hypothesis"))
    (is (str/includes? (str/lower-case (:overlay (:debug modes/builtin-modes))) "repl_eval"))
    (is (str/includes? (str/lower-case (:overlay (:architect modes/builtin-modes))) "hammock"))
    (is (str/includes? (str/lower-case (:overlay (:review modes/builtin-modes))) "spec-ulation"))))
