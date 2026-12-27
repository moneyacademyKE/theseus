(ns bb-agent.tools-cli-channel-gate-test
  "A turn with no chat binding must not be offered `telegram_send_file`.

   The tool can only deliver into a Telegram chat. Advertised in a headless
   CLI turn it buys a failed call and nothing else — the handler answers
   \"this turn has no chat binding\" — so the gate lives at advertisement
   time, in `bb-agent.tools`."
  (:require [bb-agent.tools :as tools]
            [clojure.test :refer [deftest is testing]]))

(defn- names
  "The tool names in a definition list."
  [defs]
  (set (map #(get-in % [:function :name]) defs)))

(defn- chat-cfg [chat-id]
  {:telegram/chat-id chat-id})

(deftest the-registry-keeps-the-schema
  (testing "the gate is about advertisement, not about the registry"
    (is (contains? (names tools/definitions) "telegram_send_file"))
    (let [d (some #(when (= "telegram_send_file" (get-in % [:function :name])) %) tools/definitions)]
      (is (some? d))
      (is (= ["path"] (get-in d [:function :parameters :required]))))))

(deftest no-chat-binding-hides-the-tool
  (testing "a turn config without a chat binding omits telegram_send_file"
    (is (not (contains? (names (tools/active-definitions {})) "telegram_send_file")))
    (is (not (contains? (names (tools/active-definitions {:session/id "cli-1"}))
                         "telegram_send_file"))))
  (testing "a nil, empty, or blank chat id is not a binding"
    (is (not (contains? (names (tools/active-definitions (chat-cfg nil))) "telegram_send_file")))
    (is (not (contains? (names (tools/active-definitions (chat-cfg ""))) "telegram_send_file")))
    (is (not (contains? (names (tools/active-definitions (chat-cfg "   "))) "telegram_send_file")))))

(deftest a-chat-binding-keeps-the-tool
  (testing "an explicit :telegram/chat-id keeps telegram_send_file advertised"
    (is (contains? (names (tools/active-definitions (chat-cfg -1001))) "telegram_send_file"))
    (is (contains? (names (tools/active-definitions {:session/id "tg-1" :telegram/chat-id 42}))
                   "telegram_send_file")))
  (testing "the live session binding shape is honoured too"
    (let [cfg {:session/id "tg-2" :telegram/send-context {:chat-id -1001 :thread-id 7}}]
      (is (contains? (names (tools/active-definitions cfg)) "telegram_send_file"))))
  (testing "a send-context without a chat id is not a binding"
    (let [cfg {:session/id "tg-3" :telegram/send-context {:thread-id 7}}]
      (is (not (contains? (names (tools/active-definitions cfg)) "telegram_send_file"))))))

(deftest the-gate-touches-nothing-else
  (let [bound (names (tools/active-definitions (chat-cfg -1001)))
        unbound (names (tools/active-definitions {}))]
    (is (contains? unbound "read_file"))
    (is (contains? unbound "shell"))
    (is (contains? unbound "web_send_file") "the web sibling keeps its own binding rule")
    (is (contains? bound "web_send_file"))
    (is (= (count bound) (inc (count unbound)))
        "the chat binding is the only difference between the two lists")))

(deftest discovery-cannot-unlock-a-chat-bound-tool
  (testing "the deferred registry hides it when the turn has no binding"
    (is (not (contains? (names (tools/deferred-definitions {:tools/lazy? true}))
                         "telegram_send_file"))))
  (testing "keyword search cannot surface it either"
    (is (not (contains? (names (tools/search-deferred-tools {:tools/lazy? true} "telegram file"))
                         "telegram_send_file"))))
  (testing "with a binding it is deferred like any other lazy tool"
    (is (contains? (names (tools/deferred-definitions {:tools/lazy? true :telegram/chat-id -1001}))
                   "telegram_send_file")))
  (testing "a discovered name cannot smuggle it past the gate"
    (let [cfg {:tools/lazy? true :tools/discovered #{"telegram_send_file"}}]
      (is (not (contains? (names (tools/active-definitions cfg)) "telegram_send_file")))
      (is (contains? (names (tools/active-definitions (assoc cfg :telegram/chat-id -1001)))
                     "telegram_send_file")))))

(deftest dispatch-keeps-its-graceful-refusal
  (testing "the tool is not `dormant` — the handler still answers with a refusal"
    (is (false? (tools/dormant? {} "telegram_send_file")))
    (is (false? (tools/dormant? (chat-cfg -1001) "telegram_send_file")))))

(deftest optional-tools-are-untouched
  (is (not-any? (names (tools/active-definitions {})) tools/optional-tools))
  (is (contains? (names (tools/active-definitions {:tools/enable-optional ["web_search"]}))
                 "web_search")))

(deftest canonical-ordering-survives-the-gate
  (let [n (mapv #(get-in % [:function :name]) (tools/active-definitions (chat-cfg -1001)))]
    (is (= (vec (sort n)) n))))

(deftest the-predicates-read-the-binding-directly
  (is (nil? (tools/chat-binding {})))
  (is (nil? (tools/chat-binding nil)))
  (is (= -1001 (tools/chat-binding (chat-cfg -1001))))
  (is (= 42 (tools/chat-binding {:telegram/send-context {:chat-id 42}})))
  (is (true? (tools/chat-unbound? {} "telegram_send_file")))
  (is (false? (tools/chat-unbound? (chat-cfg -1001) "telegram_send_file")))
  (is (false? (tools/chat-unbound? (chat-cfg -1001) "read_file"))))

(deftest a-nil-config-is-the-registry-default-not-a-turn
  (testing "there is no turn to gate, so the registry default stands"
    (is (contains? (names (tools/active-definitions nil)) "telegram_send_file"))))
