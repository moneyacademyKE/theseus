(ns bb-agent.tool.file-search-batch-test
  (:require [babashka.fs :as fs]
            [bb-agent.tool.file-search :as file-search]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-dir [f]
  (let [dir (fs/create-temp-dir {:prefix "file-search-batch-test-"})]
    (try (f (str dir))
         (finally (fs/delete-tree dir)))))

(defn- seed-fixture! [dir]
  (fs/create-dirs (fs/path dir "sub"))
  (spit (str (fs/path dir "alpha.clj"))
        "(ns alpha)\n(def foo 1)\n(def bar 2)\n(def foo-bar 3)\n")
  (spit (str (fs/path dir "beta.md"))
        "# Notes\nfoo in markdown\nbaz-99 token\n")
  (spit (str (fs/path dir "sub" "gamma.clj"))
        "(ns sub.gamma)\n(def baz 42)\n(def qux 7)\n"))

(deftest batch-string-queries-and-patterns-test
  (with-tmp-dir
    (fn [dir]
      (seed-fixture! dir)
      (testing ":queries with string items preserves order and sums :total-matches"
        (let [res (file-search/search! {:path dir :queries ["foo" "bar" "qux"]})]
          (is (= :ok (:status res)))
          (is (true? (:batch? res)))
          (is (= 3 (:count res)))
          (is (= ["foo" "bar" "qux"] (mapv :query (:results res))))
          (is (every? #(= :ok (:status %)) (:results res)))
          ;; alpha.clj has 2 foo lines + beta.md has 1 foo line = 3
          ;; alpha.clj has 2 bar lines = 2
          ;; sub/gamma.clj has 1 qux line = 1
          (is (= [3 2 1] (mapv :count (:results res))))
          (is (= 6 (:total-matches res)))
          (is (= (:total-matches res) (reduce + 0 (map (comp count :matches) (:results res)))))))

      (testing ":patterns alias works identically"
        (let [res (file-search/search! {:path dir :patterns ["qux" "baz-99"]})]
          (is (= :ok (:status res)))
          (is (true? (:batch? res)))
          (is (= 2 (:count res)))
          (is (= ["qux" "baz-99"] (mapv :query (:results res))))
          (is (= [1 1] (mapv :count (:results res))))
          (is (= 2 (:total-matches res)))))

      (testing "string keys \"queries\" and \"patterns\" work"
        (let [r1 (file-search/search! {"path" dir "queries" ["qux" "bar"]})
              r2 (file-search/search! {"path" dir "patterns" ["baz-99"]})]
          (is (= :ok (:status r1)))
          (is (true? (:batch? r1)))
          (is (= 3 (:total-matches r1)))
          (is (= :ok (:status r2)))
          (is (true? (:batch? r2)))
          (is (= 1 (:total-matches r2))))))))

(deftest batch-map-items-override-options-test
  (with-tmp-dir
    (fn [dir]
      (seed-fixture! dir)
      (let [sub-dir (str (fs/path dir "sub"))
            res (file-search/search!
                 {:path dir
                  :queries [{:query "foo" :glob "*.clj"}
                            {:pattern "baz" :path sub-dir}
                            {:query "baz-\\d+" :regex true}
                            {:query "FOO" :case_insensitive true :glob "*.md"}]})]
        (is (= :ok (:status res)))
        (is (true? (:batch? res)))
        (is (= 4 (:count res)))
        (let [[r-glob r-path r-regex r-ci] (:results res)]
          (testing "glob override restricts to .clj"
            (is (= :ok (:status r-glob)))
            (is (= "foo" (:query r-glob)))
            (is (= 2 (:count r-glob)))
            (is (every? #(str/ends-with? (:path %) "alpha.clj") (:matches r-glob))))
          (testing "path override + :pattern normalization restricts to sub/"
            (is (= :ok (:status r-path)))
            (is (= "baz" (:query r-path)))
            (is (= 1 (:count r-path)))
            (is (str/ends-with? (:path (first (:matches r-path))) "gamma.clj")))
          (testing "regex override matches baz-99"
            (is (= :ok (:status r-regex)))
            (is (= 1 (:count r-regex))))
          (testing "case_insensitive + glob override matches beta.md"
            (is (= :ok (:status r-ci)))
            (is (= 1 (:count r-ci)))
            (is (str/ends-with? (:path (first (:matches r-ci))) "beta.md"))))
        (is (= 5 (:total-matches res)))))))

(deftest batch-empty-error-and-cap-12-test
  (with-tmp-dir
    (fn [dir]
      (seed-fixture! dir)
      (testing "empty :queries returns clean error-result"
        (let [res (file-search/search! {:path dir :queries []})]
          (is (= :error (:status res)))
          (is (string? (:error/message res)))
          (is (not (str/blank? (:error/message res))))))

      (testing "empty :patterns returns clean error-result"
        (let [res (file-search/search! {:path dir :patterns []})]
          (is (= :error (:status res)))
          (is (string? (:error/message res)))))

      (testing "> 12 queries is capped at 12 preserving first 12 in order"
        (let [qs (mapv #(format "tok-%02d" %) (range 1 16))
              _ (spit (str (fs/path dir "tokens.txt"))
                      (str/join "\n" qs))
              res (file-search/search! {:path dir :queries qs})]
          (is (= :ok (:status res)))
          (is (true? (:batch? res)))
          (is (= 12 (:count res)))
          (is (true? (:batch-truncated? res)))
          (is (= (subvec qs 0 12) (mapv :query (:results res))))
          (is (= 12 (:total-matches res))))))))

(deftest batch-bounded-max-results-and-error-isolation-test
  (with-tmp-dir
    (fn [dir]
      (spit (str (fs/path dir "many.txt"))
            (str/join "\n" (map #(str "needle line " %) (range 1 35))))
      (testing "per-query default max_results is bounded to 25"
        (let [res (file-search/search! {:path dir :queries ["needle"]})]
          (is (= :ok (:status res)))
          (is (= 25 (:count (first (:results res)))))
          (is (= 25 (:total-matches res)))))

      (testing "top-level max_results smaller than 25 is respected; >25 is clamped to 25"
        (let [r-small (file-search/search! {:path dir :max_results 5 :queries ["needle"]})
              r-large (file-search/search! {:path dir :max_results 50 :queries ["needle"]})]
          (is (= 5 (:total-matches r-small)))
          (is (= 25 (:total-matches r-large)))))

      (testing "error in one sub-query does not fail sibling sub-queries"
        (let [res (file-search/search! {:path dir
                                        :queries [{:query "[unclosed" :regex true}
                                                  "needle"]})]
          (is (= :ok (:status res)))
          (is (= 2 (:count res)))
          (is (= :error (:status (first (:results res)))))
          (is (string? (:error/message (first (:results res)))))
          (is (= 0 (:count (first (:results res)))))
          (is (= :ok (:status (second (:results res)))))
          (is (= 25 (:count (second (:results res)))))
          (is (= 25 (:total-matches res))))))))

(deftest single-query-unchanged-test
  (with-tmp-dir
    (fn [dir]
      (seed-fixture! dir)
      (let [res (file-search/search! {:path dir :query "qux"})]
        (is (= :ok (:status res)))
        (is (nil? (:batch? res)))
        (is (nil? (:clamped-max-results? res)))
        (is (= "qux" (:query res)))
        (is (= 1 (count (:matches res))))))))

(deftest single-query-max-results-clamping-test
  (with-tmp-dir
    (fn [dir]
      (spit (str (fs/path dir "bulk.txt"))
            (str/join "\n" (map #(str "needle line " %) (range 1 70))))
      (testing "max_results > 50 clamps cleanly to 50 with :clamped-max-results? true"
        (let [res (file-search/search! {:path dir :query "needle" :max_results 100})]
          (is (= :ok (:status res)))
          (is (true? (:clamped-max-results? res)))
          (is (= 50 (count (:matches res))))
          (is (true? (:truncated? res)))
          (is (= 50 (:next-offset res)))))

      (testing "max_results <= 50 does not set :clamped-max-results?"
        (let [res (file-search/search! {:path dir :query "needle" :max_results 50})]
          (is (= :ok (:status res)))
          (is (nil? (:clamped-max-results? res)))
          (is (= 50 (count (:matches res))))))

      (testing "non-positive and non-integer max_results still return :error"
        (doseq [bad [0 -1 "bad" 1.5]]
          (is (= :error (:status (file-search/search! {:path dir :query "needle" :max_results bad})))
              (pr-str bad))))

      (testing "context_lines > 10 clamps to 10 and < 0 clamps to 0"
        (let [hi (file-search/search! {:path dir :query "needle line 30" :context_lines 25})
              lo (file-search/search! {:path dir :query "needle line 30" :context_lines -3})]
          (is (= :ok (:status hi)))
          (is (= 10 (:context-lines hi)))
          (is (= 10 (count (:context/before (first (:matches hi))))))
          (is (= :ok (:status lo)))
          (is (nil? (:context-lines lo)))
          (is (not (contains? (first (:matches lo)) :context/before))))))))
