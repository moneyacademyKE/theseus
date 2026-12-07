(ns bb-agent.v190-repo-map-file-outline-test
  "v1.90.0 (ADR 0106) Red/Green TDD tests:
   1. repo_map on a single file returns :mode :file-outline with exact 1-based
      line numbers for both public and private symbols, plus :ns and :deps.
   2. repo_map with :file and :include_tests true discovers paired test files
      via find-related-tests.
   3. Single-file outline refuses protected secret paths and binary files."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.tool :as tool]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [prefix]
  (str (fs/create-temp-dir {:prefix (str "theseus-v190-" prefix "-")})))

(deftest repo-map-single-file-outline-returns-line-numbers-and-related-tests
  (testing "passing a regular file path returns line-numbered public+private symbols and deps"
    (let [root (tmp-dir "outline")
          src-file (str (fs/path root "src" "app" "core.clj"))
          test-file (str (fs/path root "test" "app" "core_test.clj"))]
      (try
        (fs/create-dirs (fs/path root "src" "app"))
        (fs/create-dirs (fs/path root "test" "app"))
        (spit src-file (str "(ns app.core\n"
                            "  (:require [clojure.string :as str]))\n\n"
                            "(defn- helper-fn [x]\n"
                            "  (str/trim x))\n\n"
                            "(defn public-api [s]\n"
                            "  (helper-fn s))\n"))
        (spit test-file (str "(ns app.core-test\n"
                             "  (:require [app.core :as c]\n"
                             "            [clojure.test :refer [deftest is]]))\n"
                             "(deftest ok (is (= \"a\" (c/public-api \" a \"))))\n"))
        ;; Direct single-file path
        (let [r (tool/execute-tool-request {:tool/name "repo_map"
                                            :tool/args {:path src-file}})]
          (is (= :ok (:status r)))
          (is (= :file-outline (:mode r)))
          (is (= "app.core" (:ns r)))
          (is (= ["clojure.string"] (:deps r)))
          (is (= 2 (count (:symbols r))))
          (is (= [{:kind :defn- :name "helper-fn" :line 4 :public? false}
                  {:kind :defn :name "public-api" :line 7 :public? true}]
                 (:symbols r)))
          (is (str/includes? (:output r) "L4 defn- helper-fn"))
          (is (str/includes? (:output r) "L7 defn public-api")))
        ;; Repo root + :file + :include_tests true
        (let [r (tool/execute-tool-request {:tool/name "repo_map"
                                            :tool/args {:path root
                                                        :file "src/app/core.clj"
                                                        :include_tests true}})]
          (is (= :ok (:status r)))
          (is (= :file-outline (:mode r)))
          (is (= ["test/app/core_test.clj"] (:related-tests r)))
          (is (str/includes? (:output r) "test/app/core_test.clj")))
        (finally
          (fs/delete-tree root))))))

(deftest repo-map-single-file-outline-guards-secrets-and-binaries
  (testing "refuses protected secret files and binary blobs"
    (let [home (tmp-dir "sec")
          secret-cfg (str (fs/path home "config.edn"))
          bin-file (str (fs/path home "blob.bin"))]
      (try
        (spit secret-cfg "{:providers {:openai {:api-key \"secret\"}}}\n")
        (fs/write-bytes bin-file (byte-array [0 1 2 3 0 4]))
        (with-redefs [config/home (constantly home)]
          (let [r-sec (tool/execute-tool-request {:tool/name "repo_map" :tool/args {:path secret-cfg}})
                r-bin (tool/execute-tool-request {:tool/name "repo_map" :tool/args {:path bin-file}})]
            (is (= :error (:status r-sec)))
            (is (false? (:executed? r-sec)))
            (is (= :error (:status r-bin)))
            (is (false? (:executed? r-bin)))))
        (finally
          (fs/delete-tree home))))))
