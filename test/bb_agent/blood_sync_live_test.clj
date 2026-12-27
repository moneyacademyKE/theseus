(ns bb-agent.blood-sync-live-test
  "Subprocess smoke test for the `bb blood:sync` task.

  The CLI is driven the way an operator drives it: a real `bb blood:sync`
  subprocess, a temp Beads EDN file holding two sample beads, and the
  default dry run. The Beads file must come back byte-identical, and the
  process must exit 0 when the `bloodbankai` binary can answer, or say so
  gracefully when it cannot.

  The real binary is used when this machine has one. A stub binary stands
  in for the deterministic assertions, so the dry-run contract (list, never
  create) is checked at the process boundary and not merely at the function
  boundary. Nothing here writes to a real store: a dry run only reads."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-bankai :as bk]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private sample-beads
  [{:id "bd-live-1" :title "Live smoke one" :description "First sample bead"
    :priority :p1 :status :open :labels ["smoke"]}
   {:id "bd-live-2" :title "Live smoke two" :description "Second sample bead"
    :priority :p2 :status :open :labels ["smoke"]}])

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

(defn- bb-bin
  "The `bb` executable on PATH, or nil."
  []
  (some-> (fs/which "bb") str))

(defn- run-sync
  "Run `bb blood:sync` as a subprocess with `args` after the task name.

  `:env` adds environment overrides for the child, which is how the binary
  is pointed at a stub or at nothing at all."
  [{:keys [args env]}]
  (let [root (repo-root)
        bin (bb-bin)]
    (when-not bin
      (throw (ex-info "bb executable not found on PATH" {})))
    (let [proc (apply p/process
                      {:out :string :err :string :dir root :extra-env (or env {})}
                      bin "blood:sync" (or args []))
          r (deref proc 120000 :timeout)]
      {:out (or (:out r) "") :err (or (:err r) "") :exit (or (:exit r) :timeout)})))

(defn- write-beads!
  "Write the two sample beads to `path` and return the bytes written."
  [path]
  (let [text (pr-str sample-beads)]
    (spit path text)
    text))

(defn- stub-binary!
  "Write an executable stub `bloodbankai` into `dir`. The stub logs its argv
  to $BLOOD_SYNC_STUB_LOG and answers every verb with an empty store.

  `spit` takes one content argument, so the whole script is one string.

  Returns the stub path."
  [dir]
  (let [stub (str (fs/path dir "bloodbankai"))
        script (str "#!/bin/sh\n"
                    "if [ -n \"$BLOOD_SYNC_STUB_LOG\" ]; then\n"
                    "  printf '%s\\n' \"$*\" >> \"$BLOOD_SYNC_STUB_LOG\"\n"
                    "fi\n"
                    "printf '{\"tasks\":[]}'\n")]
    (spit stub script)
    (.setExecutable (java.io.File. ^String stub) true)
    stub))

(defn- store-ready?
  "True when the checkout holds a readable bankai store, so a live run has
  something to list."
  []
  (fs/exists? (fs/path (repo-root) ".bankai" "tasks.bdb")))

;; --- the live run -----------------------------------------------------------

(deftest live-sync-dry-run-leaves-the-beads-file-byte-identical
  (let [dir (fs/create-temp-dir {:prefix "blood-sync-live-"})]
    (try
      (let [beads (str (fs/path dir "beads.edn"))
            before (write-beads! beads)
            r (run-sync {:args ["--beads-file" beads]})
            after (slurp beads)
            text (str (:out r) (:err r))]
        (is (= before after)
            "a dry run must leave the beads file byte-identical")
        (is (or (str/includes? text "dry run")
                (str/includes? text "blood-sync"))
            (str "the output must mention the dry run or blood-sync, got: " text))
        (if (and (bk/available? {}) (store-ready?))
          (is (= 0 (:exit r))
              (str "exit=" (:exit r) " out=" (:out r) " err=" (:err r)))
          (do
            (is (= 1 (:exit r))
                (str "exit=" (:exit r) " out=" (:out r) " err=" (:err r)))
            (is (or (str/includes? text "binary not found")
                    (str/includes? text "could not read the bloodbankai store"))
                (str "expected a graceful failure, got: " text)))))
      (finally
        (fs/delete-tree dir)))))

(deftest live-sync-reports-a-missing-binary-gracefully
  (let [dir (fs/create-temp-dir {:prefix "blood-sync-live-"})]
    (try
      (let [beads (str (fs/path dir "beads.edn"))
            before (write-beads! beads)
            r (run-sync {:args ["--beads-file" beads]
                         :env {"BLOODBANKAI_BIN"
                               (str (fs/path dir "no-such-bloodbankai"))}})
            text (str (:out r) (:err r))]
        (is (= 1 (:exit r)) text)
        (is (str/includes? text "binary not found") text)
        (is (str/includes? text "blood-sync") text)
        (is (= before (slurp beads))
            "a failed dry run must not write to the beads file"))
      (finally
        (fs/delete-tree dir)))))

(deftest live-sync-plans-without-creating-when-the-store-is-empty
  (let [dir (fs/create-temp-dir {:prefix "blood-sync-live-"})]
    (try
      (let [beads (str (fs/path dir "beads.edn"))
            log (str (fs/path dir "stub.log"))
            stub (stub-binary! dir)
            before (write-beads! beads)
            r (run-sync {:args ["--beads-file" beads]
                         :env {"BLOODBANKAI_BIN" stub
                               "BLOOD_SYNC_STUB_LOG" log}})
            text (str (:out r) (:err r))]
        (is (= 0 (:exit r)) text)
        (is (str/includes? (:out r) "dry run") text)
        (is (str/includes? (:out r) "2 to create") text)
        (is (= before (slurp beads))
            "a dry run must leave the beads file byte-identical"))
      (finally
        (fs/delete-tree dir)))))

(deftest live-sync-never-invokes-create-in-a-dry-run
  (let [dir (fs/create-temp-dir {:prefix "blood-sync-live-"})]
    (try
      (let [beads (str (fs/path dir "beads.edn"))
            log (str (fs/path dir "stub.log"))
            stub (stub-binary! dir)
            _ (write-beads! beads)
            r (run-sync {:args ["--beads-file" beads]
                         :env {"BLOODBANKAI_BIN" stub
                               "BLOOD_SYNC_STUB_LOG" log}})
            calls (if (fs/exists? log)
                    (remove str/blank? (str/split-lines (slurp log)))
                    [])]
        (is (= 0 (:exit r)) (str (:out r) (:err r)))
        (is (= ["list"] calls)
            (str "a dry run must only list, but the binary saw: " calls))
        (is (not-any? #(str/includes? % "create") calls)
            (str "a dry run must never create, but the binary saw: " calls)))
      (finally
        (fs/delete-tree dir)))))

(deftest live-sync-without-a-beads-file-fails-cleanly
  (let [r (run-sync {:args []})
        text (str (:out r) (:err r))]
    (is (= 1 (:exit r)) text)
    (is (str/includes? text "no beads file given") text)))

(deftest live-sync-help-exits-zero
  (let [r (run-sync {:args ["--help"]})
        text (str (:out r) (:err r))]
    (is (= 0 (:exit r)) text)
    (is (str/includes? text "--beads-file") text)
    (is (str/includes? text "--apply") text)))
