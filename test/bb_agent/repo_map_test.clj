(ns bb-agent.repo-map-test
  "Red/green TDD suite for v1.11.0 Structural Repo Map & Context Intelligence (30 features)."
  (:require [babashka.fs :as fs]
            [bb-agent.repo-map :as repo-map]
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
