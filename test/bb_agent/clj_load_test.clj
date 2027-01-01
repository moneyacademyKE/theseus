(ns bb-agent.clj-load-test
  "Verification suite for bd-978f: a Clojure file that parses but cannot load
   must be refused at the write seam, not only at the delimiter gate."
  (:require [babashka.fs :as fs]
            [bb-agent.clj-load :as clj]
            [bb-agent.config :as config]
            [bb-agent.tool.file-edit :as fe]
            [bb-agent.tool.file-io :as fio]
            [bb-agent.tool.file-write :as fw]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private incident-source
  (str "(ns demo.core)\n"
       "(defn live-kernels? \"does the native path load\" (every? (fn [k] true) (keys k)))\n"))

(def ^:private fixed-source
  (str "(ns demo.core)\n"
       "(defn live-kernels? [] (every? (fn [k] true) (keys k)))\n"))

(defn- with-tmp-dir [f]
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-clj-load-"}))]
    (try
      (with-redefs [config/home (constantly dir)]
        (f dir))
      (finally
        (fs/delete-tree dir)))))

(deftest load-check-refuses-the-incident-form
  (testing "the form that cost a turn is refused and named"
    (let [r (clj/load-check incident-source)]
      (is (false? (:ok? r)))
      (is (str/includes? (:error r) "will not load"))))
  (testing "the same source with a parameter vector loads"
    (is (true? (:ok? (clj/load-check fixed-source)))))
  (testing "a variadic parameter vector is legal"
    (is (true? (:ok? (clj/load-check "(defn f [& args] args)")))))
  (testing "a local named def is not a def missing its symbol"
    (is (true? (:ok? (clj/load-check "(let [def (some? x)] def)"))))))

(deftest syntax-check-content-refuses-unloadable-and-says-so
  (let [r (fio/syntax-check-content "demo.clj" incident-source)]
    (is (false? (:ok? r)))
    (is (= :unloadable (:reason r)))
    (is (not (str/includes? (fio/syntax-refusal-message "demo.clj" r) "invalid syntax"))))
  (testing "a delimiter fault still reads as a syntax fault"
    (let [r (fio/syntax-check-content "demo.clj" "(defn f [x] (+ x 1])")]
      (is (false? (:ok? r)))
      (is (nil? (:reason r))))))

(deftest write-file-refuses-an-unloadable-namespace
  (with-tmp-dir
    (fn [dir]
      (let [f (str (fs/path dir "broken.clj"))
            res (fw/write-file! {:path f :content incident-source})]
        (is (= :error (:status res)) (str (:error/message res)))
        (is (str/includes? (:error/message res) "will not load"))
        (is (not (fs/exists? f)))))))

(deftest write-file-batch-refuses-an-unloadable-namespace
  (with-tmp-dir
    (fn [dir]
      (let [f1 (str (fs/path dir "ok.clj"))
            f2 (str (fs/path dir "broken.clj"))
            res (fw/write-file! {:create-dirs? true
                                  :cwd dir
                                  :files [{:path f1 :content "(ns ok)\n(defn hi [] :ok)\n"}
                                          {:path f2 :content incident-source}]})]
        (is (= :error (:status res)) (str (:error/message res)))
        (is (not (fs/exists? f2)))))))

(deftest edit-file-refuses-an-unloadable-namespace
  (with-tmp-dir
    (fn [dir]
      (testing "the whole-file content door"
        (let [f (str (fs/path dir "whole.clj"))
              res (fe/edit-file! {:path f :content incident-source})]
          (is (= :error (:status res)) (str (:error/message res)))
          (is (str/includes? (:error/message res) "will not load"))
          (is (not (fs/exists? f)))))
      (testing "the anchor-edit door"
        (let [f (str (fs/path dir "anchor.clj"))]
          (spit f "(ns demo.core)\n(defn f [] 1)\n")
          (let [res (fe/edit-file! {:path f
                                    :old_text "(defn f [] 1)"
                                    :new_text "(defn f \"doc\" (every? (fn [k] true) (keys k)))"})]
            (is (= :error (:status res)) (str (:error/message res)))
            (is (str/includes? (:error/message res) "will not load"))
            (is (str/includes? (slurp f) "(defn f [] 1)"))))))))
