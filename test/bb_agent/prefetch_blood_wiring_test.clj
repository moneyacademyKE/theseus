(ns bb-agent.prefetch-blood-wiring-test
  "Wave 15: the Turn-0 prefetch file walk and marker scan now prefer the
  already-installed in-process Blood FFI kernels
  (`bb-agent.blood-file-list/list-files!` and
  `bb-agent.blood-file-search/search!`) over Java `file-seq` and per-file
  Babashka slurps.

  The contract pinned here is not speed, it is that the native door is walked
  only when it provably sees the same file set as the pure-Clojure door, and
  that the pure door still answers when it cannot. Every parity assertion
  compares both implementations on the same input.

  Marker literals are spelled in pieces: this file must not itself be a marker
  hit when a real scan runs over the repo."
  (:require [babashka.fs :as fs]
            [bb-agent.blood-file-list :as bfl]
            [bb-agent.blood-file-search :as bfs]
            [bb-agent.prefetch :as prefetch]
            [bb-agent.test-support :as test-support]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private m-todo (str "TO" "DO"))
(def ^:private m-fixme (str "FIX" "ME"))
(def ^:private m-hack "HACK")
(def ^:private m-absent "SEC-NOPE")

(defn- priv
  "Fetch a private helper of bb-agent.prefetch; works under both the JVM and
  Babashka SCI, where ns-resolve and resolve disagree about visibility."
  [sym]
  @(or (resolve (symbol "bb-agent.prefetch" (name sym)))
       (ns-resolve 'bb-agent.prefetch sym)))

(def collect-clj (priv 'collect-dir-files-clj))
(def collect-blood (priv 'collect-dir-files-blood))
(def collect-wired (priv 'collect-dir-files))
(def markers-clj (priv 'find-marker-files-clj))
(def markers-blood (priv 'marker-files-blood))
(def markers-wired (priv 'find-marker-files))

(defn- ffi-ready? []
  (and (bfl/ffi-available?) (bfs/ffi-available?)))

(defn- repo-root []
  (let [cwd (System/getProperty "user.dir")
        guess (str (fs/home) "/theseus/theseus")]
    (cond
      (fs/exists? (fs/path cwd "src" "bb_agent" "prefetch.clj")) cwd
      (fs/exists? (fs/path guess "src" "bb_agent" "prefetch.clj")) guess
      :else nil)))

(defn- with-repo
  "Runs `f` against a scratch repo root containing an empty src/ tree."
  [f]
  (fs/with-temp-dir [tmp {}]
    (let [root (str tmp)]
      (fs/create-dirs (fs/path root "src" "nested"))
      (f root))))

(defn- clean-fixture!
  "Files the native walker can read: no dot names, no skipped dirs, no oversized
  files, all inside the shared text-extension set except one decoy."
  [root]
  (spit (str (fs/path root "src" "a.clj")) (str "(ns a) ;; " m-todo " fix me\n"))
  (spit (str (fs/path root "src" "b.clj")) "(ns b) (def x 1)\n")
  (spit (str (fs/path root "src" "f.txt")) (str m-fixme " in plain text\n"))
  (spit (str (fs/path root "src" "nested" "c.md")) (str "# C\n" m-fixme " later\n"))
  (spit (str (fs/path root "src" "nested" "d.edn")) (str "{:k 1} ; " m-hack "\n"))
  (spit (str (fs/path root "src" "e.png")) "not-a-text-ext")
  root)

(deftest temp-fixture-collect-parity-test
  (with-repo
    (fn [root]
      (clean-fixture! root)
      (let [clj (collect-clj root "src")
            native (when (ffi-ready?) (collect-blood root "src"))]
        (testing "pure reference door: sorted relative text files, wrong exts excluded"
          (is (= ["src/a.clj" "src/b.clj" "src/f.txt" "src/nested/c.md" "src/nested/d.edn"]
                 clj)))
        (when (ffi-ready?)
          (testing "native FFI door returns the identical vector on a native-readable tree"
            (is (= clj native))))
        (testing "wired door is identical to the pure reference"
          (is (= clj (collect-wired root "src"))))
        (testing "missing dir is nil on both doors"
          (is (nil? (collect-clj root "nope")))
          (is (nil? (collect-wired root "nope"))))))))

(deftest temp-fixture-marker-parity-test
  (with-repo
    (fn [root]
      (clean-fixture! root)
      (let [wanted [m-todo m-fixme m-hack]
            clj (markers-clj root wanted)
            native (when (ffi-ready?) (markers-blood root (collect-blood root "src") wanted))]
        (testing "reference scan returns the documented shape"
          (is (= {:total-scanned 5
                  :markers wanted
                  :paths ["src/a.clj" "src/f.txt" "src/nested/c.md" "src/nested/d.edn"]
                  :exhaustive? true}
                 clj)))
        (when (ffi-ready?)
          (testing "native scan agrees map-for-map"
            (is (= clj native))))
        (testing "wired scan agrees with the reference"
          (is (= clj (markers-wired root wanted))))
        (testing "no markers yields nil; unmatched markers yield zero paths, still exhaustive"
          (is (nil? (markers-wired root [])))
          (is (= {:total-scanned 5 :markers [m-absent] :paths [] :exhaustive? true}
                 (markers-wired root [m-absent]))))))))

(deftest native-door-abstains-on-unreadable-names-test
  "The defect class this wiring could have introduced: the native search kernel
  never descends into dot-directories or `target`, while the Clojure walk does.
  Had the native door answered anyway, Turn-0 would have reported an existing
  marker as absent - a silent wrong answer. It abstains; the pure door answers."
  (with-repo
    (fn [root]
      (fs/create-dirs (fs/path root "src" "target"))
      (fs/create-dirs (fs/path root "src" ".cache"))
      (spit (str (fs/path root "src" "a.clj")) "(ns a)\n")
      (spit (str (fs/path root "src" ".hidden.clj")) (str m-todo " hidden\n"))
      (spit (str (fs/path root "src" "target" "leak.clj")) (str m-todo " in a skipped dir\n"))
      (spit (str (fs/path root "src" ".cache" "deep.md")) (str m-fixme " in a dot dir\n"))
      (let [clj (collect-clj root "src")]
        (testing "reference door sees every file, native-skipped names included"
          (is (= ["src/.cache/deep.md" "src/.hidden.clj" "src/a.clj" "src/target/leak.clj"]
                 clj)))
        (when (ffi-ready?)
          (testing "native collect refuses to vouch for a set the native searcher cannot read"
            (is (nil? (collect-blood root "src"))))
          (testing "a forced native marker scan over that set abstains rather than miss"
            (is (nil? (markers-blood root clj [m-todo])))))
        (testing "the wired door still finds every marker via the pure reference"
          (is (= ["src/.hidden.clj" "src/target/leak.clj"]
                 (:paths (markers-wired root [m-todo]))))
          (is (= ["src/.cache/deep.md"]
                 (:paths (markers-wired root [m-fixme])))))))))

(deftest native-door-abstains-on-oversized-file-test
  "blood_file_search caps reads at 1 MB while a Babashka slurp does not, so a
  marker past that cap is invisible natively. The native door must abstain
  instead of under-reporting an exhaustive scan."
  (with-repo
    (fn [root]
      (spit (str (fs/path root "src" "small.clj")) "(ns small)\n")
      (spit (str (fs/path root "src" "big.clj"))
            (str (apply str (repeat 60000 ";; pad line for size\n")) m-todo " late\n"))
      (let [clj (collect-clj root "src")
            size (fs/size (fs/path root "src" "big.clj"))]
        (is (> size 1048576))
        (is (= ["src/big.clj" "src/small.clj"] clj))
        (when (ffi-ready?)
          (is (nil? (markers-blood root clj [m-todo])) "native scan must abstain, not miss"))
        (is (= ["src/big.clj"] (:paths (markers-wired root [m-todo]))))
        (is (:exhaustive? (markers-wired root [m-todo])))))))

(deftest wired-door-actually-calls-native-kernels-test
  "Without this, a silently dormant wiring would still pass every parity test
  above (both doors agree, because the pure one always answered). The spies
  prove Turn-0 really walks the in-process Blood kernels on the live tree, while
  the results stay correct because the spies delegate."
  (test-support/live (and (ffi-ready?) (some? (repo-root)))
    (let [base (repo-root)
          real-list bfl/list-files!
          real-search bfs/search!
          seen (atom {:list 0 :search 0})
          wanted [m-todo m-fixme]
          ref-markers (markers-clj base wanted)
          ref-files (collect-clj base "src")]
      (with-redefs [bfl/list-files! (fn [dir opts]
                                      (swap! seen update :list inc)
                                      (real-list dir opts))
                    bfs/search! (fn [dir pattern opts]
                                  (swap! seen update :search inc)
                                  (real-search dir pattern opts))]
        (is (= ref-files (collect-wired base "src")))
        (is (pos? (:list @seen)) "native lister should be on the live path")
        (is (= ref-markers (markers-wired base wanted)))
        (is (= (count wanted) (:search @seen)) "one native scan per marker")
        (is (= ref-markers (markers-clj base wanted)))))))

(deftest real-src-parity-test
  (test-support/live (and (ffi-ready?) (some? (repo-root)))
    (let [base (repo-root)
          clj-src (collect-clj base "src")
          ffi-src (collect-blood base "src")
          clj-test (collect-clj base "test")
          ffi-test (collect-blood base "test")
          wanted [m-todo m-fixme]
          clj-markers (markers-clj base wanted)
          ffi-markers (markers-blood base ffi-src wanted)]
      (testing "the live tree is large enough to be a meaningful fixture"
        (is (> (count clj-src) 100))
        (is (> (count clj-test) 100)))
      (testing "native collect == Clojure collect on src/, byte-identical and ordered"
        (is (= clj-src ffi-src)))
      (testing "wired collect == reference collect on src/ and test/"
        (is (= clj-src (collect-wired base "src")))
        (is (= clj-test (collect-wired base "test"))))
      (when (some? ffi-test)
        (testing "native collect agrees on test/ too when it can vouch for the set"
          (is (= clj-test ffi-test))))
      (testing "native marker scan == Clojure marker scan on the live tree"
        (is (:exhaustive? clj-markers))
        (is (= clj-markers ffi-markers))
        (is (= clj-markers (markers-wired base wanted)))))))

(deftest marker-scan-speedup-test
  "The measured payoff, asserted as a ratchet against the native door ever being
  slower than the slurp loop it replaced. Numbers are printed so the receipt
  lands in the run output rather than in a claim."
  (test-support/live (and (ffi-ready?) (some? (repo-root)))
    (let [base (repo-root)
          time (fn [n f]
                 (dotimes [_ 2] (f))
                 (let [t0 (System/nanoTime)]
                   (dotimes [_ n] (f))
                   (double (/ (- (System/nanoTime) t0) 1e6 n))))
          files (collect-blood base "src")
          wanted [m-todo m-fixme]
          clj (time 7 #(markers-clj base wanted))
          native (time 7 #(markers-blood base files wanted))
          wired (time 7 #(markers-wired base wanted))]
      (println (str "prefetch marker scan over " (count files) " src files "
                    (str/join "/" wanted)
                    " reference=" (format "%.2f" clj) "ms"
                    " native-only=" (format "%.2f" native) "ms ("
                    (format "%.2f" (/ clj native)) "x)"
                    " wired-total=" (format "%.2f" wired) "ms ("
                    (format "%.2f" (/ clj wired)) "x)"))
      (is (= (markers-clj base wanted) (markers-blood base files wanted)))
      (is (> (/ clj native) 1.25) "native scan should beat the Babashka slurp loop")
      (is (> (/ clj wired) 1.05) "the wired door should beat the pure one end to end"))))

(deftest prefetch-block-reports-helper-numbers-test
  "The seam that matters to the operator: whichever door answers, the Turn-0
  exhaustive-marker note must be rendered from the reference scan's numbers, so
  an accelerated scan can never narrow the completeness claim."
  (test-support/live (and (ffi-ready?) (some? (repo-root)))
    (let [base (repo-root)
          wanted [m-todo m-fixme]
          ref (markers-clj base wanted)
          block (prefetch/prefetch-block
                 (str "audit src/bb_agent/prefetch.clj for " m-todo " and " m-fixme " markers")
                 base)]
      (is (string? block))
      (is (str/includes? block "Exhaustive marker scan"))
      (is (str/includes? block (str "scanned ALL " (:total-scanned ref) " files in src/")))
      (is (str/includes? block (str "found EXACTLY " (count (:paths ref)) " matching")))
      (is (= ref (markers-wired base wanted))))))
