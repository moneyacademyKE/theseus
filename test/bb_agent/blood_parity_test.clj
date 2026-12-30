(ns bb-agent.blood-parity-test
  "OpenCrabs parity tests for the Theseus blood_bankai surface.

  Pure stub tests pin the argv and derived-op behaviour; live tests run against
  an isolated throwaway store so the shared ~/bankai mesh is never mutated."
  (:require [bb-agent.blood-bankai :as bk]
            [bb-agent.blood-bankai-ops :as ops]
            [bb-agent.test-support :refer [live]]
            [bb-agent.tool.blood :as blood]
            [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]))

(def ^:private missing-bin "/nonexistent/blood-binary-for-parity-tests")

(defn- temp-dir []
  (str (fs/create-temp-dir {:prefix "bloodbankai-parity-"})))

(defn- stub! [dir body]
  (let [path (str (fs/path dir "bloodbankai"))]
    (spit path body)
    (doto (java.io.File. ^String path) (.setExecutable true true))
    path))

;; --- shared store default ---------------------------------------------------

(deftest default-cwd-prefers-explicit-then-shared-then-cwd
  (is (= "/tmp/custom" (bk/default-cwd {:cwd "/tmp/custom"})))
  (let [home (System/getProperty "user.home")
        shared (str (fs/path home "bankai" ".bankai" "tasks.bdb"))]
    (is (= (if (fs/exists? shared) (str (fs/path home "bankai")) ".")
           (bk/default-cwd {})))))

;; --- pure argv builders -----------------------------------------------------

(deftest lifecycle-argv-builders
  (is (= ["update" "bk-1" "--claim" "opencrabs"]
         (bk/update-args {:id "bk-1" :claim "opencrabs"})))
  (is (= ["update" "bk-1" "completed"] (bk/update-args {:id "bk-1" :status "completed"})))
  (is (= ["update" "bk-1" "--priority" "2" "--label" "a" "--label" "b"
          "--remove-label" "old" "--force"]
         (bk/update-args {:id "bk-1" :priority 2 :labels ["a" "b"]
                          :remove-labels "old" :force true})))
  (is (= ["dep" "add" "bk-1" "bk-2" "--type" "blocks"]
         (bk/dep-add-args {:id "bk-1" :depends-on "bk-2" :type "blocks"})))
  (is (= ["search" "audit" "--limit" "10"] (bk/search-args {:query "audit" :limit 10})))
  (is (= ["stale" "--days" "7"] (bk/stale-args {:days 7})))
  (is (= ["stale"] (bk/stale-args {}))))

;; --- derived ops over a stub binary -----------------------------------------

(deftest filter-receipt-status-assignee-limit-offset-compact
  (let [receipt {:ok? true :exit 0 :err "" :bin "stub" :out ""
                 :data [{:id "a" :title "A" :status "open" :assignee "sam"
                         :priority 1 :kind "task" :created_at 1}
                        {:id "b" :title "B" :status "open" :assignee "moe"
                         :priority 2 :kind "task" :created_at 2}
                        {:id "c" :title "C" :status "completed" :assignee "sam"
                         :priority 3 :kind "task" :created_at 3}]}
        r (ops/filter-receipt receipt {:status "open" :assignee "sam" :compact "true"})]
    (is (= [{:id "a" :title "A" :status "open" :priority 1 :kind "task" :assignee "sam"}]
           (:data r)))
    (is (string? (:out r)))
    (is (= ["b" "c"]
           (mapv :id (:data (ops/filter-receipt receipt {:limit "2" :offset "1"})))))
    (is (= {:ok? false :exit 127 :data nil :error :binary-missing}
           (ops/filter-receipt {:ok? false :exit 127 :data nil :error :binary-missing} {})))))

(deftest label-args-and-bounded-number
  (is (= ["--label" "a" "--label" "b"] (ops/label-args "a, b")))
  (is (= [] (ops/label-args "{{labels}}")))
  (is (= "10" (ops/bounded-number "10" "50" 100)))
  (is (= "50" (ops/bounded-number nil "50" 100)))
  (is (thrown? Exception (ops/bounded-number "1001" "50" 1000))))

(deftest dep-tree-and-prime-query-with-stub
  (let [dir (temp-dir)]
    (try
      (let [stub (stub! dir "#!/bin/sh\ncase \"$1\" in\n list) printf '[{\"id\":\"bk-1\",\"title\":\"Parent\",\"relationships\":[{\"target_id\":\"bk-2\"}]},{\"id\":\"bk-2\",\"title\":\"Child\",\"relationships\":[]}]' ;;\n search) printf '[{\"id\":\"bk-1\",\"score\":0.9}]' ;;\n show) printf '{\"id\":\"bk-1\",\"title\":\"Parent\",\"status\":\"open\",\"priority\":1}' ;;\n *) printf '{\"ok\":true}' ;;\nesac\n")
            opts {:bin stub :cwd dir}]
        (is (= {:id "bk-1" :title "Parent"
                :depends_on [{:id "bk-2" :title "Child" :depends_on []}]}
               (:data (ops/dep-tree "bk-1" opts))))
        (is (= [{:id "bk-1" :title "Parent" :status "open" :priority 1 :score 0.9}]
               (:data (ops/prime-query (assoc opts :query "parent"))))))
      (finally (fs/delete-tree dir)))))

;; --- dispatcher parity with OpenCrabs action names --------------------------

(deftest action-enum-covers-opencrabs-surface
  (doseq [action ["create" "claim" "complete" "update" "add_dep" "add-dep"
                  "retrieve" "ready" "list" "blocked" "stale" "count" "search"
                  "history" "dep-tree" "claim-next" "doctor" "health"
                  "setup-check" "wisp-list" "integration-report" "prime-query"]]
    (is (contains? blood/bankai-actions action) (str action " advertised"))))

(deftest every-new-action-degrades-on-missing-binary
  (let [cases [["claim" {:id "bk-1"}] ["complete" {:id "bk-1"}]
               ["update" {:id "bk-1"}] ["add-dep" {:id "bk-1" :depends-on "bk-2"}]
               ["retrieve" {:id "bk-1"}] ["blocked" {}]
               ["stale" {}] ["count" {}] ["search" {:query "audit"}]
               ["history" {:id "bk-1"}] ["dep-tree" {:id "bk-1"}]
               ["claim-next" {}] ["doctor" {}] ["health" {}]
               ["setup-check" {}] ["wisp-list" {}]
               ["integration-report" {}] ["prime-query" {:query "audit"}]]]
    (doseq [[action extra] cases]
      (let [r (blood/run-blood-bankai-tool (assoc extra :action action :bin missing-bin))]
        (is (= :binary-missing (:error r)) (str action " reports binary-missing"))
        (is (false? (:executed? r)))))))

;; --- live smoke in a throwaway workspace ------------------------------------

(deftest live-parity-lifecycle-in-isolated-store
  (live (bk/available?)
    (let [dir (temp-dir)
          opts {:cwd dir :timeout 15000}
          init (bk/init! opts)
          created (blood/run-blood-bankai-tool
                   (assoc opts :action "create" :title "Parity smoke task"
                          :priority 2 :labels "parity"))
          id (get-in created [:data :id])]
      (try
        (is (true? (:ok? init)) (str "init failed: " (:out init) (:err init)))
        (is (= :ok (:status created)) (str "create failed: " (:error/message created)))
        (is (string? id))
        (testing "list/ready/count/search/prime-query/doctor all answer"
          (doseq [action ["list" "ready" "count" "doctor" "prime-query" "prime"]]
            (let [r (blood/run-blood-bankai-tool
                     (assoc opts :action action :query "parity"))]
              (is (= :ok (:status r)) (str action " failed: " (:error/message r))))))
        (testing "claim -> update -> dep-tree -> complete"
          (is (= :ok (:status (blood/run-blood-bankai-tool
                               (assoc opts :action "claim" :id id)))))
          (is (= :ok (:status (blood/run-blood-bankai-tool
                               (assoc opts :action "update" :id id :priority 1)))))
          (is (= :ok (:status (blood/run-blood-bankai-tool
                               (assoc opts :action "dep-tree" :id id)))))
          (is (= :ok (:status (blood/run-blood-bankai-tool
                               (assoc opts :action "complete" :id id))))))
        (finally (fs/delete-tree dir))))))
