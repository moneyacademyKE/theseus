(ns codegraph-benchmark
  (:require [bb-agent.code-graph :as cg] [bb-agent.graph-store :as store]
            [babashka.fs :as fs] [babashka.process :as proc] [clojure.string :as s]))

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
  (let [t (System/nanoTime) x (f)] [x (quot (- (System/nanoTime) t) 1000)]))

(defn touched [defs patch]
  ;; Ignore zero-length destination spans: deletion anchors aren't edits.
  (let [ranges (#'cg/hunks (s/replace patch #"(?m)^@@ -[0-9,]+ \+[0-9]+,0 @@.*$" ""))]
    (into (sorted-set) (for [[id {:keys [file row end]}] defs
                             [lo hi] (ranges file)
                             :when (and (<= row hi) (<= lo (or end row)))] id))))

(defn change [root tar pre rev before]
  ;; Separate root avoids timestamp collisions. Only pre-change tests are visible.
  (fs/with-temp-dir [tmp {}]
    (let [dest (fs/real-path tmp)
          _ (fs/copy-tree (fs/path root "test") (fs/path dest "test"))
          _ (proc/shell "git" "archive" "-o" tar rev "src")
          _ (proc/shell "tar" "-xf" tar "-C" (str dest))
          patch (fn [a b] (:out (proc/shell {:out :string} "git" "diff" "--no-color" "--no-renames"
                                            "--dst-prefix=b/" "-U0" a b "--" "src")))
          after (#'cg/index dest)
          old (touched (:defs before) (patch rev pre))
          new (touched (:defs after) (patch pre rev))
          ids (into old new)
          paths (into #{} (concat (map #(get-in before [:defs % :file]) old)
                                  (map #(get-in after [:defs % :file]) new)))]
      {:class (cond (empty? ids) :none (> (count paths) 1) :multi-file
                    (= 1 (count ids)) :single :else :multi-var)
       :vars (count ids) :after after :old old :new new})))

(defn diagnose [before files truth k]
  (let [ranks (zipmap files (iterate inc 1))]
    (into (sorted-map)
          (for [f truth :let [r (ranks f)] :when (or (nil? r) (> r k))]
            [f (or r (if (contains? (:tests before) f) :no-candidate :not-indexed))]))))

(def budgets [1 3 5])
;; First twelve non-merge revisions modifying src and an existing *_test.clj
;; walking back from 26e233ef, excluding the original panels. No manual seeds.
(def independent ["5af54ae" "19fb2d0" "31bb058" "ca3d5a6" "c90f39e" "95d42a2"
                  "e4e77e6" "a2471d1" "f37e1da" "7462f4c" "1f1268f" "72973dd"])

(defn combined [rank before after old new]
  (->> (concat (rank before old) (rank after new))
       (sort-by (juxt (comp - :score) :file)) (map :file) distinct vec))

(defn relevance [truth files k]
  (let [xs (take k files) hits (count (filter truth xs))]
    {:hits hits :outside-oracle (- (count xs) hits) :actual (count truth)
     :abstentions (if (seq xs) 0 1)}))

(defn predict [rankers history before {:keys [after old new]} seed]
  (let [a (assoc before :cochanges history) b (assoc after :cochanges history)]
    (vec (for [[method rank] rankers
               input (if seed [:seed :diff] [:diff])
               :let [[files us] (timed #(if (= input :diff)
                                          (combined rank a b old new)
                                          (mapv :file (rank a [seed]))))]]
           {:method method :input input :files files :rank-us us}))))

(defn outcome [before truth {:keys [files] :as prediction} k]
  (let [picks (vec (take k files))]
    (merge (dissoc prediction :files) (relevance truth files k)
           {:budget k :suggestions (count picks) :chars (count (pr-str picks))
            :ceiling (min k (count truth)) :predictions picks :observed truth
            :misses (diagnose before files truth k)})))

(defn git [& args] (s/trim (:out (apply proc/shell {:out :string} "git" args))))

(defn replay [root history-fn rankers panel [rev seed]]
  (fs/with-temp-dir [tmp {}]
    (binding [store/*directory* (fs/path tmp "cache")]
      (let [pre (git "rev-parse" (str rev "^")) dir (fs/real-path tmp)
            tar (str dir "/src.tar")
            _ (git "archive" "-o" tar pre "src" "test")
            _ (proc/shell "tar" "-xf" tar "-C" (str dir))
            [history history-us] (timed #(history-fn root pre))
            [before build-us] (timed #(cg/index dir))
            id (when seed (str "bb-agent." seed))
            [delta change-us] (timed #(change dir tar pre rev before))
            predictions (predict rankers history before delta id)
            ;; Read labels only after all rankings have been realized.
            truth (into (sorted-set) (remove s/blank?)
                        (s/split-lines (git "diff" "--no-renames" "--diff-filter=M"
                                            "--name-only" pre rev "--" "test")))]
        (when (or (empty? truth) (and id (not (get-in before [:defs id]))))
          (throw (ex-info "Invalid replay" {:rev rev :seed id})))
        (prn {:type :cost :rev rev :history-us history-us :build-us build-us :change-us change-us})
        (vec (for [p predictions k budgets]
               (let [row (merge {:type :outcome :panel panel :rev rev :pre pre :seed id}
                                (select-keys delta [:class :vars]) (outcome before truth p k))]
                 (prn row) row)))))))

(defn summary [rows]
  (let [fields [:hits :actual :suggestions :chars :outside-oracle :abstentions :ceiling :rank-us]
        {:keys [hits actual suggestions] :as totals} (apply merge-with + (map #(select-keys % fields) rows))]
    (assoc totals :cases (count rows) :misses (- actual hits)
           :recall (/ (double hits) actual)
           :precision (when (pos? suggestions) (/ (double hits) suggestions)))))

(defn run []
  (let [root (fs/real-path (git "rev-parse" "--show-toplevel"))
        history (requiring-resolve 'bb-agent.graph-history/cochanges)
        rankers {:legacy (ns-resolve 'bb-agent.code-graph 'structural-rank) :hybrid #'cg/rank-tests}]
    (when-not (:legacy rankers) (throw (ex-info "Missing structural-rank" {})))
    (doseq [[panel cases] [[:fixed fixed] [:holdout holdout] [:independent (zipmap independent (repeat nil))]]]
      (let [rows (mapcat (partial replay root history rankers panel) (sort cases))]
        (doseq [[key rs] (sort-by key (group-by (juxt :method :input :budget) rows))]
          (prn :summary panel key (summary rs))
          (when (and (= panel :fixed) (= key [:hybrid :seed 3]) (< (:hits (summary rs)) 6))
            (throw (ex-info "Top-three recall regressed" {}))))))))

(when (= *file* (System/getProperty "babashka.file")) (run))
