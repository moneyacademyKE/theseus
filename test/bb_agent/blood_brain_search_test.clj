(ns bb-agent.blood-brain-search-test
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-brain-search :as bbs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-dir [f]
  (let [dir (fs/create-temp-dir {:prefix "corpus-test-"})]
    (try (f (str dir))
         (finally (fs/delete-tree dir)))))

(deftest resolve-bin-precedence-test
  (is (= "/opt/custom"
         (bbs/resolve-bin {:bin "/opt/custom"} {bbs/bin-env-var "/opt/env"})))
  (is (= "/opt/env"
         (bbs/resolve-bin {:bin "  "} {bbs/bin-env-var "/opt/env"})))
  (is (= (bbs/default-bin)
         (bbs/resolve-bin {} {bbs/bin-env-var "  "}))))

(deftest resolve-lib-precedence-test
  (is (= "/opt/custom.dylib"
         (bbs/resolve-lib {:lib "/opt/custom.dylib"} {bbs/lib-env-var "/opt/env.dylib"})))
  (is (= "/opt/env.dylib"
         (bbs/resolve-lib {:lib "  "} {bbs/lib-env-var "/opt/env.dylib"})))
  (is (= bbs/default-lib
         (bbs/resolve-lib {} {bbs/lib-env-var "  "}))))

(deftest available-checks-executable-and-lib-test
  (is (false? (bbs/available? {:bin "/nonexistent/blood-brain-search"})))
  (is (boolean? (bbs/available?)))
  (is (false? (bbs/ffi-available? {:lib "/nonexistent/libblood_brain_search.dylib"})))
  (is (boolean? (bbs/ffi-available?))))

(deftest fallback-ranks-multi-term-and-path-matches-test
  (with-tmp-dir
    (fn [dir]
      (spit (str (fs/path dir "blood_repl.md")) "# Blood REPL\nUses blood test --engine vm.\n")
      (spit (str (fs/path dir "other.md")) "Just one blood mention.\n")
      (spit (str (fs/path dir "unrelated.md")) "Nothing relevant here.\n")
      (let [r (bbs/search! dir "blood repl" {:bin "/nonexistent/bbs" :limit 5})]
        (is (:ok? r))
        (is (= :babashka (:engine r)))
        (is (= 3 (get-in r [:data :files_scanned])))
        (is (= 2 (get-in r [:data :total_hits])))
        (is (str/ends-with? (:path (first (get-in r [:data :hits]))) "blood_repl.md"))
        (is (= 2 (:matched_terms (first (get-in r [:data :hits])))))))))

(deftest no-fallback-returns-binary-missing-test
  (let [r (bbs/search! "/tmp" "test" {:bin "/nonexistent/bbs" :no-fallback? true})]
    (is (false? (:ok? r)))
    (is (= :binary-missing (:error r)))
    (is (str/includes? (bbs/format-results r) "failed"))))

(deftest native-and-fallback-agree-on-top-hit-test
  (live (bbs/available?)
    (with-tmp-dir
      (fn [dir]
        (spit (str (fs/path dir "class-of-defect.md")) "# Class of defect repair\nFix the whole class.\n")
        (spit (str (fs/path dir "notes.md")) "Random defect note.\n")
        (let [native (bbs/search! dir "class defect" {:limit 5})
              fallback (bbs/search! dir "class defect" {:bin "/nonexistent/bbs" :limit 5})]
          (testing "native Blood engine and Babashka fallback agree on top hit and scores"
            (is (:ok? native))
            (is (= :blood (:engine native)))
            (is (= (get-in native [:data :total_hits]) (get-in fallback [:data :total_hits])))
            (is (= (:path (first (get-in native [:data :hits])))
                   (:path (first (get-in fallback [:data :hits])))))
            (is (= (:score (first (get-in native [:data :hits])))
                   (:score (first (get-in fallback [:data :hits]))))))
          (is (str/includes? (bbs/format-results native) "[blood]")))))))

(deftest ffi-transport-parity-overflow-and-speedup-test
  (is (bbs/ffi-available?) "expected libblood_brain_search.dylib to be installed")
  (live (and (bbs/ffi-available?) (bbs/available?))
    (with-tmp-dir
      (fn [dir]
        (fs/create-dirs (fs/path dir "sub"))
        (spit (str (fs/path dir "blood_repl.md"))
              "# Blood REPL\nUses blood test --engine vm with blood repl workflows.\n")
        (spit (str (fs/path dir "sub" "notes.md"))
              "Notes mentioning blood once.\n")
        (spit (str (fs/path dir "sub" "extra.txt"))
              "Plain text file about repl tuning.\n")
        (spit (str (fs/path dir "unrelated.md"))
              "Nothing matching here at all.\n")
        (testing "default search! uses :transport :ffi and :no-ffi? true uses :transport :cli"
          (let [ffi-r (bbs/search! dir "blood repl" {:limit 5})
                cli-r (bbs/search! dir "blood repl" {:limit 5 :no-ffi? true})]
            (is (:ok? ffi-r))
            (is (= :blood (:engine ffi-r)))
            (is (= :ffi (:transport ffi-r)))
            (is (:ok? cli-r))
            (is (= :blood (:engine cli-r)))
            (is (= :cli (:transport cli-r)))
            (is (= (:data ffi-r) (:data cli-r)))))
        (testing "FFI handles overflow retry via small :capacity 16"
          (let [ffi-r (bbs/search! dir "blood repl" {:limit 5 :capacity 16})
                cli-r (bbs/search! dir "blood repl" {:limit 5 :no-ffi? true})]
            (is (:ok? ffi-r))
            (is (= :ffi (:transport ffi-r)))
            (is (= (:data ffi-r) (:data cli-r)))))
        (testing "FFI handles missing directory with :not-found"
          (let [r (bbs/search! "/nonexistent/blood-brain-search-dir" "blood")]
            (is (false? (:ok? r)))
            (is (= :blood (:engine r)))
            (is (= :ffi (:transport r)))
            (is (= :not-found (:error r)))))
        (testing "FFI is at least 20x faster than CLI subprocess"
          ;; Warm up library, SCI bytecode & OS dentry cache
          (dotimes [_ 5]
            (bbs/search! dir "blood repl" {:limit 5})
            (bbs/search! dir "blood repl" {:limit 5 :no-ffi? true}))
          (let [iters 30
                t0 (System/nanoTime)
                _ (dotimes [_ iters] (bbs/search! dir "blood repl" {:limit 5}))
                ffi-ns (- (System/nanoTime) t0)
                t1 (System/nanoTime)
                _ (dotimes [_ iters] (bbs/search! dir "blood repl" {:limit 5 :no-ffi? true}))
                cli-ns (- (System/nanoTime) t1)
                speedup (/ (double cli-ns) (double (max 1 ffi-ns)))]
            (is (>= speedup 20.0)
                (format "expected >=20x FFI speedup over CLI, got %.2fx (ffi=%.3fms cli=%.3fms)"
                        speedup (/ ffi-ns 1e6 iters) (/ cli-ns 1e6 iters)))))))))
