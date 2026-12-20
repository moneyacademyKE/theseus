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

(deftest flow-stream-preview-is-untruncated-rich-html-with-round-breaks
  (let [f (flow/make-flow {:async? false :session-id "s-stream"})
        emit (flow/flow-emit f {} 1 nil)
        long-thought (str "**First round:** " (apply str (repeat 20 "Tracing auto qualification cleanly. ")))]
    (emit {:status :text/delta :delta long-thought})
    (emit {:status :tool/call :tool "read_file" :args {:path "a.clj"}})
    (emit {:status :text/delta :delta "Second round after tool."})
    (let [html (flow/render-flow @f)]
      (is (str/includes? html "<b>First round:</b>") "stream preview must render rich HTML")
      (is (str/includes? html "Second round after tool."))
      (is (not (str/includes? html "…")) "stream preview must never middle-truncate")
      (is (str/includes? (:stream-preview @f) "\n\nSecond round")
          "tool calls must insert a clean paragraph break between rounds"))))

(deftest flow-stream-preview-preserves-whitespace-deltas-non-tool-breaks-and-4096-bound
  ;; ADR 0190: accumulation must not drop blank deltas or str/trim trailing spaces
  (let [f (flow/make-flow {:async? false :session-id "s-ws"})
        emit (flow/flow-emit f {} 1 nil)]
    (doseq [tok ["Hello" " " "world." "\n\n" "Live traffic. " "The router works."]]
      (emit {:status :text/delta :delta tok}))
    (is (= "Hello world.\n\nLive traffic. The router works." (:stream-preview @f)))
    (emit {:status :fallback/switch :reason "503"})
    (emit {:status :text/delta :delta "\n"})
    (emit {:status :text/delta :delta "Second provider resumed."})
    (is (str/ends-with? (:stream-preview @f) "The router works.\n\nSecond provider resumed."))
    (emit {:status :turn/self-heal :attempt 1 :max-attempts 2 :reason "cutoff"})
    (emit {:status :text/delta :delta "Healed output."})
    (is (str/ends-with? (:stream-preview @f) "Second provider resumed.\n\nHealed output."))
    (emit {:status :infered/escalate :reason :pressure})
    (emit {:status :text/delta :delta "Escalated round."})
    (is (str/ends-with? (:stream-preview @f) "Healed output.\n\nEscalated round.")))
  ;; Single mega-paragraph > preview-cap windows on word boundary under Telegram 4096 cap
  (let [f (flow/make-flow {:async? false :session-id "s-mega"})
        emit (flow/flow-emit f {} 1 nil)
        mega (str/join " " (repeat 600 "streamingword"))]
    (emit {:status :text/delta :delta mega})
    (let [html (flow/render-flow @f)]
      (is (< (count html) 4096) "single mega-paragraph must stay under Telegram 4096 limit")
      (is (str/starts-with? html "💬 streamingword") "tail window must start on a whole word, never mid-word"))))

(deftest mid-turn-steering-queue-and-no-buttons
  (is (nil? (delight/steering-keyboard "sess-1")) "no inline buttons on Flow Card")
  (delight/push-steer! "sess-1" "Switch to Code Mode immediately.")
  (is (= "Switch to Code Mode immediately." (delight/drain-steer! "sess-1")))
  (is (nil? (delight/drain-steer! "sess-1"))))

(deftest next-move-chips-and-no-reply-buttons
  (let [edit-turn {:tool/results [{:tool/name "edit_file" :status :ok}]
                   :assistant/final "Fixed the bug."}
        chips (delight/next-move-chips edit-turn)]
    (is (>= (count chips) 2))
    (is (nil? (delight/next-move-keyboard edit-turn)) "no inline buttons on replies")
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

(deftest telegram-gif-sender-hits-bot-api
  (let [calls (atom [])
        opts {:transport (fn [url req]
                           (swap! calls conj {:url url :req req})
                           {:status 200 :body "{\"ok\":true,\"result\":{\"message_id\":77}}"})}
        r1 (delight/send-animation! {:token "t"} 42 "https://example.com/win.gif"
                                    (assoc opts :caption "Shipped!"))]
    (is (= 77 (:message-id r1)))
    (is (str/includes? (:url (first @calls)) "/sendAnimation"))))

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
