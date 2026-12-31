(ns bb-agent.blood-chat-test
  "Unit tests for the /blood chat surface.

  Parsing is tested purely; every delegated path is exercised with with-redefs
  so no test ever shells out to a real binary, mutates a real workspace, or
  waits on a real process."
  (:require [bb-agent.blood-bankai :as bankai]
            [bb-agent.blood-chat :as chat]
            [bb-agent.blood-doctor :as doctor]
            [bb-agent.blood-marrow-session :as marrow-session]
            [bb-agent.blood-unison :as unison]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]))

;; ---------------------------------------------------------------------------
;; Fakes: every delegate is reached through a redefined var, never a binary.
;; ---------------------------------------------------------------------------

(defn- bankai-says
  "Run the handler with a fake bloodbankai adapter; returns the handler text."
  [receipt text opts]
  (with-redefs [bankai/run-cmd! (fn [_ _] receipt)]
    (chat/handle-command! text opts)))

(defn- bankai-args-and-opts
  "Run the handler with a fake bloodbankai adapter; returns [args opts]."
  [text opts]
  (let [seen (atom nil)]
    (with-redefs [bankai/run-cmd! (fn [args o]
                                    (reset! seen [args o])
                                    {:ok? true :exit 0 :out "ok" :err ""})]
      (chat/handle-command! text opts))
    @seen))

(defn- unison-says
  "Run the handler with a fake bloodunison adapter; returns the handler text."
  [receipt text opts]
  (with-redefs [unison/run-cmd! (fn [_ _] receipt)]
    (chat/handle-command! text opts)))

(defn- unison-args-and-opts
  "Run the handler with a fake bloodunison adapter; returns [args opts]."
  [text opts]
  (let [seen (atom nil)]
    (with-redefs [unison/run-cmd! (fn [args o]
                                    (reset! seen [args o])
                                    {:ok? true :exit 0 :out "ok" :err ""})]
      (chat/handle-command! text opts))
    @seen))

(defn- doctor-says
  "Run the handler with fake doctor seams; returns [text opts-seen]."
  [report text opts]
  (let [seen (atom nil)]
    (with-redefs [doctor/doctor! (fn [o] (reset! seen o) report)
                  doctor/format-report (constantly "REPORT")]
      [(chat/handle-command! text opts) @seen])))

(defn- repl-says
  "Run the handler with a fake Marrow session evaluator; returns [text args-seen]."
  [receipt text opts]
  (let [seen (atom nil)]
    (with-redefs [marrow-session/eval! (fn [expr o]
                                         (reset! seen [expr o])
                                         receipt)]
      [(chat/handle-command! text opts) @seen])))

;; ---------------------------------------------------------------------------
;; parse-command: pure
;; ---------------------------------------------------------------------------

(deftest parse-command-reads-every-supported-shape
  (testing "bare /blood and /blood help"
    (is (= {:command :help :args []} (chat/parse-command "/blood")))
    (is (= {:command :help :args []} (chat/parse-command "/blood   ")))
    (is (= {:command :help :args []} (chat/parse-command "/blood help"))))
  (testing "doctor"
    (is (= {:command :doctor :args []} (chat/parse-command "/blood doctor"))))
  (testing "bankai keeps its argv"
    (is (= {:command :bankai :args ["list" "--human"]}
           (chat/parse-command "/blood bankai list --human")))
    (is (= {:command :bankai :args []}
           (chat/parse-command "/blood bankai"))))
  (testing "unison keeps its argv"
    (is (= {:command :unison :args ["eval" "1+1"]}
           (chat/parse-command "/blood unison eval 1+1")))
    (is (= {:command :unison :args []}
           (chat/parse-command "/blood unison"))))
  (testing "repl keeps the whole expression, spaces included"
    (is (= {:command :repl :expr "assert triple(4) == 12"}
           (chat/parse-command "/blood repl assert triple(4) == 12")))
    (is (= {:command :repl :expr ""}
           (chat/parse-command "/blood repl"))))
  (testing "an unknown subcommand is named, not swallowed"
    (let [parsed (chat/parse-command "/blood nope now")]
      (is (= :unknown (:command parsed)))
      (is (= "nope" (:subcommand parsed)))))
  (testing "retired /blood stats subcommand is rejected as unknown (ADR 0335)"
    (let [parsed (chat/parse-command "/blood stats")]
      (is (= :unknown (:command parsed)))
      (is (= "stats" (:subcommand parsed)))))
  (testing "lines that are not /blood commands are refused"
    (is (= :not-blood (:command (chat/parse-command "hello"))))
    (is (= :not-blood (:command (chat/parse-command "/bloodx doctor"))))
    (is (= :not-blood (:command (chat/parse-command "/blood."))))
    (is (= :not-blood (:command (chat/parse-command nil))))))

(deftest parse-command-tolerates-telegram-quirks
  (testing "a @bot suffix is not part of the command"
    (is (= {:command :doctor :args []}
           (chat/parse-command "/blood@theseus_bot doctor"))))
  (testing "the subcommand is case-insensitive"
    (is (= {:command :doctor :args []} (chat/parse-command "/blood DOCTOR")))
    (is (= {:command :bankai :args ["list"]}
           (chat/parse-command "/blood BankAI list")))))

;; ---------------------------------------------------------------------------
;; usage-text
;; ---------------------------------------------------------------------------

(deftest usage-text-lists-every-subcommand
  (let [usage (chat/usage-text)]
    (is (str/includes? usage "/blood doctor"))
    (is (str/includes? usage "/blood bankai"))
    (is (str/includes? usage "/blood unison"))
    (is (str/includes? usage "/blood repl"))
    (is (str/includes? usage "/blood help"))))

;; ---------------------------------------------------------------------------
;; handle-command!: help, unknown, non-commands
;; ---------------------------------------------------------------------------

(deftest handle-command-help-prints-usage
  (is (= (chat/usage-text) (chat/handle-command! "/blood help" {})))
  (is (= (chat/usage-text) (chat/handle-command! "/blood" {})))
  (is (= (chat/usage-text) (chat/handle-command! "/blood   " {}))))

(deftest handle-command-names-an-unknown-subcommand
  (let [out (chat/handle-command! "/blood nope" {})]
    (is (str/includes? out "Unknown"))
    (is (str/includes? out "nope"))
    (is (str/includes? out "/blood doctor"))))

(deftest handle-command-ignores-lines-that-are-not-blood-commands
  (is (= "" (chat/handle-command! "hello there" {})))
  (is (= "" (chat/handle-command! nil {}))))

;; ---------------------------------------------------------------------------
;; handle-command!: doctor
;; ---------------------------------------------------------------------------

(deftest doctor-delegates-to-blood-doctor
  (let [[out _] (doctor-says {:checks [] :total 0 :ok 0 :missing 0 :fail 0}
                             "/blood doctor" {})]
    (is (= "REPORT" out))))

(deftest doctor-forwards-its-run-opts
  (let [[_ seen] (doctor-says {:checks []}
                              "/blood doctor"
                              {:bankai {:cwd "/tmp/store"} :probes [:p]})]
    (is (= [:p] (:probes seen)))
    (is (= {:cwd "/tmp/store"} (:bankai seen)))))

(deftest doctor-survives-a-throwing-probe
  (let [out (with-redefs [doctor/doctor! (fn [_] (throw (ex-info "probe died" {})))
                           doctor/format-report (constantly "REPORT")]
              (chat/handle-command! "/blood doctor" {}))]
    (is (str/includes? out "probe died"))))

;; ---------------------------------------------------------------------------
;; handle-command!: bankai
;; ---------------------------------------------------------------------------

(deftest bankai-runs-its-argv-through-the-adapter
  (let [out (bankai-says {:ok? true :exit 0 :out "  task list  "
                           :err "" :bin "/bin/bloodbankai"}
                          "/blood bankai list --human" {})]
    (is (= "task list" out))))

(deftest bankai-forwards-argv-and-run-opts
  (let [seen (bankai-args-and-opts "/blood bankai list --human"
                                   {:bankai {:cwd "/tmp/store"}})]
    (is (= ["list" "--human"] (first seen)))
    (is (= {:cwd "/tmp/store"} (second seen)))))

(deftest bankai-missing-binary-is-a-graceful-sentence
  (let [out (bankai-says {:ok? false :error :binary-missing :exit 127
                           :out "" :err "binary not found: /nope" :bin "/nope"}
                          "/blood bankai list" {})]
    (is (str/includes? out "not found"))
    (is (str/includes? out "/nope"))
    (is (not (str/includes? out "Exception")))))

(deftest bankai-failure-shows-stderr-and-exit-code
  (let [out (bankai-says {:ok? false :exit 3 :out ""
                           :err "unknown subcommand" :bin "/bin/bloodbankai"}
                          "/blood bankai bogus" {})]
    (is (str/includes? out "unknown subcommand"))
    (is (str/includes? out "exit 3"))))

(deftest bankai-without-args-never-spawns-a-binary
  (let [called (atom false)]
    (with-redefs [bankai/run-cmd! (fn [& _] (reset! called true) {})]
      (let [out (chat/handle-command! "/blood bankai" {})]
        (is (str/includes? out "/blood bankai"))
        (is (false? @called))))))

(deftest bankai-survives-a-throwing-adapter
  (let [out (with-redefs [bankai/run-cmd! (fn [& _] (throw (ex-info "boom" {})))]
              (chat/handle-command! "/blood bankai list" {}))]
    (is (str/includes? out "boom"))))

;; ---------------------------------------------------------------------------
;; handle-command!: unison
;; ---------------------------------------------------------------------------

(deftest unison-runs-its-argv-through-the-adapter
  (let [out (unison-says {:ok? true :exit 0 :out "0.0.23"
                           :err "" :bin "/bin/bloodunison"}
                          "/blood unison version" {})]
    (is (= "0.0.23" out))))

(deftest unison-forwards-argv-and-run-opts
  (let [seen (unison-args-and-opts "/blood unison version" {:unison {:bin "/x"}})]
    (is (= ["version"] (first seen)))
    (is (= {:bin "/x"} (second seen)))))

(deftest unison-missing-binary-is-a-graceful-sentence
  (let [out (unison-says {:ok? false :error :binary-missing :exit nil
                           :out "" :err "" :bin "/nope/bloodunison"}
                          "/blood unison version" {})]
    (is (str/includes? out "not found"))
    (is (str/includes? out "/nope/bloodunison"))))

(deftest unison-without-args-never-spawns-a-binary
  (let [called (atom false)]
    (with-redefs [unison/run-cmd! (fn [& _] (reset! called true) {})]
      (let [out (chat/handle-command! "/blood unison" {})]
        (is (str/includes? out "/blood unison"))
        (is (false? @called))))))

;; ---------------------------------------------------------------------------
;; handle-command!: repl (Marrow session)
;; ---------------------------------------------------------------------------

(deftest repl-forwards-expression-session-id-and-opts
  (let [[out seen] (repl-says {:ok? true :output "42" :error "" :prompt "marrow>" :escrow 0 :ms 1.0}
                              "/blood repl 40 + 2"
                              {:session-id "chat-99" :repl {:timeout-ms 5000}})]
    (is (= "42" out))
    (is (= "40 + 2" (first seen)))
    (is (= {:timeout-ms 5000 :session-id "chat-99"} (second seen)))))

(deftest repl-accepts-a-string-repl-session-fallback
  (let [[out seen] (repl-says {:ok? true :output "hi" :error "" :prompt "marrow>" :escrow 0 :ms 1.0}
                              "/blood repl 1 + 1"
                              {:repl-session "legacy-sid"})]
    (is (= "hi" out))
    (is (= {:session-id "legacy-sid"} (second seen)))))

(deftest repl-failure-shows-the-error
  (let [[out _] (repl-says {:ok? false :output "" :error "type mismatch" :prompt "marrow>" :escrow 0 :ms 1.0}
                           "/blood repl 1" {})]
    (is (str/includes? out "type mismatch"))))

(deftest repl-missing-binary-is-a-graceful-sentence
  (let [[out _] (repl-says {:ok? false :error :binary-missing
                            :err "binary not found: /nope/bloodunison"
                            :output "" :prompt "" :escrow 0 :ms 0.0}
                           "/blood repl 1" {})]
    (is (str/includes? out "not found"))
    (is (str/includes? out "/nope/bloodunison"))
    (is (not (str/includes? out "Exception")))))

(deftest repl-keeps-the-expression-when-the-subcommand-is-shouted
  (is (= {:command :repl :expr "assert triple(4) == 12"}
         (chat/parse-command "/blood REPL assert triple(4) == 12"))))

(deftest repl-without-an-expression-never-evaluates
  (let [called (atom false)]
    (with-redefs [marrow-session/eval! (fn [& _] (reset! called true) {})]
      (let [out (chat/handle-command! "/blood repl" {})]
        (is (str/includes? out "/blood repl"))
        (is (false? @called))))))

(deftest repl-survives-a-throwing-engine
  (let [out (with-redefs [marrow-session/eval! (fn [& _] (throw (ex-info "engine died" {})))]
              (chat/handle-command! "/blood repl 1" {}))]
    (is (str/includes? out "engine died"))))
