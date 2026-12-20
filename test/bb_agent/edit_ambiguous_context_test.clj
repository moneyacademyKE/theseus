(ns bb-agent.edit-ambiguous-context-test
  "Verification suite for v2.11.0 (ADR 0212):
   `edit_file` ambiguous exact & fuzzy matches return bounded 3-line numbered
   context windows (`:match-contexts`) for single-turn disambiguation."
  (:require [babashka.fs :as fs]
            [bb-agent.tool.file-edit :as fe]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest edit-file-ambiguous-exact-and-fuzzy-matches-return-context-windows
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v2110-edit-"})
        f (str (fs/path tmp "demo.clj"))]
    (try
      (spit f "(defn alpha [x]\n  (+ x 1))\n\n(defn beta [x]\n  (+ x 1))\n")
      (testing "exact ambiguous match includes numbered context windows for both sites"
        (let [r (fe/edit-file! {:path f :old_text "(+ x 1)" :new_text "(+ x 2)"})]
          (is (= :error (:status r)))
          (is (= [2 5] (:match-lines r)))
          (is (string? (:match-contexts r)))
          (is (str/includes? (:match-contexts r) "1: (defn alpha [x]"))
          (is (str/includes? (:match-contexts r) "4: (defn beta [x]"))
          (is (str/includes? (:error/message r) "4: (defn beta [x]"))))
      (testing "fuzzy ambiguous match includes numbered context windows for both sites"
        (let [r (fe/edit-file! {:path f :old_text "    (+ x 1))" :new_text "    (+ x 2))"})]
          (is (= :error (:status r)))
          (is (= [2 5] (:match-lines r)))
          (is (string? (:match-contexts r)))
          (is (str/includes? (:match-contexts r) "1: (defn alpha [x]"))
          (is (str/includes? (:match-contexts r) "4: (defn beta [x]"))))
      (finally
        (fs/delete-tree tmp)))))
