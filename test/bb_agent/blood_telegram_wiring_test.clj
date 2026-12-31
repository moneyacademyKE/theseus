(ns bb-agent.blood-telegram-wiring-test
  "Wiring tests for the `/blood` Telegram command.

  The seam under test is intake's chat-command router plus its operator
  gate: `/blood doctor`, `/blood help` and `/blood@theseus_bot doctor` must
  reach bb-agent.blood-chat/handle-command! with the line intact, and must
  never spawn a real binary. Every binary seam is redefined, so the suite
  stays offline and hermetic."
  (:require [bb-agent.blood-bankai :as bankai]
            [bb-agent.blood-chat :as blood-chat]
            [bb-agent.blood-doctor :as doctor]
            [bb-agent.blood-marrow-session :as marrow-session]
            [bb-agent.blood-unison :as unison]
            [bb-agent.telegram-intake :as intake]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private marker "BLOOD OK")

(defn- intake-run
  "Route one chat line through the intake seam. Returns the reply text.

  `opts` is the operator gate the intake lane would pass."
  [text opts]
  (intake/handle-chat-command
   (intake/chat-command text) "s-blood" text nil nil opts))

(deftest blood-lines-are-recognized-by-the-router
  (doseq [text ["/blood doctor" "/blood help" "/blood@theseus_bot doctor"]]
    (is (= :blood (intake/chat-command text)) text)))

(deftest blood-router-ignores-near-misses
  (is (not= :blood (intake/chat-command "/bloodx doctor")))
  (is (not= :blood (intake/chat-command "/beads list")))
  (is (not= :blood (intake/chat-command "blood doctor")))
  (is (not= :blood (intake/chat-command "/model openai/gpt-4o"))))

(deftest blood-lines-route-to-the-blood-chat-handler
  (doseq [text ["/blood doctor" "/blood help" "/blood@theseus_bot doctor"]]
    (testing text
      (let [seen (atom nil)
            reply (with-redefs [blood-chat/handle-command!
                                (fn [line opts]
                                  (reset! seen [line opts])
                                  marker)]
                    (intake-run text {:operator? true}))]
        (is (= marker reply))
        (is (= text (first @seen)) "the raw line travels to the handler intact")
        (is (true? (:operator? (second @seen))))
        (is (= "s-blood" (:session-id (second @seen))))))))

(deftest blood-doctor-never-spawns-a-binary
  (let [spawned (atom [])
        reply (with-redefs [doctor/doctor! (fn [_]
                                             (swap! spawned conj :doctor)
                                             {:checks [] :total 0 :ok 0 :missing 0 :fail 0})
                            doctor/format-report (constantly "DOCTOR REPORT")
                            bankai/run-cmd! (fn [& _]
                                              (swap! spawned conj :bankai)
                                              {})
                            unison/run-cmd! (fn [& _]
                                              (swap! spawned conj :unison)
                                              {})
                            marrow-session/eval! (fn [& _]
                                                   (swap! spawned conj :repl)
                                                   {})]
              (intake-run "/blood doctor" {:operator? true}))]
    (is (= "DOCTOR REPORT" reply))
    (is (= [:doctor] @spawned)
        "only the doctor seam may run; no binary may be spawned")))

(deftest blood-help-prints-usage-without-touching-a-binary
  (let [spawned (atom [])
        reply (with-redefs [doctor/doctor! (fn [& _]
                                             (swap! spawned conj :doctor)
                                             {})
                            bankai/run-cmd! (fn [& _]
                                              (swap! spawned conj :bankai)
                                              {})
                            unison/run-cmd! (fn [& _]
                                              (swap! spawned conj :unison)
                                              {})
                            marrow-session/eval! (fn [& _]
                                                   (swap! spawned conj :repl)
                                                   {})]
              (intake-run "/blood help" {:operator? true}))]
    (is (str/includes? reply "/blood doctor"))
    (is (str/includes? reply "/blood repl"))
    (is (empty? @spawned))))

(deftest blood-code-subcommands-need-an-operator
  (doseq [text ["/blood repl assert triple(4) == 12"
                "/blood bankai list"
                "/blood unison version"]]
    (testing text
      (let [called (atom false)
            reply (with-redefs [blood-chat/handle-command! (fn [& _]
                                                            (reset! called true)
                                                            "LEAKED")
                                marrow-session/eval! (fn [& _]
                                                       (reset! called true)
                                                       {})
                                bankai/run-cmd! (fn [& _]
                                                  (reset! called true)
                                                  {})
                                unison/run-cmd! (fn [& _]
                                                  (reset! called true)
                                                  {})]
              (intake-run text {:operator? false}))]
        (is (str/includes? (str/lower-case reply) "operator"))
        (is (false? @called)
            "a non-operator must never reach the blood handler")))))

(deftest blood-read-only-subcommands-stay-open-to-non-operators
  (doseq [text ["/blood doctor" "/blood help"]]
    (testing text
      (let [reply (with-redefs [doctor/doctor! (fn [_]
                                                 {:checks [] :total 0 :ok 0 :missing 0 :fail 0})
                                doctor/format-report (constantly "DOCTOR REPORT")]
                    (intake-run text {:operator? false}))]
        (is (not (str/includes? (str/lower-case reply) "operator only")))))))
