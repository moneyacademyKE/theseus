(ns bb-agent.v178-list-files-and-search-files-only-test
  "ADR 0094 (v1.78.0): Native read-only `list_files` tool (depth/glob/ignore-pruned,
   secret-filtered, auto-approved, read-only mode allowed) and `search` `:files_only`."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.modes :as modes]
            [bb-agent.tool :as tool]
            [bb-agent.tool.common :as common]
            [bb-agent.tools :as tools]
            [clojure.test :refer [deftest is testing]]))

(deftest list-files-prunes-bounds-globs-and-hides-secrets-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v178-lf-"})]
    (try
      (fs/create-dirs (fs/path tmp "src" "deep" "nested" "very"))
      (fs/create-dirs (fs/path tmp ".git" "objects"))
      (fs/create-dirs (fs/path tmp "node_modules" "pkg"))
      (spit (str (fs/path tmp "README.md")) "hi\n")
      (spit (str (fs/path tmp "src" "a.clj")) "(ns a)\n")
      (spit (str (fs/path tmp "src" "deep" "b.clj")) "(ns b)\n")
      (spit (str (fs/path tmp "src" "deep" "nested" "very" "c.clj")) "(ns c)\n")
      (spit (str (fs/path tmp ".git" "objects" "o")) "blob\n")
      (spit (str (fs/path tmp "node_modules" "pkg" "x.js")) "js\n")
      (spit (str (fs/path tmp "config.edn")) "{:secret 1}\n")

      (with-redefs [config/home (constantly (str tmp))]
        (testing "default list_files prunes .git/node_modules, hides protected secrets, and bounds depth to 3"
          (let [res (tool/execute-tool-request {:tool/name "list_files"
                                                :tool/args {:path (str tmp)}})]
            (is (= :ok (:status res)))
            (is (= ["README.md" "src/a.clj" "src/deep/b.clj"] (:files res)))
            (is (not (some #(= "config.edn" %) (:files res)))
                "protected secret file must not be listed")))

        (testing ":max_depth 1 lists only immediate children"
          (let [res (tool/execute-tool-request {:tool/name "list_files"
                                                :tool/args {:path (str tmp) :max_depth 1}})]
            (is (= :ok (:status res)))
            (is (= ["README.md"] (:files res)))))

        (testing ":max_depth 6 + :glob '*.clj' finds deep Clojure files"
          (let [res (tool/execute-tool-request {:tool/name "list_files"
                                                :tool/args {:path (str tmp)
                                                            :max_depth 6
                                                            :glob "*.clj"}})]
            (is (= :ok (:status res)))
            (is (= ["src/a.clj" "src/deep/b.clj" "src/deep/nested/very/c.clj"] (:files res)))))

        (testing ":max_results caps output and signals :truncated? and :total-seen"
          (let [res (tool/execute-tool-request {:tool/name "list_files"
                                                :tool/args {:path (str tmp)
                                                            :max_depth 6
                                                            :max_results 2}})]
            (is (= :ok (:status res)))
            (is (= 2 (count (:files res))))
            (is (true? (:truncated? res)))
            (is (= 4 (:total-seen res)))))

        (testing "invalid :max_depth returns an actionable error"
          (let [res (tool/execute-tool-request {:tool/name "list_files"
                                                :tool/args {:path (str tmp) :max_depth "nope"}})]
            (is (= :error (:status res))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest list-files-wiring-safe-auto-modes-schema-and-aliases-test
  (let [by-name (into {} (map (fn [d] [(get-in d [:function :name]) (:function d)])
                              tools/definitions))]
    (is (contains? by-name "list_files"))
    (is (contains? common/safe-auto-tools "list_files"))
    (doseq [m [:architect :review :research :ask]]
      (is (true? (modes/tool-allowed? m "list_files"))
          (str "list_files must be allowed in read-only mode " m)))
    (testing "common LLM aliases heal to list_files"
      (is (= "list_files" (:tool/name (common/normalize-request {:tool/name "find_files" :tool/args {}}))))
      (is (= "list_files" (:tool/name (common/normalize-request {:tool/name "glob" :tool/args {}}))))
      (is (= "list_files" (:tool/name (common/normalize-request {:tool/name "listFiles" :tool/args {}})))))))

(deftest search-files-only-mode-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v178-fo-"})]
    (try
      (spit (str (fs/path tmp "a.clj")) "needle 1\nneedle 2\nneedle 3\n")
      (spit (str (fs/path tmp "b.clj")) "other\nneedle 4\n")
      (spit (str (fs/path tmp "c.clj")) "nothing here\n")
      (let [res (tool/execute-tool-request {:tool/name "search"
                                            :tool/args {:path (str tmp)
                                                        :query "needle"
                                                        :files_only true}})]
        (is (= :ok (:status res)))
        (is (true? (:files-only res)))
        (is (= 2 (count (:files res))))
        (is (= #{(str (fs/path tmp "a.clj")) (str (fs/path tmp "b.clj"))}
               (set (:files res))))
        (is (not (contains? res :matches))))
      (let [by-name (into {} (map (fn [d] [(get-in d [:function :name]) (:function d)])
                                  tools/definitions))]
        (is (contains? (get-in by-name ["search" :parameters :properties]) "files_only")))
      (finally
        (fs/delete-tree tmp)))))
