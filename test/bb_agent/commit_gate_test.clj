(ns bb-agent.commit-gate-test
  "Red-first suite for bd-a1d3: the prose rule in code-standards.md section 15
   (revert or replay against the unfixed code and watch the test go red) now has
   a mechanical veto, and so does the roster fault that recurred on bd-978f and
   bd-6473. Gate 1 and gate 2 are each tested independently, over pure inputs,
   so neither needs a repository, a git binary, or a real commit."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.commit-gate :as cg]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private red-witness
  {:kind :observed
   :command "git stash push -- src/bb_agent/repl.clj && bb test:bb-agent; git stash pop"
   :exit 1
   :red "Ran 7 tests containing 22 assertions, 3 failures, 0 errors with both seams reverted"})

(def ^:private prose-witness
  {:kind :observed :command "bb lint" :exit 0 :summary "all green, tests pass"})

(deftest witness-gate-blocks-a-fix-claim-with-no-bead-cited
  (let [g (cg/witness-gate "fix: repair the round ceiling on shutdown" {})]
    (is (= :veto (:verdict g)))
    (is (= :witness (:gate g)))
    (is (str/includes? (:detail g) "cites no bead id"))
    (is (seq (:evidence g)))))

(deftest witness-gate-blocks-a-bead-whose-witness-never-went-red
  (let [g (cg/witness-gate "fix: close the flake (bd-978f)"
                           {"bd-978f" {:witness prose-witness}})]
    (is (= :veto (:verdict g)))
    (is (= ["bd-978f"] (map :bead (:evidence g))))
    (is (str/includes? (:detail g) "revert-to-red"))))

(deftest witness-gate-blocks-a-cited-bead-missing-from-the-ledger
  (let [g (cg/witness-gate "fix: shut the eval seam (bd-6473)"
                           {"bd-978f" {:witness red-witness}})]
    (is (= :veto (:verdict g)))
    (is (= :absent (:witness (first (:evidence g)))))))

(deftest witness-gate-passes-only-on-revert-to-red-evidence
  (let [g (cg/witness-gate "fix: shut the eval seam (bd-6473)"
                           {"bd-6473" {:witness red-witness}})]
    (is (= :pass (:verdict g)))
    (is (str/includes? (:detail g) "bd-6473"))))

(deftest non-fix-commits-are-out-of-scope-not-exempted
  (is (= :pass (:verdict (cg/witness-gate "docs: note the release cadence" {}))))
  (is (= :pass (:verdict (cg/witness-gate "memo: blood-craft-anything ideas" {})))))

(deftest red-receipt-needs-all-three-signals
  (is (false? (cg/red-receipt? nil)))
  (is (false? (cg/red-receipt? {:note "3 failures observed (exit 1)"})))
  (is (false? (cg/red-receipt? {:note "tests pass 12 of 12"})))
  (is (false? (cg/red-receipt? {:note "3 failures observed"})))
  (is (false? (cg/red-receipt? {:note "reverted and it went red"})))
  (is (true? (cg/red-receipt? red-witness)))
  (testing "nesting the claim one level deeper cannot dodge the gate"
    (is (true? (cg/red-receipt? {:gate {:checks [{:revert "stash" :red "3 failures"}]}})))))

(defn- clean-roster []
  {:status :read
   :root "/repo"
   :never-run []
   :ghost []
   :run-but-not-required []
   :on-disk #{"bb-agent.a-test" "bb-agent.b-test"}})

(def ^:private clean-runner
  "(ns bb-agent.unit-runner\n  (:require [bb-agent.a-test]\n            [bb-agent.b-test])\n  (t/run-tests 'bb-agent.a-test\n               'bb-agent.b-test)\n")

(deftest roster-gate-passes-an-honest-roster
  (let [g (cg/roster-gate (clean-roster) clean-runner)]
    (is (= :pass (:verdict g)))
    (is (= :roster (:gate g)))))

(deftest roster-gate-blocks-a-suite-on-disk-that-no-runner-names
  (let [r (assoc (clean-roster) :never-run [{:rel "test/bb_agent/orphan_test.clj" :ns "bb-agent.orphan-test"}])
        g (cg/roster-gate r clean-runner)]
    (is (= :veto (:verdict g)))
    (is (str/includes? (:detail g) "no runner names"))
    (is (= "test/bb_agent/orphan_test.clj" (:file (first (:evidence g)))))))

(deftest roster-gate-blocks-a-runner-name-with-no-file-behind-it
  (let [g (cg/roster-gate (assoc (clean-roster) :ghost ["bb-agent.ghost-test"]) clean-runner)]
    (is (= :veto (:verdict g)))
    (is (str/includes? (:detail g) "no test file behind them"))))

(deftest roster-gate-blocks-a-suite-registered-twice
  (testing "the exact bd-978f / bd-6473 fault: a duplicate :requires entry"
    (let [dup (str/replace clean-runner "[bb-agent.a-test]" "[bb-agent.a-test] [bb-agent.a-test]")
          g (cg/roster-gate (clean-roster) dup)]
      (is (= :veto (:verdict g)))
      (is (str/includes? (:detail g) "registered twice"))
      (is (str/includes? (:detail g) "bb-agent.a-test"))))
  (testing "and the duplicate run-tests door"
    (let [dup (str/replace clean-runner "(t/run-tests 'bb-agent.a-test" "(t/run-tests 'bb-agent.a-test\n               'bb-agent.a-test")
          g (cg/roster-gate (clean-roster) dup)]
      (is (= :veto (:verdict g)))
      (is (= :run-tests (:note (first (:evidence g))))))))

(deftest duplicate-registrations-names-both-lines
  (let [d (cg/duplicate-registrations "(:require [bb-agent.x-test]\n            [bb-agent.x-test])")]
    (is (= 1 (count d)))
    (is (= "bb-agent.x-test" (:ns (first d))))
    (is (= [1 2] (:lines (first d))))
    (is (= :requires (:kind (first d))))))

(deftest roster-gate-blocks-a-suite-run-but-never-required
  (let [r (assoc (clean-roster) :run-but-not-required ["bb-agent.unloaded-test"])
        g (cg/roster-gate r clean-runner)]
    (is (= :veto (:verdict g)))
    (is (str/includes? (:detail g) "run but never required"))))

(deftest verdict-combines-the-gates-and-vetoes-on-any-one
  (let [v (cg/verdict {:message "fix: shut the seam (bd-a1d3)"
                       :beads {"bd-a1d3" {:witness red-witness}}
                       :roster (clean-roster)
                       :runner-text clean-runner})]
    (is (= :PASS (:verdict v)))
    (is (= 2 (count (:gates v)))))
  (let [v (cg/verdict {:message "fix: shut the seam (bd-a1d3)"
                       :beads {}
                       :roster (clean-roster)
                       :runner-text clean-runner})]
    (is (= :VETO (:verdict v)))
    (is (seq (:evidence v)))))

(deftest report-renders-every-gate-and-its-evidence
  (let [v (cg/verdict {:message "fix: something (bd-0000)" :beads {}})
        s (cg/report v)]
    (is (str/starts-with? s "commit-gate: VETO"))
    (is (str/includes? s "[VETO] witness -"))
    (is (str/includes? s "evidence:"))))

(deftest beads-index-reads-every-ledger-shape
  (is (= ["bd-1"] (keys (cg/beads-index {"bd-1" {:status :open}}))))
  (is (= ["bd-2"] (keys (cg/beads-index {:beads {"bd-2" {:status :open}}}))))
  (is (= ["bd-3"] (keys (cg/beads-index {:tasks {"bd-3" {:status :open}}}))))
  (is (= ["bd-4"] (keys (cg/beads-index [{:id "bd-4" :status :open}]))))
  (is (= {} (cg/beads-index nil)))
  (testing "an unreadable ledger fails closed, it is not a bead with no witness"
    (is (= :veto (:verdict (cg/witness-gate "fix: x (bd-4)" (cg/beads-index nil)))))))

(defn- read-ledger-real [id]
  (get (cg/beads-index (cg/read-ledger ".beads/tasks.edn")) id))

(deftest src-paths-trigger-the-witness-gate-regardless-of-title
  (let [g (cg/witness-gate "Gate every remaining Clojure eval door on clj-load/reason (bd-df86)"
                           {"bd-df86" {:witness prose-witness}}
                           ["src/bb_agent/commit_gate.clj"])]
    (is (= :veto (:verdict g)))
    (is (= :witness (:gate g)))
    (is (str/includes? (:detail g) "revert-to-red")))
  (let [g (cg/witness-gate "beads: edit-status done" {} ["src/bb_agent/commit_gate.clj"])]
    (is (= :veto (:verdict g)))
    (is (str/includes? (:detail g) "cites no bead id"))))

(deftest typed-opt-out-is-the-only-silence-free-exemption
  (is (= :veto (:verdict (cg/witness-gate "memo: ideas" {} ["src/bb_agent/x.clj"]))))
  (is (= :pass (:verdict (cg/witness-gate "memo: ideas\n\nCommit-Gate-Opt-Out: non-fix\n" {} ["src/bb_agent/x.clj"]))))
  (is (= :veto (:verdict (cg/witness-gate "fix: x (bd-978f)" {} ["src/bb_agent/x.clj"])))))

(deftest bd-978f-removed-shape-counts-as-red-receipt
  (let [w (read-ledger-real "bd-978f")]
    (is (cg/red-receipt? w))))

(deftest verdict-threads-staged-src-files
  (let [v (cg/verdict {:message "Gate the seam (bd-df86)"
                       :beads {"bd-df86" {:witness prose-witness}}
                       :src-files ["src/bb_agent/commit_gate.clj"]})]
    (is (= :VETO (:verdict v)))
    (is (= :witness (:gate (first (:gates v)))))))

(deftest staged-paths-fail-closed-when-git-cannot-be-read
  (is (nil? (cg/staged-src-files "/nonexistent-repo-for-commit-gate"))))

(deftest parse-args-and-message-sourcing
  (is (= {"--repo" "/x" "--message" "fix (bd-1)"} (cg/parse-args ["--repo" "/x" "--message" "fix (bd-1)"])))
  (is (= true (get (cg/parse-args ["--skip-witness"]) "--skip-witness")))
  (is (= "hi" (cg/commit-message "/nope" {"--message" "hi"})))
  (is (= "" (cg/commit-message "/nope" {"--message-file" "/nope/missing"}))))

(def ^:private foreign-roster
  {:status :read
   :root "/repo"
   :never-run [{:rel "bb_agent/foreign_test.clj" :ns "bb-agent.foreign-test"}]
   :ghost []
   :run-but-not-required []
   :unparsed []})

(deftest untracked-foreign-suite-warns-instead-of-vetoing
  (testing "the exact shape that forced THESEUS_SKIP_COMMIT_GATE=1 on 7bdba0a3"
    (let [g (cg/roster-gate foreign-roster clean-runner #{"test/bb_agent/a_test.clj"})]
      (is (= :warn (:verdict g)))
      (is (str/includes? (:detail g) "untracked"))
      (is (str/includes? (:detail g) "test/bb_agent/foreign_test.clj"))
      (is (empty? (:evidence g))))))

(deftest a-warn-cannot-block-the-commit-verdict
  (let [v (cg/verdict {:message "docs: note the release cadence"
                       :beads {}
                       :roster foreign-roster
                       :runner-text clean-runner
                       :tracked-tests #{"test/bb_agent/a_test.clj"}})]
    (is (= :PASS (:verdict v)))
    (is (str/includes? (cg/report v) "[WARN] roster -"))
    (is (= 1 (count (filter #(= :warn (:verdict %)) (:gates v)))))))

(deftest tracked-or-staged-unregistered-suite-still-vetoes
  (testing "the bd-978f / bd-6473 class survives the narrowing"
    (let [r (assoc (clean-roster) :never-run [{:rel "bb_agent/new_test.clj" :ns "bb-agent.new-test"}])
          tracked #{"test/bb_agent/a_test.clj" "test/bb_agent/new_test.clj"}
          g (cg/roster-gate r clean-runner tracked)]
      (is (= :veto (:verdict g)))
      (is (str/includes? (:detail g) "tracked/staged"))
      (is (= "test/bb_agent/new_test.clj" (:file (first (:evidence g)))))
      (is (= :VETO (:verdict (cg/verdict {:message "docs: x"
                                          :beads {}
                                          :roster r
                                          :runner-text clean-runner
                                          :tracked-tests tracked})))))))

(deftest warn-and-veto-coexist-in-one-report
  (let [r {:status :read
           :root "/repo"
           :never-run [{:rel "bb_agent/foreign_test.clj" :ns "bb-agent.foreign-test"}
                       {:rel "bb_agent/mine_test.clj" :ns "bb-agent.mine-test"}]
           :ghost []
           :run-but-not-required []
           :unparsed []}
        v (cg/verdict {:message "docs: x"
                       :beads {}
                       :roster r
                       :runner-text clean-runner
                       :tracked-tests #{"test/bb_agent/mine_test.clj"}})]
    (is (= :VETO (:verdict v)))
    (is (str/includes? (cg/report v) "[VETO] roster -"))
    (is (str/includes? (cg/report v) "[WARN] roster -"))))

(deftest unreadable-git-fails-closed-to-the-unfiltered-veto
  (is (nil? (cg/tracked-test-paths "/nonexistent-repo-for-commit-gate")))
  (is (= :veto (:verdict (cg/roster-gate foreign-roster clean-runner nil))))
  (testing "an empty tracked set is an answer, not a failure: all foreign"
    (is (= :warn (:verdict (cg/roster-gate foreign-roster clean-runner #{}))))))

(deftest tracked-test-paths-reads-this-repo
  (let [t (cg/tracked-test-paths ".")]
    (is (some? t))
    (is (contains? t "test/bb_agent/commit_gate_test.clj"))))

(deftest commit-msg-hook-records-a-loud-bypass
  (testing "the real hook, not a re-telling: a skip appends the trailer"
    (let [dir (str (fs/create-temp-dir {:prefix "gate-bypass-"}))
          msg (str dir "/MSG")]
      (try
        (spit msg "fix: something (bd-0001)\n")
        (let [res @(p/process ["bash" ".githooks/commit-msg" msg]
                              {:out :string
                               :err :string
                               :env {"THESEUS_SKIP_COMMIT_GATE" "1"
                                     "THESEUS_SKIP_REASON" "foreign untracked suite"}})]
          (is (zero? (:exit res)) (str (:err res) (:out res)))
          (is (str/includes? (slurp msg) "fix: something (bd-0001)"))
          (is (str/includes? (slurp msg) "Commit-Gate-Bypass: foreign untracked suite")))
        (finally (fs/delete-tree dir))))))

(deftest hook-exec-bit-is-guarded-in-the-git-index
  (testing "the index mode is what every clone gets; a 100644 hook is ignored by git"
    (let [modes (cg/hook-index-modes ".")]
      (is (some? modes) "git ls-files -s could not be read")
      (doseq [p cg/hook-paths]
        (is (= "100755" (get modes p))
            (str p " is not executable in the git index -- git will ignore it")))))
  (testing "executable-hooks? agrees with the index"
    (is (true? (cg/executable-hooks? ".")))))

(deftest repair-hook-modes-restores-a-flipped-exec-bit
  (testing "a rewritten hook that lost its bit is repaired, not silently ignored"
    (try
      (is (zero? (:exit (cg/git-out "." "update-index" "--chmod=-x" ".githooks/pre-commit"))))
      (is (= "100644" (get (cg/hook-index-modes ".") ".githooks/pre-commit")))
      (is (false? (cg/executable-hooks? ".")))
      (cg/repair-hook-modes! ".")
      (is (true? (cg/executable-hooks? ".")))
      (finally
        (cg/repair-hook-modes! ".")))))

