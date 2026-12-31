(ns bb-agent.blood-file-list-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-file-list :as bfl]
            [bb-agent.repo-map :as repo-map]
            [bb-agent.test-support :as test-support]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-bin-and-lib-precedence-test
  (testing "opt > env > default precedence and provenance for binary"
    (let [env {bfl/bin-env-var "/env/blood-file-list"}]
      (is (= "/opt/blood-file-list"
             (bfl/resolve-bin {:bin "/opt/blood-file-list"} env)))
      (is (= :opt (:source (bfl/resolve-info {:bin "/opt/blood-file-list"} env))))
      (is (= "/env/blood-file-list" (bfl/resolve-bin {} env)))
      (is (= :env (:source (bfl/resolve-info {} env))))
      (is (= (bfl/default-bin) (bfl/resolve-bin {} {})))
      (is (= :default (:source (bfl/resolve-info {} {}))))
      (is (false? (:overridden? (bfl/resolve-info {} {}))))))
  (testing "opt > env > default precedence for FFI shared library"
    (let [env {bfl/lib-env-var "/env/libblood_file_list.dylib"}]
      (is (= "/opt/libblood_file_list.dylib"
             (bfl/resolve-lib {:lib "/opt/libblood_file_list.dylib"} env)))
      (is (= "/env/libblood_file_list.dylib" (bfl/resolve-lib {} env)))
      (is (= bfl/default-lib (bfl/resolve-lib {} {})))))
  (testing "missing binary and missing library report unavailable"
    (is (false? (bfl/available? {:bin "/nonexistent/blood-file-list"})))
    (is (false? (bfl/ffi-available? {:lib "/nonexistent/libblood_file_list.dylib"})))))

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

(deftest live-blood-ffi-parity-and-speed-test
  (test-support/live (and (bfl/ffi-available?) (bfl/available?))
    (testing "in-process FFI transport, :no-ffi? CLI fallback, and :capacity 16 overflow retry"
      (let [dir "src/bb_agent"
            ffi-res (bfl/list-files! dir)
            cli-res (bfl/list-files! dir {:no-ffi? true})
            retry-res (bfl/list-files! dir {:capacity 16})
            bb-res (bfl/list-files! dir {:bin "/nonexistent/blood-file-list"})]
        (is (:ok? ffi-res))
        (is (= :blood (:engine ffi-res)))
        (is (= :ffi (:transport ffi-res)))
        (is (:ok? cli-res))
        (is (= :blood (:engine cli-res)))
        (is (= :cli (:transport cli-res)))
        (is (:ok? retry-res))
        (is (= :ffi (:transport retry-res)))
        (is (= (:files bb-res) (:files ffi-res)))
        (is (= (:files cli-res) (:files ffi-res)))
        (is (= (:files retry-res) (:files ffi-res)))))
    (testing "FFI vs CLI vs Babashka parity on temp fixtures with filters and :max 0"
      (fs/with-temp-dir [tmp {}]
        (let [root (str tmp)]
          (fs/create-dirs (fs/path root ".git"))
          (fs/create-dirs (fs/path root "target"))
          (fs/create-dirs (fs/path root "src"))
          (spit (str (fs/path root ".git" "HEAD")) "x")
          (spit (str (fs/path root "target" "out.clj")) "x")
          (spit (str (fs/path root "src" "a.clj")) "a")
          (spit (str (fs/path root "src" "b.edn")) "b")
          (spit (str (fs/path root "src" "c.txt")) "c")
          (let [opts {:ignore-dirs #{".git" "target"} :exts #{"clj" "edn"}}
                ffi-res (bfl/list-files! root (assoc opts :capacity 16))
                cli-res (bfl/list-files! root (assoc opts :no-ffi? true))
                bb-res (bfl/list-files! root (assoc opts :bin "/nonexistent/blood-file-list"))
                zero-res (bfl/list-files! root (assoc opts :max 0))
                missing-res (bfl/list-files! (str (fs/path root "does-not-exist")))]
            (is (= :ffi (:transport ffi-res)))
            (is (= :cli (:transport cli-res)))
            (is (= (:files bb-res) (:files ffi-res)))
            (is (= (:files cli-res) (:files ffi-res)))
            (is (= 0 (:count zero-res)))
            (is (= [] (:files zero-res)))
            (is (:ok? missing-res))
            (is (= :ffi (:transport missing-res)))
            (is (= [] (:files missing-res)))))))
    (testing "20x FFI vs CLI vs Babashka benchmark on src/bb_agent"
      (let [dir "src/bb_agent"
            _ (bfl/list-files! dir)
            _ (bfl/list-files! dir {:no-ffi? true})
            _ (bfl/list-files! dir {:bin "/nonexistent/blood-file-list"})
            time-ms (fn [f]
                      (let [t0 (System/nanoTime)]
                        (dotimes [_ 20] (f))
                        (/ (- (System/nanoTime) t0) 1e6)))
            ffi-ms (time-ms #(bfl/list-files! dir))
            cli-ms (time-ms #(bfl/list-files! dir {:no-ffi? true}))
            bb-ms (time-ms #(bfl/list-files! dir {:bin "/nonexistent/blood-file-list"}))]
        (is (< ffi-ms cli-ms)
            (format "expected FFI (%.2fms) faster than CLI (%.2fms)" ffi-ms cli-ms))
        (is (< ffi-ms bb-ms)
            (format "expected FFI (%.2fms) faster than Babashka (%.2fms)" ffi-ms bb-ms))))))

(deftest live-repo-map-parity-test
  (test-support/live (bfl/available?)
    (testing "repo-map produces identical index and rendered map with native Blood vs Babashka fallback"
      (let [blood-idx (repo-map/build-index "src/bb_agent" {:use-cache? false})
            bb-idx (with-redefs [bfl/available? (constantly false)
                                 bfl/ffi-available? (constantly false)]
                     (repo-map/build-index "src/bb_agent" {:use-cache? false}))
            blood-rendered (repo-map/render-repo-map blood-idx {:budget-chars 6000})
            bb-rendered (repo-map/render-repo-map bb-idx {:budget-chars 6000})]
        (is (= (:stats bb-idx) (:stats blood-idx)))
        (is (= (:files bb-idx) (:files blood-idx)))
        (is (= (:edges bb-idx) (:edges blood-idx)))
        (is (= bb-rendered blood-rendered))))))
