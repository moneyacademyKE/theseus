(ns bb-agent.v1109-full-rdd-test
  (:require [babashka.fs :as fs]
            [bb-agent.clj-edit :as clj-edit]
            [bb-agent.config :as config]
            [bb-agent.repl :as repl]
            [bb-agent.repl-session :as repl-session]
            [bb-agent.tool :as tool]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest live-test-results-rerun-only-attributed-failures
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-rdd-rerun-"}))
        run #(repl/run-repl-tool! (merge {:cwd tmp :session/id "rdd-rerun" :reload? false} %))]
    (try
      (is (= :ok (:status (run {:code (str "(require '[clojure.test :as t]) "
                                            "(t/deftest a (t/is false) (t/is false)) "
                                            "(t/deftest green (t/is true)) "
                                            "(t/deftest b (throw (ex-info \"fixture input\" {})))")}))))
      (doseq [[selector expected ids] [[{:var "user/a"} {:var "user/a"} ["user/a"]]
                                       [{:vars ["user/a" "green" "b"]} {:vars ["user/a" "user/b"]} ["user/a" "user/b"]]
                                       [{:ns "user"} {:vars ["user/a" "user/b"]} ["user/a" "user/b"]]]]
        (let [result (run (assoc selector :action "test"))
              rerun (:test/rerun result)]
          (is (= :error (:status result)))
          (is (= (set ids) (set (:test/failing-vars result))))
          (is (true? (:test/failures-complete? result)))
          (is (= (merge {:action "test" :reload? false} expected)
                 (if (and rerun (:ns selector)) (update rerun :vars #(vec (sort %))) rerun)))
          (when rerun
            (let [replayed (run rerun)]
              (is (= (count ids) (get-in replayed [:test/summary :test])))
              (is (= (select-keys (:test/summary result) [:fail :error])
                     (select-keys (:test/summary replayed) [:fail :error])))))))
      (let [green (run {:action "test" :var "user/green"})]
        (is (= :ok (:status green)))
        (is (= [] (:test/failing-vars green)))
        (is (not (contains? green :test/rerun))))
      (is (= :ok (:status (run {:code "(t/use-fixtures :once (fn [f] (f) (t/is false)))"}))))
      (let [result (run {:action "test" :ns "user"})]
        (is (= 3 (get-in result [:test/summary :fail])))
        (is (false? (:test/failures-complete? result)))
        (is (not (contains? result :test/rerun))))
      (finally
        (repl-session/stop-server! tmp)
        (fs/delete-tree tmp)))))

(deftest persistent-nrepl-session-preserves-state-star1-taps-and-introspection
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1109-rdd-"}))
        sid "rdd-session-1"]
    (try
      (testing "Managed bb nrepl-server auto-starts and preserves def + *1 across calls"
        (let [r1 (repl/run-repl-tool! {:code "(def rdd-val 41)" :cwd tmp :session/id sid})
              r2 (repl/run-repl-tool! {:code "(inc rdd-val)" :cwd tmp :session/id sid})
              r3 (repl/run-repl-tool! {:code "(+ *1 100)" :cwd tmp :session/id sid})
              st (repl/run-repl-tool! {:action "status" :cwd tmp :session/id sid})]
          (is (= :ok (:status r1)) (pr-str r1))
          (is (= :nrepl (:mode r1)))
          (is (true? (:managed? r1)))
          (is (= "42" (:value r2)))
          (is (= "142" (:value r3)))
          (is (true? (:active? st)))
          (is (some? (:nrepl/session st)))))

      (testing "Live tap> ring buffer captures runtime values and clears cleanly"
        (let [_ (repl/run-repl-tool! {:action "clear-taps" :cwd tmp :session/id sid})
              _ (repl/run-repl-tool! {:code "(tap> {:probe :rdd-live :n 99})" :cwd tmp :session/id sid})
              t1 (repl/run-repl-tool! {:action "taps" :cwd tmp :session/id sid})
              _ (repl/run-repl-tool! {:action "clear-taps" :cwd tmp :session/id sid})
              t2 (repl/run-repl-tool! {:action "taps" :cwd tmp :session/id sid})]
          (is (= :ok (:status t1)))
          (is (some #(str/includes? (:val %) ":rdd-live") (:taps t1)))
          (is (= 0 (:count t2)))))

      (testing "Live introspection: doc, dir, apropos, meta, and last-error (*e)"
        (let [d (repl/run-repl-tool! {:action "inspect" :kind "doc" :target "clojure.core/map" :cwd tmp :session/id sid})
              dr (repl/run-repl-tool! {:action "inspect" :kind "dir" :target "clojure.string" :cwd tmp :session/id sid})
              ap (repl/run-repl-tool! {:action "inspect" :kind "apropos" :target "upper-case" :cwd tmp :session/id sid})
              _ (repl/run-repl-tool! {:code "(throw (ex-info \"rdd-boom\" {:code 503}))" :cwd tmp :session/id sid})
              le (repl/run-repl-tool! {:action "inspect" :kind "last-error" :cwd tmp :session/id sid})]
          (is (= :ok (:status d)))
          (is (str/includes? (str (:value d)) "Returns a lazy sequence"))
          (is (= :ok (:status dr)))
          (is (str/includes? (str (:value dr)) "upper-case"))
          (is (= :ok (:status ap)))
          (is (str/includes? (str (:value ap)) "upper-case"))
          (is (= :ok (:status le)))
          (is (str/includes? (str (:value le)) "rdd-boom"))))
      (finally
        (repl-session/stop-server! tmp)
        (fs/delete-tree tmp)))))

(deftest repl-runs-a-selected-cohort-with-shared-fixtures
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-rdd-cohort-"}))
        test-file (fs/path tmp "test" "probe" "cohort_test.clj")
        run #(repl/run-repl-tool! (merge {:cwd tmp :session/id "cohort"} %))]
    (try
      (fs/create-dirs (fs/parent test-file))
      (spit (str (fs/path tmp "bb.edn")) (pr-str {:paths ["test"]}))
      (spit (str test-file)
            (str "(ns probe.cohort-test (:require [clojure.test :as t]))\n"
                 "(def events (atom []))\n"
                 "(t/use-fixtures :once (fn [f] (swap! events conj :before) (f) (swap! events conj :after)))\n"
                 "(t/deftest a (swap! events conj :a) (t/is true))\n"
                 "(t/deftest b (swap! events conj :b) (t/is true))\n"
                 "(t/deftest unrelated (t/is false))\n"))
      (let [r (run {"action" "test" "vars" ["probe.cohort-test/a" "b"]})]
        (is (= :ok (:status r)) (pr-str r))
        (is (= ["probe.cohort-test/a" "probe.cohort-test/b"] (:test/vars r)))
        (is (= {:test 2 :pass 2 :fail 0 :error 0} (:test/summary r)))
        (is (= "[:before :a :b :after]" (:value (run {:code "@probe.cohort-test/events"})))))
      (let [r (run {"action" "test" "vars" ["probe.cohort-test/a" "missing"] "reload?" false})]
        (is (= :error (:status r)))
        (is (str/includes? (str (:error/message r)) "probe.cohort-test/missing"))
        (is (= "[:before :a :b :after]" (:value (run {:code "@probe.cohort-test/events"})))))
      (is (= 1 (get-in (run {:action "test" :vars ["probe.cohort-test/unrelated"]}) [:test/summary :fail])))
      (doseq [args [{:vars [] :ns "probe.cohort-test"}
                    {:vars ["probe.cohort-test/a" "other/b"]}
                    {:vars ["probe.cohort-test/a" "a"]}
                    {:vars ["probe.cohort-test/a"] :var "probe.cohort-test/a"}]]
        (let [r (run (assoc args :action "test"))]
          (is (= :error (:status r)))))
      (finally
        (repl-session/stop-server! tmp)
        (fs/delete-tree tmp)))))

(deftest structural-clj-edit-auto-reloads-and-live-test-var-runs-in-session
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1109-proj-"}))
        sid "rdd-proj-1"
        src-file (fs/path tmp "src" "demo" "math.clj")
        test-file (fs/path tmp "test" "demo" "math_test.clj")]
    (try
      (fs/create-dirs (fs/parent src-file))
      (fs/create-dirs (fs/parent test-file))
      (spit (str (fs/path tmp "bb.edn")) (pr-str {:paths ["src" "test"]}))
      (spit (str src-file)
            (str ";; keep this header comment\n"
                 "(ns demo.math)\n\n"
                 ";; keep this doc comment\n"
                 "(defn add [a b]\n"
                 "  (- a b))\n\n"
                 "(def version 1)\n"))
      (spit (str test-file)
            (str "(ns demo.math-test\n"
                 "  (:require [clojure.test :refer [deftest is]]\n"
                 "            [demo.math :as m]))\n\n"
                 "(deftest add-test\n"
                 "  (is (= 5 (m/add 2 3))))\n"))

      (testing "list_forms is read-only and bypasses :repl-gate"
        (let [cfg {:cwd tmp :session/id sid :approval/mode :auto-all :repl/enforce true :repl/evals (atom 0)}
              res (tool/handle-tool-request {:tool/name "clj_edit"
                                             :tool/args {:path "src/demo/math.clj" :op "list_forms"}}
                                            cfg)]
          (is (= :ok (:status res)))
          (is (= ["demo.math" "add" "version"] (mapv :name (:forms res))))))

      (testing "Live red/green loop: test fails -> clj_edit replaces form & auto-reloads -> test passes in ms"
        (let [red (repl/run-repl-tool! {:action "test" :ns "demo.math-test" :var "add-test" :cwd tmp :session/id sid})]
          (is (= :error (:status red)))
          (is (= 1 (get-in red [:test/summary :fail]))))

        (let [edited (clj-edit/clj-edit! {:path (str src-file)
                                          :op "replace_form"
                                          :symbol "add"
                                          :form "(defn add [a b]\n  (+ a b))"
                                          :cwd tmp
                                          :session/id sid})
              disk (slurp (str src-file))]
          (is (= :ok (:status edited)) (pr-str edited))
          (is (true? (:repl/reloaded? edited)) "Active REPL auto-reloads edited namespace")
          (is (= "demo.math" (:repl/ns edited)))
          (is (str/includes? disk ";; keep this header comment"))
          (is (str/includes? disk ";; keep this doc comment"))
          (is (str/includes? disk "(def version 1)")))

        (let [green (repl/run-repl-tool! {:action "test" :ns "demo.math-test" :var "add-test" :cwd tmp :session/id sid})]
          (is (= :ok (:status green)) (pr-str green))
          (is (= 0 (get-in green [:test/summary :fail])))
          (is (= 1 (get-in green [:test/summary :pass])))))

      (testing "insert_after, delete_form, and invalid syntax rejection"
        (let [ins (clj-edit/clj-edit! {:path (str src-file)
                                       :op "insert_after"
                                       :symbol "add"
                                       :form "(defn mul [a b] (* a b))"
                                       :cwd tmp :session/id sid})
              bad (clj-edit/clj-edit! {:path (str src-file)
                                       :op "replace_form"
                                       :symbol "mul"
                                       :form "(defn mul [a b] (* a b)"
                                       :cwd tmp :session/id sid})
              del (clj-edit/clj-edit! {:path (str src-file)
                                       :op "delete_form"
                                       :symbol "mul"
                                       :cwd tmp :session/id sid})]
          (is (= :ok (:status ins)))
          (is (= :error (:status bad)))
          (is (= :ok (:status del)))
          (is (not (str/includes? (slurp (str src-file)) "defn mul")))))
      (finally
        (repl-session/stop-server! tmp)
        (fs/delete-tree tmp)))))

(deftest inspect-ns-deps-returns-aliases-refers-and-live-dependents
  ;; ADR 0191: live namespace aliases, non-core refers, and loaded reverse dependents
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-ns-deps-test-"}))
        home (str (fs/create-temp-dir {:prefix "theseus-ns-deps-home-"}))
        sid "rdd-ns-deps-1"]
    (try
      (with-redefs [config/home (constantly home)]
        (fs/create-dirs (fs/path tmp "src" "demo"))
        (spit (str (fs/path tmp "bb.edn")) (pr-str {:paths ["src"]}))
        (spit (str (fs/path tmp "src" "demo" "core.clj"))
              "(ns demo.core (:require [clojure.string :as s] [clojure.set :refer [union]])) (defn hi [x] (s/upper-case x))")
        (spit (str (fs/path tmp "src" "demo" "app.clj"))
              "(ns demo.app (:require [demo.core :as dc])) (defn run [] (dc/hi \"ok\"))")
        (repl/run-repl-tool! {:action "eval" :code "(require (quote demo.app))" :cwd tmp :session/id sid})
        (let [by-ns (repl/run-repl-tool! {:action "inspect" :kind "ns-deps" :target "demo.core" :cwd tmp :session/id sid})
              by-file (repl/run-repl-tool! {:action "inspect" :kind "ns_deps" :file "src/demo/core.clj" :cwd tmp :session/id sid})
              bad (repl/run-repl-tool! {:action "inspect" :kind "ns-deps" :target "demo.core" :file "src/demo/core.clj" :cwd tmp :session/id sid})]
          (is (= :ok (:status by-ns)) (pr-str by-ns))
          (is (= "demo.core" (:ns/name by-ns)))
          (is (= {"s" "clojure.string"} (:ns/aliases by-ns)))
          (is (= {"clojure.set" ["union"]} (:ns/refers by-ns)))
          (is (= ["demo.app"] (:ns/dependents by-ns)))
          (is (= 1 (:ns/dependent-count by-ns)))
          (is (= :loaded-nrepl (:ns/dependents-scope by-ns)))
          (is (= :ok (:status by-file)) (pr-str by-file))
          (is (= (:ns/aliases by-ns) (:ns/aliases by-file)))
          (is (= (:ns/dependents by-ns) (:ns/dependents by-file)))
          (is (= :error (:status bad)))))
      (finally
        (repl-session/stop-server! tmp)
        (fs/delete-tree tmp)
        (fs/delete-tree home)))))

(deftest reload-with-dependents-reexpands-macros-in-topological-order-and-preserves-defonce
  ;; ADR 0195: reload :dependents? true propagates macro edits across loaded dependents
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-reldeps-test-"}))
        home (str (fs/create-temp-dir {:prefix "theseus-reldeps-home-"}))
        sid "rdd-reldeps-1"]
    (try
      (with-redefs [config/home (constantly home)]
        (fs/create-dirs (fs/path tmp "src" "demo"))
        (spit (str (fs/path tmp "bb.edn")) (pr-str {:paths ["src"]}))
        (spit (str (fs/path tmp "src" "demo" "macros.clj"))
              "(ns demo.macros) (defmacro bump [x] `(+ ~x 1))")
        (spit (str (fs/path tmp "src" "demo" "mid.clj"))
              "(ns demo.mid (:require [demo.macros :as m])) (defn step [x] (m/bump x))")
        (spit (str (fs/path tmp "src" "demo" "app.clj"))
              "(ns demo.app (:require [demo.mid :as mid])) (defonce state (atom :kept)) (defn compute [x] (mid/step x))")
        (repl/run-repl-tool! {:action "eval" :code "(require (quote demo.app))" :cwd tmp :session/id sid})
        (is (= "6" (:value (repl/run-repl-tool! {:action "eval" :code "(demo.app/compute 5)" :cwd tmp :session/id sid}))))
        (spit (str (fs/path tmp "src" "demo" "macros.clj"))
              "(ns demo.macros) (defmacro bump [x] `(+ ~x 10))")
        (repl/run-repl-tool! {:action "reload" :ns "demo.macros" :cwd tmp :session/id sid})
        (is (= "6" (:value (repl/run-repl-tool! {:action "eval" :code "(demo.app/compute 5)" :cwd tmp :session/id sid})))
            "plain reload leaves downstream macro expansion stale")
        (let [r (repl/run-repl-tool! {:action "reload" :file "src/demo/macros.clj" :dependents? true :cwd tmp :session/id sid})]
          (is (= :ok (:status r)) (pr-str r))
          (is (= "demo.macros" (:reloaded-ns r)))
          (is (= :reload-dependents (:reload-mode r)))
          (is (= ["demo.mid" "demo.app"] (:reloaded-dependents r)))
          (is (= 2 (:dependent-count r)))
          (is (nil? (:failed-dependent r)))
          (is (= "15" (:value (repl/run-repl-tool! {:action "eval" :code "(demo.app/compute 5)" :cwd tmp :session/id sid}))))
          (is (= ":kept" (:value (repl/run-repl-tool! {:action "eval" :code "@demo.app/state" :cwd tmp :session/id sid}))))))
      (finally
        (repl-session/stop-server! tmp)
        (fs/delete-tree tmp)
        (fs/delete-tree home)))))
