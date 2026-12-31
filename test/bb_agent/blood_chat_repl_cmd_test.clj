(ns bb-agent.blood-chat-repl-cmd-test
  "Unit tests for the Marrow-backed `/blood repl` meta-commands.

  The chat surface forwards the raw expression after `repl` directly to
  `bb-agent.blood-marrow-session/eval!`, which manages persistent warm
  `bloodunison marrow --json` sessions keyed by `:session-id`.

  Delegates are reached through `with-redefs`, so no test ever shells out to a
  real binary."
  (:require [bb-agent.blood-chat :as chat]
            [bb-agent.blood-marrow-session :as marrow-session]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; ---------------------------------------------------------------------------
;; Fakes: the delegate is reached through a redefined var, never a binary.
;; ---------------------------------------------------------------------------

(def ^:private meta-commands
  "The Marrow REPL meta-commands, in the order the usage text lists them."
  [":doc" ":where" ":callers" ":xray" ":load" ":break" ":fork" ":back" ":reset" ":help"])

(defn- repl-says
  "Run the chat handler with a fake Marrow session evaluator.

  Returns {:text ... :seen [expr opts] :calls n}."
  [receipt text opts]
  (let [seen (atom nil)
        calls (atom 0)
        out (atom nil)]
    (with-redefs [marrow-session/eval! (fn [expr o]
                                         (swap! calls inc)
                                         (reset! seen [expr o])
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
  (testing "meta-commands with arguments keep their arguments intact"
    (is (= {:command :repl :expr ":doc main"}
           (chat/parse-command "/blood repl :doc main")))
    (is (= {:command :repl :expr ":load /tmp/foo.bu"}
           (chat/parse-command "/blood repl :load /tmp/foo.bu"))))
  (testing "an ordinary expression keeps its spaces"
    (is (= {:command :repl :expr "1 + 2"}
           (chat/parse-command "/blood repl 1 + 2")))))

;; ---------------------------------------------------------------------------
;; usage-text
;; ---------------------------------------------------------------------------

(deftest usage-text-documents-the-repl-meta-commands
  (let [usage (chat/usage-text)]
    (is (str/includes? usage "/blood repl"))
    (is (str/includes? usage "Marrow"))
    (doseq [cmd meta-commands]
      (is (str/includes? usage cmd)
          (str "usage does not mention " cmd)))))

;; ---------------------------------------------------------------------------
;; handle-command!: the raw expression and session-id cross the seam untouched
;; ---------------------------------------------------------------------------

(deftest repl-meta-commands-forward-the-raw-expression
  (doseq [cmd meta-commands]
    (let [{:keys [seen calls]} (repl-says {:ok? true :output "ok" :error "" :prompt "marrow>" :escrow 0 :ms 1.0}
                                          (str "/blood repl " cmd)
                                          {:session-id "chat-42"
                                           :repl {:bin "/x/bloodunison"}})]
      (is (= cmd (first seen))
          (str "raw expression not forwarded: " cmd))
      (is (= {:bin "/x/bloodunison" :session-id "chat-42"} (second seen)))
      (is (= 1 calls)))))

(deftest repl-meta-commands-render-the-delegate-output
  (doseq [cmd meta-commands]
    (let [{:keys [text]} (repl-says {:ok? true :output (str "out:" cmd) :error "" :prompt "marrow>" :escrow 0 :ms 1.0}
                                    (str "/blood repl " cmd)
                                    {:session-id "chat-42"})]
      (is (= (str "out:" cmd) text)))))

(deftest repl-blank-output-renders-no-output-placeholder
  (let [{:keys [text]} (repl-says {:ok? true :output "   " :error "" :prompt "marrow>" :escrow 0 :ms 1.0}
                                  "/blood repl :reset"
                                  {:session-id "chat-42"})]
    (is (= "(no output)" text))))

;; ---------------------------------------------------------------------------
;; handle-command!: failures degrade to prose
;; ---------------------------------------------------------------------------

(deftest repl-an-unknown-meta-command-degrades-to-prose
  (let [{:keys [text]} (repl-says {:ok? false :output "" :error "Unknown command: :wat" :prompt "marrow>" :escrow 0 :ms 1.0}
                                  "/blood repl :wat"
                                  {:session-id "chat-42"})]
    (is (str/includes? text "Unknown command"))
    (is (not (str/includes? text "Exception")))))

(deftest repl-missing-binary-degrades-to-prose
  (let [{:keys [text]} (repl-says {:ok? false
                                   :error :binary-missing
                                   :err "binary not found: /nonexistent/bloodunison"
                                   :output "" :prompt "" :escrow 0 :ms 0.0}
                                  "/blood repl :help"
                                  {:session-id "chat-42"})]
    (is (str/includes? text "not found"))
    (is (str/includes? text "/nonexistent/bloodunison"))
    (is (not (str/includes? text "Exception")))))
