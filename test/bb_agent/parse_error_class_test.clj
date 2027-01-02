(ns bb-agent.parse-error-class-test
  "Class gate: every Clojure snippet a CALLER supplies must fail with a
   rejection that names its own position and shows the source.

   Three producers take caller-supplied Clojure text: `clj_edit` (the :form
   path), `workflow_helpers` (the Code Mode script path) and `repl_trace` (the
   :code path). Each one used to answer a parse fault with a bare sentence
   (\"EOF while reading, expected ) to match ( at [1,1]\", \"requires valid
   Clojure expression(s)\"), which names no line, no column and no remedy, so
   every unbalanced snippet cost a whole round of guesswork.

   The gate is deliberately mechanical: one behaviour assertion per producer,
   plus a structural assertion that each producer namespace requires the shared
   enricher, so a future producer cannot join the class by accident."
  (:require [babashka.fs :as fs]
            [bb-agent.repl-trace :as repl-trace]
            [clojure.java.io :as io]
            [bb-agent.workflow-helpers :as wh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private src-dir
  "The `src/bb_agent` directory, resolved from the classpath rather than from the
   working directory, so this gate holds wherever the suite is run from."
  (str (fs/parent (fs/path (str (io/file (io/resource "bb_agent/workflow_helpers.clj")))))))

(defn- rejection
  "The caller-visible error text of a rejection map."
  [m]
  (str (:error m) " " (:message m)))

(deftest unbalanced-workflow-script-rejection-names-line-and-column-test
  (let [err (rejection (:error (wh/parse-script-forms "(def r (sh-many")))]
    (is (str/includes? err "line") (str "must name a line, got: " err))
    (is (str/includes? err "col") (str "must name a column, got: " err))))

(deftest unbalanced-workflow-script-rejection-shows-the-source-test
  (let [err (rejection (:error (wh/parse-script-forms "(def r (sh-many")))]
    (is (str/includes? err "Unclosed") (str "must name the unclosed form, got: " err))
    (is (str/includes? err "^") (str "must show a caret, got: " err))
    (is (str/includes? err "sh-many") (str "must show the source, got: " err))))

(deftest unclosed-string-workflow-script-rejection-shows-the-source-test
  (let [err (rejection (:error (wh/parse-script-forms "(def r \"abc)")))]
    (is (str/includes? err "Unclosed") (str "must name the unclosed string, got: " err))
    (is (str/includes? err "^") (str "must show a caret, got: " err))))

(deftest readable-workflow-script-still-parses-test
  (let [res (wh/parse-script-forms "(def r 1)\n(def s 2)\n")]
    (is (nil? (:error res)) "a readable script must not be rejected")
    (is (= 2 (count (:forms res))) "a readable script must yield its forms")))

(deftest unparseable-trace-code-rejection-names-the-fault-test
  (let [r (repl-trace/handle-trace! {:action "trace" :op "run" :target "demo.pipe"
                                     :code "(demo.pipe/pipeline {:id 1"})
        err (rejection r)]
    (is (false? (:ok? r)) "an unparseable :code must be refused")
    (is (str/includes? err "does not read as Clojure")
        (str "must name the fault, got: " err))
    (is (str/includes? err "Unclosed")
        (str "must name the unclosed form, got: " err))
    (is (str/includes? err "^")
        (str "must show a caret on the offending line, got: " err))
    (is (str/includes? err "demo.pipe/pipeline")
        (str "must show the offending source, got: " err))))

(deftest blank-trace-code-still-gets-the-generic-refusal-test
  (let [r (repl-trace/handle-trace! {:action "trace" :op "run" :target "demo.pipe"
                                     :code "  "})
        err (rejection r)]
    (is (false? (:ok? r)) "blank :code must be refused")
    (is (str/includes? err "requires valid Clojure expression")
        (str "a blank code is not a parse fault, got: " err))))

(deftest every-parse-producer-namespace-requires-the-shared-enricher-test
  (doseq [f ["clj_edit.clj" "workflow_helpers.clj" "repl_trace.clj"]]
    (let [txt (str (slurp (str (fs/path src-dir f))))]
      (is (str/includes? txt "bb-agent.clj-delims")
          (str f " must route its parse rejections through bb-agent.clj-delims")))))