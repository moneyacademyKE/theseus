(ns bb-agent.blood-brain-wiring-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-brain-search :as blood-brain-search]
            [bb-agent.brain :as brain]
            [bb-agent.test-support :refer [live]]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-brain [f]
  (let [d (str (fs/create-temp-dir {:prefix "theseus-blood-brain-wiring-"}))
        kd (fs/path d "knowledge")]
    (try
      (fs/create-dirs kd)
      (f d kd)
      (finally
        (fs/delete-tree d)))))

(deftest recall-lessons-delegates-to-blood-brain-search-when-available
  (with-temp-brain
   (fn [d kd]
     (let [high (str (fs/path kd "high.md"))
           weak (str (fs/path kd "weak.md"))
           calls (atom [])]
       (spit high "Owns: alpha beta gamma. Detailed rules for alpha beta gamma.")
       (spit weak "Owns: alpha. Only alpha is covered here.")
       (with-redefs [blood-brain-search/available? (fn [& _] true)
                     blood-brain-search/search!
                     (fn [dir query opts]
                       (swap! calls conj {:dir dir :query query :opts opts})
                       {:ok? true
                        :engine :blood
                        :data {:files_scanned 2
                               :total_hits 2
                               :hits [{:path high :score 91 :matched_terms 3 :line 1 :snippet "high"}
                                      {:path weak :score 12 :matched_terms 1 :line 1 :snippet "weak"}]}})]
         (let [res (brain/recall-lessons d "alpha beta gamma" {:max-pages 2 :max-chars 4000})]
           (is (= 1 (count @calls)))
           (is (= (str kd) (:dir (first @calls))))
           (is (= "alpha beta gamma" (:query (first @calls))))
           (is (true? (get-in (first @calls) [:opts :no-fallback?])))
           (is (= ["high.md"] (mapv :name (:pages res))))
           (is (= 91 (:score (first (:pages res)))))
           (is (= ["weak.md"] (mapv :name (:review-only res))))
           (is (= :review-only (:match-quality (first (:review-only res)))))
           (is (= 12 (:score (first (:review-only res)))))))))))

(deftest recall-lessons-excludes-quarantined-and-revoked-pages-from-blood-hits
  (with-temp-brain
   (fn [d kd]
     (let [good (str (fs/path kd "good.md"))
           quarantined (str (fs/path kd "quarantined.md"))
           revoked (str (fs/path kd "revoked.md"))]
       (spit good "Owns: caching rules\nValid caching guidance.")
       (spit quarantined "---\nstatus: quarantined\n---\nCaching trap advice.")
       (spit revoked "---\nrevoked-by: adr-0143\n---\nRevoked caching advice.")
       (with-redefs [blood-brain-search/available? (fn [& _] true)
                     blood-brain-search/search!
                     (fn [_ _ _]
                       {:ok? true
                        :engine :blood
                        :data {:files_scanned 3
                               :total_hits 3
                               :hits [{:path quarantined :score 99 :matched_terms 1 :line 4 :snippet "trap"}
                                      {:path revoked :score 88 :matched_terms 1 :line 4 :snippet "revoked"}
                                      {:path good :score 42 :matched_terms 1 :line 2 :snippet "valid"}]}})]
         (let [res (brain/recall-lessons d "caching" {:max-pages 5 :max-chars 4000})]
           (is (= ["good.md"] (mapv :name (:pages res))))
           (is (empty? (:review-only res)))))))))

(deftest recall-lessons-falls-back-to-clojure-when-binary-absent-or-errors
  (with-temp-brain
   (fn [d kd]
     (spit (str (fs/path kd "high.md")) "Owns: alpha beta gamma. Detailed rules.")
     (spit (str (fs/path kd "weak.md")) "Owns: alpha. Single token only.")
     (testing "graceful fallback when blood-brain-search/available? is false"
       (let [search-called? (atom false)]
         (with-redefs [blood-brain-search/available? (fn [& _] false)
                       blood-brain-search/search! (fn [& _]
                                                    (reset! search-called? true)
                                                    (throw (ex-info "should not be called" {})))]
           (let [res (brain/recall-lessons d "alpha beta gamma" {:max-pages 2 :max-chars 4000})]
             (is (false? @search-called?))
             (is (= ["high.md"] (mapv :name (:pages res))))
             (is (= ["weak.md"] (mapv :name (:review-only res))))))))
     (testing "graceful fallback when blood-brain-search/search! returns error receipt"
       (with-redefs [blood-brain-search/available? (fn [& _] true)
                     blood-brain-search/search! (fn [& _]
                                                  {:ok? false :engine :blood :error :timeout :err "timed out"})]
         (let [res (brain/recall-lessons d "alpha beta gamma" {:max-pages 2 :max-chars 4000})]
           (is (= ["high.md"] (mapv :name (:pages res))))
           (is (= ["weak.md"] (mapv :name (:review-only res)))))))
     (testing "graceful fallback when blood-brain-search/search! throws"
       (with-redefs [blood-brain-search/available? (fn [& _] true)
                     blood-brain-search/search! (fn [& _] (throw (RuntimeException. "boom")))]
         (let [res (brain/recall-lessons d "alpha beta gamma" {:max-pages 2 :max-chars 4000})]
           (is (= ["high.md"] (mapv :name (:pages res))))
           (is (= ["weak.md"] (mapv :name (:review-only res))))))))))

(deftest recall-lessons-live-blood-brain-search-on-temp-corpus
  (live (blood-brain-search/available?)
        (with-temp-brain
         (fn [d kd]
           (spit (str (fs/path kd "strong.md"))
                 "Owns: alpha beta gamma\nDetailed rules covering alpha, beta, and gamma together.")
           (spit (str (fs/path kd "weak.md"))
                 "Owns: alpha\nOnly alpha appears in this page.")
           (spit (str (fs/path kd "quarantined.md"))
                 "---\nstatus: quarantined\n---\nalpha beta gamma should never be recalled.")
           (spit (str (fs/path kd "revoked.md"))
                 "---\nrevoked-by: source-audit\n---\nalpha beta gamma revoked page.")
           (spit (str (fs/path kd "notes.txt"))
                 "alpha beta gamma in non-markdown file.")
           (let [res (brain/recall-lessons d "alpha beta gamma" {:max-pages 5 :max-chars 4000})]
             (is (= ["strong.md"] (mapv :name (:pages res))))
             (is (= ["weak.md"] (mapv :name (:review-only res))))
             (is (= :review-only (:match-quality (first (:review-only res)))))
             (is (not-any? #(#{"quarantined.md" "revoked.md" "notes.txt"} (:name %))
                           (concat (:pages res) (:review-only res)))))
           (let [capped (brain/recall-lessons d "alpha beta gamma" {:max-pages 1 :max-chars 64})]
             (is (= 1 (count (:pages capped))))
             (is (<= (:total-chars capped) 64))
             (is (true? (:capped? capped))))))))
