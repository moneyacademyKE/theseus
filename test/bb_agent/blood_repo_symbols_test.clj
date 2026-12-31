(ns bb-agent.blood-repo-symbols-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-repo-symbols :as brs]
            [bb-agent.repo-map :as rm]
            [bb-agent.test-support :as sup]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-lib-precedence-and-fallback-test
  (testing ":lib opt > env > default"
    (is (= "/opt/lib.dylib"
           (brs/resolve-lib {:lib "/opt/lib.dylib"} {brs/lib-env-var "/env/lib.dylib"})))
    (is (= "/env/lib.dylib"
           (brs/resolve-lib {} {brs/lib-env-var "/env/lib.dylib"})))
    (is (= brs/default-lib
           (brs/resolve-lib {} {}))))
  (testing ":no-ffi? or missing lib returns nil cleanly"
    (is (false? (brs/ffi-available? {:no-ffi? true})))
    (is (nil? (brs/extract "a.clj" "(ns a)" {:no-ffi? true})))
    (is (nil? (brs/extract "a.clj" "(ns a)" {:lib "/nonexistent/libblood_repo_symbols.dylib"})))))

(deftest ffi-multilang-repo-parity-overflow-and-benchmark-test
  (sup/live (brs/ffi-available?)
    (let [samples
          [["src/app/core.clj"
            "(ns app.core\n  (:require [app.util :as u]\n            [clojure.string :as str]\n            [app.util :refer [x]]))\n(defn start! [cfg] cfg)\n(defn- helper [] 1)\n(defmacro with-x [b] b)\n(defprotocol Store (get-k [this k]))\n(defrecord Box [v])\n(defmulti dispatch :type)\n"]
           ["src/solo.clj" "(ns app.solo)\n(defn ok [] 1)\n"]
           ["web/app.tsx"
            "import { a } from './dir/util.js';\nimport b from \"../shared/types\";\nexport async function bootDeck() {}\nexport const VERSION = 1;\nexport let count = 0;\nclass Internal {}\nexport interface Config {}\ntype Alias = string;\nexport enum Mode { A }\n"]
           ["src/lib.rs"
            "pub async fn run_step() {}\nfn internal() {}\npub struct Engine {}\nenum State {}\npub trait Runner {}\n"]
           ["pkg/server.go"
            "package server\nfunc HandleReq() {}\nfunc (s *Srv) helper() {}\ntype Store struct {}\ntype Reader interface {}\n"]
           ["app/worker.py"
            "class Worker:\n    pass\nclass _Priv:\n    pass\nasync def run_job():\n    pass\ndef _helper():\n    pass\n"]
           ["bin/deploy.sh"
            "#!/usr/bin/env bash\nfunction build_all () {\n  echo hi\n}\nrun-step() {\n  echo ok\n}\n"]
           ["docs/README.md"
            "# Title\n## Section Two\n### Deep\n#### Ignored\n"]]]
      (testing "exact parity across all 7 language families"
        (doseq [[p content] samples]
          (let [got (brs/extract p content)]
            (is (= (rm/extract-ns-clj content) (:ns got)) (str "ns mismatch: " p))
            (is (= (rm/extract-symbols-clj p content) (:symbols got)) (str "symbols mismatch: " p))
            (is (= (rm/extract-deps-clj p content) (:deps got)) (str "deps mismatch: " p)))))
      (testing "overflow grow-and-retry (:capacity 16)"
        (let [[p content] (first samples)
              got (brs/extract p content {:capacity 16})]
          (is (= (rm/extract-symbols-clj p content) (:symbols got)))
          (is (= (rm/extract-deps-clj p content) (:deps got)))))
      (testing "exact parity across all src/**/*.clj files"
        (let [files (mapv str (sort (fs/glob "src" "**.clj")))
              mismatches (atom 0)]
          (doseq [f files]
            (let [c (slurp f)
                  got (brs/extract f c)
                  ok? (and (= (rm/extract-ns-clj c) (:ns got))
                           (= (rm/extract-symbols-clj f c) (:symbols got))
                           (= (rm/extract-deps-clj f c) (:deps got)))]
              (when-not ok? (swap! mismatches inc))))
          (println (format "blood_repo_symbols full src/ parity: %d files, mismatches=%d"
                           (count files) @mismatches))
          (is (zero? @mismatches))))
      (testing "benchmark FFI vs Clojure across 30 real src/bb_agent/*.clj files"
        (let [corpus (mapv (fn [p] [(str p) (slurp (str p))])
                           (take 30 (sort (fs/glob "src/bb_agent" "*.clj"))))
              iters 5
              _ (doseq [[p c] corpus] (brs/extract p c))
              t0 (System/nanoTime)
              _ (dotimes [_ iters]
                  (doseq [[p c] corpus] (brs/extract p c)))
              ffi-ms (/ (- (System/nanoTime) t0) 1e6)
              t1 (System/nanoTime)
              _ (dotimes [_ iters]
                  (doseq [[p c] corpus]
                    [(rm/extract-ns-clj c)
                     (rm/extract-symbols-clj p c)
                     (rm/extract-deps-clj p c)]))
              clj-ms (/ (- (System/nanoTime) t1) 1e6)
              speedup (/ clj-ms (max 0.001 ffi-ms))]
          (println (format "blood_repo_symbols (30 files x %d iters): FFI=%.2fms (%.2fms/pass) vs CLJ=%.2fms (%.2fms/pass) -> %.2fx speedup"
                           iters ffi-ms (/ ffi-ms iters) clj-ms (/ clj-ms iters) speedup))
          (is (> speedup 1.5)))))))
