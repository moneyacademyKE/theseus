(ns bb-agent.clj-delims-test
  "Verification suite for v2.8.0 (ADR 0209):
   Lexical Clojure delimiter diagnostics & numbered caret snippets wired into
   `repl/parse-check-clojure`."
  (:require [bb-agent.clj-delims :as cd]
            [bb-agent.repl :as repl]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest diagnose-delimiters-handles-strings-comments-and-char-literals
  (testing "balanced code with tricky strings, comments, and char literals passes"
    (is (= {:ok? true}
           (cd/diagnose-delimiters
            "(ns demo)\n;; unmatched ) ] } in comment\n(defn f [] [\"unmatched ( [ {\" \\( \\) \\] \\}])\n"))))
  (testing "unclosed delimiter reports exact opening line and col"
    (let [r (cd/diagnose-delimiters "(defn f [x]\n  (let [y (+ x 1)]\n    y)")]
      (is (false? (:ok? r)))
      (is (= :unclosed (:kind r)))
      (is (= 1 (:line r)))
      (is (= 1 (:col r)))))
  (testing "extra closing delimiter reports exact line and col"
    (let [r (cd/diagnose-delimiters "(defn f [x]\n  (+ x 1)))")]
      (is (false? (:ok? r)))
      (is (= :extra-close (:kind r)))
      (is (= 2 (:line r)))
      (is (= 11 (:col r)))))
  (testing "mismatched delimiter reports both closing and opening locations"
    (let [r (cd/diagnose-delimiters "(defn f [x] (+ x 1])")]
      (is (false? (:ok? r)))
      (is (= :mismatch (:kind r)))
      (is (= 1 (:line r)))
      (is (= 19 (:col r)))
      (is (= {:delim \( :line 1 :col 13} (:opened-at r)))))
  (testing "unclosed string literal reports opening line and col"
    (let [r (cd/diagnose-delimiters "(def s \"hello\nworld)")]
      (is (false? (:ok? r)))
      (is (= :unclosed-string (:kind r)))
      (is (= 1 (:line r)))
      (is (= 8 (:col r))))))

(deftest parse-check-clojure-wires-enriched-location-and-caret-snippet
  (let [r (repl/parse-check-clojure "(defn f [x]\n  (+ x 1)))")]
    (is (false? (:ok? r)))
    (is (= :extra-close (:kind r)))
    (is (= 2 (:line r)))
    (is (= 11 (:col r)))
    (is (str/includes? (:error r) "line 2, col 11"))
    (is (str/includes? (:context r) "^")))
  (let [ok (repl/parse-check-clojure "(defn f [x] (+ x 1))")]
    (is (true? (:ok? ok)))
    (is (= 1 (:forms ok)))))
