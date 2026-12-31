(ns bb-agent.tool.file-write-batch-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.tool.file-io :as fio]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-dir [f]
  (let [dir (fs/create-temp-dir {:prefix "theseus-write-batch-"})]
    (try
      (with-redefs [config/home (constantly (str dir))]
        (f dir))
      (finally
        (fs/delete-tree dir)))))

(deftest batch-write-creates-three-files-with-aliases-and-dirs
  (with-tmp-dir
    (fn [dir]
      (let [f1 (str (fs/path dir "alpha" "one.txt"))
            f2 (str (fs/path dir "beta" "two.txt"))
            f3 (str (fs/path dir "gamma" "three.clj"))
            res (fio/write-file!
                 {:create-dirs? true
                  :cwd (str dir)
                  :files [{:path f1 :content "first file\n"}
                          {:file_path f2 :text "second file\n"}
                          {"file_path" f3 "text" "(ns gamma.three)\n(def x 42)\n"}]})]
        (is (= :ok (:status res)))
        (is (true? (:batch? res)))
        (is (= 3 (:count res)))
        (is (= 3 (count (:files res))))
        (is (= "first file\n" (slurp f1)))
        (is (= "second file\n" (slurp f2)))
        (is (= "(ns gamma.three)\n(def x 42)\n" (slurp f3)))))))

(deftest batch-write-stops-on-clojure-syntax-error-mid-batch
  (with-tmp-dir
    (fn [dir]
      (let [f1 (str (fs/path dir "ok.clj"))
            f2 (str (fs/path dir "broken.clj"))
            f3 (str (fs/path dir "never.clj"))
            res (fio/write-file!
                 {:create-dirs? true
                  :cwd (str dir)
                  :files [{:path f1 :content "(ns ok)\n(defn hi [] :ok)\n"}
                          {:path f2 :content "(ns broken\n(defn oops ["}
                          {:path f3 :content "(ns never)\n"}]})]
        (is (= :error (:status res)))
        (is (true? (:batch? res)))
        (is (= 1 (:failed-index res)))
        (is (= 1 (count (:applied res))))
        (is (= :error (get-in res [:failed :status])))
        (is (str/includes? (:error/message res) "Batch write failed on"))
        (is (fs/exists? f1))
        (is (not (fs/exists? f2)))
        (is (not (fs/exists? f3)))))))

(deftest batch-write-runs-verify-cmd-once-after-all-files-land
  (with-tmp-dir
    (fn [dir]
      (let [f1 (str (fs/path dir "a.txt"))
            f2 (str (fs/path dir "b.txt"))
            marker (str (fs/path dir "verify-count.log"))
            cmd (str "test -f a.txt && test -f b.txt && echo ran >> " marker " && echo verified-ok")
            res (fio/write-file!
                 {:create-dirs? true
                  :cwd (str dir)
                  :verify_cmd cmd
                  :files [{:path f1 :content "A"}
                          {:path f2 :content "B"}]})]
        (is (= :ok (:status res)))
        (is (true? (:batch? res)))
        (is (= 2 (:count res)))
        (is (true? (:verify/ok? res)))
        (is (= 0 (:verify/exit res)))
        (is (integer? (:verify/ms res)))
        (is (>= (:verify/ms res) 0))
        (is (str/includes? (:verify/output res) "verified-ok"))
        (testing "verify_cmd ran exactly once"
          (is (= ["ran"] (str/split-lines (slurp marker)))))))))

(deftest batch-write-rejects-empty-files-vector
  (let [res (fio/write-file! {:files []})]
    (is (= :error (:status res)))
    (is (= "write_file :files must be a non-empty array of file objects"
           (:error/message res)))))

(deftest batch-write-caps-at-twelve-items-and-supports-string-files-key
  (with-tmp-dir
    (fn [dir]
      (let [items (mapv (fn [i]
                          {:path (str (fs/path dir (str "f-" i ".txt")))
                           :content (str "n=" i)})
                        (range 15))
            res (fio/write-file! {"files" items :cwd (str dir)})]
        (is (= :ok (:status res)))
        (is (= 12 (:count res)))
        (is (fs/exists? (fs/path dir "f-11.txt")))
        (is (not (fs/exists? (fs/path dir "f-12.txt"))))))))
