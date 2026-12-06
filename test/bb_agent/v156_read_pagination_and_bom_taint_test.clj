(ns bb-agent.v156-read-pagination-and-bom-taint-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.security :as sec]
            [bb-agent.tool :as tool]
            [bb-agent.tool.file :as tool-file]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v156-"})]
    (try
      (with-redefs [config/home (fn [] tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(deftest read-file-auto-paginates-large-files-without-marking-fully-read-test
  (testing "A 2500-line file auto-truncates at 2000 lines with pagination hint and does NOT mark fully-read"
    (with-temp-home
      (fn [tmp]
        (let [big (str (fs/path tmp "big.log"))
              small (str (fs/path tmp "small.txt"))
              dense (str (fs/path tmp "dense.json"))
              sid "v156-pag-1"
              cfg {:cwd (str tmp) :session/id sid :approval/mode :auto-all :hooks/enabled? false :repl/enforce false}]
          (spit big (str/join "\n" (map #(str "line-" (inc %)) (range 2500))))
          (spit small "hello\nworld\n")
          (spit dense (apply str (repeat 80000 "x")))
          ;; 1. 2500-line file auto-paginates at 2000 lines
          (let [r (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path big}} cfg)]
            (is (= :ok (:status r)))
            (is (true? (:truncated? r)))
            (is (= 1 (:start-line r)))
            (is (= 2000 (:end-line r)))
            (is (= 2500 (:total-lines r)))
            (is (string? (:pagination/hint r)))
            (is (not (tool-file/was-fully-read? sid big)))
            ;; write_file refuses overwrite because file was not read in full
            (let [w (tool/handle-tool-request {:tool/name "write_file" :tool/args {:path big :content "wipe"}} cfg)]
              (is (= :error (:status w)))
              (is (false? (:executed? w)))))
          ;; 2. Dense >64KB single-line file auto-truncates under 64KB
          (let [r-dense (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path dense}} cfg)]
            (is (= :ok (:status r-dense)))
            (is (true? (:truncated? r-dense)))
            (is (<= (count (:content r-dense)) 65536))
            (is (not (tool-file/was-fully-read? sid dense))))
          ;; 3. Normal small file returns full content and marks fully-read
          (let [r-small (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path small}} cfg)]
            (is (= :ok (:status r-small)))
            (is (nil? (:truncated? r-small)))
            (is (= "hello\nworld\n" (:content r-small)))
            (is (true? (tool-file/was-fully-read? sid small)))))))))

(deftest security-allows-leading-utf8-bom-and-flags-midtext-zero-width-test
  (testing "Byte-0 UTF-8 BOM does not false-trigger :zero-width-chars, while mid-text BOM and ZWSP still do"
    (let [clean-bom (sec/scan-injection "\uFEFF(ns win.bom)\n(def x 1)\n")
          mid-bom (sec/scan-injection "hello \uFEFF world")
          zwsp (sec/scan-injection "hello\u200Bworld")]
      (is (false? (:suspicious? clean-bom)))
      (is (= [] (:signals clean-bom)))
      (is (true? (:suspicious? mid-bom)))
      (is (contains? (set (:signals mid-bom)) :zero-width-chars))
      (is (true? (:suspicious? zwsp)))
      (is (contains? (set (:signals zwsp)) :zero-width-chars)))))
