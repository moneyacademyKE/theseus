(ns bb-agent.blood-file-search-test
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-file-search :as bfs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-dir [f]
  (let [dir (fs/create-temp-dir {:prefix "bfs-test-"})]
    (try (f (str dir))
         (finally (fs/delete-tree dir)))))

(defn- seed-corpus! [dir]
  (fs/create-dirs (fs/path dir "sub"))
  (fs/create-dirs (fs/path dir ".git"))
  (fs/create-dirs (fs/path dir "node_modules"))
  (spit (str (fs/path dir "alpha.clj")) "(ns alpha)\n;; Hello World\n(def x \"hello again\")\n")
  (spit (str (fs/path dir "sub" "beta.md")) "# Beta\nHello from markdown\n")
  (spit (str (fs/path dir ".git" "config")) "Hello inside git\n")
  (spit (str (fs/path dir "node_modules" "pkg.js")) "Hello inside node_modules\n")
  (fs/write-bytes (fs/path dir "binary.dat")
                  (byte-array [72 101 108 108 111 0 1 2])))

(deftest resolve-bin-precedence-test
  (is (= "/opt/custom"
         (bfs/resolve-bin {:bin "/opt/custom"} {bfs/bin-env-var "/opt/env"})))
  (is (= "/opt/env"
         (bfs/resolve-bin {:bin "  "} {bfs/bin-env-var "/opt/env"})))
  (is (= (bfs/default-bin)
         (bfs/resolve-bin {} {bfs/bin-env-var "  "}))))

(deftest resolve-lib-precedence-test
  (is (= "/opt/custom.dylib"
         (bfs/resolve-lib {:lib "/opt/custom.dylib"} {bfs/lib-env-var "/opt/env.dylib"})))
  (is (= "/opt/env.dylib"
         (bfs/resolve-lib {:lib "  "} {bfs/lib-env-var "/opt/env.dylib"})))
  (is (= bfs/default-lib
         (bfs/resolve-lib {} {bfs/lib-env-var "  "}))))

(deftest available-checks-executable-and-lib-test
  (is (false? (bfs/available? {:bin "/nonexistent/blood-file-search"})))
  (is (boolean? (bfs/available?)))
  (is (false? (bfs/ffi-available? {:lib "/nonexistent/libblood_file_search.dylib"})))
  (is (boolean? (bfs/ffi-available?))))

(deftest no-fallback-returns-binary-missing-test
  (let [r (bfs/search! "/tmp" "Hello" {:bin "/nonexistent/bfs" :no-fallback? true})]
    (is (false? (:ok? r)))
    (is (= :binary-missing (:error r)))
    (is (str/includes? (bfs/format-results r) "failed"))))

(deftest fallback-search-filters-and-limits-test
  (with-tmp-dir
    (fn [dir]
      (seed-corpus! dir)
      (testing "case-sensitive skips .git, node_modules, and binary files"
        (let [r (bfs/search! dir "Hello" {:bin "/nonexistent/bfs"})]
          (is (:ok? r))
          (is (= :babashka (:engine r)))
          (is (= 2 (get-in r [:data :files_scanned])))
          (is (= 2 (get-in r [:data :total_matches])))
          (is (false? (get-in r [:data :truncated])))
          (is (every? #(not (str/includes? (:path %) ".git")) (get-in r [:data :matches])))))
      (testing "ignore-case? finds lowercase match too"
        (let [r (bfs/search! dir "hello" {:bin "/nonexistent/bfs" :ignore-case? true})]
          (is (:ok? r))
          (is (= 3 (get-in r [:data :total_matches])))))
      (testing "ext filter restricts to .clj"
        (let [r (bfs/search! dir "Hello" {:bin "/nonexistent/bfs" :ext "clj"})]
          (is (:ok? r))
          (is (= 1 (get-in r [:data :files_scanned])))
          (is (= 1 (get-in r [:data :total_matches])))
          (is (str/ends-with? (:path (first (get-in r [:data :matches]))) "alpha.clj"))))
      (testing "limit early-exits at limit+1 and sets :truncated true"
        (let [r (bfs/search! dir "hello" {:bin "/nonexistent/bfs" :ignore-case? true :limit 1})]
          (is (:ok? r))
          (is (= 1 (get-in r [:data :files_scanned])))
          (is (= 2 (get-in r [:data :total_matches])))
          (is (= 1 (count (get-in r [:data :matches]))))
          (is (true? (get-in r [:data :truncated])))
          (is (str/includes? (bfs/format-results r) "truncated")))))))

(deftest native-search-and-parity-test
  (is (bfs/available?) "expected native blood-file-search binary to be installed")
  (live (bfs/available?)
    (with-tmp-dir
      (fn [dir]
        (seed-corpus! dir)
        (testing "case-sensitive native search skips .git, node_modules, binary"
          (let [native (bfs/search! dir "Hello")
                fallback (bfs/search! dir "Hello" {:bin "/nonexistent/bfs"})]
            (is (:ok? native))
            (is (= :blood (:engine native)))
            (is (= (:data native) (:data fallback)))
            (is (= 2 (get-in native [:data :files_scanned])))
            (is (= 2 (get-in native [:data :total_matches])))
            (is (str/includes? (bfs/format-results native) "[blood]"))))
        (testing "ignore-case? native search"
          (let [native (bfs/search! dir "hello" {:ignore-case? true})
                fallback (bfs/search! dir "hello" {:bin "/nonexistent/bfs" :ignore-case? true})]
            (is (:ok? native))
            (is (= (:data native) (:data fallback)))
            (is (= 3 (get-in native [:data :total_matches])))))
        (testing "ext filter native search"
          (let [native (bfs/search! dir "Hello" {:ext ".clj"})
                fallback (bfs/search! dir "Hello" {:bin "/nonexistent/bfs" :ext "clj"})]
            (is (:ok? native))
            (is (= (:data native) (:data fallback)))
            (is (= 1 (get-in native [:data :total_matches])))))
        (testing "limit native search"
          (let [native (bfs/search! dir "hello" {:ignore-case? true :limit 2})
                fallback (bfs/search! dir "hello" {:bin "/nonexistent/bfs" :ignore-case? true :limit 2})]
            (is (:ok? native))
            (is (= (:data native) (:data fallback)))
            (is (= 2 (count (get-in native [:data :matches]))))
            (is (true? (get-in native [:data :truncated])))))))))

(deftest ffi-transport-parity-overflow-and-workspace-test
  (is (bfs/ffi-available?) "expected libblood_file_search.dylib to be installed")
  (live (and (bfs/ffi-available?) (bfs/available?))
    (with-tmp-dir
      (fn [dir]
        (seed-corpus! dir)
        (testing "default search! uses :transport :ffi and :no-ffi? true uses :transport :cli"
          (let [ffi-r (bfs/search! dir "Hello")
                cli-r (bfs/search! dir "Hello" {:no-ffi? true})
                bb-r  (bfs/search! dir "Hello" {:bin "/nonexistent/bfs"})]
            (is (:ok? ffi-r))
            (is (= :blood (:engine ffi-r)))
            (is (= :ffi (:transport ffi-r)))
            (is (:ok? cli-r))
            (is (= :blood (:engine cli-r)))
            (is (= :cli (:transport cli-r)))
            (is (= (:data ffi-r) (:data cli-r) (:data bb-r)))))
        (testing "FFI matches CLI & Babashka on ignore-case?, ext, limit, and overflow retry"
          (doseq [[pat opts]
                  [["hello" {:ignore-case? true}]
                   ["Hello" {:ext "clj"}]
                   ["hello" {:ignore-case? true :limit 1}]
                   ["hello" {:ignore-case? true :capacity 16}]]]
            (let [ffi-r (bfs/search! dir pat opts)
                  cli-r (bfs/search! dir pat (assoc opts :no-ffi? true))
                  bb-r  (bfs/search! dir pat (assoc opts :bin "/nonexistent/bfs"))]
              (is (:ok? ffi-r))
              (is (= :ffi (:transport ffi-r)))
              (is (= (:data ffi-r) (:data cli-r) (:data bb-r))))))
        (testing "FFI handles missing directory with :not-found"
          (let [r (bfs/search! "/nonexistent/blood-file-search-dir" "Hello")]
            (is (false? (:ok? r)))
            (is (= :ffi (:transport r)))
            (is (= :not-found (:error r)))))))
    (testing "exact FFI vs CLI vs Babashka parity on src/bb_agent"
      (let [opts {:ext "clj" :limit 25 :ignore-case? true}
            ffi-r (bfs/search! "src/bb_agent" "blood-file-search" opts)
            cli-r (bfs/search! "src/bb_agent" "blood-file-search" (assoc opts :no-ffi? true))
            bb-r  (bfs/search! "src/bb_agent" "blood-file-search" (assoc opts :bin "/nonexistent/bfs"))]
        (is (:ok? ffi-r))
        (is (= :ffi (:transport ffi-r)))
        (is (= :cli (:transport cli-r)))
        (is (pos? (get-in ffi-r [:data :total_matches])))
        (is (= (:data ffi-r) (:data cli-r) (:data bb-r)))))))

(deftest max-bytes-cap-noisy-dirs-and-early-exit-parity-test
  (with-tmp-dir
    (fn [dir]
      (doseq [noisy [".blood" "vendor" "hourly-release" "code-snapshots" "releases" "locks"]]
        (fs/create-dirs (fs/path dir noisy))
        (spit (str (fs/path dir noisy "ignored.txt")) "needle inside noisy dir\n"))
      (spit (str (fs/path dir "a_first.txt")) "needle 1\nneedle 2\n")
      (spit (str (fs/path dir "b_second.txt")) "needle 3\n")
      ;; >1 MB file must be skipped by default 1,048,576-byte cap
      (let [big-blob (str (apply str (repeat 1050000 "x")) "\nneedle in huge blob\n")]
        (spit (str (fs/path dir "c_huge.edn")) big-blob))
      (testing "default 1 MB cap skips >1 MB file and noisy dirs in both engines"
        (let [fallback (bfs/search! dir "needle" {:bin "/nonexistent/bfs"})]
          (is (:ok? fallback))
          (is (= 2 (get-in fallback [:data :files_scanned])))
          (is (= 3 (get-in fallback [:data :total_matches])))
          (is (false? (get-in fallback [:data :truncated])))
          (live (bfs/available?)
            (let [native (bfs/search! dir "needle")]
              (is (:ok? native))
              (is (= :blood (:engine native)))
              (is (= (:data native) (:data fallback)))))))
      (testing "early-exit stops at limit+1 without scanning subsequent files"
        (let [fallback (bfs/search! dir "needle" {:bin "/nonexistent/bfs" :limit 1})]
          (is (:ok? fallback))
          (is (= 1 (get-in fallback [:data :files_scanned])))
          (is (= 2 (get-in fallback [:data :total_matches])))
          (is (= 1 (count (get-in fallback [:data :matches]))))
          (is (true? (get-in fallback [:data :truncated])))
          (live (bfs/available?)
            (let [native (bfs/search! dir "needle" {:limit 1})]
              (is (:ok? native))
              (is (= (:data native) (:data fallback))))))))))
