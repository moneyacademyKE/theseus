(ns bb-agent.blood-file-list-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-file-list :as bfl]
            [bb-agent.repo-map :as repo-map]
            [bb-agent.test-support :as test-support]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-bin-precedence-test
  (testing "opt > env > default precedence and provenance"
    (let [env {bfl/bin-env-var "/env/blood-file-list"}]
      (is (= "/opt/blood-file-list"
             (bfl/resolve-bin {:bin "/opt/blood-file-list"} env)))
      (is (= :opt (:source (bfl/resolve-info {:bin "/opt/blood-file-list"} env))))
      (is (= "/env/blood-file-list" (bfl/resolve-bin {} env)))
      (is (= :env (:source (bfl/resolve-info {} env))))
      (is (= (bfl/default-bin) (bfl/resolve-bin {} {})))
      (is (= :default (:source (bfl/resolve-info {} {}))))
      (is (false? (:overridden? (bfl/resolve-info {} {}))))))
  (testing "missing binary reports unavailable"
    (is (false? (bfl/available? {:bin "/nonexistent/blood-file-list"})))))

(deftest fallback-to-babashka-test
  (fs/with-temp-dir [tmp {}]
    (let [root (str tmp)]
      (fs/create-dirs (fs/path root ".git"))
      (fs/create-dirs (fs/path root "target"))
      (fs/create-dirs (fs/path root "src"))
      (spit (str (fs/path root ".git" "HEAD")) "ref: refs/heads/main\n")
      (spit (str (fs/path root "target" "out.clj")) "(ns out)\n")
      (spit (str (fs/path root "src" "a.clj")) "(ns a)\n")
      (spit (str (fs/path root "src" "b.md")) "# B\n")
      (spit (str (fs/path root "src" "c.txt")) "plain\n")
      (testing "falls back to :babashka when native binary is absent"
        (let [res (bfl/list-files! root {:bin "/nonexistent/blood-file-list"
                                         :ignore-dirs #{".git" "target"}
                                         :exts #{"clj" "md"}})]
          (is (:ok? res))
          (is (= :babashka (:engine res)))
          (is (= 2 (:count res)))
          (is (= [(str (fs/path root "src" "a.clj"))
                  (str (fs/path root "src" "b.md"))]
                 (:files res)))))
      (testing ":max caps emitted files"
        (let [res (bfl/list-files! root {:bin "/nonexistent/blood-file-list"
                                         :ignore-dirs #{".git" "target"}
                                         :max 1})]
          (is (:ok? res))
          (is (= 1 (:count res)))
          (is (= [(str (fs/path root "src" "a.clj"))] (:files res)))))
      (testing ":no-fallback? reports :binary-missing"
        (let [res (bfl/list-files! root {:bin "/nonexistent/blood-file-list"
                                         :no-fallback? true})]
          (is (false? (:ok? res)))
          (is (= :blood (:engine res)))
          (is (= :binary-missing (:error res)))))
      (testing "nonexistent directory returns empty ok result"
        (let [res (bfl/list-files! (str (fs/path root "missing"))
                                   {:bin "/nonexistent/blood-file-list"})]
          (is (:ok? res))
          (is (= :babashka (:engine res)))
          (is (= [] (:files res)))
          (is (= 0 (:count res))))))))

(deftest live-blood-matches-babashka-test
  (test-support/live (bfl/available?)
    (testing "list-files! via :blood on src/bb_agent matches :babashka fallback"
      (let [dir "src/bb_agent"
            blood-res (bfl/list-files! dir)
            bb-res (bfl/list-files! dir {:bin "/nonexistent/blood-file-list"})]
        (is (:ok? blood-res))
        (is (= :blood (:engine blood-res)))
        (is (= :babashka (:engine bb-res)))
        (is (pos? (:count blood-res)))
        (is (= (:count bb-res) (:count blood-res)))
        (is (= (:files bb-res) (:files blood-res)))))
    (testing "filter parity (--ignore, --ext, --max) between :blood and :babashka"
      (fs/with-temp-dir [tmp {}]
        (let [root (str tmp)]
          (fs/create-dirs (fs/path root ".git"))
          (fs/create-dirs (fs/path root "node_modules"))
          (fs/create-dirs (fs/path root "src"))
          (spit (str (fs/path root ".git" "config")) "x")
          (spit (str (fs/path root "node_modules" "pkg.js")) "x")
          (spit (str (fs/path root "src" "alpha.clj")) "(ns alpha)")
          (spit (str (fs/path root "src" "beta.clj")) "(ns beta)")
          (spit (str (fs/path root "src" "readme.md")) "# hi")
          (let [opts {:ignore-dirs #{".git" "node_modules"}
                      :exts #{"clj" "md"}}
                blood-res (bfl/list-files! root opts)
                bb-res (bfl/list-files! root (assoc opts :bin "/nonexistent/blood-file-list"))
                blood-max (bfl/list-files! root (assoc opts :max 2))
                bb-max (bfl/list-files! root (assoc opts :max 2 :bin "/nonexistent/blood-file-list"))]
            (is (:ok? blood-res))
            (is (= :blood (:engine blood-res)))
            (is (= (:files bb-res) (:files blood-res)))
            (is (= 2 (:count blood-max)))
            (is (= (:files bb-max) (:files blood-max)))))))))

(deftest live-repo-map-parity-test
  (test-support/live (bfl/available?)
    (testing "repo-map produces identical index and rendered map with native Blood vs Babashka fallback"
      (let [blood-idx (repo-map/build-index "src/bb_agent" {:use-cache? false})
            bb-idx (with-redefs [bfl/available? (constantly false)]
                     (repo-map/build-index "src/bb_agent" {:use-cache? false}))
            blood-rendered (repo-map/render-repo-map blood-idx {:budget-chars 6000})
            bb-rendered (repo-map/render-repo-map bb-idx {:budget-chars 6000})]
        (is (= (:stats bb-idx) (:stats blood-idx)))
        (is (= (:files bb-idx) (:files blood-idx)))
        (is (= (:edges bb-idx) (:edges blood-idx)))
        (is (= bb-rendered blood-rendered))))))
