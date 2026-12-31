(ns bb-agent.tool.file-edit-test
  (:require [babashka.fs :as fs]
            [bb-agent.tool.file-edit :as fe]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private expected-missing-path-hint
  ;; The actionable half of the message: what to pass instead. The surrounding
  ;; wording belongs to the source; this hint is the contract the caller reads.
  (str "pass {:files [{:path \"src/foo.clj\" :old_text \"...\" :new_text \"...\"}]}"))

(deftest batch-items-normalize-path-aliases
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-fe-alias-"}))]
    (try
      (let [f-file-path (str (fs/path dir "a.txt"))
            f-filepath (str (fs/path dir "b.txt"))
            f-target (str (fs/path dir "c.txt"))
            f-str-file-path (str (fs/path dir "d.txt"))
            f-content (str (fs/path dir "e.txt"))]
        (spit f-file-path "one")
        (spit f-filepath "two")
        (spit f-target "three")
        (spit f-str-file-path "four")

        (let [res (fe/edit-file!
                   {:files [{:file_path f-file-path :old_text "one" :new_text "ONE"}
                            {:filepath f-filepath :old_text "two" :new_text "TWO"}
                            {:target f-target :old_text "three" :new_text "THREE"}
                            {"file_path" f-str-file-path :old_text "four" :new_text "FOUR"}
                            {:file_path f-content :content "FIVE"}]})]
          (is (= :ok (:status res)) (:error/message res))
          (is (true? (:batch? res)))
          (is (= 5 (:count res)))
          (is (= "ONE" (slurp f-file-path)))
          (is (= "TWO" (slurp f-filepath)))
          (is (= "THREE" (slurp f-target)))
          (is (= "FOUR" (slurp f-str-file-path)))
          (is (= "FIVE" (slurp f-content)))))

      (testing "blank :path falls through to non-blank alias on the same item"
        (let [f-fallback (str (fs/path dir "fallback.txt"))]
          (spit f-fallback "before")
          (let [res (fe/edit-file!
                     {:files [{:path "   " :file_path f-fallback :old_text "before" :new_text "after"}]})]
            (is (= :ok (:status res)) (:error/message res))
            (is (= "after" (slurp f-fallback))))))
      (finally
        (fs/delete-tree dir)))))

(deftest batch-outer-path-propagates-to-files-items
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-fe-parent-"}))]
    (try
      (testing "outer :path propagates to :edits item"
        (let [f (str (fs/path dir "edits.txt"))]
          (spit f "alpha beta")
          (let [res (fe/edit-file!
                     {:path f
                      :files [{:edits [{:old_text "alpha" :new_text "ALPHA"}
                                       {:old_text "beta" :new_text "BETA"}]}]})]
            (is (= :ok (:status res)) (:error/message res))
            (is (= "ALPHA BETA" (slurp f))))))

      (testing "outer :file_path propagates to :old_text/:new_text and :edits items"
        (let [f (str (fs/path dir "parent-fp.txt"))]
          (spit f "hello world")
          (let [res (fe/edit-file!
                     {:file_path f
                      :files [{:old_text "hello" :new_text "HI"}
                              {:edits [{:old_text "world" :new_text "WORLD"}]}]})]
            (is (= :ok (:status res)) (:error/message res))
            (is (= "HI WORLD" (slurp f))))))

      (testing "outer :file_path propagates to :text write item"
        (let [f (str (fs/path dir "parent-text.txt"))
              res (fe/edit-file!
                   {:file_path f
                    :files [{:text "written via text"}]})]
          (is (= :ok (:status res)) (:error/message res))
          (is (= "written via text" (slurp f)))))

      (testing "item-level path overrides outer path"
        (let [f-outer (str (fs/path dir "outer.txt"))
              f-item (str (fs/path dir "item.txt"))]
          (spit f-outer "keep")
          (spit f-item "change")
          (let [res (fe/edit-file!
                     {:path f-outer
                      :files [{:file_path f-item :old_text "change" :new_text "changed"}]})]
            (is (= :ok (:status res)) (:error/message res))
            (is (= "keep" (slurp f-outer)))
            (is (= "changed" (slurp f-item))))))
      (finally
        (fs/delete-tree dir)))))

(deftest batch-missing-path-returns-actionable-hint
  (testing "item with :old_text/:new_text and no path anywhere"
    (let [res (fe/edit-file! {:files [{:old_text "a" :new_text "b"}]})]
      (is (= :error (:status res)) "no row applied, so the batch is an error")
      (is (= 0 (:failed-index res)))
      (is (true? (:batch? res)))
      (is (str/includes? (:error/message res) "item #0"))
      (is (str/includes? (:error/message res) "[:new_text :old_text]"))
      (is (str/includes? (:error/message res) expected-missing-path-hint))))

  (testing "item with :edits and blank outer :path"
    (let [res (fe/edit-file! {:path "   " :files [{:edits [{:old_text "a" :new_text "b"}]}]})]
      (is (= :error (:status res)) "no row applied, so the batch is an error")
      (is (= 0 (:failed-index res)))
      (is (str/includes? (:error/message res) "item #0"))
      (is (str/includes? (:error/message res) "[:edits]"))
      (is (str/includes? (:error/message res) expected-missing-path-hint))))

  (testing "later missing-path item reports correct index and does not mention generic requires :path"
    (let [dir (str (fs/create-temp-dir {:prefix "theseus-fe-idx-"}))]
      (try
        (let [f (str (fs/path dir "first.txt"))]
          (spit f "aaa")
          (let [res (fe/edit-file! {:files [{:path f :old_text "aaa" :new_text "bbb"}
                                            {:content "orphan"}]})]
            (is (= :partial (:status res))
                "one row applied and one failed is :partial, not a bare :error")
            (is (= 1 (:failed-index res)))
            (is (= 1 (:applied-count res)))
            (is (str/includes? (:error/message res) "item #1"))
            (is (str/includes? (:error/message res) "[:content]"))
            (is (str/includes? (:error/message res) "1 of 2"))
            (is (not (str/includes? (:error/message res) "edit_file requires :path")))))
        (finally
          (fs/delete-tree dir))))))

(deftest single-file-edit-normalizes-path-aliases
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-fe-single-alias-"}))]
    (try
      (testing "search-replace edits accept :file_path, :filepath, :target, and \"file_path\""
        (let [f-file-path (str (fs/path dir "a.txt"))
              f-filepath (str (fs/path dir "b.txt"))
              f-target (str (fs/path dir "c.txt"))
              f-str-file-path (str (fs/path dir "d.txt"))]
          (spit f-file-path "one")
          (spit f-filepath "two")
          (spit f-target "three")
          (spit f-str-file-path "four")

          (let [r1 (fe/edit-file! {:file_path f-file-path :old_text "one" :new_text "ONE"})
                r2 (fe/edit-file! {:filepath f-filepath :old_text "two" :new_text "TWO"})
                r3 (fe/edit-file! {:target f-target :old_text "three" :new_text "THREE"})
                r4 (fe/edit-file! {"file_path" f-str-file-path :old_text "four" :new_text "FOUR"})]
            (is (= :ok (:status r1)) (:error/message r1))
            (is (= :ok (:status r2)) (:error/message r2))
            (is (= :ok (:status r3)) (:error/message r3))
            (is (= :ok (:status r4)) (:error/message r4))
            (is (= "ONE" (slurp f-file-path)))
            (is (= "TWO" (slurp f-filepath)))
            (is (= "THREE" (slurp f-target)))
            (is (= "FOUR" (slurp f-str-file-path))))))

      (testing ":content writes accept :file_path, :filepath, :target, and \"file_path\""
        (let [f-file-path (str (fs/path dir "w-a.txt"))
              f-filepath (str (fs/path dir "w-b.txt"))
              f-target (str (fs/path dir "w-c.txt"))
              f-str-file-path (str (fs/path dir "w-d.txt"))
              r1 (fe/edit-file! {:file_path f-file-path :content "W1"})
              r2 (fe/edit-file! {:filepath f-filepath :content "W2"})
              r3 (fe/edit-file! {:target f-target :content "W3"})
              r4 (fe/edit-file! {"file_path" f-str-file-path :content "W4"})]
          (is (= :ok (:status r1)) (:error/message r1))
          (is (= :ok (:status r2)) (:error/message r2))
          (is (= :ok (:status r3)) (:error/message r3))
          (is (= :ok (:status r4)) (:error/message r4))
          (is (= "W1" (slurp f-file-path)))
          (is (= "W2" (slurp f-filepath)))
          (is (= "W3" (slurp f-target)))
          (is (= "W4" (slurp f-str-file-path)))))

      (testing "blank :path falls through to non-blank alias on single-file edit"
        (let [f-fallback (str (fs/path dir "single-fallback.txt"))]
          (spit f-fallback "before")
          (let [res (fe/edit-file! {:path "   " :file_path f-fallback :old_text "before" :new_text "after"})]
            (is (= :ok (:status res)) (:error/message res))
            (is (= "after" (slurp f-fallback))))))
      (finally
        (fs/delete-tree dir)))))
