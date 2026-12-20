(ns bb-agent.v1115-edit-search-ergonomics-test
  "Red/Green TDD suite for v1.115.0 (ADR 0126 — Pillar B coding-agent ergonomics):
   1. Fuzzy-line edit_file preserves file block indentation delta (both under-indented and over-indented old_text)
   2. Failed edit_file miss returns a 5-line numbered :nearest-context window around :nearest-line
   3. Case-sensitive search returning 0 matches attaches :hint + :case-insensitive-files when CI matches exist"
  (:require [babashka.fs :as fs]
            [bb-agent.tool.file :as tf]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp [prefix f]
  (let [d (str (fs/create-temp-dir {:prefix prefix}))]
    (try (f d)
         (finally (fs/delete-tree (fs/path d))))))

(deftest fuzzy-edit-preserves-indentation-delta-test
  (testing "under-indented old_text (2 spaces vs file 4 spaces) re-indents new_text to 4 spaces"
    (with-tmp "theseus-v1115-indent-"
      (fn [dir]
        (let [f (str (fs/path dir "demo.py"))]
          (spit f (str "class Foo:\n"
                       "    def bar(self, x):\n"
                       "        return x + 1\n"))
          (let [res ((get tf/handlers "edit_file")
                     {:path f
                      :old_text "  def bar(self, x):\n      return x + 1"
                      :new_text "  def bar(self, x):\n      return x + 2"})]
            (is (= :ok (:status res)) (pr-str res))
            (is (= :fuzzy-lines (:mode res)))
            (is (= (str "class Foo:\n"
                        "    def bar(self, x):\n"
                        "        return x + 2\n")
                   (slurp f))))))))
  (testing "over-indented old_text (6 spaces vs file 2 spaces) dedents new_text to 2 spaces"
    (with-tmp "theseus-v1115-dedent-"
      (fn [dir]
        (let [f (str (fs/path dir "demo.yaml"))]
          (spit f "root:\n  host: localhost\n  port: 8080\n")
          (let [res ((get tf/handlers "edit_file")
                     {:path f
                      :old_text "      host: localhost\n      port: 8080"
                      :new_text "      host: 127.0.0.1\n      port: 9090"})]
            (is (= :ok (:status res)) (pr-str res))
            (is (= "root:\n  host: 127.0.0.1\n  port: 9090\n"
                   (slurp f)))))))))

(deftest edit-file-miss-returns-multiline-numbered-context-test
  (testing "when old_text misses, edit_file returns a 5-line numbered :nearest-context window"
    (with-tmp "theseus-v1115-ctx-"
      (fn [dir]
        (let [f (str (fs/path dir "sample.clj"))]
          (spit f (str "(ns sample)\n"
                       "(def alpha 1)\n"
                       "(defn compute-total [items tax]\n"
                       "  (* (reduce + items) tax))\n"
                       "(def omega 9)\n"))
          (let [res ((get tf/handlers "edit_file")
                     {:path f
                      :old_text "(defn compute-total [items rate]\n  (+ items rate))"
                      :new_text "(defn compute-total [items] items)"})]
            (is (= :error (:status res)))
            (is (= 3 (:nearest-line res)))
            (is (string? (:nearest-context res)))
            (is (str/includes? (:nearest-context res) "2:"))
            (is (str/includes? (:nearest-context res) "3:"))
            (is (str/includes? (:nearest-context res) "4:"))
            (is (str/includes? (:error/message res) "3:"))))))))

(deftest search-zero-match-case-insensitive-recovery-hint-test
  (testing "case-sensitive search with 0 hits attaches :hint when case-insensitive matches exist"
    (with-tmp "theseus-v1115-search-"
      (fn [dir]
        (spit (str (fs/path dir "config.clj")) "(defn ParseConfig [m] m)\n")
        (let [res ((get tf/handlers "search") {:path dir :query "parseconfig"})]
          (is (= :ok (:status res)))
          (is (empty? (:matches res)))
          (is (string? (:hint res)))
          (is (str/includes? (:hint res) "case_insensitive=true"))
          (is (= 1 (count (:case-insensitive-files res)))))
        ;; When exact match succeeds, no :hint is attached
        (let [res-hit ((get tf/handlers "search") {:path dir :query "ParseConfig"})]
          (is (= :ok (:status res-hit)))
          (is (= 1 (count (:matches res-hit))))
          (is (nil? (:hint res-hit))))))))

(deftest search-zero-match-detects-regex-identifier-and-files-only-misses
  (with-tmp "theseus-v2150-search-"
    (fn [dir]
      (let [f (str (fs/path dir "sample.clj"))
            search-fn (get tf/handlers "search")]
        (spit f "(ns demo.taste-loop)\n(defn AlphaBeta [] :ok)\n")
        (let [r-re (search-fn {:path dir :query "Alpha|Gamma"})
              r-id (search-fn {:path dir :query "taste_loop"})
              r-fo (search-fn {:path dir :query "alphabeta" :files_only true})]
          (is (= [f] (:regex-files r-re)))
          (is (str/includes? (:hint r-re) "regex=true"))
          (is (= "taste-loop" (:alternate-query r-id)))
          (is (= [f] (:alternate-identifier-files r-id)))
          (is (str/includes? (:hint r-id) "taste-loop"))
          (is (= [f] (:case-insensitive-files r-fo)))
          (is (str/includes? (:hint r-fo) "case_insensitive=true")))))))
