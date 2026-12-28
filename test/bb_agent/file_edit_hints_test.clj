(ns bb-agent.file-edit-hints-test
  "Tests for edit_file Clojure/EDN syntax-refusal clj_edit hints and
   verify_cmd timing telemetry (:verify/ms)."
  (:require [babashka.fs :as fs]
            [bb-agent.tool-hints :as hints]
            [bb-agent.tool.file-edit :as fe]
            [bb-agent.tool.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest clojure-and-edn-syntax-refusal-includes-clj-edit-hint
  (let [tmp (fs/create-temp-dir {:prefix "theseus-fe-hints-"})
        clj-file (str (fs/path tmp "sample.clj"))
        edn-file (str (fs/path tmp "config.edn"))
        json-file (str (fs/path tmp "data.json"))]
    (try
      (spit clj-file "(defn add [a b]\n  (+ a b))\n")
      (spit edn-file "{:a 1 :b 2}\n")
      (spit json-file "{\"a\": 1}\n")

      (testing "Clojure syntax refusal keeps Refused: invalid prefix, adds clj_edit hint, and classifies as :syntax-error"
        (let [res (fe/edit-file! {:path clj-file
                                  :old_text "(+ a b))"
                                  :new_text "(+ a b)"})
              msg (:error/message res)]
          (is (= :error (:status res)))
          (is (str/starts-with? msg "Refused: invalid Clojure syntax"))
          (is (str/includes? msg "clj_edit"))
          (is (str/includes? msg "replace_form"))
          (is (str/includes? msg "update_form"))
          (is (= :syntax-error (hints/classify-tool-failure msg)))))

      (testing "EDN syntax refusal keeps Refused: invalid prefix, adds clj_edit hint, and classifies as :syntax-error"
        (let [res (fe/edit-file! {:path edn-file
                                  :old_text ":b 2}"
                                  :new_text ":b 2"})
              msg (:error/message res)]
          (is (= :error (:status res)))
          (is (str/starts-with? msg "Refused: invalid EDN syntax"))
          (is (str/includes? msg "clj_edit"))
          (is (= :syntax-error (hints/classify-tool-failure msg)))))

      (testing "JSON syntax refusal does not recommend clj_edit"
        (let [res (fe/edit-file! {:path json-file
                                  :old_text "1}"
                                  :new_text "1"})
              msg (:error/message res)]
          (is (= :error (:status res)))
          (is (str/starts-with? msg "Refused: invalid JSON syntax"))
          (is (not (str/includes? msg "clj_edit")))
          (is (= :syntax-error (hints/classify-tool-failure msg)))))
      (finally
        (fs/delete-tree tmp)))))

(deftest verify-cmd-reports-non-negative-verify-ms
  (let [tmp (fs/create-temp-dir {:prefix "theseus-fe-vms-"})
        f1 (str (fs/path tmp "one.txt"))
        f2 (str (fs/path tmp "two.txt"))]
    (try
      (spit f1 "alpha\n")
      (spit f2 "beta\n")
      (with-redefs [proc/run-verify-cmd! (fn [_ _ _] {:ok? true :exit 0})]
        (testing "batch edit_file with verify_cmd reports non-negative :verify/ms"
          (let [res (fe/edit-file! {:files [{:path f1 :old_text "alpha" :new_text "ALPHA"}
                                            {:path f2 :old_text "beta" :new_text "BETA"}]
                                    :verify_cmd "echo ok"})]
            (is (= :ok (:status res)))
            (is (true? (:batch? res)))
            (is (= {:ok? true :exit 0} (:verify res)))
            (is (integer? (:verify/ms res)))
            (is (not (neg? (:verify/ms res))))))

        (testing "single edit_file with verify_cmd also reports non-negative :verify/ms"
          (let [res (fe/edit-file! {:path f1
                                    :old_text "ALPHA"
                                    :new_text "alpha2"
                                    :verify_cmd "echo ok"})]
            (is (= :ok (:status res)))
            (is (= {:ok? true :exit 0} (:verify res)))
            (is (integer? (:verify/ms res)))
            (is (not (neg? (:verify/ms res))))))

        (testing "batch edit_file without verify_cmd omits :verify/ms"
          (let [res (fe/edit-file! {:files [{:path f2 :old_text "BETA" :new_text "beta2"}]})]
            (is (= :ok (:status res)))
            (is (not (contains? res :verify/ms))))))
      (finally
        (fs/delete-tree tmp)))))
