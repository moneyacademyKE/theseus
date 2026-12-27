(ns bb-agent.blood-chat-scan-test
  "Unit tests for the /blood scan subcommand of the chat surface.

  Every delegate is reached through a redefined var, so no test reads a real
  session log, touches the data home, or shells out to the native scanner."
  (:require [bb-agent.blood-chat :as chat]
            [bb-agent.blood-session-scan :as bscan]
            [bb-agent.config :as config]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; ---------------------------------------------------------------------------
;; Fakes: the scanner is reached through a redefined var, never a binary.
;; ---------------------------------------------------------------------------

(def ^:private ok-receipt
  {:ok? true
   :engine :babashka
   :data {:files 2 :bytes 1024 :turns 7 :halted_turns 1 :progress_halted 0
          :tool_results 12 :errors 3 :denied 2 :cce 0 :old_text_not_found 1
          :syntax_refused 0 :telegram_no_chat 4}})

(defn- scan-says
  "Run the handler with a fake scanner; returns [text path-seen]."
  [receipt text opts]
  (let [seen (atom nil)]
    (with-redefs [bscan/scan! (fn [path] (reset! seen path) receipt)]
      [(chat/handle-command! text opts) @seen])))

;; ---------------------------------------------------------------------------
;; parse-command: pure
;; ---------------------------------------------------------------------------

(deftest parse-command-reads-the-scan-shape
  (testing "a bare scan has no path"
    (is (= {:command :scan :path nil :args []}
           (chat/parse-command "/blood scan"))))
  (testing "the first token is the path"
    (is (= {:command :scan :path "/tmp/sessions" :args []}
           (chat/parse-command "/blood scan /tmp/sessions"))))
  (testing "the remaining tokens are args"
    (is (= {:command :scan :path "/tmp/a.edn" :args ["--json"]}
           (chat/parse-command "/blood scan /tmp/a.edn --json"))))
  (testing "surrounding whitespace is not part of the path"
    (is (= {:command :scan :path "/tmp/a.edn" :args []}
           (chat/parse-command "/blood scan  /tmp/a.edn  ")))))

(deftest parse-command-is-tolerant-about-scan-casing-and-suffixes
  (testing "the subcommand is case-insensitive"
    (is (= {:command :scan :path "/tmp/a.edn" :args []}
           (chat/parse-command "/blood SCAN /tmp/a.edn"))))
  (testing "an @bot suffix is not part of the command"
    (is (= {:command :scan :path "/tmp/a.edn" :args []}
           (chat/parse-command "/blood@theseus_bot scan /tmp/a.edn"))))
  (testing "a longer word is not a scan"
    (is (= :unknown (:command (chat/parse-command "/blood scanner"))))))

(deftest usage-text-documents-scan
  (let [usage (chat/usage-text)]
    (is (str/includes? usage "/blood scan"))
    (is (str/includes? usage "[path]"))))

;; ---------------------------------------------------------------------------
;; handle-command!: scan
;; ---------------------------------------------------------------------------

(deftest scan-delegates-to-the-session-scanner
  (let [[out seen] (scan-says ok-receipt "/blood scan /tmp/sessions" {})]
    (is (= "/tmp/sessions" seen))
    (is (str/includes? out "blood-session-scan"))
    (is (str/includes? out "2 files"))
    (is (str/includes? out "turns=7"))))

(deftest scan-prefers-the-explicit-path
  (let [[_ seen] (scan-says ok-receipt "/blood scan /explicit/path"
                             {:scan-path "/from/opts"})]
    (is (= "/explicit/path" seen))))

(deftest scan-falls-back-to-the-scan-path-option
  (let [[_ seen] (scan-says ok-receipt "/blood scan" {:scan-path "/from/opts"})]
    (is (= "/from/opts" seen))))

(deftest scan-defaults-to-the-session-log-directory
  (let [[_ seen] (with-redefs [config/home (constantly "/tmp/fake-home")]
                   (scan-says ok-receipt "/blood scan" {}))]
    (is (= "/tmp/fake-home/state/sessions" seen))))

(deftest scan-ignores-a-blank-scan-path-option
  (let [[_ seen] (with-redefs [config/home (constantly "/tmp/fake-home")]
                   (scan-says ok-receipt "/blood scan" {:scan-path "   "}))]
    (is (= "/tmp/fake-home/state/sessions" seen))))

(deftest scan-renders-a-failed-scan-as-prose
  (let [[out _] (scan-says {:ok? false :engine :babashka :error :not-found
                            :err "cannot read /nope"}
                           "/blood scan /nope" {})]
    (is (str/includes? out "failed"))
    (is (str/includes? out "cannot read /nope"))
    (is (not (str/includes? out "Exception")))))

(deftest scan-survives-a-throwing-scanner
  (let [out (with-redefs [bscan/scan! (fn [_] (throw (ex-info "boom" {})))]
              (chat/handle-command! "/blood scan /tmp/x" {}))]
    (is (str/includes? out "blood scan failed"))
    (is (str/includes? out "boom"))))

(deftest scan-survives-a-throwing-summary-renderer
  (let [out (with-redefs [bscan/scan! (fn [_] ok-receipt)
                          bscan/format-summary (fn [_] (throw (ex-info "renderer died" {})))]
              (chat/handle-command! "/blood scan /tmp/x" {}))]
    (is (str/includes? out "renderer died"))))

(deftest scan-never-runs-for-lines-that-are-not-blood-commands
  (let [called (atom false)]
    (with-redefs [bscan/scan! (fn [_] (reset! called true) ok-receipt)]
      (is (= "" (chat/handle-command! "hello there" {})))
      (is (= "" (chat/handle-command! nil {}))))
    (is (false? @called))))

(deftest scan-never-runs-for-an-unknown-subcommand
  (let [called (atom false)]
    (with-redefs [bscan/scan! (fn [_] (reset! called true) ok-receipt)]
      (let [out (chat/handle-command! "/blood scanner /tmp/x" {})]
        (is (str/includes? out "Unknown"))
        (is (str/includes? out "scanner"))))
    (is (false? @called))))
