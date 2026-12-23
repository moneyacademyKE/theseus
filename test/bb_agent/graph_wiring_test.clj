(ns bb-agent.graph-wiring-test
  (:require [babashka.fs :as fs]
            [bb-agent.graph-runtime :as runtime]
            [bb-agent.graph-wiring :as w]
            [clojure.string] [clojure.test :refer [deftest is]]))

(def graph {:defs {"demo/a" {:file "src/demo.clj" :row 1 :end 2}
                   "demo/b" {:file "src/demo.clj" :row 3 :end 4}}
            :in {"demo/b" #{"demo/a"}} :out {"demo/a" #{"demo/b"}}})

(deftest bd463b-static-audit-ratchet
  (fs/with-temp-dir [root {}]
    (doseq [dir ["src" "test" "modules/x"]] (fs/create-dirs (fs/path root dir)))
    (let [src (str (fs/path root "src/demo.clj"))
          marker (str (fs/path root "executed"))
          audit #(w/report root % :architecture "all")]
      (spit src (str "(ns demo) (spit " (pr-str marker) " 1)\n"
                     "(def definitions [{:name \"ok\"}])\n"
                     "(def handlers {\"ok\" a}) (def aliases {\"old\" \"ok\"})"))
      (spit (str (fs/path root "test/demo_test.clj")) "(deftest example (run \"ok\"))")
      (is (:ok? (w/report root graph "wiring" "old")))
      (is (= ["demo/b"] (:siblings (w/report root graph :siblings "demo/a"))))
      (let [before (audit graph)]
        (is (:ok? before))
        (spit src "(def definitions [{:name \"lost\"}]) (def handlers {\"extra\" b})
                   (def routes {\"bad\" nope}) (def aliases {\"loop\" \"loop\"})" :append true)
        (spit (str (fs/path root "modules/x/module.edn")) "{:namespaces [missing]}")
        (let [after (audit (assoc-in graph [:out "demo/b"] #{"demo/a"}))]
          (is (= [["demo/a" "demo/b"]] (:cycles after)))
          (is (= #{:missing-schema :missing-handler :missing-test :unresolved-route
                   :missing-module :alias-cycle :cycle}
                 (set (map :kind (w/regressions before after)))))
          (is (empty? (w/regressions after after)))
          (is (empty? (w/regressions after before)))))
      (is (not (fs/exists? marker))))))

(deftest bd463b-dispatch-chain-and-lost-registration
  (fs/with-temp-dir [root {}]
    (doseq [dir ["src" "test"]] (fs/create-dirs (fs/path root dir)))
    (let [main (str (fs/path root "src/main.clj"))
          wiring #(w/report root graph :wiring "legacy")]
      (spit (str (fs/path root "src/demo.clj"))
            "(ns demo) (def handlers {\"leaf\" a})")
      (spit main "(ns main (:require [demo :as d]))
                  (def schemas [{:name \"leaf\"}])
                  (def aliases {\"legacy\" \"leaf\"})
                  (def handlers (merge d/handlers))
                  (defn dispatch [tool] (advise (get handlers tool)))")
      (spit (str (fs/path root "test/check.clj"))
            "(deftest unrelated (is (= \"leaf\" x))) (deftest integration (dispatch \"legacy\"))")
      (let [r (wiring)]
        (is (:ok? r))
        (is (= ["integration"] (map :value (:tests r))))
        (is (= ["demo/a" "demo/handlers" "main/handlers" "main/advise"]
               (map #(get-in r [% 0 :target]) [:handlers :registrations :dispatch :post-processing]))))
      (spit main (clojure.string/replace (slurp main) "d/handlers" "{}"))
      (is (= [:unwired-module] (:defects (wiring)))))))

(deftest bd463b-runtime-is-bounded-structural-evidence
  (binding [runtime/*counts* (atom {})]
    (dotimes [_ 2]
      (runtime/observe! {:tool "leaf" :implementation 'demo/a :revision "abc"
                         :args "private" :result "private"}))
    (runtime/observe! {:tool "leaf" :implementation "bad payload"})
    (is (= [{:event :tool-dispatched :tool "leaf" :implementation "demo/a"
             :revision "abc" :count 2}]
           (:observations (w/report nil nil :observations "leaf"))))
    (dotimes [n 300] (runtime/observe! {:tool (str "probe" n)}))
    (is (= 256 (count (runtime/observations))))
    (runtime/observe! {:tool "probe0"})
    (is (= 2 (:count (first (runtime/observations "probe0")))))))

(deftest bd463b-special-dispatch-branches
  (fs/with-temp-dir [root {}]
    (fs/create-dirs (fs/path root "src"))
    (spit (str (fs/path root "src/main.clj"))
          "(ns main) (defn handle-tool-request [tool]
             (case tool \"special\" (direct) (if approved (run-discover-tools) (run-discover-tools))))")
    (doseq [[tool target] [["special" "main/direct"] ["discover_tools" "main/run-discover-tools"]]]
      (is (= [target] (map :target (:routes (w/report root {} :wiring tool))))))))
