(ns bb-agent.swarm-parallel-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.core :as core]
            [bb-agent.provider :as provider]
            [bb-agent.subagent :as subagent]
            [bb-agent.tools :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(deftest parallel-safe-predicates
  (testing "accepts explicit read_only, worktree, read-only role, and string-keyed args"
    (is (true? (subagent/parallel-safe? {:read_only true :prompt "scan"})))
    (is (true? (subagent/parallel-safe? {"read_only" true "prompt" "scan"})))
    (is (true? (subagent/parallel-safe? {:worktree true :prompt "edit"})))
    (is (true? (subagent/parallel-safe? {"worktree" true "prompt" "edit"})))
    (is (true? (subagent/parallel-safe? {:role "researcher" :prompt "find"})))
    (is (true? (subagent/parallel-safe? {:role "spec-auditor" :prompt "audit"}))))
  (testing "rejects unisolated write-capable subagents"
    (is (false? (subagent/parallel-safe? {:prompt "edit directly"})))
    (is (false? (subagent/parallel-safe? {:read_only false :worktree false :prompt "edit"})))
    (is (false? (subagent/parallel-safe? nil)))))

(deftest lease-spec-prevents-unisolated-writer-collisions
  (testing "two unisolated writers in the same cwd share one exclusive workspace lease"
    (let [a (subagent/lease-spec {:id "sub-1" :parent-cwd "/repo" :child-cwd "/repo"
                                  :read-only? false :use-wt? false})
          b (subagent/lease-spec {:id "sub-2" :parent-cwd "/repo" :child-cwd "/repo"
                                  :read-only? false :use-wt? false})]
      (is (= (:resource a) (:resource b)))
      (is (= "workspace:/repo" (:resource a)))
      (is (= :exclusive (:mode a)))))
  (testing "read-only subagents take shared lease on workspace"
    (let [r (subagent/lease-spec {:id "sub-1" :parent-cwd "/repo" :child-cwd "/repo"
                                  :read-only? true :use-wt? false})]
      (is (= "workspace:/repo" (:resource r)))
      (is (= :shared (:mode r)))))
  (testing "worktree subagents get isolated exclusive leases"
    (let [a (subagent/lease-spec {:id "sub-1" :parent-cwd "/repo" :child-cwd "/tmp/wt1"
                                  :read-only? false :use-wt? true})
          b (subagent/lease-spec {:id "sub-2" :parent-cwd "/repo" :child-cwd "/tmp/wt2"
                                  :read-only? false :use-wt? true})]
      (is (not= (:resource a) (:resource b)))
      (is (= :exclusive (:mode a))))))

(deftest default-concurrency-raised-to-6
  (is (= 6 subagent/default-max-concurrent)))

(deftest capture-worktree-diff-includes-untracked-and-renames
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-wt-diff-test-"}))]
    (try
      (p/sh {:dir dir} "git" "init" "-b" "main")
      (p/sh {:dir dir} "git" "config" "user.email" "test@example.com")
      (p/sh {:dir dir} "git" "config" "user.name" "Test")
      (spit (str (fs/path dir "old.txt")) "hello\n")
      (p/sh {:dir dir} "git" "add" "old.txt")
      (p/sh {:dir dir} "git" "commit" "-m" "init")
      ;; Rename tracked file + create brand new untracked file
      (p/sh {:dir dir} "git" "mv" "old.txt" "new.txt")
      (spit (str (fs/path dir "created.clj")) "(ns created)\n(def x 42)\n")
      (let [res (subagent/capture-worktree-diff dir)]
        (is (some #(= "new.txt" %) (:worktree/changed-files res)))
        (is (some #(= "created.clj" %) (:worktree/changed-files res)))
        (is (str/includes? (str (:worktree/diff res)) "new file"))
        (is (str/includes? (str (:worktree/diff res)) "+(def x 42)")))
      (finally
        (fs/delete-tree dir)))))

(deftest spawn-subagent-schema-exposes-read-only-and-accurate-max-rounds
  (let [schema (->> tools/definitions
                    (map :function)
                    (filter #(= "spawn_subagent" (:name %)))
                    first)
        props (get-in schema [:parameters :properties])]
    (is (contains? props "read_only"))
    (is (= "boolean" (get-in props ["read_only" :type])))
    (is (str/includes? (get-in props ["max_rounds" :description]) "1-36"))
    (is (str/includes? (get-in props ["max_rounds" :description]) "default 24"))))

(deftest core-fans-out-isolated-subagents-in-parallel
  (let [latch (CountDownLatch. 3)
        all-concurrent? (atom false)
        calls (atom 0)
        fake-complete (fn [_provider _request]
                        (let [n (swap! calls inc)]
                          (if (= n 1)
                            {:status :ok
                             :content ""
                             :tool/requests [{:tool/id "c1" :tool/name "spawn_subagent"
                                              :tool/args {:prompt "scan a" :read_only true}}
                                             {:tool/id "c2" :tool/name "spawn_subagent"
                                              :tool/args {:prompt "scan b" :read_only true}}
                                             {:tool/id "c3" :tool/name "spawn_subagent"
                                              :tool/args {:prompt "scan c" :read_only true}}]}
                            {:status :ok
                             :content "All 3 workers finished in parallel."
                             :tool/requests []})))
        fake-runner (fn [_cfg prompt]
                      (.countDown latch)
                      ;; Only passes if all 3 workers execute simultaneously!
                      (when (.await latch 3 TimeUnit/SECONDS)
                        (reset! all-concurrent? true))
                      {:turn/ok true :assistant/final (str "done: " prompt)})
        cfg {:session/id (str "test-swarm-" (java.util.UUID/randomUUID))
             :provider :fake
             :approval/mode :auto-all
             :subagent/runner fake-runner
             :subagent/max-concurrent 6
             :max-tool-rounds 4}
        turn (with-redefs [provider/complete fake-complete]
               (core/run-turn! cfg "fan out 3 read-only checks"))]
    (is (true? @all-concurrent?) "expected all 3 isolated subagents to run concurrently")
    (is (not (false? (:turn/ok turn))))
    (is (str/includes? (str (:assistant/final turn)) "All 3 workers"))))
