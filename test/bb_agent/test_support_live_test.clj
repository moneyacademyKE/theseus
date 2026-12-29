(ns bb-agent.test-support-live-test
  "bd-66bd: a live-gated test must never pass in silence.

  Before this seam, a body gated on an external binary read `(when (ur/available?)
  ...)`; with the binary missing it vanished and clojure.test still reported
  `Ran 12 tests containing 0 assertions, 0 failures` — a green that meant nothing,
  on any box that lacked the binary. `live` keeps the skip but counts and prints
  it, the unit runner names the tally, and the tree sweep below is the absence
  gate that stops the silent shape from coming back."
  (:require [babashka.process :as p]
            [bb-agent.test-support :as sup :refer [live]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private test-dir "test/bb_agent")

(defn- witness-run
  "Run the sticky-pool suite in a child `bb` whose BLOODUNISON_BIN points at a
  path that cannot exist, so only the skip machinery is under test. A child is
  required: getenv is fixed for the life of the JVM, so no in-process binding can
  make the binary look absent. Output is redirected to a file because a captured
  stream must be slurped, not str'd."
  []
  (let [out-file (str (System/getProperty "java.io.tmpdir") "/bd-66bd-witness.out")
        expr (str "(require (quote bb-agent.test-support) (quote bb-agent.blood-unison-session-test)"
                  " (quote clojure.test))"
                  " (bb-agent.test-support/reset-skips!)"
                  " (print (with-out-str (clojure.test/run-tests (quote bb-agent.blood-unison-session-test))))"
                  " (println \"WITNESS-SKIPS\" (bb-agent.test-support/skip-count))")
        proc @(p/process ["sh" "-c"
                          (str "BLOODUNISON_BIN=/nonexistent exec bb -cp src:test -e '"
                               expr "' > " out-file " 2>&1")]
                         {:out :string})]
    {:exit (:exit proc) :out (slurp out-file)}))

(deftest live-counts-a-skip-when-the-gate-is-false
  (let [before (sup/skip-count)
        out (with-out-str (live false (is (= :never :reached))))
        entry (last (sup/skips))]
    (testing "the false branch records exactly one skip"
      (is (= 1 (- (sup/skip-count) before))))
    (testing "the skip is announced on stdout, not swallowed"
      (is (str/starts-with? (str/triml out) "SKIP"))
      (is (str/includes? out "gate false: false")))
    (testing "the record names the gate form"
      (is (= "gate false: false" (:reason entry))))))

(deftest body-runs-and-nothing-is-counted-when-the-gate-is-true
  (let [before (sup/skip-count)
        out (with-out-str (live true (is (= :reached :reached))))]
    (is (zero? (- (sup/skip-count) before)))
    (is (not (str/includes? out "SKIP")))))

(deftest recorded-skip-names-a-real-location
  (sup/reset-skips!)
  (live false (is (= :never :reached)))
  (let [w (:where (last (sup/skips)))]
    (is (re-find #"^(?!NO_SOURCE_PATH|unknown-source).+\.clj:\d+$" w)
        (str "skip location is not a resolvable file:line: " w))))

(deftest reset-skips-zeroes-the-tally
  (sup/record-skip! "where/a.clj:1" "manual")
  (is (pos? (sup/skip-count)))
  (is (zero? (sup/reset-skips!)))
  (is (empty? (sup/skips)))
  (is (= "0 skipped (live gate)" (sup/skip-suffix 0))))

(deftest sweep-flags-a-silent-gate-and-ignores-prose
  (let [dir (io/file (System/getProperty "java.io.tmpdir") "bd-66bd-sweep")
        planted (.getPath (io/file dir "planted_test.clj"))]
    (.mkdirs dir)
    (spit (io/file dir "planted_test.clj")
          "(ns planted-test)\n(deftest a-test\n  (when (ur/available?)\n    (is true)))\n")
    (spit (io/file dir "prose_test.clj")
          "(ns prose-test\n  \"the retired shape was (when (ur/available?) ...).\")\n")
    (let [sites (sup/silent-gate-sites dir)]
      (is (= [{:file planted :count 1}] sites)
          (str "sweep should flag only the planted gate, saw: " (pr-str sites))))
    (is (= 1 (sup/total-silent-gates dir)))))

(deftest no-silent-live-gates-remain-under-test-bb-agent
  (is (empty? (sup/silent-gate-sites test-dir))
      "silent (when ...available?) gates still present in the test tree"))

(deftest unit-runner-owns-the-skip-tally
  (let [src (slurp (io/file test-dir "unit_runner.clj"))]
    (is (str/includes? src "[bb-agent.test-support :as sup]")
        "the runner must require the skip seam")
    (is (str/includes? src "(sup/reset-skips!)")
        "the runner must zero the counter before the run")
    (is (str/includes? src "(sup/skip-suffix (sup/skip-count))")
        "the runner must print the tally in its summary")
    (is (= 2 (long (count (re-seq #"bb-agent\.test-support-live-test" src))))
        "the guard suite must be in both the requires and the roster")))

(deftest binary-less-run-reports-skips-not-silence
  (live (= 0 (:exit @(p/process ["bb" "--version"] {:out :string :err :string})))
    (let [res (witness-run)
          out (:out res)]
      (is (zero? (:exit res)) (str "child run exited " (:exit res) ": " out))
      (is (re-find #"WITNESS-SKIPS [1-9][0-9]*" out)
          (str "the absent binary produced no visible skip count: " out))
      (is (str/includes? out "SKIP ") (str "no per-body SKIP line: " out))
      (is (re-find #"Ran \d+ tests containing \d+ assertions" out)
          (str "no run summary: " out))
      (is (str/includes? out "0 failures")
          "the run stays green — this seam is about visibility, not red"))))
