(require '[bb-agent.code-graph :as g] '[bb-agent.graph-store :as store]
         '[babashka.fs :as fs] '[babashka.process :as proc] '[clojure.string :as s])

(def fixed {"e4c2989" "telegram-social-video/publisher-video?"
            "79d9573" "telegram-intake/handle-chat-command"
            "6580d5a" "taste/opposite-primary-conflict?"
            "42fe56e" "repl-flowbook/render-markdown"
            "b0a2850" "telegram-flow/humanize-duration"
            "589fc1f" "tool.path/subtree-may-contain-secrets?"
            "0badbde" "shell-lexer/dangerous-perms?"
            "e0355e9" "beads/format-board"})
(def holdout {"d44f339" "core/run-turn!" "994580e" "core/run-turn!"
              "8497dab" "tool.file-search/search!" "ee7b2ef" "a2a-client/parse-body"})

(defn timed [f]
  (let [t (System/nanoTime) x (f)] [x (quot (- (System/nanoTime) t) 1000000)]))

(defn touched [defs patch]
  ;; Ignore zero-length destination spans: deletion anchors aren't edits.
  (let [ranges (#'g/hunks (s/replace patch #"(?m)^@@ -[0-9,]+ \+[0-9]+,0 @@.*$" ""))]
    (into (sorted-set) (for [[id {:keys [file row end]}] defs
                             [lo hi] (ranges file)
                             :when (and (<= row hi) (<= lo (or end row)))] id))))

(defn combined [before after old new]
  (->> (concat (#'g/rank-tests before old) (#'g/rank-tests after new))
       (sort-by (juxt (comp - :score) :file))
       (map :file) distinct vec))

(defn change [root tar pre rev before]
  ;; Separate root avoids timestamp collisions. Only pre-change tests are visible.
  (fs/with-temp-dir [tmp {}]
    (let [dest (fs/real-path tmp)
          _ (fs/copy-tree (fs/path root "test") (fs/path dest "test"))
          _ (proc/shell "git" "archive" "-o" tar rev "src")
          _ (proc/shell "tar" "-xf" tar "-C" (str dest))
          patch (fn [a b] (:out (proc/shell {:out :string} "git" "diff" "--no-color" "--no-renames"
                                            "--dst-prefix=b/" "-U0" a b "--" "src")))
          after (#'g/index dest)
          old (touched (:defs before) (patch rev pre))
          new (touched (:defs after) (patch pre rev))
          ids (into old new)
          paths (into #{} (concat (map #(get-in before [:defs % :file]) old)
                                  (map #(get-in after [:defs % :file]) new)))]
      {:class (cond (empty? ids) :none (> (count paths) 1) :multi-file
                    (= 1 (count ids)) :single :else :multi-var)
       :vars (count ids) :files (combined before after old new)})))

(defn diagnose [before files truth]
  (let [ranks (zipmap files (iterate inc 1))]
    (into (sorted-map)
          (for [f truth :let [r (ranks f)] :when (or (nil? r) (> r 3))]
            [f (or r (if (contains? (:tests before) f) :no-candidate :not-indexed))]))))

(defn relevance [truth files k]
  (let [xs (take k files) hits (count (filter truth xs))]
    {:hits hits :outside-oracle (- (count xs) hits) :actual (count truth)
     :abstentions (if (seq xs) 0 1)}))

(defn replay [[rev seed]]
  (fs/with-temp-dir [tmp {}]
    (binding [store/*directory* (fs/path tmp "cache")]
      (let [pre (str rev "^") root (fs/real-path tmp) tar (str root "/src.tar")
            _ (proc/shell "git" "archive" "-o" tar pre "src" "test")
            _ (proc/shell "tar" "-xf" tar "-C" (str root))
            truth (set (remove s/blank? (s/split-lines (:out (proc/shell {:out :string} "git" "diff" "--diff-filter=M" "--name-only" pre rev "--" "test")))))
            id (str "bb-agent." seed)
            query #(g/query root {:graph_op "tests" :query id})
            [cold build] (timed query)
            _ (reset! @#'g/cache nil)
            [restored disk] (with-redefs [g/analyze (fn [_] (throw (ex-info "cache miss" {})))] (timed query))
            [warm latency] (timed query)
            before (g/index root)
            {:keys [file row]} (get-in before [:defs id])
            advice (when row (#'g/hints root {file [[row row]]}))
            files (mapv second (re-seq #" (test/[^:]+):" (:output warm "")))
            score (fn [n] (let [xs (take n files)] [(count (filter truth xs)) (count xs) (count truth)]))]
        (when-not (and (= :ok (:status cold)) (= cold restored warm) (seq truth) row
                       (= (:tests advice) (take 3 files)))
          (throw (ex-info "invalid replay" {:rev rev :cold (:error cold) :restored (:error restored)})))
        (prn rev (score 3) (score 5) [build disk latency] (count (pr-str advice)) (take 5 files) (:test-evidence advice) :missed (remove (set (take 3 files)) truth))
        (let [{ranked :files :keys [class vars]} (change root tar pre rev before)
              hits #(count (filter truth (take % ranked)))
              counts [(first (score 3)) (hits 3) (hits 5) (min 3 (count truth)) (count truth)]]
          (prn :diff rev class vars counts (diagnose before ranked truth))
          {:seed files :diff ranked :truth truth :class class :counts counts :scores [(score 3) (score 5)]})))))

(defn report [label cases]
  (let [rows (mapv replay cases)
        totals (mapv (fn [i] (apply mapv + (map #(nth (:scores %) i) rows))) [0 1])]
    (doseq [[k rs] (assoc (group-by :class rows) :all rows)]
      (prn label k (count rs) :seed3-diff3-diff5-ceiling3-actual (apply mapv + (map :counts rs))))
    (doseq [method [:seed :diff] k [1 3 5]]
      (prn label method k (apply merge-with + (map #(relevance (:truth %) (method %) k) rows))))
    (prn label :hits-suggestions-actual totals)
    totals))
(require '[clojure.test :as t])
(t/deftest change-evidence
  (let [defs {"a/x" {:file "src/a.clj" :row 2 :end 5}}
        patch "+++ b/src/a.clj\n@@ -3 +2,0 @@"
        graph {:defs defs :tests {"test/a_test.clj" #{}}}]
    (t/is (empty? (touched defs patch)))
    (t/is (= #{"a/x"} (touched defs (str patch "\n@@ -2,0 +4 @@"))))
    (t/is (= ["test/a_test.clj"] (combined graph {} ["a/x"] [])))
    (t/is (= ["test/a_test.clj"] (combined graph graph ["a/x"] ["a/x"])))
    (t/is (= {"d" 4 "e" :no-candidate "f" :not-indexed}
             (diagnose {:tests {"e" #{}}} ["a" "b" "c" "d"] #{"a" "d" "e" "f"})))))

(t/deftest bd463b-cutoff-accounting
  (let [score #(relevance #{:b :e} %1 %2)]
    (t/is (= [0 1 2] (mapv #(-> (score [:a :b :c :d :e] %) :hits) [1 3 5])))
    (t/is (= {:hits 0 :outside-oracle 1 :actual 2 :abstentions 0} (score [:a] 3)))
    (t/is (= {:hits 0 :outside-oracle 0 :actual 2 :abstentions 1} (score [] 3)))))

(when-not (t/successful? (t/run-tests *ns*)) (throw (ex-info "Invalid change evidence" {})))
(let [base (report :fixed fixed)]
  (report :holdout holdout)
  (when (< (ffirst base) 6) (throw (ex-info "Top-three recall regressed" {:scores base}))))
