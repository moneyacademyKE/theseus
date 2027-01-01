(ns bb-agent.clj-delims-test
  "Verification suite for v2.8.0 (ADR 0209):
   Lexical Clojure delimiter diagnostics & numbered caret snippets wired into
   `repl/parse-check-clojure`."
  (:require [babashka.fs :as fs]
            [bb-agent.clj-delims :as cd]
            [bb-agent.parse-check :as pc]
            [bb-agent.repl :as repl]
            [bb-agent.tool.file-io :as fio]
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

(deftest alias-resolution-is-not-a-syntax-fault
  (testing "a declared alias resolves, so ::alias/kw is never a delimiter fault"
    (is (= {:ok? true}
           (fio/syntax-check-content
            "demo.clj"
            "(ns demo.core\n  (:require [bb-agent.tool.common :as common]))\n(def x ::common/invalid)\n"))))
  (testing "an undeclared alias parses too: name resolution is require's job, not the gate's"
    (is (= {:ok? true}
           (fio/syntax-check-content
            "demo.clj"
            "(ns demo.core)\n(def y ::nope/missing)\n"))))
  (testing "a string literal that names a delimiter fault is not itself one"
    (is (= {:ok? true}
           (fio/syntax-check-content
            "fixture.clj"
            "(def msg \"Unclosed ( at line 3\")\n(def q (str \"a\" (char 34)))\n"))))
  (testing "declared-aliases reads the ns form, including bare self-aliasing clauses"
    (is (= '{common bb-agent.tool.common, clojure.string clojure.string}
           (pc/declared-aliases
            "(ns d.core\n  (:require [bb-agent.tool.common :as common] [clojure.string]))")))
    (is (= {} (pc/declared-aliases "(defn f [] 1)")))
    (is (= {} (pc/declared-aliases nil))))
  (testing "resolve-alias prefers the declaration, else the placeholder, and never throws"
    (let [al (pc/declared-aliases "(ns d (:require [a.b :as c]))")]
      (is (= 'a.b (pc/resolve-alias al 'c)))
      (is (= 'bb-agent.parse-check.probe (pc/resolve-alias al 'zz)))
      (is (= 'bb-agent.parse-check.probe (pc/resolve-alias {} 'anything)))))
  (testing "parse-all still throws when the source genuinely is not readable Clojure"
    (is (thrown? Exception (pc/parse-all "(defn f [x]")))))

(deftest the-file-that-triggered-this-refusal-now-parses-clean
  (let [candidates ["src/bb_agent/tool/file_search.clj"
                    "theseus/src/bb_agent/tool/file_search.clj"]
        p (first (filter fs/exists? candidates))]
    (is (some? p) "run from the repo root so the shipping receipt resolves")
    (when p
      (is (= {:ok? true} (fio/syntax-check-content p (slurp p)))))))

(deftest real-delimiter-faults-still-refuse-through-the-fixed-gate
  (testing "extra closing paren is still refused with location and caret snippet"
    (let [r (repl/parse-check-clojure "(defn f [x]\n  (+ x 1)))")]
      (is (false? (:ok? r)))
      (is (= :extra-close (:kind r)))
      (is (= 2 (:line r)))
      (is (= 11 (:col r)))
      (is (str/includes? (:error r) "line 2, col 11"))
      (is (str/includes? (:context r) "^"))))
  (testing "lenient aliases do not paper over an unclosed paren in the same source"
    (let [r (repl/parse-check-clojure "(ns d (:require [a.b :as c]))\n(def x ::c/y (foo")]
      (is (false? (:ok? r)))
      (is (= :unclosed (:kind r)))))
  (testing "the pre-write gate refuses a malformed doc end to end"
    (is (false? (:ok? (fio/syntax-check-content "bad.clj" "(defn f [x] (+ x 1])"))))))
