(ns bb-agent.blood-codemode-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as string]
            [bb-agent.blood-codemode :as cm]
            [bb-agent.blood-bankai :as bankai]
            [bb-agent.blood-unison :as unison]
            [bb-agent.blood-unison-repl :as unison-repl]
            [bb-agent.blood-verify :as bv]
            [bb-agent.blood-repl :as brepl]
            [bb-agent.blood-doctor :as doctor]))

(def expected-bindings
  "The helper surface this namespace promises to inject."
  '#{bbk-prime bbk-ready bbk-create! bbk-presets
     bbk-sync-plan bbk-sync!
     bu-eval bu-type bu-hash bu-lsp bu-verify bu-repl-eval! marrow-eval!
     brepl-eval! doctor! watch!
     scan-sessions! search-brain!
     audit-coords! search-files! usage-stats! lex-shell!
     blooddb-context! blooddb-blame codegraph-context!
     helpers-doc})

;; ---------------------------------------------------------------------------
;; bindings-map
;; ---------------------------------------------------------------------------

(deftest bindings-map-keys-test
  (let [m (cm/bindings-map)]
    (testing "the map exposes exactly the documented helper symbols"
      (is (= expected-bindings (set (keys m)))))
    (testing "every value is a plain fn a workflow script can call"
      (doseq [[sym f] m]
        (is (fn? f) (str sym " is not a fn"))))
    (testing "the map is built fresh per call, never shared state"
      (is (not (identical? (cm/bindings-map) (cm/bindings-map)))))))

(deftest bindings-map-delegates-test
  (testing "an injected fn calls the helper it names"
    (with-redefs [cm/bbk-prime (fn [& _] :prime-stub)]
      (is (= :prime-stub ((get (cm/bindings-map) 'bbk-prime))))))
  (testing "the injected helpers-doc entry returns the doc string"
    (let [doc ((get (cm/bindings-map) 'helpers-doc))]
      (is (string? doc))
      (is (= doc cm/helpers-doc))))
  (testing "an injected fn forwards its arguments"
    (with-redefs [cm/bu-eval (fn [& args] (vec args))]
      (is (= ["1 + 1" {:cwd "/tmp"}]
             ((get (cm/bindings-map) 'bu-eval) "1 + 1" {:cwd "/tmp"}))))))

;; ---------------------------------------------------------------------------
;; helpers-doc
;; ---------------------------------------------------------------------------

(deftest helpers-doc-test
  (let [doc cm/helpers-doc
        lines (string/split-lines doc)]
    (testing "it is a string"
      (is (string? doc)))
    (testing "every helper gets its own described line"
      (doseq [sym expected-bindings]
        (is (some #(re-find (re-pattern (str "^\\s*" sym "\\s+\\S")) %) lines)
            (str "no description line for " sym))))
    (testing "it names every helper the bindings map injects"
      (doseq [sym (keys (cm/bindings-map))]
        (is (re-find (re-pattern (str sym)) doc) (str "missing " sym))))))

;; ---------------------------------------------------------------------------
;; Delegation to the adapters underneath
;; ---------------------------------------------------------------------------

(deftest bankai-delegation-test
  (testing "bbk-prime delegates to the store briefing"
    (with-redefs [bankai/prime (fn [opts] {:ok? true :out "brief" :opts opts})]
      (is (= {:ok? true :out "brief" :opts {:cwd "/tmp"}}
             (cm/bbk-prime {:cwd "/tmp"})))))
  (testing "the zero-arity form delegates with empty opts"
    (with-redefs [bankai/prime (fn [opts] {:ok? true :opts opts})]
      (is (= {:ok? true :opts {}} (cm/bbk-prime)))))
  (testing "bbk-ready delegates"
    (with-redefs [bankai/ready (fn [opts] {:ok? true :out "ready" :opts opts})]
      (is (= {:ok? true :out "ready" :opts {:cwd "/tmp"}}
             (cm/bbk-ready {:cwd "/tmp"})))))
  (testing "bbk-create! hands the task map over unchanged"
    (with-redefs [bankai/create! (fn [m] {:ok? true :data {:title (:title m)}})]
      (is (= {:ok? true :data {:title "t"}} (cm/bbk-create! {:title "t"})))))
  (testing "bbk-presets delegates"
    (with-redefs [bankai/formula-presets (fn [opts] {:ok? true :out "presets" :opts opts})]
      (is (= {:ok? true :out "presets" :opts {}} (cm/bbk-presets))))))

(deftest unison-delegation-test
  (testing "bu-eval delegates"
    (with-redefs [unison/eval-expr (fn [expr opts] {:ok? true :out (str expr) :opts opts})]
      (is (= {:ok? true :out "1 + 1" :opts {:cwd "/tmp"}}
             (cm/bu-eval "1 + 1" {:cwd "/tmp"})))
      (is (= {:ok? true :out "1 + 1" :opts {}} (cm/bu-eval "1 + 1")))))
  (testing "bu-type delegates"
    (with-redefs [unison/type-expr (fn [_expr opts] {:ok? true :out "i64" :opts opts})]
      (is (= {:ok? true :out "i64" :opts {}} (cm/bu-type "1")))))
  (testing "bu-repl-eval! delegates for both vector and string inputs"
    (with-redefs [unison-repl/eval-session! (fn [lines opts] {:ok? true :lines lines :opts opts})]
      (is (= {:ok? true :lines ["(+ 40 2)"] :opts {}}
             (cm/bu-repl-eval! "(+ 40 2)")))
      (is (= {:ok? true :lines ["(define x 40)" "(+ x 2)"] :opts {:timeout-ms 5000}}
             (cm/bu-repl-eval! ["(define x 40)" "(+ x 2)"] {:timeout-ms 5000}))))))

(deftest verify-delegation-test
  (testing "bu-hash delegates to the verification helper"
    (with-redefs [bv/content-hash (fn [_expr opts] {:ok? true :hash "abc" :opts opts})]
      (is (= {:ok? true :hash "abc" :opts {}} (cm/bu-hash "expr")))))
  (testing "bu-lsp delegates to the diagnostics helper"
    (with-redefs [bv/lsp-check-file! (fn [file opts] {:ok? true :file file :opts opts})]
      (is (= {:ok? true :file "a.blood" :opts {}} (cm/bu-lsp "a.blood")))))
  (testing "bu-verify delegates to the snippet verifier"
    (with-redefs [bv/verify-snippet! (fn [n src opts] {:ok? true :name n :src src :opts opts})]
      (is (= {:ok? true :name "n" :src "src" :opts {}} (cm/bu-verify "n" "src"))))))

(deftest repl-delegation-test
  (with-redefs [brepl/eval! (fn [session expr opts] {:ok? true :session session :expr expr :opts opts})]
    (testing "the session is handed to the adapter and back"
      (is (= {:ok? true :session {:engine :vm :defs []}
              :expr "assert 1u64 == 1u64" :opts {}}
             (cm/brepl-eval! {:engine :vm :defs []} "assert 1u64 == 1u64"))))
    (testing "the one-arity form starts a fresh session"
      (let [r (cm/brepl-eval! "assert 1u64 == 1u64")]
        (is (= :vm (:engine (:session r))))
        (is (= [] (:defs (:session r))))))))

(deftest doctor-delegation-test
  (with-redefs [doctor/doctor! (fn [opts] {:checks [] :total 0 :ok 0 :missing 0 :fail 0 :opts opts})]
    (is (= {:checks [] :total 0 :ok 0 :missing 0 :fail 0 :opts {:probes []}}
           (cm/doctor! {:probes []})))))

;; ---------------------------------------------------------------------------
;; Graceful degradation: a throwing adapter is a value, not an exception
;; ---------------------------------------------------------------------------

(deftest graceful-failure-test
  (testing "a throwing store adapter becomes a failure receipt"
    (with-redefs [bankai/prime (fn [_] (throw (ex-info "boom" {:why "test"})))]
      (let [r (cm/bbk-prime)]
        (is (false? (:ok? r)))
        (is (= :exception (:error r)))
        (is (re-find #"boom" (:err r))))))
  (testing "a throwing unison adapter becomes a failure receipt"
    (with-redefs [unison/eval-expr (fn [_ _] (throw (ex-info "boom" {})))]
      (let [r (cm/bu-eval "1")]
        (is (false? (:ok? r)))
        (is (= :exception (:error r)))
        (is (re-find #"boom" (:err r))))))
  (testing "a throwing verification adapter becomes a failure receipt"
    (with-redefs [bv/content-hash (fn [_ _] (throw (ex-info "boom" {})))]
      (let [r (cm/bu-hash "1")]
        (is (false? (:ok? r)))
        (is (= :exception (:error r))))))
  (testing "a throwing repl adapter becomes a failure receipt"
    (with-redefs [brepl/eval! (fn [_ _ _] (throw (ex-info "boom" {})))]
      (let [r (cm/brepl-eval! "assert 1u64 == 1u64")]
        (is (false? (:ok? r)))
        (is (= :exception (:error r))))))
  (testing "a throwing unison-repl adapter becomes a failure receipt"
    (with-redefs [unison-repl/eval-session! (fn [_ _] (throw (ex-info "boom" {})))]
      (let [r (cm/bu-repl-eval! "(+ 40 2)")]
        (is (false? (:ok? r)))
        (is (= :exception (:error r))))))
  (testing "a throwing doctor adapter becomes a failure receipt"
    (with-redefs [doctor/doctor! (fn [_] (throw (ex-info "boom" {})))]
      (let [r (cm/doctor!)]
        (is (false? (:ok? r)))
        (is (= :exception (:error r)))))))