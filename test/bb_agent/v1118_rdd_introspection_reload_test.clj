(ns bb-agent.v1118-rdd-introspection-reload-test
  "Red/Green TDD suite for v1.118.0 (ADR 0129 — Pillar 1 RDD):
   1. inspect {:kind \"doc\"|\"meta\"} auto-requires cold qualified namespaces
   2. inspect {:kind \"ns-vars\"} lists interned vars with :kind (:fn/:atom/:value) & :private?
   3. inspect {:kind \"sample\"} derefs live atoms / bounds values to <=1000 chars
   4. reload accepts :file auto-discovery and :all? (:reload-all)"
  (:require [babashka.fs :as fs]
            [bb-agent.repl :as repl]
            [bb-agent.repl-session :as rs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-rdd-workspace [f]
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1118-rdd-"}))
        src-file (fs/path tmp "src" "rdd_demo" "core.clj")]
    (try
      (fs/create-dirs (fs/parent src-file))
      (spit (str (fs/path tmp "bb.edn")) (pr-str {:paths ["src"]}))
      (spit (str src-file)
            (str "(ns rdd-demo.core)\n"
                 "(defonce state-atom (atom {:count 42 :mode :live}))\n"
                 "(def ^:private secret-k 7)\n"
                 "(defn greet \"Greets name.\" [n] (str \"hi \" n))\n"))
      (f tmp (str src-file))
      (finally
        (rs/stop-server! tmp)
        (fs/delete-tree (fs/path tmp))))))

(deftest inspect-auto-requires-cold-ns-and-exposes-ns-vars-and-sample-test
  (testing "cold namespace doc/meta, ns-vars ghost-state inventory, and bounded atom sample all succeed in 1 shot"
    (with-rdd-workspace
      (fn [tmp _src-file]
        (let [sid "v1118-inspect"
              ;; Cold namespace — NEVER manually required in this nREPL session!
              doc-res (repl/run-repl-tool! {:action "inspect" :kind "doc" :target "rdd-demo.core/greet"
                                            :cwd tmp :session/id sid})
              meta-res (repl/run-repl-tool! {:action "inspect" :kind "meta" :target "rdd-demo.core/greet"
                                             :cwd tmp :session/id sid})
              vars-res (repl/run-repl-tool! {:action "inspect" :kind "ns-vars" :target "rdd-demo.core"
                                             :cwd tmp :session/id sid})
              samp-res (repl/run-repl-tool! {:action "inspect" :kind "sample" :target "rdd-demo.core/state-atom"
                                             :cwd tmp :session/id sid})]
          (is (= :ok (:status doc-res)) (pr-str doc-res))
          (is (str/includes? (str (:value doc-res)) "Greets name."))
          (is (= :ok (:status meta-res)) (pr-str meta-res))
          (is (str/includes? (str (:value meta-res)) "greet"))
          (is (= :ok (:status vars-res)) (pr-str vars-res))
          (is (str/includes? (str (:value vars-res)) "state-atom"))
          (is (str/includes? (str (:value vars-res)) ":atom"))
          (is (str/includes? (str (:value vars-res)) "secret-k"))
          (is (= :ok (:status samp-res)) (pr-str samp-res))
          (is (str/includes? (str (:value samp-res)) ":count 42")))))))

(deftest reload-supports-file-discovery-and-reload-all-test
  (testing "reload accepts :file (relative or absolute) and :all? true (:reload-all)"
    (with-rdd-workspace
      (fn [tmp src-file]
        (let [sid "v1118-reload"
              r1 (repl/run-repl-tool! {:action "reload" :file "src/rdd_demo/core.clj"
                                       :cwd tmp :session/id sid})
              _ (spit src-file
                      (str "(ns rdd-demo.core)\n"
                           "(defn greet \"Greets v2.\" [n] (str \"hello-v2 \" n))\n"))
              r2 (repl/run-repl-tool! {:action "reload" :file src-file :all? true
                                       :cwd tmp :session/id sid})
              ev (repl/run-repl-tool! {:action "eval" :code "(rdd-demo.core/greet \"moe\")"
                                       :cwd tmp :session/id sid})]
          (is (= :ok (:status r1)) (pr-str r1))
          (is (= "rdd-demo.core" (:reloaded-ns r1)))
          (is (= :reload (:reload-mode r1)))
          (is (= :ok (:status r2)) (pr-str r2))
          (is (= :reload-all (:reload-mode r2)))
          (is (= :ok (:status ev)))
          (is (str/includes? (str (:value ev)) "hello-v2 moe")))))))

(deftest inspect-find-doc-searches-docstrings-and-ranks-project-vars-before-core
  (testing "inspect find-doc matches docstring concepts and ranks project namespaces ahead of clojure.core"
    (with-rdd-workspace
      (fn [tmp src-file]
        (spit src-file
              (str "(ns rdd-demo.core)\n"
                   "(defn warp \"Applies amber-compass telemetry folding.\" [x] x)\n"))
        (let [sid "v1118-find-doc"
              _ (repl/run-repl-tool! {:action "reload" :file src-file :cwd tmp :session/id sid})
              res (repl/run-repl-tool! {:action "inspect" :kind "find-doc" :target "amber-compass"
                                        :cwd tmp :session/id sid})
              hits (edn/read-string (str (:value res)))]
          (is (= :ok (:status res)) (pr-str res))
          (is (= 1 (count hits)))
          (is (= "rdd-demo.core/warp" (:symbol (first hits))))
          (is (= "([x])" (:arglists (first hits))))
          (is (str/includes? (:doc (first hits)) "amber-compass")))))))
