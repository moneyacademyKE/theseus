(ns bb-agent.blood-chat-brain-test
  "Tests for the `/blood brain <query>` subcommand of the /blood chat surface.

  The brain kernel is reached through a redefined var, so no test ever shells
  out to a real binary, reads a real corpus, or waits on a real process. The
  only real code under test is the parsing, the wiring and the rendering."
  (:require [bb-agent.blood-brain-search :as bbs]
            [bb-agent.blood-chat :as chat]
            [bb-agent.config :as config]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]))

;; ---------------------------------------------------------------------------
;; Fakes: the brain kernel is reached through a redefined var, never a binary.
;; ---------------------------------------------------------------------------

(defn- ok-receipt
  "A successful brain-search receipt carrying one hit."
  []
  {:ok? true
   :engine :babashka
   :data {:files_scanned 3
          :total_hits 1
          :hits [{:path "/brain/knowledge/task-plane.md"
                   :score 12
                   :matched_terms 2
                   :line 7
                   :snippet "the task plane owns beads"}]}})

(defn- brain-says
  "Run the handler with a fake brain-search kernel.

  Returns [text seen], where seen is the [dir query opts] triple the kernel
  was called with (nil when it was never called)."
  [receipt text opts]
  (let [seen (atom nil)]
    (with-redefs [bbs/search! (fn [dir query o]
                                (reset! seen [dir query o])
                                receipt)]
      [(chat/handle-command! text opts) @seen])))

;; ---------------------------------------------------------------------------
;; parse-command: pure
;; ---------------------------------------------------------------------------

(deftest parse-command-reads-the-brain-subcommand
  (testing "the query keeps its spaces"
    (is (= {:command :brain :query "task plane"}
           (chat/parse-command "/blood brain task plane"))))
  (testing "a bare brain subcommand has an empty query"
    (is (= {:command :brain :query ""} (chat/parse-command "/blood brain")))
    (is (= {:command :brain :query ""} (chat/parse-command "/blood brain   "))))
  (testing "inner spacing survives; outer spacing does not"
    (is (= {:command :brain :query "spaced   query"}
           (chat/parse-command "/blood brain   spaced   query   "))))
  (testing "the subcommand is case-insensitive but the query is not"
    (is (= {:command :brain :query "Foo Bar"}
           (chat/parse-command "/blood BRAIN Foo Bar"))))
  (testing "a @bot suffix is not part of the command"
    (is (= {:command :brain :query "x"}
           (chat/parse-command "/blood@theseus_bot brain x"))))
  (testing "a longer word that starts with brain is not the brain subcommand"
    (let [parsed (chat/parse-command "/blood brainy thing")]
      (is (= :unknown (:command parsed)))
      (is (= "brainy" (:subcommand parsed))))))

(deftest brain-does-not-capture-other-lines
  (is (= "" (chat/handle-command! "brain tissue" {})))
  (is (= "" (chat/handle-command! nil {})))
  (is (= :not-blood (:command (chat/parse-command "brain")))))

;; ---------------------------------------------------------------------------
;; usage-text
;; ---------------------------------------------------------------------------

(deftest usage-text-documents-the-brain-subcommand
  (let [usage (chat/usage-text)]
    (is (str/includes? usage "/blood brain"))
    (is (str/includes? usage "/blood brain <query>"))
    (is (str/includes? usage "/blood doctor"))
    (is (str/includes? usage "/blood scan"))))

;; ---------------------------------------------------------------------------
;; handle-command!: delegation
;; ---------------------------------------------------------------------------

(deftest brain-delegates-to-the-brain-search-kernel
  (let [[out seen] (brain-says (ok-receipt) "/blood brain task plane" {})]
    (is (= "task plane" (nth seen 1)))
    (is (= {:limit 10} (nth seen 2)))
    (is (str/includes? out "blood-brain-search"))
    (is (str/includes? out "/brain/knowledge/task-plane.md"))))

(deftest brain-searches-the-callers-brain-directory
  (let [[_ seen] (brain-says (ok-receipt) "/blood brain x" {:brain-dir "/tmp/corpus"})]
    (is (= "/tmp/corpus" (nth seen 0)))))

(deftest brain-defaults-to-the-theseus-home-brain-directory
  (let [[_ seen] (brain-says (ok-receipt) "/blood brain x" {})]
    (is (= (str (config/home) "/brain") (nth seen 0)))))

(deftest brain-ignores-a-blank-brain-directory
  (let [[_ seen] (brain-says (ok-receipt) "/blood brain x" {:brain-dir "   "})]
    (is (= (str (config/home) "/brain") (nth seen 0)))))

(deftest brain-forwards-the-limit
  (let [[_ seen] (brain-says (ok-receipt) "/blood brain x" {:brain-limit 3})]
    (is (= {:limit 3} (nth seen 2)))))

(deftest brain-renders-through-the-shared-result-formatter
  (let [out (with-redefs [bbs/search! (fn [_ _ _] (ok-receipt))
                           bbs/format-results (constantly "RENDERED")]
              (chat/handle-command! "/blood brain x" {}))]
    (is (= "RENDERED" out))))

;; ---------------------------------------------------------------------------
;; handle-command!: the unhappy paths
;; ---------------------------------------------------------------------------

(deftest brain-with-a-blank-query-returns-the-usage-line
  (let [called (atom false)
        out (with-redefs [bbs/search! (fn [& _]
                                        (reset! called true)
                                        (ok-receipt))]
              (chat/handle-command! "/blood brain" {}))]
    (is (false? @called))
    (is (str/includes? out "Usage"))
    (is (str/includes? out "/blood brain <query>"))))

(deftest brain-survives-a-throwing-search
  (let [out (with-redefs [bbs/search! (fn [& _] (throw (ex-info "search died" {})))]
              (chat/handle-command! "/blood brain x" {}))]
    (is (str/includes? out "blood brain failed"))
    (is (str/includes? out "search died"))))

(deftest brain-survives-a-throwing-formatter
  (let [out (with-redefs [bbs/search! (fn [_ _ _] (ok-receipt))
                           bbs/format-results (fn [_] (throw (ex-info "render died" {})))]
              (chat/handle-command! "/blood brain x" {}))]
    (is (str/includes? out "blood brain failed"))
    (is (str/includes? out "render died"))))

(deftest brain-renders-a-failed-receipt-as-prose
  (let [out (with-redefs [bbs/search! (fn [_ _ _] {:ok? false
                                                    :engine :blood
                                                    :error :binary-missing
                                                    :err "binary not found"})]
              (chat/handle-command! "/blood brain x" {}))]
    (is (str/includes? out "failed"))
    (is (str/includes? out "binary not found"))))
