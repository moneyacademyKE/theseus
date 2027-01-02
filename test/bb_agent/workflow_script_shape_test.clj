(ns bb-agent.workflow-script-shape-test
  (:require [bb-agent.clj-delims :as clj-delims]
            [bb-agent.workflow :as workflow]
            [bb-agent.workflow-helpers :as wf-helpers]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest long-single-line-delimiter-error-carries-rewrite-advice
  (testing "short and multi-line scripts get no advice"
    (is (nil? (wf-helpers/long-line-script-advice "(println :ok)")))
    (is (nil? (wf-helpers/long-line-script-advice
                (str/join "\n" (repeat 20 "(println :ok)"))))))
  (testing "long single-line delimiter error names multi-line + batched forms"
    (let [src (str "(let [x \"" (apply str (repeat 250 "a")) "\"] (println x)")
          msg (wf-helpers/check-delimiters src)]
      (is (string? msg))
      (is (str/includes? msg "multi-line"))
      (is (str/includes? msg "sh-many"))
      (is (str/includes? msg "edit-many"))
      (is (str/includes? msg ":args")))))

(deftest long-valid-script-still-runs
  (let [src (str "(log \"" (apply str (repeat 250 "x")) "\")")
        res (workflow/run-workflow! {:script src} {})]
    (is (= :ok (:status res)))))

(deftest long-broken-script-rejected-with-advice
  (let [src (str "(let [x \"" (apply str (repeat 250 "a")) "\"] (println x)")
        res (workflow/run-workflow! {:script src} {})]
    (is (= :error (:status res)))
    (is (str/includes? (:error/message res) "multi-line"))))
(deftest multi-line-long-offending-line-carries-rewrite-advice
  (testing "short multi-line delimiter errors get no advice"
    (let [msg (wf-helpers/check-delimiters "(println :ok)\n(let [x 1] (println x)")]
      (is (string? msg))
      (is (not (str/includes? msg "multi-line")))))
  (testing "multi-line script with a >120-char offending line gets the advice"
    (let [src (str "(println :ok)\n(let [x \"" (apply str (repeat 250 "a")) "\"] (println x)")
          msg (wf-helpers/check-delimiters src)]
      (is (string? msg))
      (is (str/includes? msg "…"))
      (is (str/includes? msg "multi-line"))
      (is (str/includes? msg "sh-many"))
      (is (str/includes? msg "edit-many")))))

(deftest long-single-line-nested-quotes-rejected-at-the-door
  (let [q "\""
        bs "\\"
        esc-q (str bs q)]
    (testing "shape check is narrow: only long single-line scripts with nested quotes"
      (is (nil? (wf-helpers/long-single-line-script-error "(println :ok)")))
      (is (nil? (wf-helpers/long-single-line-script-error
                  (str/join "\n" (repeat 5 (str "(println " q "ok" q ")"))))))
      (is (nil? (wf-helpers/long-single-line-script-error
                  (str "(log " q (apply str (repeat 250 "x")) q ")")))))
    (testing "even a balanced long single-line nested-quote script is rejected with working forms"
      (let [src (str "(log " q (apply str (repeat 80 (str "a" esc-q "b"))) q ")")
            msg (wf-helpers/long-single-line-script-error src)
            res (workflow/run-workflow! {:script src} {})]
        (is (nil? (wf-helpers/check-delimiters src))
            "premise: this script is delimiter-balanced")
        (is (string? msg))
        (is (str/includes? msg "multi-line"))
        (is (str/includes? msg "sh-many"))
        (is (str/includes? msg "edit-many"))
        (is (= :error (:status res)))
        (is (false? (:executed? res)))
        (is (str/includes? (:error/message res) "multi-line"))))))

(deftest preflight-rejects-broken-or-forbidden-scripts-before-any-tool-fires
  (let [calls (atom [])
        cfg {:workflow/call-tool (fn [nm args]
                                   (swap! calls conj [nm args])
                                   {:status :ok :output "ok" :stdout "ok" :exit/code 0})}
        script (str "(call-tool! \"shell\" {:cmd \"echo first\"})\n"
                    "(let [x 1]")
        res (workflow/run-workflow! {:script script} cfg)]
    (is (= :error (:status res)))
    (is (= false (:executed? res)))
    (is (= 0 (:tool-calls res)))
    (is (empty? @calls))
    (is (str/includes? (:error/message res) "Unclosed")))
  (doseq [expr ["(slurp \"data.txt\")"
                "(spit \"data.txt\" \"x\")"
                "(Thread/sleep 1)"
                "(Long/parseLong \"1\")"
                "(java.util.regex.Pattern/quote \"a\")"
                "(run_workflow {:script \"(println :nested)\"})"
                "(.toUpperCase \"x\")"
                "(String/valueOf 1)"]]
    (let [calls (atom [])
          cfg {:workflow/call-tool (fn [nm args]
                                     (swap! calls conj [nm args])
                                     {:status :ok :output "ok" :stdout "ok" :exit/code 0})}
          script (str "(call-tool! \"shell\" {:cmd \"echo first\"})\n" expr)
          res (workflow/run-workflow! {:script script} cfg)]
      (is (= :error (:status res)) expr)
      (is (= :forbidden (:error/kind res)) expr)
      (is (= false (:executed? res)) expr)
      (is (empty? @calls) expr)))
  (let [res (workflow/run-workflow! {:script "(quote (slurp \"data.txt\"))"} {})]
    (is (= :ok (:status res))
        "quoted data mentioning a denied fn is not a forbidden call")))

(deftest sh-argv-helpers-quote-safely-and-normalize
  (let [calls (atom [])
        cfg {:cwd "/Users/moe/theseus/theseus"
             :workflow/call-tool (fn [nm args]
                                   (swap! calls conj [nm args])
                                   {:status :ok :stdout "ok\n" :stderr "" :exit/code 0})}
        script (str "[(sh-argv [\"bb\" \"rsi\" \"cycle\" \"--label\" \"a b|c\"] {:cwd cwd})\n"
                    " (bb-cmd [\"lint\"] {:cwd cwd})\n"
                    " (git-cmd [\"status\" \"--short\"] {:cwd cwd})]")
        res (workflow/run-workflow! {:script script} cfg)]
    (is (= :ok (:status res)) (:error/message res))
    (is (= 3 (count @calls)))
    (is (= "bb rsi cycle --label 'a b|c'" (:cmd (second (first @calls)))))
    (is (= "/Users/moe/theseus/theseus" (:cwd (second (first @calls)))))
    (is (= "bb lint" (:cmd (second (second @calls)))))
    (is (= "git status --short" (:cmd (second (nth @calls 2)))))
    (is (every? #(and (:ok? %) (= 0 (:exit %)) (= "ok\n" (:stdout %))) (:result res)))))

(deftest sh-argv-failure-respects-allow-fail
  (let [stub (fn [_ _] {:status :error :stdout "" :stderr "boom"
                         :exit/code 2 :error/message "Shell command failed"})
        cfg {:workflow/call-tool stub}
        allowed (workflow/run-workflow! {:script "(sh-argv [\"false\"] {:allow-fail? true})"} cfg)
        raised (workflow/run-workflow! {:script "(sh-argv [\"false\"])"} cfg)]
    (is (= :ok (:status allowed)))
    (is (= false (:ok? (:result allowed))))
    (is (= 2 (:exit (:result allowed))))
    (is (= "boom" (:stderr (:result allowed))))
    (is (= :error (:status raised)))
    (is (str/includes? (:error/message raised) "exit 2"))
    (is (str/includes? (:error/message raised) "boom"))))

(deftest sh-argv-failure-message-names-the-class-and-remedy
  (let [stub (fn [_ _] {:status :error :stdout "" :stderr "boom" :exit/code 127
                         :failure/class :command-not-found
                         :failure/hint "Command 'nope' not found (exit 127). Check the spelling."
                         :error/message "Shell command failed"})
        cfg {:workflow/call-tool stub}
        raised (workflow/run-workflow! {:script "(sh-argv [\"nope\"])"} cfg)]
    (is (= :error (:status raised)))
    (is (str/includes? (:error/message raised) "command-not-found")
        (str "message must name the class: " (pr-str (:error/message raised))))
    (is (str/includes? (:error/message raised) "Check the spelling"))))

(deftest char-literal-quote-does-not-fabricate-a-delimiter-error
  (testing "a valid double-quote char literal must not open a phantom string"
    (let [q (char 92)
          d (char 34)]
      (is (nil? (wf-helpers/check-delimiters (str "(def x " q d ")"))))
      (is (nil? (wf-helpers/check-delimiters (str "(cond (= ch " q d ") :a :else :b)"))))
      (is (nil? (wf-helpers/check-delimiters (str "(let [nxt " q d "] nxt)")))))))

(deftest eval-rejections-name-their-own-remedy
  (testing "an unresolved symbol is reported against the live roster instead of costing a probe round"
    (let [absent (workflow/explain-eval-error "Unable to resolve symbol: nope-helper"
                                              '[args cwd log sh-argv])
          bound (workflow/explain-eval-error "Unable to resolve symbol: sh-argv"
                                            '[args cwd log sh-argv])
          arity (workflow/explain-eval-error
                  "Wrong number of args (3) passed to: bb-agent.workflow-helpers/grep-many-fn")
          unknown (workflow/explain-eval-error "boom")]
      (is (= :eval/unbound-symbol (:error/kind absent)))
      (is (false? (:helper/bound? absent)))
      (is (= "nope-helper" (:helper/symbol absent)))
      (is (str/includes? (:hint absent) "sh-argv"))
      (is (= :eval/unbound-symbol (:error/kind bound)))
      (is (true? (:helper/bound? bound)))
      (is (str/includes? (:hint bound) "context-injection"))
      (is (= :eval/wrong-arity (:error/kind arity)))
      (is (= "3" (:args/passed arity)))
      (is (str/includes? (:hint arity) "call shape is wrong"))
      (is (nil? unknown))))

  (testing "an empty error stays unclassified rather than being padded with a guess"
    (is (nil? (workflow/explain-eval-error "" '[args])))
    (is (nil? (workflow/explain-eval-error nil '[args])))))

(deftest namespace-qualified-symbols-are-not-helper-rejections
  (testing "a namespace-qualified symbol is not labelled a Code Mode helper rejection"
    (let [qualified (workflow/explain-eval-error "Unable to resolve symbol: k/instrument-path"
                                                 '[args cwd log sh-argv])]
      (is (= :eval/unbound-symbol (:error/kind qualified)))
      (is (str/includes? (:hint qualified) "namespace-qualified"))
      (is (not (str/includes? (:hint qualified) "is not a Code Mode helper in this build"))
          "a namespace-qualified symbol must not be labelled a helper rejection"))))

(deftest out-of-bounds-slices-name-their-own-remedy
  (testing "a fixed-offset substring overrun names the clamp helper instead of staying bare"
    (let [expl (workflow/explain-eval-error
                 "Range [0, 300) out of bounds for length 0")]
      (is (= :eval/out-of-bounds (:error/kind expl)))
      (is (str/includes? (:hint expl) "(clip s n)"))
      (is (str/includes? (:hint expl) "clamps"))))
  (testing "the class survives a different offset and length"
    (let [expl (workflow/explain-eval-error
                 "Range [0, 2200) out of bounds for length 52")]
      (is (= :eval/out-of-bounds (:error/kind expl)))
      (is (str/includes? (:hint expl) "(clip s n)"))))
  (testing "an unrelated failure is not padded with a guess"
    (is (nil? (workflow/explain-eval-error "boom")))))

(deftest script-shape-failures-name-their-own-remedy
  (testing "a nil value inside a script is classified, not left as a bare class name"
    (let [expl (workflow/explain-eval-error
                 "class java.lang.NullPointerException: null")]
      (is (= :eval/null-value (:error/kind expl)))
      (is (str/includes? (:hint expl) "nil value"))))
  (testing "a wrong-typed argument names the expected type"
    (let [expl (workflow/explain-eval-error
                 "class java.lang.ClassCastException: java.lang.String cannot be cast to clojure.lang.IPersistentMap")]
      (is (= :eval/wrong-type (:error/kind expl)))
      (is (str/includes? (:hint expl) "wrong type"))))
  (testing "an unbalanced form inside a helper argument is classified"
    (let [expl (workflow/explain-eval-error
                 "Invalid Clojure syntax in :form: EOF while reading, expected ) to match ( at [1,3]")]
      (is (= :eval/unbalanced-form (:error/kind expl)))
      (is (str/includes? (:hint expl) "unbalanced"))))
  (testing "an unrelated failure is still not padded with a guess"
    (is (nil? (workflow/explain-eval-error "boom")))))

(deftest wrong-member-spelling-in-a-bound-namespace-names-the-real-member
  (testing "a member of a bound namespace spelled wrong names the real member"
    (let [expl (workflow/explain-eval-error "Unable to resolve symbol: str/includes")]
      (is (= :eval/unbound-symbol (:error/kind expl)))
      (is (str/includes? (:hint expl) "includes?"))
      (is (str/includes? (:hint expl) "IS bound"))))
  (testing "snake_case spelling of a kebab-case member is matched too"
    (let [expl (workflow/explain-eval-error "Unable to resolve symbol: str/starts_with?")]
      (is (str/includes? (:hint expl) "starts-with?"))))
  (testing "a member that does not exist at all is not given an invented one"
    (let [expl (workflow/explain-eval-error "Unable to resolve symbol: str/nope")]
      (is (nil? (re-find #"no such member" (str (:hint expl)))))))
  (testing "the args map is not a namespace"
    (let [expl (workflow/explain-eval-error "Unable to resolve symbol: args/adapter")]
      (is (str/includes? (:hint expl) ":args map")))))

(deftest an-empty-script-rejection-names-its-own-remedy
  (testing "the blank-script refusal carries a hint instead of a bare complaint"
    (let [res (workflow/run-workflow! {:script ""} {})]
      (is (= :error (:status res)))
      (is (str/includes? (:error/message res) "non-empty"))
      (is (str/includes? (:hint res) ":args map")))))

(deftest sci-arity-rejections-name-their-own-remedy
  (testing "SCI's own arity dialect is classified, not passed through bare"
    (let [expl (workflow/explain-eval-error "Cannot call grep-many-fn with 3 arguments")]
      (is (= :eval/wrong-arity (:error/kind expl)))
      (is (= "3" (:args/passed expl)))
      (is (= "grep-many" (:helper/symbol expl)))
      (is (str/includes? (:hint expl) "call shape is wrong"))
      (is (str/includes? (:hint expl) "grep-many"))))
  (testing "the class survives a different helper and arg count"
    (let [expl (workflow/explain-eval-error "Cannot call parallel with 8 arguments")]
      (is (= :eval/wrong-arity (:error/kind expl)))
      (is (= "8" (:args/passed expl)))
      (is (= "parallel" (:helper/symbol expl)))))
  (testing "the JVM dialect still classifies and names the helper"
    (let [expl (workflow/explain-eval-error
                 "Wrong number of args (3) passed to: bb-agent.workflow-helpers/grep-many-fn")]
      (is (= :eval/wrong-arity (:error/kind expl)))
      (is (= "grep-many" (:helper/symbol expl)))))
  (testing "an unrelated failure is not padded with a guess"
    (is (nil? (workflow/explain-eval-error "boom")))))

(deftest helpers-tolerate-a-trailing-opts-map
  (testing "a trailing opts map (or an over-long call) is not an arity crash"
    (doseq [script ["(grep-many [\"x\"] \"src\" {})"
                    "(read-many [\"bb.edn\"] {})"
                    "(sh-many [\"true\"] cwd {})"
                    "(parallel [1] identity {})"]]
      (let [res (workflow/run-workflow! {:script script} {})]
        (is (not (str/includes? (str (:error/message res)) "Cannot call"))
            (str "expected no arity crash, got: " (pr-str (:error/message res))))))))





(deftest script-parse-failure-names-its-location-test
  (let [e (try (throw (ex-info "EOF while reading, expected ) to match ( at [1,1]" {}))
                   (catch Exception e e))
        msg (bb-agent.workflow/explain-script-parse-error "(defn alpha [] " e)]
    (assert (string? msg) "the rejection must carry text")
    (assert (re-find #"line" msg) (str "the rejection must name a line, got: " msg))))

(deftest unmatched-delimiter-names-its-remedy-test
  (let [r (bb-agent.workflow/explain-eval-error "Unmatched delimiter: )")]
    (assert (= :eval/unbalanced-form (:error/kind r))
            (str "unmatched delimiter must be classified, got " (pr-str r)))
    (assert (string? (:hint r))
            "the rejection must carry a remedy")
    (assert (not (str/blank? (:hint r)))
            "the remedy must not be empty")))

(deftest located-mismatch-names-its-remedy-test
  (let [r (bb-agent.workflow/explain-eval-error
            "Unmatched delimiter: }, expected: ] to match [ at [1 6]")]
    (assert (= :eval/unbalanced-form (:error/kind r)))
    (assert (string? (:hint r)))))

(deftest two-extra-closers-are-both-named-test
  (testing "check-delimiters names every extra closer, not just the first"
    (let [src "(def a 1))\n(def b 2))"
          msg (wf-helpers/check-delimiters src)]
      (is (string? msg) "unbalanced script is rejected")
      (is (str/includes? msg "line 1, col 10")
          (str "first extra closer must be named, got: " msg))
      (is (str/includes? msg "line 2, col 10")
          (str "second extra closer must be named too, got: " msg))))
  (testing "diagnose-delimiters-bb returns all faults, first still on :kind/:line/:col"
    (let [d (clj-delims/diagnose-delimiters-bb "(def a 1))\n(def b 2))")
          faults (:faults d)]
      (is (false? (:ok? d)))
      (is (= :extra-close (:kind d)))
      (is (= 1 (:line d)))
      (is (= 10 (:col d)))
      (is (= 2 (count faults)) (str "expected both faults, got: " (pr-str faults)))
      (is (= [[1 10] [2 10]] (mapv (juxt :line :col) faults))))))

(defn- numbered-fault-entries
  "The numbered fault entries of a check-delimiters message, in report order.
   The 'near:' context lines are indented, so only the 'N. <fault>' lines match."
  [msg]
  (->> (str/split-lines (str msg))
       (filter #(re-matches #"^\d+\. .+" %))
       (mapv #(str/trim (str/replace % #"^\d+\. " "")))))

(defn- fault-count
  "How many delimiter faults a message reports. A single-fault message carries
   no numbering, so it counts as 1."
  [msg]
  (cond
    (nil? msg) 0
    :else (let [entries (numbered-fault-entries msg)]
            (if (seq entries) (count entries) 1))))

(defn- fault-lines
  "The 1-based source lines named by the fault entries, in report order."
  [msg]
  (mapv (fn [e] (Long/parseLong (second (re-find #"line (\d+)" e))))
        (numbered-fault-entries msg)))

(deftest correct-closers-are-not-faults-test
  (testing "a balanced closer is not reported as a fault"
    (let [msg (wf-helpers/check-delimiters "(def a))")]
      (is (string? msg) "unbalanced script is rejected")
      (is (= 1 (fault-count msg)) (str "expected exactly 1 fault, got: " msg))
      (is (str/includes? msg "line 1, col 8")
          (str "the extra closer must be named, got: " msg))
      (is (not (str/includes? msg "Mismatched delimiter"))
          (str "a correct closer must not be reported as a mismatch, got: " msg))))
  (testing "a later balanced line is not named"
    (let [msg (wf-helpers/check-delimiters "(def a))\n(def b 2)")]
      (is (= 1 (fault-count msg)) (str "expected exactly 1 fault, got: " msg))
      (is (not (str/includes? msg "line 2"))
          (str "line 2 is balanced and must not be named, got: " msg))))
  (testing "two extra closers still name both, and no line is named twice"
    (let [msg (wf-helpers/check-delimiters "(def a 1))\n(def b 2))")
          lines (fault-lines msg)]
      (is (= 2 (fault-count msg)) (str "expected exactly 2 faults, got: " msg))
      (is (= [1 2] lines) (str "expected lines 1 and 2 once each, got: " lines))
      (is (not (str/includes? msg "Mismatched delimiter"))
          (str "no bogus mismatch may be reported, got: " msg)))))