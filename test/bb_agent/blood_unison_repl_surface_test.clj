(ns bb-agent.blood-unison-repl-surface-test
  "Unit + live surface tests for `bb-agent.blood-unison-repl` across:
  1. Code Mode (`bb-agent.blood-codemode/bu-repl-eval!`)
  2. Telegram/CLI chat router (`bb-agent.blood-chat` `/blood unison-repl` + `/blood help`)
  3. LLM optional tool (`blood_unison_repl` schema, handler, and `tool/handle-tool-request`)"
  (:require [bb-agent.test-support :refer [live]]
            [bb-agent.blood-chat :as chat]
            [bb-agent.blood-codemode :as cm]
            [bb-agent.blood-unison-repl :as unison-repl]
            [bb-agent.tool :as tool]
            [bb-agent.tool.blood :as blood]
            [bb-agent.tool.blood-schema :as schema]
            [bb-agent.tools :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private missing-bin
  "/nonexistent/definitely-not-here/bloodunison")

;; ---------------------------------------------------------------------------
;; 1. Code Mode surface: bu-repl-eval!
;; ---------------------------------------------------------------------------

(deftest codemode-bu-repl-eval-binding-and-delegation-test
  (let [m (cm/bindings-map)]
    (testing "bu-repl-eval! is exported in bindings-map and helpers-doc"
      (is (fn? (get m 'bu-repl-eval!)))
      (is (str/includes? cm/helpers-doc "bu-repl-eval!")))
    (testing "accepts a single string, multi-line string, or vector of lines"
      (let [seen (atom [])]
        (with-redefs [unison-repl/eval-session!
                      (fn [lines opts]
                        (swap! seen conj [lines opts])
                        {:ok? true :engine :bloodunison :exit 0
                         :results [{:ok true :kind "eval" :output "42" :type "Int"}]})]
          (is (true? (:ok? ((get m 'bu-repl-eval!) "(+ 40 2)"))))
          (is (true? (:ok? ((get m 'bu-repl-eval!) "(define x 40)\n\n(+ x 2)"))))
          (is (true? (:ok? ((get m 'bu-repl-eval!) ["(define x 40)" "(+ x 2)"] {:timeout-ms 4000})))))
        (is (= [[["(+ 40 2)"] {}]
                [["(define x 40)" "(+ x 2)"] {}]
                [["(define x 40)" "(+ x 2)"] {:timeout-ms 4000}]]
               @seen))))
    (testing "degrades exceptions into a uniform failure receipt"
      (with-redefs [unison-repl/eval-session! (fn [& _] (throw (ex-info "repl boom" {})))]
        (let [r ((get m 'bu-repl-eval!) "(+ 40 2)")]
          (is (false? (:ok? r)))
          (is (= :exception (:error r)))
          (is (str/includes? (:err r) "repl boom")))))))

(deftest codemode-bu-repl-eval-live-test
  (live (unison-repl/available?)
    (let [r1 (cm/bu-repl-eval! "(+ 40 2)")
          r2 ((get (cm/bindings-map) 'bu-repl-eval!) ["(define x 40)" "(+ x 2)"])]
      (testing "single string evaluates live to 42"
        (is (true? (:ok? r1)) (str "eval failed: " (:err r1)))
        (is (= "42" (get-in r1 [:results 0 :output]))))
      (testing "vector of lines preserves session state live"
        (is (true? (:ok? r2)) (str "eval failed: " (:err r2)))
        (is (= 2 (count (:results r2))))
        (is (= "42" (get-in r2 [:results 1 :output])))))))

;; ---------------------------------------------------------------------------
;; 2. Chat surface: /blood unison-repl and /blood help
;; ---------------------------------------------------------------------------

(deftest chat-unison-repl-parse-help-and-unit-test
  (testing "parse-command recognizes /blood unison-repl preserving spaces"
    (is (= {:command :unison-repl :expr ""}
           (chat/parse-command "/blood unison-repl")))
    (is (= {:command :unison-repl :expr "(+ 40 2)"}
           (chat/parse-command "/blood unison-repl (+ 40 2)")))
    (is (= {:command :unison-repl :expr "(+ 40 2)"}
           (chat/parse-command "/blood@theseus_bot UNISON-REPL (+ 40 2)"))))
  (testing "/blood help documents /blood unison-repl"
    (let [help (chat/handle-command! "/blood help" {})]
      (is (= (chat/usage-text) help))
      (is (str/includes? help "/blood unison-repl <expr>"))))
  (testing "blank expr returns usage without invoking adapter"
    (let [called (atom false)
          out (with-redefs [unison-repl/eval-session! (fn [& _] (reset! called true) {})]
                (chat/handle-command! "/blood unison-repl" {}))]
      (is (false? @called))
      (is (str/includes? out "Usage: /blood unison-repl <expr>"))))
  (testing "missing binary renders prose, never a stack trace"
    (let [out (chat/handle-command! "/blood unison-repl (+ 40 2)"
                                    {:unison-repl {:bin missing-bin}})]
      (is (str/includes? out "bloodunison binary not found"))))
  (testing "adapter exceptions render prose"
    (let [out (with-redefs [unison-repl/eval-session! (fn [& _] (throw (ex-info "chat boom" {})))]
                (chat/handle-command! "/blood unison-repl (+ 40 2)" {}))]
      (is (str/includes? out "blood unison-repl failed"))
      (is (str/includes? out "chat boom")))))

(deftest chat-unison-repl-live-test
  (live (unison-repl/available?)
    (let [out (chat/handle-command! "/blood unison-repl (+ 40 2)" {})]
      (is (string? out))
      (is (str/includes? out "42")))))

;; ---------------------------------------------------------------------------
;; 3. LLM tool surface: blood_unison_repl
;; ---------------------------------------------------------------------------

(deftest tool-blood-unison-repl-schema-and-registration-test
  (let [advertised (set (map #(get-in % [:function :name]) tools/definitions))
        active-default (set (map #(get-in % [:function :name]) (tools/active-definitions {})))
        active-all (set (map #(get-in % [:function :name])
                             (tools/active-definitions {:tools/enable-optional :all})))]
    (testing "registered in tier1 schema, tier1 handlers, definitions, and optional-tools"
      (is (contains? schema/tier1-tool-names "blood_unison_repl"))
      (is (some #(= "blood_unison_repl" (get-in % [:function :name]))
                schema/tier1-definitions))
      (is (= #'blood/run-blood-unison-repl-tool
             (get blood/tier1-handlers "blood_unison_repl")))
      (is (contains? advertised "blood_unison_repl"))
      (is (contains? tools/optional-tools "blood_unison_repl")))
    (testing "schema exposes lines, code, timeout_ms, and bin"
      (let [props (get-in schema/unison-repl-definition
                          [:function :parameters :properties])]
        (is (= "array" (get-in props ["lines" :type])))
        (is (= "string" (get-in props ["code" :type])))
        (is (= "integer" (get-in props ["timeout_ms" :type])))
        (is (= "string" (get-in props ["bin" :type])))))
    (testing "dormant by default and auto-exposed under :tools/enable-optional :all"
      (is (not (contains? active-default "blood_unison_repl")))
      (is (true? (tools/dormant? {} "blood_unison_repl")))
      (is (contains? active-all "blood_unison_repl"))
      (is (false? (tools/dormant? {:tools/enable-optional :all} "blood_unison_repl"))))))

(deftest tool-blood-unison-repl-handler-unit-test
  (testing "refuses missing :lines and :code"
    (let [r (blood/run-blood-unison-repl-tool {})]
      (is (= :error (:status r)))
      (is (= :lines (:missing r)))
      (is (false? (:executed? r)))))
  (testing "forwards :lines / :code and :timeout_ms to eval-session!"
    (let [seen (atom [])]
      (with-redefs [unison-repl/eval-session!
                    (fn [lines opts]
                      (swap! seen conj [lines opts])
                      {:ok? true :engine :bloodunison :exit 0 :err "" :bin "/bin/bu"
                       :results [{:ok true :kind "eval" :output "42" :type "Int" :hash "" :error ""}]})]
        (let [r1 (blood/run-blood-unison-repl-tool {:lines ["(+ 40 2)"] :timeout_ms 2500})
              r2 (blood/run-blood-unison-repl-tool {:code "(define x 40)\n(+ x 2)" :timeout_ms 3000})]
          (is (= :ok (:status r1)))
          (is (= "42" (:output r1)))
          (is (= :ok (:status r2)))
          (is (= "42" (:output r2)))))
      (is (= [[["(+ 40 2)"] {:timeout-ms 2500}]
              [["(define x 40)" "(+ x 2)"] {:timeout-ms 3000}]]
             @seen))))
  (testing "missing binary returns structured error with :executed? false"
    (let [r (blood/run-blood-unison-repl-tool {:code "(+ 40 2)" :bin missing-bin})]
      (is (= :error (:status r)))
      (is (= :binary-missing (:error r)))
      (is (false? (:executed? r)))))
  (testing "exceptions never escape handler"
    (with-redefs [unison-repl/eval-session! (fn [& _] (throw (ex-info "tool boom" {})))]
      (let [r (blood/run-blood-unison-repl-tool {:code "(+ 40 2)"})]
        (is (= :error (:status r)))
        (is (false? (:executed? r)))
        (is (str/includes? (:error/message r) "tool boom"))))))

(deftest tool-blood-unison-repl-live-dispatch-test
  (live (unison-repl/available?)
    (testing "denied when dormant"
      (let [r (tool/handle-tool-request {:tool/name "blood_unison_repl"
                                         :tool/args {:code "(+ 40 2)"}
                                         :approval/policy :auto-all}
                                        {})]
        (is (= :denied (:status r)))
        (is (= :dormant (:denial/source r)))))
    (testing "dispatches live under :tools/enable-optional :all and evaluates (+ 40 2) -> 42"
      (let [r (tool/handle-tool-request {:tool/name "blood_unison_repl"
                                         :tool/args {:lines ["(+ 40 2)"]}
                                         :approval/policy :auto-all}
                                        {:tools/enable-optional :all})]
        (is (= :ok (:status r)) (str "dispatch failed: " (pr-str r)))
        (is (= "blood_unison_repl" (:tool/name r)))
        (is (true? (:executed? r)))
        (is (= "42" (:output r)))
        (is (= "42" (get-in r [:results 0 :output])))
        (is (str/includes? (:summary r) "42"))))))
