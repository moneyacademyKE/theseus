(ns bb-agent.blood-repl-test
  (:require [bb-agent.test-support :refer [live]]
            [bb-agent.blood-repl :as br]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; ---------------------------------------------------------------------------
;; Pure session state
;; ---------------------------------------------------------------------------

(deftest new-session-test
  (let [s (br/new-session)]
    (is (= :vm (:engine s)))
    (is (= [] (br/list-defs s)))
    (is (= :native (:engine (br/new-session {:engine :native}))))
    (is (thrown? Exception (br/new-session {:engine :jit})))))

(deftest add-def-test
  (let [s (br/new-session)
        s1 (br/add-def s "pub fn a() -> i64 { 1 }")
        s2 (br/add-def s1 "  pub fn b() -> i64 { 2 }  ")]
    (is (= ["pub fn a() -> i64 { 1 }" "pub fn b() -> i64 { 2 }"]
           (br/list-defs s2)))
    (testing "blank input is a no-op"
      (is (= (br/list-defs s2) (br/list-defs (br/add-def s2 "   \n  "))))
      (is (= (br/list-defs s2) (br/list-defs (br/add-def s2 nil)))))
    (testing "add-def never mutates the input session"
      (is (= [] (br/list-defs s))))))

(deftest reset-session-test
  (let [s (-> (br/new-session) (br/set-engine :native)
              (br/add-def "pub fn a() -> i64 { 1 }"))
        r (br/reset-session s)]
    (is (= [] (br/list-defs r)))
    (is (= :native (:engine r)))
    (is (= 1 (count (br/list-defs s))))))

(deftest set-engine-test
  (let [s (br/new-session)]
    (is (= :native (:engine (br/set-engine s :native))))
    (is (= :vm (:engine (br/set-engine (br/set-engine s :native) :vm))))
    (is (thrown? Exception (br/set-engine s :interpreted)))
    (is (thrown? Exception (br/set-engine s nil)))))

(deftest list-defs-test
  (is (= [] (br/list-defs {})))
  (is (vector? (br/list-defs (br/new-session)))))

(deftest definition-shape-test
  (is (true? (br/definition? "pub fn triple(n: i64) -> i64 { n * 3 }")))
  (is (true? (br/definition? "fn helper() -> i64 { 1 }")))
  (is (true? (br/definition? "pub struct Point { x: i64, y: i64 }")))
  (is (true? (br/definition? "@derive(Copy)\npub struct P { x: i64 }")))
  (is (false? (br/definition? "assert triple(4) == 12")))
  (is (false? (br/definition? "let x: i64 = 1")))
  (is (false? (br/definition? ""))))

;; ---------------------------------------------------------------------------
;; Snippet rendering
;; ---------------------------------------------------------------------------

(deftest render-snippet-test
  (let [s (-> (br/new-session) (br/add-def "pub fn triple(n: i64) -> i64 { n * 3 }"))
        out (br/render-snippet s "assert triple(4) == 12")]
    (is (str/starts-with? out "namespace brepl"))
    (is (str/includes? out "pub fn triple(n: i64) -> i64 { n * 3 }"))
    (is (str/includes? out "test \"repl\" {"))
    (is (str/includes? out "    assert triple(4) == 12"))
    (is (str/ends-with? out "}\n"))
    (testing "definition-shaped expr lands in the item section, not the body"
      (let [out2 (br/render-snippet (br/new-session)
                                    "pub fn double(n: i64) -> i64 { n * 2 }")]
        (is (str/includes? out2 "pub fn double(n: i64) -> i64 { n * 2 }\n\n"))
        (is (str/includes? out2 "    assert 1u64 == 1u64"))))
    (testing "blank expr still renders a valid test body"
      (is (str/includes? (br/render-snippet (br/new-session) "  ") "assert 1u64 == 1u64")))
    (testing "test-name is configurable"
      (is (str/includes? (br/render-snippet (br/new-session) "assert 1u64 == 1u64" {:test-name "x"})
                         "test \"x\" {")))))

(deftest render-snippet-provide-test
  (testing ":host wraps the body in provide { std.sys.Host }"
    (let [out (br/render-snippet (br/new-session) "assert 1u64 == 1u64" {:provide :host})]
      (is (str/includes? out "    provide { std.sys.Host } {"))
      (is (str/includes? out "        assert 1u64 == 1u64"))
      (is (str/ends-with? out "    }\n}\n"))))
  (testing ":memfs resolves to std.sys.MemFs, collections join"
    (is (str/includes? (br/render-snippet (br/new-session) "assert 1u64 == 1u64" {:provide :memfs})
                       "provide { std.sys.MemFs } {"))
    (is (str/includes? (br/render-snippet (br/new-session) "assert 1u64 == 1u64"
                                          {:provide [:host :memfs]})
                       "provide { std.sys.Host, std.sys.MemFs } {")))
  (testing "no provide ⇒ no provide block"
    (is (not (str/includes? (br/render-snippet (br/new-session) "assert 1u64 == 1u64") "provide")))))

(deftest render-package-test
  (let [p (br/render-package)]
    (is (str/includes? p "Package {"))
    (is (str/includes? p "name: \"brepl\""))))

(deftest blood-args-test
  (is (= ["test" "--engine" "vm" "--no-color"] (br/blood-args :vm)))
  (is (= ["test" "--engine" "native" "--no-color"] (br/blood-args :native)))
  (testing "--show-output never appears: the VM engine refuses it"
    (is (not-any? #{"--show-output"} (br/blood-args :vm)))
    (is (not-any? #{"--show-output"} (br/blood-args :native)))))

;; ---------------------------------------------------------------------------
;; Binary resolution
;; ---------------------------------------------------------------------------

(deftest resolve-bin-test
  (is (= "/x/blood" (br/resolve-bin {:bin "/x/blood" :env {"BLOOD_BIN" "/y/blood"}})))
  (is (= "/y/blood" (br/resolve-bin {:env {"BLOOD_BIN" "/y/blood"}})))
  (is (= br/default-bin (br/resolve-bin {:env {}})))
  (is (= br/default-bin (br/resolve-bin {:bin "  " :env {}}))))

(deftest available?-test
  (is (false? (br/available? {:bin "/nonexistent/blood-not-here"})))
  (is (false? (br/available? {:env {"BLOOD_BIN" "/nonexistent/blood-not-here"}})))
  (is (boolean? (br/available?))))

;; ---------------------------------------------------------------------------
;; Commands
;; ---------------------------------------------------------------------------

(deftest handle-command-help-test
  (let [r (br/handle-command! (br/new-session) ":help")]
    (is (true? (:ok? r)))
    (is (= :help (:command r)))
    (is (str/includes? (:out r) ":reset"))
    (is (str/includes? (:out r) ":native"))))

(deftest handle-command-defs-test
  (testing "empty session"
    (let [r (br/handle-command! (br/new-session) ":defs")]
      (is (true? (:ok? r)))
      (is (= "No definitions yet." (:out r)))))
  (testing "lists accumulated defs, numbered"
    (let [s (br/new-session)
          s (br/add-def s "pub fn a() -> i64 { 1 }")
          s (br/add-def s "pub fn b() -> i64 { 2 }")
          r (br/handle-command! s ":defs")]
      (is (str/includes? (:out r) "pub fn a() -> i64 { 1 }"))
      (is (str/includes? (:out r) "[2]"))
      (is (str/includes? (:out r) "pub fn b() -> i64 { 2 }")))))

(deftest handle-command-reset-test
  (let [s (br/new-session)
        s (br/add-def s "pub fn a() -> i64 { 1 }")
        r (br/handle-command! s ":reset")]
    (is (true? (:ok? r)))
    (is (= :reset (:command r)))
    (is (= [] (br/list-defs (:session r))))
    (is (= 1 (count (br/list-defs s))))))

(deftest handle-command-engine-test
  (let [s (br/new-session)
        rn (br/handle-command! s ":native")
        rv (br/handle-command! (:session rn) "/vm")]
    (is (= :native (:engine (:session rn))))
    (is (= :native (:engine rn)))
    (is (= :vm (:engine (:session rv))))
    (is (str/includes? (:out rn) "native"))))

(deftest handle-command-unknown-test
  (let [s (br/new-session)
        r (br/handle-command! s ":wat")]
    (is (false? (:ok? r)))
    (is (= :unknown-command (:error r)))
    (is (= :wat (:command r)))
    (is (= s (:session r)))
    (is (str/includes? (:err r) "Unknown command"))))

(deftest handle-command-blank-test
  (let [r (br/handle-command! (br/new-session) "   ")]
    (is (true? (:ok? r)))
    (is (= :noop (:command r)))
    (is (= "" (:out r)))))

(deftest handle-command-expression-delegates-test
  (testing "an expression line goes to eval!, and a missing binary is graceful"
    (let [s (br/new-session)
          r (br/handle-command! s "assert 1u64 == 1u64" {:bin "/nonexistent/blood-not-here"})]
      (is (= :eval (:command r)))
      (is (false? (:ok? r)))
      (is (= :binary-missing (:error r)))
      (is (= s (:session r)))
      (is (= :vm (:engine r))))))

;; ---------------------------------------------------------------------------
;; Missing binary
;; ---------------------------------------------------------------------------

(deftest eval-missing-binary-test
  (let [s (br/new-session)
        r (br/eval! s "assert 1u64 == 1u64" {:bin "/nonexistent/blood-not-here"})]
    (is (false? (:ok? r)))
    (is (= :binary-missing (:error r)))
    (is (= s (:session r)))
    (is (= "" (:out r)))
    (is (string? (:err r)))
    (is (= :vm (:engine r)))
    (testing "engine is echoed from the session"
      (is (= :native (:engine (br/eval! (br/new-session {:engine :native})
                                        "assert 1u64 == 1u64"
                                        {:bin "/nonexistent/blood-not-here"})))))))

;; ---------------------------------------------------------------------------
;; Live smoke — only runs when a real blood binary is installed
;; ---------------------------------------------------------------------------

(deftest live-smoke-test
  (live (br/available?)
    (let [opts {:timeout 120000}
          s (br/new-session)
          r1 (br/eval! s "pub fn triple(n: i64) -> i64 { n * 3 }" opts)
          s1 (:session r1)
          r2 (br/eval! s1 "assert triple(4) == 12" opts)]
      (is (true? (:ok? r1)) (str "def eval failed: " (:err r1) (:out r1)))
      (is (= 1 (count (br/list-defs s1))))
      (is (true? (:ok? r2)) (str "assert eval failed: " (:err r2) (:out r2)))
      (is (= :vm (:engine r2)))
      (testing "a failing assertion reports not-ok and leaves the session alone"
        (let [r3 (br/eval! s1 "assert triple(4) == 13" opts)]
          (is (false? (:ok? r3)))
          (is (= s1 (:session r3)))
          (is (str/includes? (str (:err r3) (:out r3)) "13"))))
      (testing "native engine runs the same snippet"
        (let [r4 (br/eval! (br/set-engine s1 :native)
                           "assert triple(5) == 15" (assoc opts :engine :native))]
          (is (true? (:ok? r4)) (str "native eval failed: " (:err r4) (:out r4)))
          (is (= :native (:engine r4)))))
      (testing "provide { std.sys.Host } compiles inside the test body"
        (let [r5 (br/eval! s1 "let n: i64 = 20 + 22\n    assert n == 42"
                           (assoc opts :provide :host))]
          (is (true? (:ok? r5)) (str "provide eval failed: " (:err r5) (:out r5)))))
      (testing "handle-command! drives a full def-then-assert round trip"
        (let [a (br/handle-command! (br/new-session)
                                    "pub fn quad(n: i64) -> i64 { n * 4 }" opts)
              b (br/handle-command! (:session a) "assert quad(3) == 12" opts)]
          (is (true? (:ok? a)) (str (:err a)))
          (is (= 1 (count (br/list-defs (:session a)))))
          (is (true? (:ok? b)) (str (:err b))))))))
