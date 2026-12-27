(ns bb-agent.cli-agent-isolate-test
  "Isolated headless CLI sessions (Wave 11, w11-cli-isolate).

   `--new` / `--ephemeral` (or THESEUS_CLI_ISOLATE=1) mints a unique session
   id (`cli-ephemeral-<uuid prefix>`) so parallel headless CLI workers never
   append to the same default.edn. Bare `theseus PROMPT` stays exactly as it
   was: same session, same file, same behaviour."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.cli-agent :as cli-agent]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.rich :as rich]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private ephemeral-id-re #"^cli-ephemeral-[0-9a-f]{12}$")
(def ^:private ephemeral-file-re #"^cli-ephemeral-[0-9a-f]{12}\.edn$")

(defn- capture
  "Run `run-prompt!` with the turn runner stubbed and a hermetic home.

   `opts` may carry :isolate-env — the ambient THESEUS_CLI_ISOLATE value to
   simulate — so the unit seam never depends on the machine's environment.
   Returns {:calls [{:cfg :prompt}] :usage {:msg :code} :out \"stdout\"}."
  [args & [{:keys [isolate-env]}]]
  (let [home (fs/create-temp-dir {:prefix "theseus-cli-isolate-unit-"})
        calls (atom [])
        usage (atom nil)
        out (java.io.StringWriter.)
        isolate? (cli-agent/isolate-requested? (or isolate-env "0"))]
    (try
      (with-redefs [config/home (constantly (str home))
                    cli-agent/isolate-requested? (constantly isolate?)
                    core/run-turn! (fn [cfg prompt]
                                     (swap! calls conj {:cfg cfg :prompt prompt})
                                     {:turn/ok true :assistant/final "ok"})
                    rich/final-message (constantly "ok")
                    rich/terminal identity]
        (binding [*out* out]
          (cli-agent/run-prompt! args
                                  (constantly {:provider :fake
                                               :model "fake-deterministic"
                                               :session/id "default"})
                                  (fn [msg code] (reset! usage {:msg msg :code code})))))
      {:calls @calls :usage @usage :out (str out)}
      (finally
        (fs/delete-tree home)))))

;;; ---------------------------------------------------------------- unit seam

(deftest bare-prompt-keeps-the-configured-session
  (let [{:keys [calls usage]} (capture ["say" "pong"])]
    (is (nil? usage) "a bare prompt is not a usage error")
    (is (= 1 (count calls)))
    (is (= "say pong" (:prompt (first calls))))
    (is (= "default" (get-in (first calls) [:cfg :session/id]))
        "backwards compatibility: the prompt still lands in the configured session")))

(deftest bare-prompt-never-mints-an-ephemeral-session
  (let [{:keys [calls]} (capture ["say" "pong"])]
    (is (not (re-matches ephemeral-id-re (get-in (first calls) [:cfg :session/id])))
        "no flag, no env var, no new session file")))

(deftest new-flag-mints-an-ephemeral-session-id
  (let [{:keys [calls usage]} (capture ["--new" "say" "pong"])
        cfg (:cfg (first calls))]
    (is (nil? usage))
    (is (= "say pong" (:prompt (first calls))) "the flag never leaks into the prompt")
    (is (re-matches ephemeral-id-re (:session/id cfg)))
    (is (not= "default" (:session/id cfg))
        "an isolated worker must not append to default.edn")))

(deftest ephemeral-alias-behaves-like-new
  (let [{:keys [calls]} (capture ["--ephemeral" "say" "pong"])]
    (is (re-matches ephemeral-id-re (get-in (first calls) [:cfg :session/id])))))

(deftest isolate-flag-composes-with-ask-in-either-order
  (let [c1 (:calls (capture ["--new" "--ask" "hi"]))
        c2 (:calls (capture ["--ask" "--new" "hi"]))]
    (doseq [calls [c1 c2]]
      (is (fn? (get-in (first calls) [:cfg :approval/ask]))
          "--ask still installs the interactive approver")
      (is (re-matches ephemeral-id-re (get-in (first calls) [:cfg :session/id]))
          "--ask and --new compose in either order"))))

(deftest explicit-thread-wins-over-isolation
  (let [c1 (:calls (capture ["--new" "--thread" "review" "hi"]))
        c2 (:calls (capture ["--thread" "review" "--new" "hi"]))]
    (doseq [calls [c1 c2]]
      (is (= "cli-thread-review" (get-in (first calls) [:cfg :session/id]))
          "a named thread is an explicit identity; isolation never overrides it"))))

(deftest two-isolated-runs-never-share-a-session-id
  (let [a (get-in (capture ["--new" "one"]) [:calls 0 :cfg :session/id])
        b (get-in (capture ["--new" "two"]) [:calls 0 :cfg :session/id])]
    (is (not= a b) "parallel workers get distinct session ids")
    (is (re-matches ephemeral-id-re a))
    (is (re-matches ephemeral-id-re b))))

(deftest ephemeral-session-id-shape-is-unique
  (let [id (cli-agent/ephemeral-session-id)]
    (is (re-matches ephemeral-id-re id))
    (is (not= id (cli-agent/ephemeral-session-id))
        "every call mints a fresh id")))

(deftest isolate-env-var-truth-table
  (is (cli-agent/isolate-requested? "1"))
  (is (cli-agent/isolate-requested? "true"))
  (is (cli-agent/isolate-requested? "TRUE"))
  (is (cli-agent/isolate-requested? " 1 "))
  (is (not (cli-agent/isolate-requested? "0")))
  (is (not (cli-agent/isolate-requested? "false")))
  (is (not (cli-agent/isolate-requested? "")))
  (is (not (cli-agent/isolate-requested? nil)))
  (is (= (cli-agent/isolate-requested? (System/getenv "THESEUS_CLI_ISOLATE"))
         (cli-agent/isolate-requested?))
      "the no-arg arity reads the process environment, not a private copy"))

(deftest env-var-set-isolates-without-any-flag
  (let [{:keys [calls]} (capture ["say" "pong"] {:isolate-env "1"})]
    (is (re-matches ephemeral-id-re (get-in (first calls) [:cfg :session/id]))
        "THESEUS_CLI_ISOLATE=1 isolates the session with no flag at all")))

(deftest usage-text-documents-the-new-flag
  (let [{:keys [usage]} (capture [])]
    (is (= 2 (:code usage)))
    (is (str/includes? (:msg usage) "[--new]")))
  (let [{:keys [usage]} (capture ["--bogus-flag" "hello"])]
    (is (= 2 (:code usage)))
    (is (str/includes? (:msg usage) "Unknown flag: --bogus-flag"))
    (is (str/includes? (:msg usage) "[--new]"))))

(deftest unknown-and-invalid-inputs-still-fail-the-old-way
  (let [{:keys [usage calls]} (capture ["--bogus-flag" "hello"])]
    (is (= 2 (:code usage)))
    (is (empty? calls) "a rejected prompt never reaches the provider"))
  (let [{:keys [usage calls]} (capture ["--thread" "not/a/name" "x"])]
    (is (= 2 (:code usage)))
    (is (str/includes? (:msg usage) "Thread name must be"))
    (is (empty? calls)))
  (let [{:keys [usage calls]} (capture ["--ask" "--ask" "x"])]
    (is (= 2 (:code usage)) "a repeated --ask is still an unknown flag")
    (is (empty? calls))))

(deftest double-dash-still-ends-flag-parsing
  (let [{:keys [calls]} (capture ["--new" "--" "--weird"])]
    (is (= "--weird" (:prompt (first calls)))))
  (let [{:keys [usage calls]} (capture ["--new" "--"])]
    (is (= 2 (:code usage)))
    (is (empty? calls))))

;;; ------------------------------------------------------------- e2e receipts

(defn- shell!
  "Run `bb ...` against a throwaway Theseus home.
   THESEUS_CLI_ISOLATE defaults to \"0\" so a bare run is deterministic no
   matter what the machine's environment says; a test that wants isolation
   passes its own value."
  [home env args]
  (apply p/shell {:out :string :err :string :continue true
                  :extra-env (merge {"THESEUS_CLI_ISOLATE" "0"}
                                    (zipmap ["THESEUS_HOME" "HOME" "USERPROFILE"]
                                            (repeat (str home)))
                                    env)}
         "bb" args))

(defn- session-files
  "The persisted session file names in a throwaway home (.edn only)."
  [home]
  (let [dir (fs/path home "state" "sessions")]
    (if (fs/exists? dir)
      (set (filter #(str/ends-with? % ".edn") (map fs/file-name (fs/list-dir dir))))
      #{})))

(defn- turns-in [home file]
  (edn/read-string (slurp (str (fs/path home "state" "sessions" file)))))

(deftest bare-theseus-prompt-still-writes-default-edn
  (let [home (fs/create-temp-dir {:prefix "theseus-cli-isolate-bare-"})]
    (try
      (let [result (shell! home {} ["agent" "say" "pong"])]
        (is (= 0 (:exit result)) (:err result))
        (is (= "pong" (str/trim (:out result))))
        (is (= #{"default.edn"} (session-files home))
            "no flag means no new session file — byte-for-byte the old behaviour")
        (is (= "default" (:session/id (first (turns-in home "default.edn"))))))
      (finally
        (fs/delete-tree home)))))

(deftest new-flag-writes-an-isolated-session-file
  (let [home (fs/create-temp-dir {:prefix "theseus-cli-isolate-new-"})]
    (try
      (let [result (shell! home {} ["agent" "--new" "say" "pong"])
            files (session-files home)]
        (is (= 0 (:exit result)) (:err result))
        (is (= "pong" (str/trim (:out result))))
        (is (= 1 (count files)) "exactly one session file, and it is not default.edn")
        (let [f (first files)]
          (is (re-matches ephemeral-file-re f))
          (is (= (subs f 0 (- (count f) 4)) (:session/id (first (turns-in home f))))
              "the turn is filed under the isolated session id")))
      (finally
        (fs/delete-tree home)))))

(deftest env-var-isolates-the-session-too
  (let [home (fs/create-temp-dir {:prefix "theseus-cli-isolate-env-"})]
    (try
      (let [result (shell! home {"THESEUS_CLI_ISOLATE" "1"} ["agent" "say" "pong"])
            files (session-files home)]
        (is (= 0 (:exit result)) (:err result))
        (is (= 1 (count files)))
        (is (re-matches ephemeral-file-re (first files))
            "THESEUS_CLI_ISOLATE=1 isolates without any flag"))
      (finally
        (fs/delete-tree home)))))

(deftest env-var-off-keeps-the-default-session
  (let [home (fs/create-temp-dir {:prefix "theseus-cli-isolate-envoff-"})]
    (try
      (let [result (shell! home {"THESEUS_CLI_ISOLATE" "0"} ["agent" "say" "pong"])
            files (session-files home)]
        (is (= 0 (:exit result)) (:err result))
        (is (= #{"default.edn"} files)
            "THESEUS_CLI_ISOLATE=0 is the old behaviour, byte for byte"))
      (finally
        (fs/delete-tree home)))))

(deftest two-isolated-workers-never-collide-in-one-file
  (let [home (fs/create-temp-dir {:prefix "theseus-cli-isolate-par-"})]
    (try
      (let [r1 (shell! home {} ["agent" "--new" "say" "one"])
            r2 (shell! home {} ["agent" "--new" "say" "two"])
            files (session-files home)]
        (is (= 0 (:exit r1)) (:err r1))
        (is (= 0 (:exit r2)) (:err r2))
        (is (= 2 (count files)) "two workers, two session files — no collision")
        (doseq [f files]
          (is (re-matches ephemeral-file-re f))
          (is (= 1 (count (turns-in home f)))
              "each worker owns its own history; neither appended to the other")))
      (finally
        (fs/delete-tree home)))))
