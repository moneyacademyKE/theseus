(ns bb-agent.blood-chat-repl-cmd-test
  "Unit tests for the `/blood repl` meta-commands.

  The chat surface forwards the raw expression after `repl` to
  bb-agent.blood-repl, which owns the :defs / :reset / :vm / :native / :help
  dispatcher. These tests pin three things: the usage text documents the
  meta-commands, the raw expression crosses the seam untouched, and the
  session atom is mutated with the session the delegate returns.

  Delegates are reached through with-redefs, so no test ever shells out to a
  real blood binary. The end-to-end tests use the real dispatcher, whose
  meta-commands are pure - they never reach a binary."
  (:require [bb-agent.blood-chat :as chat]
            [bb-agent.blood-repl :as repl]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; ---------------------------------------------------------------------------
;; Fakes: the delegate is reached through a redefined var, never a binary.
;; ---------------------------------------------------------------------------

(def ^:private meta-commands
  "The REPL meta-commands, in the order the usage text lists them."
  [":defs" ":reset" ":vm" ":native" ":help"])

(def ^:private missing-bin
  "A binary path that does not exist. The meta-commands never touch it; the
  point is that they would fail loudly if they did."
  {:bin "/nonexistent/blood-not-here"})

(defn- repl-says
  "Run the chat handler with a fake repl engine.

  Returns {:text ... :seen [session expr opts] :calls n}. The fake returns
  the receipt it is handed, so the caller controls exactly what the chat
  surface sees."
  [receipt text opts]
  (let [seen (atom nil)
        calls (atom 0)
        out (atom nil)]
    (with-redefs [repl/handle-command! (fn [session expr o]
                                         (swap! calls inc)
                                         (reset! seen [session expr o])
                                         receipt)]
      (reset! out (chat/handle-command! text opts)))
    {:text @out :seen @seen :calls @calls}))

;; ---------------------------------------------------------------------------
;; parse-command: the meta-command survives parsing untouched
;; ---------------------------------------------------------------------------

(deftest parse-command-keeps-the-meta-command-raw
  (testing "each meta-command survives parsing as the whole expression"
    (doseq [cmd meta-commands]
      (is (= {:command :repl :expr cmd}
             (chat/parse-command (str "/blood repl " cmd)))
          (str "meta-command not parsed raw: " cmd))))
  (testing "the slash form is accepted too"
    (is (= {:command :repl :expr "/defs"}
           (chat/parse-command "/blood repl /defs"))))
  (testing "an ordinary expression keeps its spaces"
    (is (= {:command :repl :expr "assert triple(4) == 12"}
           (chat/parse-command "/blood repl assert triple(4) == 12")))))

;; ---------------------------------------------------------------------------
;; usage-text
;; ---------------------------------------------------------------------------

(deftest usage-text-documents-the-repl-meta-commands
  (let [usage (chat/usage-text)]
    (is (str/includes? usage "/blood repl"))
    (doseq [cmd meta-commands]
      (is (str/includes? usage cmd)
          (str "usage does not mention " cmd)))))

;; ---------------------------------------------------------------------------
;; handle-command!: the raw expression crosses the seam untouched
;; ---------------------------------------------------------------------------

(deftest repl-meta-commands-forward-the-raw-expression
  (doseq [cmd meta-commands]
    (let [session (atom {:engine :vm :defs []})
          {:keys [seen calls]} (repl-says {:ok? true
                                           :command (keyword (subs cmd 1))
                                           :session {:engine :vm :defs []}
                                           :engine :vm :out "ok" :err ""}
                                          (str "/blood repl " cmd)
                                          {:repl-session session
                                           :repl {:bin "/x/blood"}})]
      (is (= cmd (second seen))
          (str "raw expression not forwarded: " cmd))
      (is (= {:engine :vm :defs []} (first seen)))
      (is (= {:bin "/x/blood"} (nth seen 2)))
      (is (= 1 calls)))))

(deftest repl-meta-commands-render-the-delegate-output
  (doseq [cmd meta-commands]
    (let [{:keys [text]} (repl-says {:ok? true
                                     :command (keyword (subs cmd 1))
                                     :session {:engine :vm :defs []}
                                     :engine :vm :out (str "out:" cmd) :err ""}
                                    (str "/blood repl " cmd)
                                    {:repl-session (atom {:engine :vm :defs []})})]
      (is (= (str "out:" cmd) text)))))

;; ---------------------------------------------------------------------------
;; handle-command!: the session atom is mutated with the returned session
;; ---------------------------------------------------------------------------

(deftest repl-meta-commands-mutate-the-session-atom
  (testing ":reset clears the accumulated definitions"
    (let [session (atom {:engine :vm :defs ["pub fn a() -> i64 { 1 }"]})]
      (repl-says {:ok? true :command :reset
                  :session {:engine :vm :defs []}
                  :engine :vm :out "Session reset: definitions cleared."
                  :err ""}
                 "/blood repl :reset"
                 {:repl-session session})
      (is (= [] (:defs @session)))
      (is (= :vm (:engine @session)))))
  (testing ":vm and :native move the engine"
    (doseq [[cmd engine] [[":vm" :vm] [":native" :native]]]
      (let [session (atom {:engine :vm :defs []})]
        (repl-says {:ok? true :command (keyword (subs cmd 1))
                    :session {:engine engine :defs []}
                    :engine engine :out (str "Engine: " (name engine)) :err ""}
                   (str "/blood repl " cmd)
                   {:repl-session session})
        (is (= engine (:engine @session))
            (str "engine not mutated by " cmd)))))
  (testing ":defs and :help leave the definitions alone"
    (doseq [cmd [":defs" ":help"]]
      (let [defs ["pub fn a() -> i64 { 1 }"]
            session (atom {:engine :vm :defs defs})]
        (repl-says {:ok? true :command (keyword (subs cmd 1))
                    :session {:engine :vm :defs defs}
                    :engine :vm :out "ok" :err ""}
                   (str "/blood repl " cmd)
                   {:repl-session session})
        (is (= defs (:defs @session))))))
  (testing "the session map itself is never mutated in place"
    (let [original {:engine :vm :defs ["pub fn a() -> i64 { 1 }"]}
          session (atom original)]
      (repl-says {:ok? true :command :reset :session {:engine :vm :defs []}
                  :engine :vm :out "reset" :err ""}
                 "/blood repl :reset"
                 {:repl-session session})
      (is (= ["pub fn a() -> i64 { 1 }"] (:defs original)))))
  (testing "a receipt without a session leaves the atom alone"
    (let [session (atom {:engine :vm :defs ["pub fn a() -> i64 { 1 }"]})]
      (repl-says {:ok? true :command :defs :out "ok" :err ""}
                 "/blood repl :defs"
                 {:repl-session session})
      (is (= {:engine :vm :defs ["pub fn a() -> i64 { 1 }"]} @session)))))

;; ---------------------------------------------------------------------------
;; handle-command!: failures degrade to prose
;; ---------------------------------------------------------------------------

(deftest repl-an-unknown-meta-command-degrades-to-prose
  (let [{:keys [text]} (repl-says {:ok? false :command :wat
                                    :error :unknown-command
                                    :session {:engine :vm :defs []}
                                    :engine :vm :out "" :err "Unknown command: :wat"}
                                   "/blood repl :wat"
                                   {:repl-session (atom {:engine :vm :defs []})})]
    (is (str/includes? text "Unknown command"))
    (is (not (str/includes? text "Exception")))))

;; ---------------------------------------------------------------------------
;; End to end against the real dispatcher (pure - no binary involved)
;; ---------------------------------------------------------------------------

(deftest repl-meta-commands-work-against-the-real-dispatcher
  (testing "every meta-command answers without touching a binary"
    (doseq [cmd meta-commands]
      (let [session (atom {:engine :vm :defs []})
            text (chat/handle-command! (str "/blood repl " cmd)
                                       {:repl-session session
                                        :repl missing-bin})]
        (is (string? text))
        (is (not (str/includes? text "not found"))
            (str "meta-command " cmd " reached the binary path")))))
  (testing ":native moves the engine in the real dispatcher"
    (let [session (atom {:engine :vm :defs []})]
      (is (= "Engine: native"
             (chat/handle-command! "/blood repl :native"
                                   {:repl-session session :repl missing-bin})))
      (is (= :native (:engine @session)))))
  (testing ":reset clears the definitions in the real dispatcher"
    (let [session (atom {:engine :vm :defs ["pub fn a() -> i64 { 1 }"]})]
      (chat/handle-command! "/blood repl :reset"
                            {:repl-session session :repl missing-bin})
      (is (= [] (:defs @session)))))
  (testing ":defs lists what the session holds"
    (let [session (atom {:engine :vm :defs ["pub fn a() -> i64 { 1 }"]})]
      (is (str/includes? (chat/handle-command! "/blood repl :defs"
                                               {:repl-session session})
                          "pub fn a() -> i64 { 1 }"))))
  (testing ":help shows the REPL commands"
    (let [text (chat/handle-command! "/blood repl :help" {})]
      (is (str/includes? text ":defs"))
      (is (str/includes? text ":reset"))
      (is (str/includes? text ":native")))))
