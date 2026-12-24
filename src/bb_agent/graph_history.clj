(ns bb-agent.graph-history
  (:require [babashka.process :as p] [clojure.string :as str]))

(defn pairs [text]
  (frequencies
   (for [block (str/split text #"(?m)^@")
         :let [paths (set (str/split-lines block))]
         :when (<= (count paths) 32)
         src paths :when (re-find #"(?:^|/)src/" src)
         test paths :when (re-find #"(?:^|/)test/" test)] [src test])))

(defonce ^:private recent (atom nil))

(defn cochanges [root rev]
  (let [git (fn [& args] (str/trim (:out (apply p/shell {:dir (str root) :out :string :err :string} "git" args))))
        sha (git "rev-parse" "--verify" (str rev "^{commit}"))
        k [(str root) sha] [prev result] @recent]
    (if (= k prev) result
      (let [counts (pairs (git "log" "-250" "--no-merges" "--no-renames" "--format=format:@" "--name-only" sha "--" "src" "test" "modules"))]
        (reset! recent [k counts]) counts))))

(defn available [root rev]
  (try (cochanges root rev) (catch Exception _ {})))
