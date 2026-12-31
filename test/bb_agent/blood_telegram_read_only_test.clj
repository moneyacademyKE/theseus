(ns bb-agent.blood-telegram-read-only-test
  "The `/blood` read-only versus operator-only split in the Telegram intake seam.

  Read subcommands — bare `/blood`, `help`, `doctor`, `scan`, `brain`, and a
  bare `watch` — must answer for every participant. Mutating ones — `repl`,
  `bankai`, `unison`, `sync`, and `watch --save` — must require `:operator? true`
  and must never reach a handler for anyone else. Every delegate is reached
  through a plain var and redefined here, so the suite stays offline and
  hermetic: no binary is ever spawned."
  (:require [bb-agent.blood-chat :as blood-chat]
            [bb-agent.blood-bankai-sync :as sync]
            [bb-agent.telegram-intake :as intake]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private marker "BLOOD HANDLER")

(def ^:private read-only-lines
  ["/blood"
   "/blood help"
   "/blood doctor"
   "/blood scan"
   "/blood scan /tmp/session.edn"
   "/blood brain task plane"
   "/blood watch"])

(def ^:private mutating-lines
  ["/blood repl assert triple(4) == 12"
   "/blood bankai list"
   "/blood unison version"
   "/blood sync"
   "/blood sync --apply"
   "/blood watch --save"])

(defn- intake-run
  "Route one chat line through the intake seam and return the reply text."
  ([text opts] (intake-run text "s-blood" opts))
  ([text session-id opts]
   (intake/handle-chat-command
    (intake/chat-command text) session-id text nil nil opts)))

(defn- with-blood-handler
  "Run `f` with the Blood handler and the sync delegate replaced by recorders.
  Every mutating seam funnels through one of these two vars, so anything that
  reaches either one is recorded instead of executed."
  [f]
  (let [calls (atom [])]
    (with-redefs [blood-chat/handle-command! (fn [line opts]
                                               (swap! calls conj [(str/trim line) opts])
                                               marker)
                  sync/sync! (fn [& _] (swap! calls conj :sync-write))]
      [(f calls) @calls])))

;; ---------------------------------------------------------------------------
;; The predicate itself: one pure seam, total classification
;; ---------------------------------------------------------------------------

(deftest read-only-lines-are-open-to-everyone
  (doseq [text read-only-lines]
    (testing text
      (is (false? (intake/blood-operator-only? (blood-chat/parse-command text)))))))

(deftest mutating-lines-need-an-operator
  (doseq [text mutating-lines]
    (testing text
      (is (true? (intake/blood-operator-only? (blood-chat/parse-command text)))))))

(deftest the-save-flag-is-what-makes-watch-a-write
  (doseq [text ["/blood watch --save" "/blood watch --SAVE" "/blood watch --Save"]]
    (testing text
      (is (true? (intake/blood-operator-only? (blood-chat/parse-command text))))))
  (doseq [text ["/blood watch" "/blood watch now"]]
    (testing text
      (is (false? (intake/blood-operator-only? (blood-chat/parse-command text)))))))

(deftest subcommand-casing-does-not-widen-the-gate
  (is (false? (intake/blood-operator-only? (blood-chat/parse-command "/blood SCAN"))))
  (is (false? (intake/blood-operator-only? (blood-chat/parse-command "/blood Brain planes"))))
  (is (true? (intake/blood-operator-only? (blood-chat/parse-command "/blood SYNC"))))
  (is (true? (intake/blood-operator-only? (blood-chat/parse-command "/blood Repl 1 + 1")))))

(deftest unknown-and-non-blood-lines-are-not-gated
  (is (false? (intake/blood-operator-only? (blood-chat/parse-command "/blood nope"))))
  (is (false? (intake/blood-operator-only? (blood-chat/parse-command "/beads list"))))
  (is (false? (intake/blood-operator-only? (blood-chat/parse-command ""))))
  (is (false? (intake/blood-operator-only? {}))))

(deftest declared-set-and-predicate-cannot-drift
  (let [declared @#'intake/blood-mutating-subcommands
        gated (set (filter #(intake/blood-operator-only? {:command %})
                           [:help :doctor :scan :brain :watch :unknown
                            :bankai :unison :repl :sync]))]
    (is (= #{:bankai :unison :repl :sync} declared))
    (is (= declared gated))
    (is (not (contains? declared :scan)) "scan reads; it must stay open")
    (is (not (contains? declared :brain)) "brain reads; it must stay open")
    (is (not (contains? declared :watch)) "bare watch reads; only --save writes")))

;; ---------------------------------------------------------------------------
;; The intake seam: what actually reaches the handler
;; ---------------------------------------------------------------------------

(deftest read-only-lines-route-to-blood-and-stay-open
  (doseq [text (conj read-only-lines "/blood@theseus_bot help" "/blood@theseus_bot scan")]
    (testing text
      (let [[reply calls] (with-blood-handler
                            (fn [_] (intake-run text {:operator? false})))]
        (is (= :blood (intake/chat-command text)))
        (is (= marker reply))
        (is (= 1 (count calls)) "the handler runs exactly once")
        (is (= text (first (first calls))) "the raw line travels intact")
        (is (false? (:operator? (second (first calls)))))
        (is (not (str/includes? (str/lower-case reply) "operator only")))))))

(deftest read-only-lines-answer-without-an-operator-flag-at-all
  (doseq [text ["/blood" "/blood help" "/blood doctor" "/blood scan"
                "/blood brain task plane" "/blood watch"]]
    (testing text
      (let [[reply calls] (with-blood-handler
                            (fn [_] (intake-run text nil)))]
        (is (= marker reply) "a missing operator flag is a reader, not a lock")
        (is (false? (:operator? (second (first calls)))))))))

(deftest mutating-lines-refuse-a-non-operator
  (doseq [text mutating-lines]
    (testing text
      (let [[reply calls] (with-blood-handler
                            (fn [_] (intake-run text {:operator? false})))]
        (is (str/includes? (str/lower-case reply) "operator"))
        (is (str/includes? reply "modifies state") "the refusal names the reason")
        (is (empty? calls)
            "no handler, no binary, no store write for a non-operator")))))

(deftest mutating-lines-refuse-a-missing-operator-flag
  (doseq [text mutating-lines]
    (testing text
      (let [[reply calls] (with-blood-handler
                            (fn [_] (intake-run text nil)))]
        (is (str/includes? (str/lower-case reply) "operator") "fail closed")
        (is (empty? calls))))))

(deftest mutating-lines-reach-the-handler-for-an-operator
  (doseq [text mutating-lines]
    (testing text
      (let [[reply calls] (with-blood-handler
                            (fn [_] (intake-run text {:operator? true})))]
        (is (= marker reply))
        (is (= 1 (count calls)))
        (is (= text (first (first calls))))
        (is (true? (:operator? (second (first calls)))))))))

(deftest operator-lines-never-lose-the-repl-session
  (let [[_ calls] (with-blood-handler
                    (fn [_] (intake-run "/blood repl 1 + 1" "s-repl" {:operator? true})))]
    (is (= "s-repl" (:session-id (second (first calls))))
        "/blood repl pins the per-session id so per-session definitions stay bound")
    (is (nil? (:repl-session (second (first calls))))
        "the retired :repl-session key stays retired — Marrow keys on :session-id")))

(deftest a-non-operator-sync-never-writes
  (doseq [text ["/blood sync" "/blood sync --apply"]]
    (testing text
      (let [writes (atom 0)]
        (with-redefs [blood-chat/handle-command! (fn [& _] marker)
                      sync/sync! (fn [& _] (swap! writes inc) {})]
          (let [reply (intake-run text {:operator? false})]
            (is (str/includes? (str/lower-case reply) "operator"))
            (is (zero? @writes) "sync must not touch the store for a non-operator")))))))
