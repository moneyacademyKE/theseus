(ns bb-agent.v174-multi-edit-and-search-context-test
  "ADR 0090 (v1.74.0): Atomic multi-edit (`edit_file :edits`), `search`
   `:context_lines` and `:case_insensitive`, and advertised tool schemas."
  (:require [babashka.fs :as fs]
            [bb-agent.tool.file :as tool-file]
            [bb-agent.tools :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- call-edit [args]
  ((get tool-file/handlers "edit_file") args))

(defn- call-search [args]
  ((get tool-file/handlers "search") args))

(deftest search-continuation-covers-the-result-set
  (let [tmp (fs/create-temp-dir {:prefix "theseus-search-pages-"})]
    (try
      (let [f (fs/path tmp "many.log")
            run (fn [path args] (call-search (merge {:path (str path) :query "hit"} args)))
            lines (mapv #(+ 2 (* 3 %)) (range 57))
            names (mapv #(format "unit-%02d.txt" %) (range 54))]
        (spit (str f) (apply str (repeat 57 "before\nHit\nafter\n")))
        (doseq [name (rseq names)] (spit (str (fs/path tmp name)) "hit\nhit\n"))
        (testing "the default limit and continuation recover all lines with context"
          (let [args {:case_insensitive true :context_lines 1}
                a (run f args)
                b (run f (assoc args :offset 50))]
            (is (= [:ok :ok] (mapv :status [a b])))
            (is (= [50 7] (mapv (comp count :matches) [a b])))
            (is (= [50 nil] (mapv :next-offset [a b])))
            (is (= [true nil] (mapv :truncated? [a b])))
            (is (= lines (mapv :line/number (concat (:matches a) (:matches b)))))
            (is (= [{:line/number 151 :line/text "before"}]
                   (:context/before (first (:matches b)))))
            (is (empty? (:matches (run f (assoc args :offset 57)))))))
        (testing "files-only offsets count paths, not matching lines"
          (let [args {:files_only true :glob "*.txt"}
                a (run tmp args)
                b (run tmp (assoc args :offset 50))]
            (is (= [:ok :ok] (mapv :status [a b])))
            (is (= [50 4] (mapv (comp count :files) [a b])))
            (is (= [50 nil] (mapv :next-offset [a b])))
            (is (= names (mapv (comp str fs/file-name) (concat (:files a) (:files b)))))))
        (testing "small regex pages and directory line positions use the same continuation contract"
          (let [small (run f {:regex true :case_insensitive true :max_results 2 :offset 2})
                crossing (run tmp {:glob "*.txt" :max_results 2 :offset 1})]
            (is (= [8 11] (mapv :line/number (:matches small))))
            (is (= 4 (:next-offset small)))
            (is (= [["unit-00.txt" 2] ["unit-01.txt" 1]]
                   (mapv (juxt (comp str fs/file-name :path) :line/number) (:matches crossing))))
            (is (= 3 (:next-offset crossing)))))
        (testing "invalid bounds are rejected, >50 max_results clamps cleanly, and an exhausted page is not a case mismatch"
          (doseq [args [{:offset -1} {:offset "bad"} {:offset 1.5} {:max_results 0}]]
            (is (= :error (:status (run f args))) (pr-str args)))
          (let [clamped (run f {:case_insensitive true :max_results 51})]
            (is (= :ok (:status clamped)))
            (is (true? (:clamped-max-results? clamped)))
            (is (= 50 (count (:matches clamped))))
            (is (true? (:truncated? clamped))))
          (is (nil? (:hint (run f {:offset 1}))))
          (is (some? (:hint (run f {}))))))
      (finally (fs/delete-tree tmp)))))

(deftest edit-file-atomic-multi-edit-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v174-multiedit-"})]
    (try
      (let [f (fs/path tmp "sample.clj")]
        (spit (str f)
              (str "(ns demo.core)\n\n"
                   "(def a 1)\n"
                   "(def b 2)\n"
                   "(def c 3)\n"))

        (testing "applies multiple disjoint edits atomically in one call"
          (let [res (call-edit {:path (str f)
                                :edits [{:old_text "(def a 1)" :new_text "(def a 10)"}
                                        {:old_text "(def c 3)" :new_text "(def c 30)"}]})]
            (is (= :ok (:status res)))
            (is (= :multi-edit (:mode res)))
            (is (= 2 (:edits-applied res)))
            (is (= 2 (:replacements res)))
            (is (= "(ns demo.core)\n\n(def a 10)\n(def b 2)\n(def c 30)\n"
                   (slurp (str f))))))

        (testing "rolls back all edits when a later edit fails and reports :edit-index"
          (let [before (slurp (str f))
                res (call-edit {:path (str f)
                                :edits [{:old_text "(def b 2)" :new_text "(def b 200)"}
                                        {:old_text "(def nonexistent 999)" :new_text "(def z 0)"}]})]
            (is (= :error (:status res)))
            (is (= 1 (:edit-index res)))
            (is (str/includes? (:error/message res) "Edit #2"))
            (is (= before (slurp (str f)))
                "first edit must NOT be written to disk when second edit fails")))

        (testing "rolls back all edits when combined result fails Clojure syntax check"
          (let [before (slurp (str f))
                res (call-edit {:path (str f)
                                :edits [{:old_text "(def a 10)" :new_text "(def a 11)"}
                                        {:old_text "(def c 30)" :new_text "(def c 30"}]})]
            (is (= :error (:status res)))
            (is (str/includes? (:error/message res) "invalid Clojure syntax"))
            (is (= before (slurp (str f))))))

        (testing "rejects empty :edits vector and net no-op batches"
          (let [empty-res (call-edit {:path (str f) :edits []})
                noop-res (call-edit {:path (str f)
                                     :edits [{:old_text "(def b 2)" :new_text "(def b 9)"}
                                             {:old_text "(def b 9)" :new_text "(def b 2)"}]})]
            (is (= :error (:status empty-res)))
            (is (= :error (:status noop-res)))
            (is (true? (:no-op? noop-res))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest edit-file-multi-edit-preserves-crlf-and-bom-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v174-crlf-"})]
    (try
      (let [f (fs/path tmp "win.txt")]
        (spit (str f) "\uFEFFalpha\r\nbeta\r\ngamma\r\n")
        (let [res (call-edit {:path (str f)
                              :edits [{:old_text "alpha" :new_text "ALPHA"}
                                      {:old_text "gamma" :new_text "GAMMA"}]})]
          (is (= :ok (:status res)))
          (is (= "\uFEFFALPHA\r\nbeta\r\nGAMMA\r\n" (slurp (str f))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest search-context-lines-and-case-insensitive-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v174-search-"})]
    (try
      (let [f (fs/path tmp "notes.txt")]
        (spit (str f)
              (str "line 1 header\n"
                   "line 2 setup\n"
                   "line 3 [TargetToken] here\n"
                   "line 4 follow\n"
                   "line 5 footer\n"))

        (testing "default search omits :context/before and :context/after"
          (let [res (call-search {:path (str f) :query "[TargetToken]"})
                m (first (:matches res))]
            (is (= :ok (:status res)))
            (is (= 3 (:line/number m)))
            (is (not (contains? m :context/before)))
            (is (not (contains? m :context/after)))))

        (testing ":context_lines returns bounded 1-based before/after lines"
          (let [res (call-search {:path (str f) :query "[TargetToken]" :context_lines 2})
                m (first (:matches res))]
            (is (= :ok (:status res)))
            (is (= 2 (:context-lines res)))
            (is (= [{:line/number 1 :line/text "line 1 header"}
                    {:line/number 2 :line/text "line 2 setup"}]
                   (:context/before m)))
            (is (= [{:line/number 4 :line/text "line 4 follow"}
                    {:line/number 5 :line/text "line 5 footer"}]
                   (:context/after m)))))

        (testing ":case_insensitive works for both literal (with regex metachars) and regex queries"
          (let [lit-miss (call-search {:path (str f) :query "[targettoken]"})
                lit-hit (call-search {:path (str f) :query "[targettoken]" :case_insensitive true})
                re-hit (call-search {:path (str f) :query "target.*here" :regex true :case_insensitive true})]
            (is (empty? (:matches lit-miss)))
            (is (= 1 (count (:matches lit-hit))))
            (is (= 3 (:line/number (first (:matches lit-hit)))))
            (is (= 1 (count (:matches re-hit))))))

        (testing "invalid :context_lines returns an actionable error"
          (let [res (call-search {:path (str f) :query "line" :context_lines "not-a-num"})]
            (is (= :error (:status res))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest tools-schema-exposes-multi-edit-and-search-ergonomics-test
  (let [by-name (into {} (map (fn [d] [(get-in d [:function :name]) (:function d)])
                              tools/definitions))
        edit-props (get-in by-name ["edit_file" :parameters :properties])
        edit-req (set (get-in by-name ["edit_file" :parameters :required]))
        search-props (get-in by-name ["search" :parameters :properties])]
    (is (contains? edit-props "edits"))
    (is (contains? edit-props "files"))
    (is (empty? edit-req) "path is one of two accepted shapes (single or batched), so it is not unconditionally required")
    (is (contains? search-props "context_lines"))
    (is (contains? search-props "case_insensitive"))
    (is (= 50 (get-in search-props ["max_results" :maximum])))
    (is (= 0 (get-in search-props ["offset" :minimum])))))
