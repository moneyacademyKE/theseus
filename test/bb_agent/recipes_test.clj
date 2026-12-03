(ns bb-agent.recipes-test
  "Red/green TDD tests for v1.26.0 Typed Automation Recipes DSL."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.recipes :as recipes]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-recipes-test-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest validates-typed-params-and-shell-escapes-interpolation
  (let [recipe {:id "greet-release"
                :title "Greet Release"
                :params {:tag {:type :string :required? true}
                         :count {:type :int :default 2}
                         :env {:type :enum :choices #{"staging" "prod"} :default "staging"}}
                :steps [{:id "s1" :kind :shell :command "echo {{tag}} {{count}} {{env}}"}]}]
    (testing "missing required param fails validation cleanly"
      (let [bad (recipes/plan-recipe recipe {})]
        (is (false? (:ok? bad)))
        (is (seq (:errors bad)))))
    (testing "evil shell payload is single-quote escaped in :shell steps"
      (let [planned (recipes/plan-recipe recipe {:tag "v1'; echo pwned; echo 'x" :env "prod"})
            cmd (get-in planned [:steps 0 :command])]
        (is (true? (:ok? planned)))
        (is (str/includes? cmd "'v1'\"'\"'; echo pwned; echo '\"'\"'x'"))
        (is (str/includes? cmd " 2 'prod'"))))))

(deftest detects-nested-recipe-cycles-and-executes-with-checkpoints
  (let [home (tmp-dir "runs")
        r-a {:id "loop-a" :steps [{:id "call-b" :kind :recipe :recipe "loop-b"}]}
        r-b {:id "loop-b" :steps [{:id "call-a" :kind :recipe :recipe "loop-a"}]}]
    (with-redefs [config/home (constantly home)]
      (testing "cycle guard rejects recursive recipe composition"
        (let [res (recipes/run-recipe! r-a {} {:registry {"loop-a" r-a "loop-b" r-b}})]
          (is (false? (:ok? res)))
          (is (= :recipe-cycle (:error res)))))
      (testing "executes :check, :note, :when, :retry and saves run checkpoint"
        (let [attempts (atom 0)
              wf {:id "verify-flow"
                  :params {:skip? {:type :bool :default false}}
                  :steps [{:id "always-note" :kind :note :text "Starting run"}
                          {:id "skipped-step" :kind :check :when "{{skip?}}" :fn (fn [_] false)}
                          {:id "flaky-check" :kind :check :retry 1
                           :fn (fn [_] (= 2 (swap! attempts inc)))}]}
              res (recipes/run-recipe! wf {:skip? false} {:save? true})]
          (is (true? (:ok? res)))
          (is (= :skipped (get-in res [:receipts 1 :status])))
          (is (= :passed (get-in res [:receipts 2 :status])))
          (is (fs/regular-file? (:run-path res))))))))

(deftest builtin-recipes-and-workspace-discovery
  (let [ws (tmp-dir "disc")
        home (tmp-dir "home")]
    (fs/create-dirs (fs/path ws ".theseus" "recipes"))
    (spit (str (fs/path ws ".theseus" "recipes" "custom.edn"))
          (pr-str {:id "custom-smoke" :title "Custom Smoke" :steps [{:id "n1" :kind :note :text "ok"}]}))
    (let [all (recipes/discover-recipes ws home)
          ids (set (map :id all))]
      (is (contains? ids "release-preflight"))
      (is (contains? ids "custom-smoke"))
      (is (str/includes? (recipes/format-recipes-report ws home) "custom-smoke")))))
