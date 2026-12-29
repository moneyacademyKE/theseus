(ns bb-agent.blood-brain-search-test
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-brain-search :as bbs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-dir [f]
  (let [dir (fs/create-temp-dir {:prefix "corpus-test-"})]
    (try (f (str dir))
         (finally (fs/delete-tree dir)))))

(deftest resolve-bin-precedence-test
  (is (= "/opt/custom"
         (bbs/resolve-bin {:bin "/opt/custom"} {bbs/bin-env-var "/opt/env"})))
  (is (= "/opt/env"
         (bbs/resolve-bin {:bin "  "} {bbs/bin-env-var "/opt/env"})))
  (is (= (bbs/default-bin)
         (bbs/resolve-bin {} {bbs/bin-env-var "  "}))))

(deftest fallback-ranks-multi-term-and-path-matches-test
  (with-tmp-dir
    (fn [dir]
      (spit (str (fs/path dir "blood_repl.md")) "# Blood REPL\nUses blood test --engine vm.\n")
      (spit (str (fs/path dir "other.md")) "Just one blood mention.\n")
      (spit (str (fs/path dir "unrelated.md")) "Nothing relevant here.\n")
      (let [r (bbs/search! dir "blood repl" {:bin "/nonexistent/bbs" :limit 5})]
        (is (:ok? r))
        (is (= :babashka (:engine r)))
        (is (= 3 (get-in r [:data :files_scanned])))
        (is (= 2 (get-in r [:data :total_hits])))
        (is (str/ends-with? (:path (first (get-in r [:data :hits]))) "blood_repl.md"))
        (is (= 2 (:matched_terms (first (get-in r [:data :hits])))))))))

(deftest no-fallback-returns-binary-missing-test
  (let [r (bbs/search! "/tmp" "test" {:bin "/nonexistent/bbs" :no-fallback? true})]
    (is (false? (:ok? r)))
    (is (= :binary-missing (:error r)))
    (is (str/includes? (bbs/format-results r) "failed"))))

(deftest native-and-fallback-agree-on-top-hit-test
  (live (bbs/available?)
    (with-tmp-dir
      (fn [dir]
        (spit (str (fs/path dir "class-of-defect.md")) "# Class of defect repair\nFix the whole class.\n")
        (spit (str (fs/path dir "notes.md")) "Random defect note.\n")
        (let [native (bbs/search! dir "class defect" {:limit 5})
              fallback (bbs/search! dir "class defect" {:bin "/nonexistent/bbs" :limit 5})]
          (testing "native Blood binary and Babashka fallback agree on top hit and scores"
            (is (:ok? native))
            (is (= :blood (:engine native)))
            (is (= (get-in native [:data :total_hits]) (get-in fallback [:data :total_hits])))
            (is (= (:path (first (get-in native [:data :hits])))
                   (:path (first (get-in fallback [:data :hits])))))
            (is (= (:score (first (get-in native [:data :hits])))
                   (:score (first (get-in fallback [:data :hits]))))))
          (is (str/includes? (bbs/format-results native) "[blood]")))))))
