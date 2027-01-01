(ns bb-agent.eval-door-gate-test
  "bd-df86: every remaining Clojure eval door refuses source that parses but
   cannot load. bd-978f shut the write seam, bd-6473 shut repl_eval and
   run_workflow; this covers bb_eval (cold and warm), warm_eval, speculative,
   and the two repl_trace load-string doors.

   The load fault must be reported as 'will not load', never as a compiler
   crash, and unparseable source must keep the delimiter verdict so the two
   gates never compete for the same answer."
  (:require [bb-agent.clj-load :as clj]
            [bb-agent.repl-trace :as trace]
            [bb-agent.speculative :as spec]
            [bb-agent.tool.bb-eval :as bb-eval]
            [bb-agent.warm-eval :as warm]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- quote-in
  "Fixtures are Clojure SOURCE held as data; % becomes a double quote so the
   gate judging this file sees no nested escape sequences."
  [s]
  (str/replace s "%" (str (char 34))))

(def unloadable
  (quote-in "(defn live-kernels? %doc% (every? (fn [k] true) (keys k)))"))

(def unparseable "(defn g [x (inc x)")

(defn- msg-of [res]
  (str (or (:error/message res) (:error res) "")))

(deftest cold-bb-eval-refuses-unloadable-before-temp-file
  (let [res (bb-eval/run-bb-eval! {:code unloadable})
        msg (msg-of res)]
    (is (= :error (:status res)))
    (is (str/includes? msg "will not load"))
    (is (str/includes? msg "parameter vector"))
    (is (not (str/includes? msg "ISeq")))
    (is (false? (:executed? res)))))

(deftest warm-bb-eval-refuses-unloadable-before-sci
  (let [res (bb-eval/run-bb-eval! {:code unloadable :warm true :session/id :gate-probe})
        msg (msg-of res)]
    (is (= :error (:status res)))
    (is (str/includes? msg "will not load"))
    (is (str/includes? msg "parameter vector"))
    (is (not (str/includes? msg "ISeq")))))

(deftest eval-warm-refuses-unloadable-before-sci-eval-string
  (let [res (warm/eval-warm! {:code unloadable :session-id :gate-probe})
        msg (msg-of res)]
    (is (false? (:ok? res)))
    (is (str/includes? msg "will not load"))
    (is (not (str/includes? msg "ISeq")))))

(deftest speculative-refuses-unloadable-candidate-before-fork
  (let [res (spec/speculate! {:candidates [{:id "bad" :code unloadable}]
                              :verify "(fn [v] true)"})
        msg (msg-of res)]
    (is (false? (:ok? res)))
    (is (str/includes? msg "will not load"))
    (is (str/includes? msg "bad"))
    (is (not (str/includes? msg "ISeq")))))

(deftest speculative-refuses-unloadable-setup-and-verify
  (let [good [{:id "ok" :code "(+ 1 2)"}]
        setup (spec/speculate! {:setup unloadable :candidates good :verify "(fn [v] true)"})
        verify (spec/speculate! {:candidates good :verify unloadable})]
    (is (str/includes? (msg-of setup) "setup will not load"))
    (is (str/includes? (msg-of verify) "verify will not load"))))

(deftest trace-run-refuses-unloadable-before-load-string
  (let [res (trace/handle-trace! {:op "run" :target "clojure.string/join" :code unloadable})
        msg (msg-of res)]
    (is (false? (:ok? res)))
    (is (= :run (:trace/op res)))
    (is (str/includes? msg "will not load"))
    (is (not (str/includes? msg "ISeq")))))

(deftest trace-find-refuses-unloadable-before-load-string
  (let [res (trace/handle-trace! {:op "find" :code unloadable})
        msg (msg-of res)]
    (is (false? (:ok? res)))
    (is (= :find (:trace/op res)))
    (is (str/includes? msg "will not load"))
    (is (not (str/includes? msg "ISeq")))))

(deftest unparseable-keeps-delimiter-verdict-at-every-door
  (testing "clj-load/reason is nil for unparseable source, so no door claims a load fault"
    (is (nil? (clj/reason unparseable)))
    (doseq [res [(bb-eval/run-bb-eval! {:code unparseable})
                 (warm/eval-warm! {:code unparseable})
                 (spec/speculate! {:candidates [{:id "u" :code unparseable}]})
                 (trace/handle-trace! {:op "run" :code unparseable})
                 (trace/handle-trace! {:op "find" :code unparseable})]]
      (is (not (str/includes? (msg-of res) "will not load"))))))

(deftest valid-source-passes-every-gate
  (is (nil? (clj/reason "(defn f [x] (inc x))")))
  (let [cold (bb-eval/run-bb-eval! {:code "(+ 1 2)"})
        w (bb-eval/run-bb-eval! {:code "(+ 1 2)" :warm true :session/id :gate-ok})
        s (spec/speculate! {:candidates [{:id "ok" :code "(+ 1 2)"}]
                            :verify "(fn [v] (== v 3))"})]
    (is (= :ok (:status cold)))
    (is (= :ok (:status w)))
    (is (true? (:ok? s)))))
