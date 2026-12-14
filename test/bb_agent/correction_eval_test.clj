(ns bb-agent.correction-eval-test
  (:require [babashka.fs :as fs]
            [bb-agent.eval-harness :as eval]
            [clojure.test :refer [deftest is testing]]))

(def fixture
  {:id "prefer-file-reader"
   :assertions {:required-tools ["read_file"] :forbidden-tools ["shell"]}})

(defn- trajectory [& tools]
  {:id "private-session" :metadata {:note "private-session"}
   :steps (mapv (fn [name] {:tool name :args {:path "private-session"}
                          :output "private-session"}) tools)})

(deftest opted-in-correction-must-fail-before-and-pass-after
  (let [old (trajectory "shell")
        fixed (trajectory "read_file")
        review (eval/compare-correction fixture old fixed)]
    (is (= :ready-for-review (:status review)))
    (is (= [0 1] (mapv #(get-in review [% :passed]) [:baseline :candidate])))
    (is (false? (get-in review [:comparison :regression?])))
    (is (not (.contains (pr-str review) "private-session")))
    (is (= :baseline-passed (:status (eval/compare-correction fixture fixed fixed))))
    (is (= :candidate-failed (:status (eval/compare-correction fixture old old))))
    (is (true? (get-in (eval/compare-correction fixture fixed old) [:comparison :regression?])))))

(deftest correction-input-is-bounded-and-data-only
  (doseq [invalid [(assoc fixture :prompt "private-session")
                   (assoc fixture :id "./private-session")
                   (assoc fixture :assertions {})
                   (assoc-in fixture [:assertions :custom-pred] 'run-something)
                   (assoc-in fixture [:assertions :required-tools] ["shell"])
                   (assoc-in fixture [:assertions :required-tools] ["a password"])]]
    (is (thrown? clojure.lang.ExceptionInfo (eval/compare-correction invalid {} {}))))
  (is (thrown? clojure.lang.ExceptionInfo (eval/compare-correction fixture {} (trajectory))))
  (is (thrown? clojure.lang.ExceptionInfo
               (eval/compare-correction fixture {:steps [{:tool nil}]} (trajectory)))))

(deftest correction-files-are-read-only
  (fs/with-temp-dir [dir {}]
    (let [paths (mapv #(str (fs/path dir %)) ["fixture.edn" "before.traj.edn" "after.traj.edn"])]
      (doseq [[path data] (map vector paths [fixture (trajectory "shell") (trajectory "read_file")])]
        (spit path (pr-str data)))
      (is (= :ready-for-review (:status (apply eval/compare-correction-files paths))))
      (is (= 3 (count (fs/list-dir dir))))
      (testing "a malformed file is reported without echoing its contents"
        (spit (first paths) "[private-session #broken private-session]")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot read the correction fixture"
                              (apply eval/compare-correction-files paths)))))))
