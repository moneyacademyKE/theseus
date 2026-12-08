(ns bb-agent.v193-search-and-list-files-fastpath-test
  "Red/green TDD suite for v1.93.0 (ADR 0109):
   1. path/subtree-may-contain-secrets? soundly identifies when a directory walk
      can skip per-file realpath syscalls for non-symlink regular files.
   2. search and list_files preserve 100% symlink-secret blocking and binary
      file skipping on the fast path.
   3. search reads each file at most once and stops lazily at match cap."
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [bb-agent.config :as config]
            [bb-agent.tool :as tool]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.path :as tpath]
            [clojure.test :refer [deftest is testing]]))

(deftest subtree-may-contain-secrets-detects-overlap-and-short-circuits-normal-repos
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v193-proj-"}))
        fake-home (str (fs/create-temp-dir {:prefix "theseus-v193-home-"}))]
    (try
      (with-redefs [config/home (constantly fake-home)]
        (testing "isolated project dir outside config/home and user.home short-circuits to false"
          (is (false? (tpath/subtree-may-contain-secrets? tmp))))
        (testing "config/home and user.home / ~/.ssh / ~/.gnupg return true"
          (is (true? (tpath/subtree-may-contain-secrets? fake-home)))
          (is (true? (tpath/subtree-may-contain-secrets? (System/getProperty "user.home"))))
          (is (true? (tpath/subtree-may-contain-secrets? "~/.ssh")))
          (is (true? (tpath/subtree-may-contain-secrets? "~/.gnupg")))))
      (testing "rebound config/home inside project dir flips to true"
        (with-redefs [config/home (constantly tmp)]
          (is (true? (tpath/subtree-may-contain-secrets? tmp)))))
      (finally
        (fs/delete-tree tmp)
        (fs/delete-tree fake-home)))))

(deftest search-and-list-files-preserve-symlink-secret-blocking-on-fastpath
  (let [proj (str (fs/create-temp-dir {:prefix "theseus-v193-sym-proj-"}))
        fake-home (str (fs/create-temp-dir {:prefix "theseus-v193-sym-home-"}))
        secret-file (str (fs/path fake-home "config.edn"))
        src-dir (fs/path proj "src")
        ok-file (str (fs/path src-dir "ok.clj"))
        bin-file (str (fs/path src-dir "blob.bin"))
        sym-file (fs/path src-dir "leak.edn")]
    (try
      (fs/create-dirs src-dir)
      (spit secret-file "{:api-key \"needle-secret-value\"}\n")
      (spit ok-file "(def x \"needle-secret-value\")\n")
      (fs/write-bytes bin-file (.getBytes "abc\u0000needle-secret-value\n" "UTF-8"))
      (when (platform/symlinks-supported?)
        (fs/create-sym-link sym-file (fs/path secret-file)))
      (with-redefs [config/home (constantly fake-home)]
        (is (false? (tpath/subtree-may-contain-secrets? proj)))
        (let [s (tool/execute-tool-request {:tool/name "search"
                                            :tool/args {:path proj :query "needle-secret-value"}})
              sf (tool/execute-tool-request {:tool/name "search"
                                             :tool/args {:path proj :query "needle-secret-value" :files_only true}})
              lf (tool/execute-tool-request {:tool/name "list_files"
                                             :tool/args {:path proj}})]
          (is (= :ok (:status s)))
          (is (= [ok-file] (mapv :path (:matches s))))
          (is (= :ok (:status sf)))
          (is (= [ok-file] (:files sf)))
          (is (= :ok (:status lf)))
          (is (some #{"src/ok.clj"} (:files lf)))
          (is (not (some #{"src/leak.edn"} (:files lf))))))
      (finally
        (fs/delete-tree proj)
        (fs/delete-tree fake-home)))))

(deftest search-early-stops-at-cap-and-signals-truncated
  (let [proj (str (fs/create-temp-dir {:prefix "theseus-v193-cap-"}))]
    (try
      (dotimes [i 15]
        (spit (str (fs/path proj (format "f%02d.txt" i)))
              (apply str (repeat 10 "match-token-line\n"))))
      (let [res (tool/execute-tool-request {:tool/name "search"
                                            :tool/args {:path proj :query "match-token-line"}})]
        (is (= :ok (:status res)))
        (is (true? (:truncated? res)))
        (is (= common/max-search-results (count (:matches res)))))
      (finally
        (fs/delete-tree proj)))))
