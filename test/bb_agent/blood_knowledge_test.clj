(ns bb-agent.blood-knowledge-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-knowledge :as bk]
            [bb-agent.knowledge :as k]
            [bb-agent.test-support :as sup]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-bin-and-lib-precedence-test
  (testing "precedence: (:bin opts) > $BLOOD_KNOWLEDGE_BIN > default"
    (is (= "/opt/custom/bk"
           (bk/resolve-bin {:bin "/opt/custom/bk"}
                           {"BLOOD_KNOWLEDGE_BIN" "/env/bk"})))
    (is (= "/env/bk"
           (bk/resolve-bin {}
                           {"BLOOD_KNOWLEDGE_BIN" "/env/bk"})))
    (is (= (bk/default-bin)
           (bk/resolve-bin {} {})))
    (let [info (bk/resolve-info {} {"BLOOD_KNOWLEDGE_BIN" "/env/bk"})]
      (is (= :env (:source info)))
      (is (= "BLOOD_KNOWLEDGE_BIN" (:env-var info)))
      (is (true? (:overridden? info)))))
  (testing "precedence: (:lib opts) > $BLOOD_KNOWLEDGE_LIB > default-lib"
    (let [env {bk/lib-env-var "/env/libblood_knowledge.dylib"}]
      (is (= "/opt/libblood_knowledge.dylib"
             (bk/resolve-lib {:lib "/opt/libblood_knowledge.dylib"} env)))
      (is (= "/env/libblood_knowledge.dylib" (bk/resolve-lib {} env)))
      (is (= bk/default-lib (bk/resolve-lib {} {}))))
    (is (false? (bk/ffi-available? {:lib "/nonexistent/libblood_knowledge.dylib"})))))

(deftest missing-binary-and-fallback-test
  (let [missing "/tmp/definitely-missing-blood-knowledge-bin-xyz"]
    (testing "available? returns false and guards! returns :binary-missing"
      (is (false? (bk/available? {:bin missing})))
      (let [res (bk/guards! "/tmp" ["/tmp"] [] {:bin missing})]
        (is (false? (:ok? res)))
        (is (= :binary-missing (:error res)))))
    (testing "knowledge/guard-coverage-summary falls back cleanly to Babashka"
      (let [root (str (fs/create-temp-dir {:prefix "bk-fallback"}))
            kdir (str root "/knowledge")]
        (try
          (fs/create-dirs kdir)
          (fs/create-dirs (str root "/src"))
          (spit (str root "/src/guard.clj") "(ns guard)\n;; line 2\n")
          (spit (str kdir "/rule.md") "# Rule\nlast-reviewed: 2026-12-30\nSee src/guard.clj:2\n")
          (with-redefs [bk/available? (constantly false)]
            (let [s (k/guard-coverage-summary kdir [root] [])]
              (is (= 1 (:pages s)))
              (is (= 1 (:machine-backed s)))
              (is (= 1.0 (:g s)))))
          (with-redefs [bk/available? (constantly true)
                        bk/guards! (constantly {:ok? false :error :binary-missing})]
            (let [s (k/guard-coverage-summary kdir [root] [])]
              (is (= 1 (:pages s)))
              (is (= 1 (:machine-backed s)))))
          (finally
            (fs/delete-tree root)))))))

(deftest temp-fixture-parity-test
  (sup/live (bk/available?)
    (let [root (str (fs/create-temp-dir {:prefix "bk-parity"}))
          kdir (str root "/knowledge")
          ledger (str root "/improvements.md")]
      (try
        (fs/create-dirs kdir)
        (fs/create-dirs (str root "/src"))
        (fs/create-dirs (str root "/other"))
        (fs/create-dirs (str root "/dup_a"))
        (fs/create-dirs (str root "/dup_b"))
        (spit (str root "/src/machine.clj") "(ns machine)\n;; line 2\n;; line 3\n")
        (spit (str root "/other/machine.clj") "(ns other.machine)\n;; line 2\n")
        (spit (str root "/dup_a/same.clj") "(ns same)\n;; identical\n")
        (spit (str root "/dup_b/same.clj") "(ns same)\n;; identical\n")
        (spit ledger (str "## 2026-12-20 — scout\n"
                          "- cites backed.md and wording\n"
                          "## repo/undated\n"
                          "- cites wording.md\n"))
        (spit (str kdir "/backed.md")
              "# Backed\nlast-reviewed: 2026-12-25\nEnforced at src/machine.clj:2 and same.clj:2.\n")
        (spit (str kdir "/wording.md")
              "# Wording\nlast-reviewed: 2026-01-01\nProse only. See backed.md:1 and Memory/Other.clj:5.\n")
        (spit (str kdir "/ghost.md")
              "# Ghost\nEnforced at src/nope.clj:9 and src/machine.clj:99.\n")
        (spit (str kdir "/guess.md")
              "# Guess\nlast-reviewed: 2026-12-25\nEnforced at machine.clj:2.\n")
        (let [bb-res (k/guard-coverage-summary-bb kdir [root] [ledger])
              bk-res (bk/guards! kdir [root] [ledger])]
          (is (:ok? bk-res))
          (is (= bb-res (:data bk-res))))
        (finally
          (fs/delete-tree root))))))

(deftest real-brain-corpus-parity-test
  (let [brain-dir "/Users/moe/theseus/brain"
        kdir "/Users/moe/theseus/brain/knowledge"
        src-dir "/Users/moe/theseus/theseus/src"
        ledgers [(str brain-dir "/improvements.md")
                 (str brain-dir "/wins.md")]]
    (sup/live (and (bk/available?) (fs/directory? brain-dir) (fs/directory? src-dir))
      (testing "exact parity on /Users/moe/theseus/brain + src"
        (let [bb-res (k/guard-coverage-summary-bb brain-dir [src-dir] ledgers)
              bk-res (bk/guards! brain-dir [src-dir] ledgers)]
          (is (:ok? bk-res))
          (is (= bb-res (:data bk-res)))))
      (testing "exact parity on /Users/moe/theseus/brain/knowledge + src"
        (let [bb-res (k/guard-coverage-summary-bb kdir [src-dir] ledgers)
              bk-res (bk/guards! kdir [src-dir] ledgers)]
          (is (:ok? bk-res))
          (is (= bb-res (:data bk-res))))))))

(deftest live-blood-ffi-parity-and-speed-test
  (let [brain-dir "/Users/moe/theseus/brain"
        kdir "/Users/moe/theseus/brain/knowledge"
        src-dir "/Users/moe/theseus/theseus/src"
        ledgers [(str brain-dir "/improvements.md")
                 (str brain-dir "/wins.md")]]
    (sup/live (and (bk/ffi-available?)
                   (bk/available?)
                   (fs/directory? kdir)
                   (fs/directory? src-dir))
      (testing "FFI transport, :no-ffi? CLI fallback, overflow retry (:capacity 16), and exact parity"
        (let [ffi-res (bk/guards! kdir [src-dir] ledgers)
              cli-res (bk/guards! kdir [src-dir] ledgers {:no-ffi? true})
              retry-res (bk/guards! kdir [src-dir] ledgers {:capacity 16})
              missing-res (bk/guards! "/nonexistent/blood_knowledge_dir" [src-dir] [])]
          (is (:ok? ffi-res))
          (is (= :blood (:engine ffi-res)))
          (is (= :ffi (:transport ffi-res)))
          (is (:ok? cli-res))
          (is (= :blood (:engine cli-res)))
          (is (= :cli (:transport cli-res)))
          (is (:ok? retry-res))
          (is (= :blood (:engine retry-res)))
          (is (= :ffi (:transport retry-res)))
          (is (= (:data cli-res) (:data ffi-res)))
          (is (= (:data cli-res) (:data retry-res)))
          (is (false? (:ok? missing-res)))
          (is (= :ffi (:transport missing-res)))
          (is (= :no-such-path (:error missing-res)))))
      (testing "20x FFI vs CLI speedup on /Users/moe/theseus/brain/knowledge"
        (let [_ (bk/guards! kdir [src-dir] ledgers)
              _ (bk/guards! kdir [src-dir] ledgers {:no-ffi? true})
              time-ms (fn [f]
                        (let [t0 (System/nanoTime)]
                          (dotimes [_ 20] (f))
                          (/ (- (System/nanoTime) t0) 1e6)))
              ffi-ms (time-ms #(bk/guards! kdir [src-dir] ledgers))
              cli-ms (time-ms #(bk/guards! kdir [src-dir] ledgers {:no-ffi? true}))]
          (is (< ffi-ms cli-ms)
              (format "expected FFI (%.2fms) faster than CLI (%.2fms)" ffi-ms cli-ms)))))))
