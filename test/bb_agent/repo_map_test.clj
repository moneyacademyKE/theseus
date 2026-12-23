(ns bb-agent.repo-map-test
  "Red/green TDD suite for v1.11.0 Structural Repo Map & Context Intelligence (30 features)."
  (:require [babashka.fs :as fs]
            [bb-agent.repo-map :as repo-map] [bb-agent.code-graph :as graph] [bb-agent.graph-store]
            [bb-agent.tool.common :as tc]
            [bb-agent.tools :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- temp-repo []
  (let [d (str (fs/temp-dir) "/theseus-repomap-" (random-uuid))]
    (fs/create-dirs (str d "/src/app"))
    (fs/create-dirs (str d "/test/app"))
    (fs/create-dirs (str d "/web/js"))
    (spit (str d "/src/app/core.clj")
          "(ns app.core (:require [app.util :as u]))\n(defn start! [cfg] (u/helper cfg))\n(defn- internal [] :ok)\n")
    (spit (str d "/src/app/util.clj")
          "(ns app.util)\n(defn helper [x] x)\n(defrecord Box [v])\n")
    (spit (str d "/test/app/core_test.clj")
          "(ns app.core-test (:require [app.core :as core]))\n(deftest smoke-test (is (some? core/start!)))\n")
    (spit (str d "/web/js/app.js")
          "import { helper } from './util.js';\nexport function bootDeck() { return helper(); }\nexport const VERSION = 1;\n")
    (spit (str d "/README.md") "# Demo Repo\n## Architecture\n")
    d))

(deftest multi-language-symbol-and-dependency-extraction
  (let [dir (temp-repo)
        clj-syms (repo-map/extract-symbols "src/app/core.clj" (slurp (str dir "/src/app/core.clj")))
        js-syms (repo-map/extract-symbols "web/js/app.js" (slurp (str dir "/web/js/app.js")))
        rs-syms (repo-map/extract-symbols "src/lib.rs" "pub fn run_step() {}\npub struct Engine {}\n")
        py-syms (repo-map/extract-symbols "main.py" "class Runner:\n    pass\ndef execute():\n    return 1\n")
        md-syms (repo-map/extract-symbols "README.md" "# Demo Repo\n## Architecture\n")
        reqs (repo-map/extract-deps "src/app/core.clj" (slurp (str dir "/src/app/core.clj")))
        js-deps (repo-map/extract-deps "web/js/app.js" (slurp (str dir "/web/js/app.js")))]
    (is (= #{"start!" "internal"} (set (map :name clj-syms))))
    (is (= #{"bootDeck" "VERSION"} (set (map :name js-syms))))
    (is (= #{"run_step" "Engine"} (set (map :name rs-syms))))
    (is (= #{"Runner" "execute"} (set (map :name py-syms))))
    (is (= #{"Demo Repo" "Architecture"} (set (map :name md-syms))))
    (is (contains? (set reqs) "app.util"))
    (is (contains? (set js-deps) "util.js"))))

(deftest pagerank-indexing-related-tests-and-budget-render
  (let [dir (temp-repo)
        index (repo-map/build-index dir {:use-cache? false})]
    (is (= 5 (get-in index [:stats :files])))
    (testing "util.clj has higher PageRank / in-degree because core.clj requires it"
      (let [ranked (repo-map/rank-files index {:query "helper"})]
        (is (= "src/app/util.clj" (:path (first ranked))))))
    (testing "find-related-tests pairs src/app/core.clj with test/app/core_test.clj"
      (is (contains? (set (repo-map/find-related-tests index "src/app/core.clj"))
                     "test/app/core_test.clj")))
    (testing "budget-constrained render fits inside :budget-chars cleanly"
      (let [rendered (repo-map/render-repo-map index {:budget-chars 260 :query "start"})]
        (is (<= (count rendered) 320))
        (is (str/includes? rendered "src/app/core.clj"))))))

(deftest context-pruning-and-tool-surface-wiring
  (let [msgs [{:role :user :content "read a"}
              {:role :tool :tool/call {:name "read_file" :args {:path "a.clj"}} :content "old a content 12345"}
              {:role :tool :tool/call {:name "read_file" :args {:path "b.clj"}} :content (apply str (repeat 400 "x"))}
              {:role :tool :tool/call {:name "read_file" :args {:path "a.clj"}} :content "new a content 67890"}
              {:role :user :content "recent"}]
        deduped (repo-map/dedupe-file-reads msgs)
        pruned (repo-map/prune-stale-tool-outputs deduped {:keep-recent 2 :max-stale-chars 40})]
    (is (str/includes? (:content (nth deduped 1)) "superseded"))
    (is (<= (count (:content (nth pruned 2))) 100)))
  (testing "repo_map tool is registered and safe-auto"
    (is (some #(= "repo_map" (get-in % [:function :name])) tools/definitions))
    (is (contains? tc/safe-auto-tools "repo_map"))))

(deftest native-code-graph-navigation
  (fs/with-temp-dir [root {}]
    (let [src (str root "/src/a.clj") test-file (str root "/test/a_test.clj")
          run (fn [op id & [opts]]
                ((get (repo-map/handlers-map) "repo_map")
                 (merge {:path (str root) :graph_op op :query id} opts)))
          ids (fn [& args] (mapv #(first (str/split % #" "))
                                (remove str/blank? (str/split-lines (:output (apply run args))))))]
      (fs/create-dirs (fs/parent src))
      (fs/create-dirs (fs/parent test-file))
      (spit src "(ns a)\n(defn leaf [] 1)\n(def saved leaf)\n(defn mid [] (leaf))\n(defn cycle [] (cycle) (mid))")
      (spit test-file "(ns a-test (:require [a :as x]))\n(defn check [] (x/mid))")
      (is (str/includes? (:output (run "lookup" "a/leaf")) "src/a.clj:2"))
      (is (= ["a/mid"] (ids "callers" "a/leaf")))
      (is (= ["a/leaf"] (ids "callees" "a/mid")))
      (is (= #{"a/saved" "a/mid" "a/cycle" "a-test/check"} (set (ids "impact" "a/leaf"))))
      (is (= ["a-test/check"] (ids "tests" "a/leaf")))
      (is (= ["a-test/check" "a/mid" "a/leaf"] (ids "path" "a-test/check" {:target "a/leaf"})))
      (is (empty? (ids "path" "a/leaf" {:target "a/mid"})))
      (is (str/includes? (:output (run "context" "a/leaf")) "(defn mid"))
      (let [r (run "context" "a/leaf" {:budget_chars 12})]
        (is (:truncated? r)) (is (= 12 (count (:output r)))))
      (is (every? #(str/includes? (:output (run "tests" "a/leaf")) %) [":paired" ":namespace" ":indirect"]))
      (spit test-file "(ns a-test (:require [a]))")
      (is (str/includes? (:output (run "tests" "a/leaf")) ":paired"))
      (fs/delete test-file)
      (is (empty? (ids "tests" "a/leaf")))
      (spit src "(ns a) (def other 2)")
      (is (= :error (:status (run "lookup" "a/leaf"))))
      (is (= ["a/other"] (ids "lookup" "a/other"))))))

(deftest restart-cache
  (fs/with-temp-dir [tmp {}]
    (binding [bb-agent.graph-store/*directory* (fs/path tmp "cache")]
      (let [root (fs/real-path tmp) p (fs/path root "src/a.clj")
            disk (bb-agent.graph-store/location root)
            clear! #(reset! @#'graph/cache nil)
            lookup #(graph/query root {:graph_op "lookup" :query "a/x"})]
        (fs/create-dirs (fs/parent p))
        (spit (str p) "(ns a) (def x 1)")
        (is (= :ok (:status (lookup))))
        (is (fs/exists? disk))
        (is (nil? (bb-agent.graph-store/load-index root "other")))
        (clear!)
        (with-redefs [graph/analyze (fn [_] (throw (ex-info "unexpected rebuild" {})))]
          (is (= :ok (:status (lookup)))))
        (spit (str disk) "broken") (clear!)
        (is (= :ok (:status (lookup))))
        (is (some? (bb-agent.graph-store/load-index root graph/analysis-config)))
        (spit (str p) "(ns a) (def other 2)") (clear!)
        (is (= :error (:status (lookup))))))))

(deftest automatic-advice-is-scoped-and-optional
  (fs/with-temp-dir [root {}]
    (let [src (fs/path root "src/bb_agent/code_graph.clj")
          r {:status :ok :path (str src) :start-line 2 :end-line 2}
          diff {:status :ok :cwd (str root) :stdout "+++ b/src/bb_agent/code_graph.clj\n@@ -3 +3 @@"}
          read! #(graph/advise "read_file" % 5000)]
      (fs/create-dirs (fs/path root ".git"))
      (fs/create-dirs (fs/parent src))
      (fs/create-dirs (fs/path root "test"))
      (spit (str src) "(ns a)\n(defn leaf [] 1)\n(defn parent [] (leaf))")
      (spit (fs/file root "test/check.clj") "(ns check (:require [a :as x])) (defn test-it [] (x/parent))")
      (let [a (:code-graph (read! r)) b (:code-graph (graph/advise "git_diff" diff 5000))]
        (is (= ["a/leaf"] (:vars a) (:callees b)))
        (is (= ["a/parent"] (:callers a) (:vars b)))
        (is (= ["test/check.clj"] (:tests a)))
        (is (= r (dissoc (read! r) :code-graph)))
        (is (= r (graph/advise "other" r 10)))
        (is (nil? (:code-graph (read! (assoc r :status :error)))))
        (spit (str src) "(ns broken")
        (is (= :unavailable (:code-graph (read! r))))))))
