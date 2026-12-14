(ns bb-agent.telegram-delight-test
  "ADR 0145: Red/Green TDD for Telegram Anti-Boredom Engine:
   - Narrative beats + archetype badge + plan progress bar
   - Mid-turn steering queue + inline steering keyboard
   - Next-move completion chips + callback dispatch
   - Live reaction choreography (deduplicated phase transitions)
   - Telegram GIF (sendAnimation) & sticker (sendSticker) senders
   - Image generation via configured provider (image_gen/generate!)"
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.image-gen :as img]
            [bb-agent.telegram-delight :as delight]
            [bb-agent.telegram-flow :as flow]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest narrative-beat-and-flow-render-include-archetype-and-progress
  (let [beat (delight/narrative-beat {:archetype :scientific-debugger
                                      :archetype-label "Scientific Debugger"
                                      :entries [{:name "read_file" :status :ok}
                                                {:name "edit_file" :status :running}]
                                      :plan {:steps [{:status :done} {:status :done} {:status :in-progress} {:status :pending}]}})
        f (flow/make-flow {:async? false :session-id "s-beat"})]
    (is (str/includes? beat "Scientific Debugger"))
    (is (str/includes? beat "2/4"))
    (swap! f assoc :archetype :scientific-debugger :archetype-label "Scientific Debugger"
           :entries [{:name "edit_file" :context "core.clj" :status :running}])
    (let [html (flow/render-flow @f)]
      (is (str/includes? html "Scientific Debugger")))))

(deftest mid-turn-steering-queue-and-keyboard
  (let [kb (delight/steering-keyboard "sess-1")]
    (is (= 1 (count (:inline_keyboard kb))))
    (is (= 1 (count (first (:inline_keyboard kb)))))
    (delight/push-steer! "sess-1" "Switch to Code Mode immediately.")
    (is (= "Switch to Code Mode immediately." (delight/drain-steer! "sess-1")))
    (is (nil? (delight/drain-steer! "sess-1")))))

(deftest next-move-chips-adapt-to-turn-outcome
  (let [edit-turn {:tool/results [{:tool/name "edit_file" :status :ok}]
                   :assistant/final "Fixed the bug."}
        chips (delight/next-move-chips edit-turn)
        kb (delight/next-move-keyboard edit-turn)]
    (is (>= (count chips) 2))
    (is (some #(str/includes? (:callback_data %) "chip:") (first (:inline_keyboard kb))))
    (is (string? (delight/chip-prompt "run_tests")))))

(deftest reaction-choreography-deduplicates-identical-phases
  (let [sent (atom [])
        tracker (delight/new-reaction-tracker)
        tcfg {:token "t"}
        opts {:transport (fn [_url req]
                           (swap! sent conj (:body req))
                           {:status 200 :body "{\"ok\":true}"})}]
    (is (= "👀" (delight/phase-emoji "read_file" :running)))
    (is (= "⚡" (delight/phase-emoji "edit_file" :running)))
    (delight/react-phase! tracker tcfg 42 99 "👀" opts)
    (delight/react-phase! tracker tcfg 42 99 "👀" opts)
    (delight/react-phase! tracker tcfg 42 99 "⚡" opts)
    (is (= 2 (count @sent)))))

(deftest telegram-gif-and-sticker-senders-hit-bot-api
  (let [calls (atom [])
        opts {:transport (fn [url req]
                           (swap! calls conj {:url url :req req})
                           {:status 200 :body "{\"ok\":true,\"result\":{\"message_id\":77}}"})}
        r1 (delight/send-animation! {:token "t"} 42 "https://example.com/win.gif"
                                    (assoc opts :caption "Shipped!"))
        r2 (delight/send-sticker! {:token "t"} 42 "CAACAgIAAxkBAA" opts)]
    (is (= 77 (:message-id r1)))
    (is (= 77 (:message-id r2)))
    (is (str/includes? (:url (first @calls)) "/sendAnimation"))
    (is (str/includes? (:url (second @calls)) "/sendSticker"))))

(deftest image-gen-writes-png-from-b64-provider-response
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-imggen-"}))
        tiny-png-b64 "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="]
    (try
      (with-redefs [config/home (fn [] dir)]
        (let [res (img/generate!
                   {:prompt "A mischievous neon crab architect in a hammock"}
                   {:providers {:openai-compatible {:base-url "https://api.example.test/v1"
                                                    :api-key "sk-test"}}}
                   {:transport (fn [url req]
                                 (let [body (json/parse-string (:body req) true)]
                                   (is (str/ends-with? url "/images/generations"))
                                   (is (= img/default-image-model (:model body)))
                                   {:status 200
                                    :body (json/generate-string {:data [{:b64_json tiny-png-b64}]})}))})]
          (is (true? (:ok? res)))
          (is (fs/exists? (:path res)))
          (is (str/ends-with? (:path res) ".png"))
          (is (pos? (:bytes res)))))
      (finally
        (fs/delete-tree dir)))))
