(ns bb-agent.blood-fastpath-wiring-test
  "Regression tests for live hot-path wiring of the 4 Tier-1 native Blood
  kernels into file_search, coordinates, stats, and blood_codemode."
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-codemode :as cm]
            [bb-agent.blood-coords :as blood-coords]
            [bb-agent.blood-file-search :as blood-search]
            [bb-agent.blood-usage-stats :as blood-usage]
            [bb-agent.coordinates :as coords]
            [bb-agent.stats :as stats]
            [bb-agent.tool.file-search :as fsearch]
            [clojure.test :refer [deftest is]]))

(deftest file-search-uses-native-blood-on-large-cold-tree-and-preserves-schema
  (live (blood-search/available?)
    (fsearch/clear-search-text-cache!)
    (let [r (fsearch/search! {:path "src" :query "blood-coords" :max_results 5})]
      (is (= :ok (:status r)))
      (is (= :blood (:engine r)))
      (is (pos? (count (:matches r))))
      (is (<= (count (:matches r)) 5))
      (let [m (first (:matches r))]
        (is (string? (:path m)))
        (is (pos-int? (:line/number m)))
        (is (string? (:line/text m)))
        (is (= "blood-coords" (:match m)))))))

(deftest file-search-falls-through-to-zero-match-hint-when-no-literal-hit
  (let [tmp (fs/create-temp-dir {:prefix "theseus-bfs-zmh-"})]
    (try
      (spit (str (fs/path tmp "sample.clj")) "(def camelCaseThing 1)\n")
      (fsearch/clear-search-text-cache!)
      (let [r (fsearch/search! {:path (str tmp) :query "camelcasething" :engine :blood})]
        (is (= :ok (:status r)))
        (is (empty? (:matches r)))
        (is (string? (:hint r))))
      (finally
        (fs/delete-tree tmp)))))

(deftest coordinates-main-fast-flag-delegates-to-blood-coords
  (live (blood-coords/available?)
    (let [tmp (fs/create-temp-dir {:prefix "theseus-coords-fast-"})
          brain (fs/path tmp "brain")
          repo (fs/path tmp "repo")]
      (try
        (fs/create-dirs brain)
        (fs/create-dirs (fs/path repo "src"))
        (spit (str (fs/path repo "src" "ok.clj")) "(ns ok)\n(def a 1)\n")
        (spit (str (fs/path brain "note.md")) "See src/ok.clj:2 for details.\n")
        (let [out (with-out-str
                    (is (= 0 (coords/-main ["--fast" (str brain) "--index" (str repo)]))))]
          (is (re-find #"blood-coords \[blood\]" out))
          (is (re-find #"1 ok, 0 unsupported" out)))
        (finally
          (fs/delete-tree tmp))))))

(deftest stats-fast-usage-summary-uses-blood-usage-stats
  (let [r (stats/fast-usage-summary)]
    (is (map? (:outbox r)))
    (is (true? (get-in r [:usage :ok?])))
    (live (blood-usage/available?)
      (is (= :blood (get-in r [:usage :engine]))))))

(deftest codemode-exposes-all-four-tier1-blood-helpers
  (let [m (cm/bindings-map)]
    (doseq [sym '[audit-coords! search-files! usage-stats! lex-shell!]]
      (is (contains? m sym))
      (is (fn? (get m sym)))
      (is (re-find (re-pattern (java.util.regex.Pattern/quote (name sym)))
                   cm/helpers-doc)))))
