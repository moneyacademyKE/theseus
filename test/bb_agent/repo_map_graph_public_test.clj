(ns bb-agent.repo-map-graph-public-test
  (:require [clojure.string]
            [babashka.fs :as fs]
            [bb-agent.repo-map :as repo]
            [bb-agent.tools :as tools]
            [clojure.test :refer [deftest is]]))

(deftest public-graph-reports
  (fs/with-temp-dir [root {}]
    (fs/create-dirs (fs/path root "src"))
    (spit (str root "/src/foo.clj") "(ns foo) (defn x [] 1) (defn y [] (x))")
    (let [run (fn [op opts] ((get (repo/handlers-map) "repo_map")
                             (assoc opts :path (str root) :graph_op op)))
          edges (run "relationships" {:query "foo/x" :budget_chars 12})]
      (is (= 12 (count (:output edges))))
      (is (:truncated? edges))
      (is (some #(= [:calls "foo/y" "foo/x"] ((juxt :kind :from :to) %)) (:relationships edges)))
      (is (= ["foo/y"] (:affected-callers (run "planning" {:targets ["foo/x"]}))))
      (is (= :error (:status (run "planning" {:query "foo/missing"}))))
      (is (map? (:metrics (run "metrics" {}))))
      (is (= :baseline-required (get-in (run "changes" {:mode "release"}) [:coverage :reason])))
      (doseq [op ["architecture" "wiring" "siblings" "observations"]]
        (let [r (run op {:query (if (= op "siblings") "foo/x" "read_file")})]
          (is (= :ok (:status r)) (str op (:error r))))))))

(deftest public-graph-schema
  (let [tool (some #(when (= "repo_map" (:name %)) %) (map :function tools/definitions))
        props (get-in tool [:parameters :properties])
        ops (set (get-in props ["graph_op" :enum]))
        reference (slurp "skills/codegraph/REFERENCE.md")
        workflow (slurp "skills/codegraph/SKILL.md")
        entries (fn [s] (set (map second (re-seq #"(?m)^- `([^`]+)` — .+" s))))]
    (is (= ops (entries reference)))
    (is (= ops (set (map second (re-seq #"`([^`]+)`" workflow)))))
    (is (not= ops (entries (clojure.string/replace-first reference "- `" "- missing `"))))
    (is (every? (set (get-in props ["graph_op" :enum]))
                ["architecture" "wiring" "siblings" "observations" "relationships" "changes" "metrics" "planning"]))
    (is (every? (set (keys props)) ["targets" "mode" "baseline" "candidate"]))
    (is (every? #(.contains % "Code Mode") [reference workflow]))
    (is (every? #(.contains % "two per decision") [reference]))
    (is (.contains workflow "one branch, not a checklist"))))
