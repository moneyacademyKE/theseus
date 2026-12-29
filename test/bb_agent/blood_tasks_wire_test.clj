(ns bb-agent.blood-tasks-wire-test
  "Tests for the `blood:sync` and `blood:watch` task wiring in bb.edn.

  Both are operator-facing entry points into the hybrid stack: `blood:sync`
  syncs Beads tasks into the BloodBankai store (dry run by default), and
  `blood:watch` watches the native binaries for latency drift against a
  saved baseline. The wiring lives in bb.edn, so it is verified by reading
  the task map as data, by checking the file order, and by driving the real
  `bb blood:sync` task as a subprocess.

  Nothing here writes to the Beads store or the BloodBankai store, and no
  native binary is spawned: the subprocess cases stop at `--help` and at a
  missing beads file, both of which return before any store is touched."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [clojure.walk :as walk]))

(def ^:dynamic *tmp-dir* nil)

(use-fixtures :each
  (fn [f]
    (let [dir (fs/create-temp-dir {:prefix "blood-tasks-wire-"})]
      (binding [*tmp-dir* dir]
        (try
          (f)
          (finally
            (fs/delete-tree dir)))))))

;; --- reading bb.edn --------------------------------------------------------

(defn- repo-root
  "Nearest ancestor of the working directory that holds bb.edn and src/."
  []
  (loop [dir (str (fs/absolutize (fs/cwd)))]
    (let [parent (str (fs/parent dir))]
      (cond
        (and (fs/exists? (fs/path dir "bb.edn"))
             (fs/exists? (fs/path dir "src" "bb_agent")))
        dir
        (= parent dir) nil
        :else (recur parent)))))

(defn- bb-edn-text
  "Raw text of bb.edn."
  []
  (slurp (str (fs/path (repo-root) "bb.edn"))))

(defn- parse-bb-edn
  "Parse bb.edn as data. Falls back to edamame when the file carries reader
  macros clojure.edn rejects - bb.edn has regex literals."
  [text]
  (or (try (edn/read-string text) (catch Exception _ nil))
      (try ((requiring-resolve 'edamame.core/parse-string) text)
           (catch Exception _ nil))))

(defn- parsed-tasks
  "The :tasks map of bb.edn as data."
  []
  (get (parse-bb-edn (bb-edn-text)) :tasks))

(defn- task
  "One task map by its symbol key."
  [k]
  (get (parsed-tasks) k))

(defn- requires-of
  "The namespace symbols a task requires."
  [t]
  (map first (filter vector? (:requires t))))

(defn- symbols-in
  "Every symbol appearing anywhere inside `x`."
  [x]
  (let [acc (atom #{})]
    (walk/postwalk (fn [form]
                     (when (symbol? form) (swap! acc conj form))
                     form)
                   x)
    @acc))

(defn- run-bb
  "Run `bb <args>` as a subprocess from the repo root."
  [& args]
  (let [root (repo-root)
        bb-bin (some-> (fs/which "bb") str)]
    (when-not bb-bin
      (throw (ex-info "bb executable not found on PATH" {})))
    (let [proc (apply p/process
                      {:out :string :err :string :dir root}
                      bb-bin args)
          r (deref proc 180000 :timeout)]
      {:out (or (:out r) "") :err (or (:err r) "") :exit (or (:exit r) :timeout)})))

;; --- bb.edn parses ---------------------------------------------------------

(deftest bb-edn-parses-cleanly-test
  (let [edn-map (parse-bb-edn (bb-edn-text))]
    (is (map? edn-map) "bb.edn must parse as a map")
    (is (map? (:tasks edn-map)) "bb.edn must carry a :tasks map")
    (is (> (count (:tasks edn-map)) 100)
        "bb.edn must still carry the whole task roster")))

;; --- blood:sync ------------------------------------------------------------

(deftest blood-sync-task-exists-test
  (let [t (task 'blood:sync)]
    (is (some? t) "blood:sync must exist in bb.edn")
    (is (seq (:task t)) "blood:sync must carry a task body")))

(deftest blood-sync-doc-documents-the-flags-test
  (let [doc (str (:doc (task 'blood:sync)))]
    (is (str/includes? doc "--beads-file"))
    (is (str/includes? doc "--apply"))
    (is (str/includes? doc "--limit"))))

(deftest blood-sync-requires-the-cli-namespace-test
  (is (some #{'bb-agent.blood-sync-cli} (requires-of (task 'blood:sync)))))

(deftest blood-sync-task-body-runs-the-cli-and-exits-test
  (let [syms (symbols-in (task 'blood:sync))]
    (is (contains? syms 'sync-cli/-main)
        "the task body must call the CLI entry point")
    (is (contains? syms '*command-line-args*)
        "the CLI must receive the command line")
    (is (contains? syms 'System/exit)
        "the task must exit with the CLI's exit code")))

;; --- blood:watch -----------------------------------------------------------

(deftest blood-watch-task-exists-test
  (let [t (task 'blood:watch)]
    (is (some? t) "blood:watch must exist in bb.edn")
    (is (seq (:task t)) "blood:watch must carry a task body")))

(deftest blood-watch-requires-bench-and-health-watch-test
  (let [reqs (requires-of (task 'blood:watch))]
    (is (some #{'bb-agent.blood-health-watch} reqs))
    (is (some #{'bb-agent.blood-bench} reqs))))

(deftest blood-watch-doc-documents-save-and-the-baseline-env-test
  (let [doc (str (:doc (task 'blood:watch)))]
    (is (str/includes? doc "--save"))
    (is (str/includes? doc "BLOOD_BENCH_BASELINE"))))

(deftest blood-watch-task-body-wires-check-save-and-exit-test
  (let [syms (symbols-in (task 'blood:watch))]
    (is (contains? syms 'watch/check!)
        "the task must run the health check")
    (is (contains? syms 'bench/compare-hybrid!)
        "--save must benchmark through blood-bench")
    (is (contains? syms 'watch/save-baseline!)
        "--save must write the baseline")
    (is (contains? syms 'watch/format-alerts)
        "the task must render the alerts")
    (is (contains? syms 'System/exit)
        "the task must exit 1 when the check is not :ok?")))

(deftest blood-watch-defaults-the-baseline-path-test
  (let [body (pr-str (task 'blood:watch))]
    (is (str/includes? body "BLOOD_BENCH_BASELINE")
        "the baseline path must come from the environment")
    (is (str/includes? body ".theseus/blood_bench_baseline.edn")
        "the default baseline path must be under ~/.theseus")))

;; --- file order ------------------------------------------------------------

(deftest blood-tasks-follow-blood-repl-in-the-file-test
  (let [text (bb-edn-text)
        ;; Anchor on the task DEFINITIONS, not bare names: a docstring that
        ;; mentions blood:sync (test:bb-agent-live does) is not a definition
        ;; and must not read as a file-order violation.
        i-repl (str/index-of text " blood:repl {")
        i-sync (str/index-of text " blood:sync {")
        i-watch (str/index-of text " blood:watch {")
        i-e2e (str/index-of text "   test:e2e:all {:doc")]
    (is (some? i-repl))
    (is (some? i-sync))
    (is (some? i-watch))
    (is (some? i-e2e))
    (is (< i-repl i-sync) "blood:sync must come after blood:repl")
    (is (< i-sync i-watch) "blood:watch must come after blood:watch's sibling")
    (is (< i-watch i-e2e) "both blood tasks must sit before test:e2e:all")))

;; --- the real task ---------------------------------------------------------

(deftest blood-sync-help-task-exits-zero-test
  (let [r (run-bb "blood:sync" "--help")]
    (is (= 0 (:exit r)) (str (:out r) (:err r)))
    (is (str/includes? (:out r) "--beads-file"))
    (is (str/includes? (:out r) "--apply"))
    (is (str/includes? (:out r) "--limit"))))

(deftest blood-sync-missing-beads-file-exits-one-test
  (let [r (run-bb "blood:sync" "--beads-file"
                  (str (fs/path *tmp-dir* "absent.edn")))]
    (is (= 1 (:exit r)) (str (:out r) (:err r)))
    (is (str/includes? (:out r) "failed"))
    (is (str/includes? (:out r) "not found"))))
