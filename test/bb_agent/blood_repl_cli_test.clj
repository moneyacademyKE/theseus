(ns bb-agent.blood-repl-cli-test
  "Tests for the `bb blood:repl` task wiring in bb.edn.

   The task owns the REPL's durable side: it reads BLOOD_REPL_HISTORY and
   BLOOD_REPL_SESSION, loads a persisted session on startup, appends every
   non-blank interactive line to the history file, persists the session after
   it changes, and supports the :history and :save commands. The wiring lives
   in bb.edn, so these tests read bb.edn and drive the real task as a
   subprocess against temporary paths."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-repl :as br]
            [bb-agent.blood-repl-history :as hist]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]))

(def ^:dynamic *tmp-dir* nil)

(use-fixtures :each
  (fn [f]
    (let [dir (fs/create-temp-dir {:prefix "blood-repl-cli-"})]
      (binding [*tmp-dir* dir]
        (try
          (f)
          (finally
            (fs/delete-tree dir)))))))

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

(defn- parse-bb-edn
  "Parse bb.edn as data. Falls back to edamame when the file carries reader
   macros that clojure.edn rejects."
  [text]
  (or (try (edn/read-string text) (catch Exception _ nil))
      (try ((requiring-resolve 'edamame.core/parse-string) text)
           (catch Exception _ nil))))

(defn- bb-edn-text
  "Raw text of bb.edn."
  []
  (slurp (str (fs/path (repo-root) "bb.edn"))))

(defn- blood-repl-task
  "The `blood:repl` task map as data."
  []
  (get-in (parse-bb-edn (bb-edn-text)) [:tasks 'blood:repl]))

(defn- tmp-path
  "Path of a scratch file inside the current test's temp directory."
  [name]
  (str (fs/path *tmp-dir* name)))

(defn- run-repl
  "Run `bb blood:repl` as a subprocess.

   :input is stdin text (interactive mode), :args are command-line arguments
   (single-shot mode). BLOOD_REPL_HISTORY and BLOOD_REPL_SESSION point at
   scratch files; :env adds further environment overrides."
  [{:keys [input args history session env]}]
  (let [root (repo-root)
        bb-bin (some-> (fs/which "bb") str)]
    (when-not bb-bin
      (throw (ex-info "bb executable not found on PATH" {})))
    (let [proc (apply p/process
                      {:in (java.io.ByteArrayInputStream.
                            (.getBytes (or input "") "UTF-8"))
                       :out :string :err :string :dir root
                       :extra-env (merge {"BLOOD_REPL_HISTORY" history
                                          "BLOOD_REPL_SESSION" session}
                                         env)}
                      bb-bin "blood:repl" (or args []))
          r (deref proc 180000 :timeout)]
      {:out (or (:out r) "") :err (or (:err r) "") :exit (or (:exit r) :timeout)})))

(deftest bb-edn-parses-cleanly-test
  (let [edn-map (parse-bb-edn (bb-edn-text))]
    (is (map? edn-map) "bb.edn must parse as a map")
    (is (contains? (:tasks edn-map) 'blood:repl))
    (is (seq (get-in edn-map [:tasks 'blood:repl :task]))
        "blood:repl must carry a task body")))

(deftest blood-repl-task-requires-history-ns-test
  (let [task (blood-repl-task)
        requires (map first (filter vector? (:requires task)))]
    (is (some #{'bb-agent.blood-repl-history} requires)
        "the task must require the history namespace")
    (is (some #{'bb-agent.blood-repl} requires))
    (is (str/includes? (str (:doc task)) "BLOOD_REPL_HISTORY"))
    (is (str/includes? (str (:doc task)) "BLOOD_REPL_SESSION"))))

(deftest history-round-trip-with-temp-paths-test
  (let [history (tmp-path "blood_repl.history")
        session (tmp-path "blood_repl_session.edn")
        def "pub fn f() -> u8 { 1u8 }"]
    (is (= ["assert 1u64 == 1u64"]
           (hist/append-history! history "assert 1u64 == 1u64" {})))
    (is (= ["assert 1u64 == 1u64"] (hist/load-history history)))
    (is (= "assert 1u64 == 1u64\n" (slurp history)))
    (is (= {:defs [def] :engine :native}
           (hist/save-session! session {:defs [def] :engine :native})))
    (is (= {:defs [def] :engine :native} (hist/load-session session)))))

(deftest blood-repl-task-persists-history-and-session-test
  (let [history (tmp-path "e2e.history")
        session (tmp-path "e2e.session.edn")
        r (run-repl {:input ":help\n:defs\n:history\n:save\n"
                     :history history :session session})]
    (is (= 0 (:exit r)) (str (:out r) (:err r)))
    (is (str/includes? (:out r) "Blood REPL commands"))
    (is (str/includes? (:out r) "No definitions yet."))
    (is (str/includes? (:out r) "Session saved"))
    (is (= [":help" ":defs" ":history" ":save"] (hist/load-history history))
        "every non-blank interactive line is appended to history")
    (let [saved (hist/load-session session)]
      (is (some? saved) ":save must persist the session")
      (is (= [] (:defs saved)))
      (is (= :vm (:engine saved))))))

(deftest blood-repl-task-loads-persisted-session-test
  (let [history (tmp-path "load.history")
        session (tmp-path "load.session.edn")
        def "pub fn triple(n: i64) -> i64 { n * 3 }"]
    (hist/save-session! session {:defs [def] :engine :native})
    (let [r (run-repl {:input ":defs\n" :history history :session session})]
      (is (= 0 (:exit r)) (str (:out r) (:err r)))
      (is (str/includes? (:out r) "triple")
          "a persisted session must be loaded on startup"))
    (is (= [def] (:defs (hist/load-session session)))
        "a session that did not change must survive the run")))

(deftest blood-repl-task-skips-blank-lines-test
  (let [history (tmp-path "blank.history")
        session (tmp-path "blank.session.edn")
        r (run-repl {:input "\n   \n:help\n" :history history :session session})]
    (is (= 0 (:exit r)) (str (:out r) (:err r)))
    (is (= [":help"] (hist/load-history history))
        "blank lines are not written to history")))

(deftest blood-repl-single-shot-help-exits-zero-test
  (let [history (tmp-path "single.history")
        session (tmp-path "single.session.edn")
        r (run-repl {:args [":help"] :history history :session session})]
    (is (= 0 (:exit r)) (str (:out r) (:err r)))
    (is (str/includes? (:out r) "Blood REPL commands"))))

(deftest blood-repl-single-shot-unknown-command-exits-one-test
  (let [history (tmp-path "unknown.history")
        session (tmp-path "unknown.session.edn")
        r (run-repl {:args [":not-a-command"] :history history :session session})]
    (is (= 1 (:exit r)) (str (:out r) (:err r)))
    (is (str/includes? (:err r) "Unknown command"))))

(deftest blood-repl-single-shot-eval-failure-exits-one-test
  (let [history (tmp-path "eval.history")
        session (tmp-path "eval.session.edn")
        r (run-repl {:args ["assert 1u64 == 1u64"]
                     :history history :session session
                     :env {"BLOOD_BIN" "/nonexistent/blood-binary"}})]
    (is (= 1 (:exit r)) (str (:out r) (:err r)))
    (is (str/includes? (:err r) "blood binary not found"))))

(deftest blood-repl-single-shot-eval-success-exits-zero-test
  (let [history (tmp-path "ok.history")
        session (tmp-path "ok.session.edn")]
    (if (br/available?)
      (let [r (run-repl {:args ["assert 1u64 == 1u64"]
                         :history history :session session})]
        (is (= 0 (:exit r)) (str (:out r) (:err r))))
      (is (some? (br/resolve-bin {}))
          "single-shot mode needs a blood binary to evaluate against"))))
