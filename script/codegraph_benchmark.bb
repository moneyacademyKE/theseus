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
            {:keys [file row]} (get-in @@#'g/cache [:graph :defs id])
            advice (when row (#'g/hints root {file [[row row]]}))
            files (mapv second (re-seq #" (test/[^:]+):" (:output warm "")))
            score (fn [n] (let [xs (take n files)] [(count (filter truth xs)) (count xs) (count truth)]))]
        (when-not (and (= :ok (:status cold)) (= cold restored warm) (seq truth) row
                       (= (:tests advice) (take 3 files)))
          (throw (ex-info "invalid replay" {:rev rev :cold (:error cold) :restored (:error restored)})))
        (prn rev (score 3) (score 5) [build disk latency] (count (pr-str advice)) (take 5 files) (:test-evidence advice) :missed (remove (set (take 3 files)) truth))
        [(score 3) (score 5)]))))

(defn report [label cases]
  (let [rows (mapv replay cases)
        totals (mapv (fn [i] (apply mapv + (map #(nth % i) rows))) [0 1])]
    (prn label :hits-suggestions-actual totals)
    totals))
(let [base (report :fixed fixed)]
  (report :holdout holdout)
  (when (< (ffirst base) 6) (throw (ex-info "Top-three recall regressed" {:scores base}))))
