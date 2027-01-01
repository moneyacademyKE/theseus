(ns bb-agent.eval-load-gate-test
  "bd-6473: the two EVAL entry points must refuse Clojure that parses but cannot load.

  bd-978f shut the write seam. This is the sibling door: repl_eval and run_workflow
  accepted a defn whose docstring sits where the parameter vector belongs, and the
  macroexpander then threw Don't know how to create ISeq from: clojure.lang.Symbol on
  every rerun -- five rounds spent recompiling a form the reader was happy with and
  the compiler was not.

  The wording is part of the contract: a load fault must never be reported as a
  syntax error, because that mislabel is what sent the previous investigation down
  the wrong road. An unparseable source keeps its delimiter verdict, so the two
  gates never compete for the same answer."
  (:require [bb-agent.clj-load :as clj]
            [bb-agent.repl :as r]
            [bb-agent.workflow :as wf]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- quote-in
  "These fixtures are Clojure SOURCE held as data. % becomes a double quote so the
  namespace carries no nested escape sequences: the gate judges this file too, and
  it should only have to judge real code."
  [s]
  (str/replace s "%" (str (char 34))))

(def unloadable
  (quote-in "(defn live-kernels? %doc% (every? (fn [k] true) (keys k)))"))

(def unparseable "(defn g [x (inc x)")

(def wf-unloadable
  (quote-in "(defn f %doc% (call-tool %probe% {:n 1})) (f)"))

(def probe-form (quote-in "(call-tool %probe% {:n 1})"))

(def stub-calls (atom []))

(defn stub-cfg []
  {:workflow/call-tool (fn [tname _targs]
                         (swap! stub-calls conj tname)
                         {:status :ok :output :done})})

(deftest repl-eval-refuses-unloadable-source
  (testing "repl_eval refuses rather than handing the fault to the macroexpander"
    (let [res (r/eval-code! {:code unloadable})
          msg (str (:error res))]
      (is (false? (:ok? res)))
      (is (str/includes? msg "will not load"))
      (is (not (str/includes? msg "syntax error")))
      (is (str/includes? msg "parameter vector")))))

(deftest repl-eval-keeps-the-delimiter-refusal-separate
  (testing "unparseable source still gets the delimiter verdict, not a load one"
    (let [res (r/eval-code! {:code unparseable})
          msg (str (:error res))]
      (is (false? (:ok? res)))
      (is (str/includes? msg "syntax error"))
      (is (not (str/includes? msg "will not load"))))))

(deftest repl-eval-still-runs-valid-source
  (testing "the gate judges shape, not content: ordinary eval is untouched"
    (let [res (r/eval-code! {:code "(+ 1 2)"})]
      (is (true? (:ok? res)))
      (is (str/includes? (str (:value res)) "3")))))

(deftest run-workflow-refuses-unloadable-script-before-evaluating
  (reset! stub-calls [])
  (let [res (wf/run-workflow! {:script wf-unloadable} (stub-cfg))
        msg (str (:error/message res))]
    (is (= :error (:status res)))
    (is (str/includes? msg "will not load"))
    (is (not (str/includes? msg "syntax error")))
    (testing "the refusal lands BEFORE evaluation: no inner tool ever ran"
      (is (empty? @stub-calls)))))

(deftest run-workflow-keeps-the-delimiter-refusal-separate
  (reset! stub-calls [])
  (let [res (wf/run-workflow! {:script unparseable} (stub-cfg))
        msg (str (:error/message res))]
    (is (= :error (:status res)))
    (is (not (str/includes? msg "will not load")))
    (is (empty? @stub-calls))))

(deftest run-workflow-still-runs-valid-scripts
  (reset! stub-calls [])
  (let [res (wf/run-workflow! {:script probe-form} (stub-cfg))]
    (is (= :ok (:status res)))
    (is (= ["probe"] @stub-calls))))

(deftest reason-is-the-bare-predicate-shared-by-both-seams
  (testing "reason gives the fault without the write seam's namespace prefix"
    (is (str/starts-with? (str (clj/reason unloadable)) "defn live-kernels?"))
    (is (nil? (clj/reason unparseable)))
    (is (nil? (clj/reason "(defn f [x] (inc x))")))
    (is (str/starts-with? (:error (clj/load-check unloadable))
                          "the namespace will not load:"))))
