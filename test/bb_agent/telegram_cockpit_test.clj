(ns bb-agent.telegram-cockpit-test
  "Red/green TDD suite for v1.18.0 Telegram Cockpit Power-UX & Balanced HTML Split (28 features)."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.telegram-cockpit :as cockpit]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.telegram-rich :as tr]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- temp-home []
  (let [d (str (fs/temp-dir) "/theseus-tgcockpit-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest balanced-html-split-never-leaves-unclosed-tags-across-chunks
  (let [code-body (str/join "\n" (map #(str "(defn f" % " [x] (+ x " % "))") (range 160)))
        html (str "<pre>" code-body "</pre>")
        chunks (tr/split-message-html-safe html 800)]
    (is (> (count chunks) 1))
    (doseq [c chunks]
      (is (<= (count c) 800))
      (is (str/includes? c "<pre>"))
      (is (str/includes? c "</pre>")))
    (is (str/includes? (tr/progress-bar 3 4 10) "75%"))
    (is (seq (tr/sparkline [1 5 2 8])))))

(deftest callback-codec-64-byte-limit-and-dashboard-keyboards
  (let [home (temp-home)]
    (with-redefs [config/home (constantly home)]
      (let [cb (cockpit/encode-callback :mode "architect-very-long-identifier-that-could-overflow-64-bytes-if-unbounded")
            decoded (cockpit/decode-callback cb)]
        (is (<= (count (.getBytes ^String cb "UTF-8")) 64))
        (is (= :mode (:op decoded))))
      (testing "/status dashboard & inline keyboards render cleanly"
        (let [dash (cockpit/status-dashboard "tg-1")
              kb (cockpit/cockpit-keyboard)
              mode-kb (cockpit/mode-keyboard)]
          (is (str/includes? dash "Cockpit"))
          (is (str/includes? dash "Outbox"))
          (is (vector? (:inline_keyboard kb)))
          (is (= 7 (count (mapcat identity (:inline_keyboard mode-kb)))))))
      (testing "/status and /resume route through shared chat commands"
        (is (= :status (intake/chat-command "/status")))
        (is (= :resume (intake/chat-command "/resume")))
        (is (string? (intake/handle-chat-command :status "tg-1" "/status" nil nil)))
        (is (string? (intake/handle-chat-command :resume "tg-1" "/resume" nil nil)))))))

(deftest burst-coalescer-flushes-only-the-newest-payload
  (let [queued (atom [])
        flushed (atom [])
        coalescer (cockpit/make-coalescer 5 #(swap! flushed conj %))]
    ;; Hold dispatch until the whole burst is queued, then await the real worker.
    (with-redefs [clojure.core/future-call #(swap! queued conj %)]
      (doseq [payload [:msg-1 :msg-2 :msg-3]]
        (cockpit/offer! coalescer payload)))
    (is (empty? @flushed))
    (is (= 1 (count @queued)))
    (when-let [flush (first @queued)]
      (is (not= ::timeout (deref (future-call flush) 5000 ::timeout))))
    (is (= [:msg-3] @flushed))))
