(ns bb-agent.rsi-empirical-test
  (:require [babashka.fs :as fs]
            [bb-agent.action-receipts :as receipts]
            [bb-agent.autonomy-wiring :as wiring]
            [bb-agent.config :as config]
            [bb-agent.eval-harness :as eh]
            [bb-agent.rsi :as rsi]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-home [f]
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-rsi-emp-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(deftest receipts-persist-pii-free-failure-keys-and-cluster-cleanly
  (with-tmp-home
    (fn [_]
      (let [p1 (receipts/append-receipt! {:session/id "s1" :tool "edit_file" :kind :error :ok? false :ms 12
                                          :error "old_text not found in /Users/moe/repo/a.clj at line 42"})
            _ (receipts/append-receipt! {:session/id "s2" :tool "edit_file" :kind :error :ok? false :ms 15
                                         :error "old_text not found in /Users/bob/other/b.clj at line 99"})
            _ (receipts/append-receipt! {:session/id "s3" :tool "shell" :kind :ok :ok? true :ms 5})
            ;; Inject one malformed JSONL line to verify resilience
            _ (spit (str p1) "{not valid json\n" :append true)
            loaded (receipts/load-receipts)
            clusters (receipts/failure-clusters {:limit 5})
            raw-log (slurp (str p1))]
        (is (= 3 (count loaded)))
        (is (not (str/includes? raw-log "/Users/moe")))
        (is (= 1 (count clusters)))
        (is (= "edit_file" (:tool (first clusters))))
        (is (= 2 (:count (first clusters))))
        (is (str/starts-with? (:failure/key (first clusters)) "edit_file:"))))))

(deftest autonomy-post-tool-pipeline-persists-failure-key-on-tool-error
  (with-tmp-home
    (fn [tmp]
      (wiring/post-tool-pipeline
       {:tool/name "shell" :tool/args {:cmd "false"}}
       {:status :error :error/message "command failed at /tmp/secret/run.sh exit 1" :ms 8}
       {:session/id "s-pipe" :cwd tmp :hooks/enabled? false :autonomy/record-in-tests? true})
      (let [clusters (receipts/failure-clusters {})]
        (is (= 1 (count clusters)))
        (is (= "shell" (:tool (first clusters))))
        (is (= 1 (:count (first clusters))))))))

(deftest eval-harness-compare-runs-blocks-dropped-cases-circularity
  (let [baseline {:pass-rate 0.5
                  :cases [{:id "c1" :ok? true :tokens 100}
                          {:id "c2" :ok? false :tokens 120}]}
        shrunk-candidate {:pass-rate 1.0
                          :cases [{:id "c1" :ok? true :tokens 95}]}
        honest-candidate {:pass-rate 1.0
                          :cases [{:id "c1" :ok? true :tokens 100}
                                  {:id "c2" :ok? true :tokens 110}]}
        bad-diff (eh/compare-runs baseline shrunk-candidate {})
        good-diff (eh/compare-runs baseline honest-candidate {})]
    (testing "dropping a failing baseline case triggers circularity-risk and regression"
      (is (= ["c2"] (:dropped-cases bad-diff)))
      (is (true? (:circularity-risk? bad-diff)))
      (is (true? (:regression? bad-diff))))
    (testing "retaining all baseline cases and fixing c2 passes cleanly"
      (is (empty? (:dropped-cases good-diff)))
      (is (false? (:circularity-risk? good-diff)))
      (is (false? (:regression? good-diff)))
      (is (= 0.5 (:pass-rate-delta good-diff))))))

(deftest rsi-digest-includes-failure-clusters-and-compare-digests-computes-deltas
  (with-tmp-home
    (fn [_]
      (receipts/append-receipt! {:session/id "s1" :tool "repl_eval" :kind :error :ok? false :ms 10
                                 :error "Could not locate foo.bar"})
      (let [d (rsi/digest [])
            md-path (rsi/write-digest! d)
            md (slurp (str md-path))]
        (is (= 1 (count (:failure-clusters d))))
        (is (str/includes? md "Top Failure Signatures"))
        (is (str/includes? md "repl_eval")))))
  (let [before {:tools {"shell" {:calls 20 :ok 14 :fail 6}
                        "edit_file" {:calls 10 :ok 9 :fail 1}}
                :failure-clusters [{:failure/key "shell:aaa" :tool "shell" :count 6}
                                   {:failure/key "edit_file:bbb" :tool "edit_file" :count 1}]}
        after {:tools {"shell" {:calls 20 :ok 19 :fail 1}
                       "edit_file" {:calls 10 :ok 7 :fail 3}}
               :failure-clusters [{:failure/key "shell:aaa" :tool "shell" :count 1}
                                  {:failure/key "edit_file:ccc" :tool "edit_file" :count 3}]}
        delta (rsi/compare-digests before after)]
    (is (= ["shell"] (:improved-tools delta)))
    (is (= ["edit_file"] (:regressed-tools delta)))
    (is (true? (:net-improved? delta)))
    (is (some #(= "edit_file:bbb" %) (get-in delta [:signature-deltas :resolved])))
    (is (some #(= "edit_file:ccc" %) (get-in delta [:signature-deltas :new])))))
