(ns bb-agent.brain-test
  (:require [babashka.fs :as fs]
            [bb-agent.brain :as brain]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- tmp-brain
  "Temp brain dir with an empty knowledge/ subdir."
  []
  (let [d (str (fs/create-temp-dir))]
    (fs/create-dirs (fs/path d "knowledge"))
    d))

(deftest knowledge-index-uses-owns-line
  (let [d (tmp-brain)
        k (fs/path d "knowledge" "30-jobs.md")]
    (spit (str k) "# 30-jobs\n> **Owns:** durable job queue facts.\n\nbody")
    (is (= ["30-jobs.md — > **Owns:** durable job queue facts."]
           (brain/knowledge-index d)))))

(deftest knowledge-index-falls-back-to-first-line
  (let [d (tmp-brain)]
    (spit (str (fs/path d "knowledge" "40-notes.md")) "\nFirst line scope\n")
    (is (= ["40-notes.md — First line scope"]
           (brain/knowledge-index d)))))

(deftest knowledge-index-empty-when-missing
  (let [d (str (fs/create-temp-dir))]
    (is (= [] (brain/knowledge-index d)))
    (is (= [] (brain/knowledge-index (fs/path d "nowhere"))))))

(deftest identity-files-never-indexed
  (let [d (tmp-brain)]
    (spit (str (fs/path d "00-soul.md")) "soul")
    (is (= [] (brain/knowledge-index d)))))

(deftest context-includes-both-layers
  (let [d (tmp-brain)]
    (spit (str (fs/path d "00-soul.md")) "soul-text")
    (spit (str (fs/path d "knowledge" "30-jobs.md")) "Owns: jobs")
    (let [ctx (brain/load-brain-context d)]
      (is (str/includes? ctx "## 00-soul.md"))
      (is (str/includes? ctx "soul-text"))
      (is (str/includes? ctx "index only"))
      (is (str/includes? ctx "30-jobs.md")))))

(deftest context-without-knowledge-is-plain-load
  (let [d (tmp-brain)]
    (spit (str (fs/path d "00-soul.md")) "soul-text")
    (is (= (brain/load-brain d)
           (brain/load-brain-context d)))))

(deftest append-only-ledgers-indexed-not-injected
  (let [d (tmp-brain)]
    (spit (str (fs/path d "00-soul.md")) "soul-identity")
    (spit (str (fs/path d "improvements.md")) (apply str "IMP-BODY\n" (repeat 5000 "abcdefghi\n")))
    (spit (str (fs/path d "wins.md")) (apply str "WIN-BODY\n" (repeat 2000 "123456789\n")))
    (spit (str (fs/path d "knowledge" "30-jobs.md")) "Owns: jobs")
    (let [body (brain/load-brain d)
          ctx (brain/load-brain-context d)
          ledgers (brain/ledger-index d)]
      (is (str/includes? body "soul-identity"))
      (is (not (str/includes? body "IMP-BODY")))
      (is (not (str/includes? body "WIN-BODY")))
      (is (= 2 (count ledgers)))
      (is (str/includes? (first ledgers) "improvements.md"))
      (is (str/includes? (second ledgers) "wins.md"))
      (is (str/includes? ctx "soul-identity"))
      (is (str/includes? ctx "## Ledgers"))
      (is (str/includes? ctx "improvements.md"))
      (is (str/includes? ctx "wins.md"))
      (is (str/includes? ctx "30-jobs.md"))
      (is (not (str/includes? ctx "IMP-BODY")))
      (is (not (str/includes? ctx "WIN-BODY")))
      (is (< (count ctx) 2000)))))

(deftest recall-lessons-separates-single-token-matches-as-review-only
  (let [d (tmp-brain)
        kd (fs/path d "knowledge")]
    (spit (str (fs/path kd "high.md")) "Owns: alpha beta gamma. Detailed rules for alpha beta gamma.")
    (spit (str (fs/path kd "weak.md")) "Owns: alpha. Only alpha is covered here.")
    (let [result (brain/recall-lessons d "alpha beta gamma" {:max-pages 2 :max-chars 4000})]
      (is (= ["high.md"] (mapv :name (:pages result))))
      (is (= ["weak.md"] (mapv :name (:review-only result))))
      (is (= :review-only (:match-quality (first (:review-only result)))))
      (is (<= (count (:review-only result)) 2)))))

