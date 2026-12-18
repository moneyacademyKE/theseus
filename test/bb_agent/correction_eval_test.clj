(ns bb-agent.correction-eval-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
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

(defn- cohort-cli [dir fixture-file manifest-file]
  (let [home (str (fs/create-dirs (fs/path dir "home")))
        data (str (fs/create-dirs (fs/path dir "data")))]
    (process/shell {:extra-env {"HOME" home "USERPROFILE" home "THESEUS_HOME" data}
                    :continue true :out :string :err :string}
                   "bb" "eval" "correction-cohort" fixture-file manifest-file)))

(deftest correction-cohort-protects-controls-and-verifies-baselines
  (fs/with-temp-dir [dir {}]
    (let [fixture-file (str (fs/path dir "fixture.edn"))
          manifest (str (fs/path dir "pairs.edn"))
          pairs [{:id "repro-a" :expect-before :fail :before "a0.edn" :after "a1.edn"}
                 {:id "repro-b" :expect-before :fail :before "b0.edn" :after "b1.edn"}
                 {:id "control" :expect-before :pass :before "c0.edn" :after "c1.edn"}]
          save! (fn [file value] (spit (str (fs/path dir file)) (pr-str value)))
          run! (fn [] (cohort-cli dir fixture-file manifest))]
      (save! "fixture.edn" fixture)
      (save! "pairs.edn" pairs)
      (doseq [[file tools] {"a0.edn" ["shell"] "a1.edn" ["read_file"]
                            "b0.edn" ["search" "shell"] "b1.edn" ["search" "read_file"]
                            "c0.edn" ["read_file"] "c1.edn" ["read_file"]}]
        (save! file (apply trajectory tools)))
      (testing "two reproductions flip and the passing control stays green"
        (let [{:keys [exit out err]} (run!)]
          (is (= 0 exit))
          (is (= "" err))
          (is (re-find #"matched: 3/3; passed before: 1/3; passed after: 3/3" out))
          (is (re-find #"control: expected pass; pass -> pass" out))
          (is (re-find #"Correction cohort: ready-for-review" out))
          (is (not (.contains out "private-session")))))
      (testing "a rising aggregate cannot hide a control regression"
        (save! "c1.edn" (trajectory "read_file" "shell"))
        (let [{:keys [exit out]} (run!)]
          (is (= 1 exit))
          (is (re-find #"passed before: 1/3; passed after: 2/3" out))
          (is (re-find #"control: expected pass; pass -> fail" out))
          (is (re-find #"Correction cohort: candidate-failed" out))))
      (testing "a green candidate cannot make up for a non-reproducing baseline"
        (save! "c1.edn" (trajectory "read_file"))
        (save! "a0.edn" (trajectory "read_file"))
        (let [{:keys [exit out]} (run!)]
          (is (= 1 exit))
          (is (re-find #"matched: 2/3; passed before: 2/3; passed after: 3/3" out))
          (is (re-find #"Correction cohort: baseline-mismatch" out))))
      (testing "invalid cohorts never report partial evidence"
        (doseq [invalid [(pop pairs)
                         (assoc-in pairs [1 :id] "repro-a")
                         (assoc-in pairs [1 :after] "a1.edn")
                         (assoc-in pairs [1 :before] "../b0.edn")
                         (assoc-in pairs [1 :before] "missing.edn")]]
          (save! "pairs.edn" invalid)
          (let [{:keys [exit out]} (run!)]
            (is (= 2 exit))
            (is (= "" out))))))))

(deftest correction-cohort-pins-the-baseline-failure-signature
  (fs/with-temp-dir [dir {}]
    (let [save! (fn [file value]
                  (let [path (str (fs/path dir file))]
                    (spit path (pr-str value))
                    path))
          rule (save! "fixture.edn" fixture)
          expected [[:missing-required "read_file"]]
          pairs [{:id "repro" :expect-before :fail :expect-failures expected
                  :before "r0.edn" :after "r1.edn"}
                 {:id "control" :expect-before :pass :before "c0.edn" :after "c1.edn"}]
          run! (fn [rows] (cohort-cli dir rule (save! "pairs.edn" rows)))]
      (doseq [file ["r1.edn" "c0.edn" "c1.edn"]]
        (save! file (trajectory "read_file")))
      (doseq [[tools observed code matched verdict]
              [[[] expected 0 2 "ready-for-review"]
               [["read_file" "shell"] [[:used-forbidden "shell"]] 1 1 "baseline-mismatch"]
               [["shell"] [[:missing-required "read_file"] [:used-forbidden "shell"]]
                1 1 "baseline-mismatch"]]]
        (save! "r0.edn" (apply trajectory tools))
        (let [{:keys [exit out err]} (run! pairs)]
          (is (= code exit))
          (is (= "" err))
          (is (.contains out (str "matched: " matched "/2; passed before: 1/2; passed after: 2/2")))
          (is (.contains out (str "expected " (pr-str expected) "; observed " (pr-str observed))))
          (is (.contains out (str "Correction cohort: " verdict)))
          (is (not (.contains out "private-session")))))
      (doseq [invalid [(assoc-in pairs [0 :expect-failures] [])
                       (assoc-in pairs [0 :expect-failures] [[:missing-required "search"]])
                       (assoc-in pairs [0 :expect-failures] (into expected expected))
                       (assoc-in pairs [1 :expect-failures] expected)]]
        (let [{:keys [exit out]} (run! invalid)]
          (is (= 2 exit))
          (is (= "" out)))))))
