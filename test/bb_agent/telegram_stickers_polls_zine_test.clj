(ns bb-agent.telegram-stickers-polls-zine-test
  "ADR 0146: Red/Green TDD for:
   - Image-gen automatic model fallback on 503/403
   - Custom Eileen sticker pack registry + mood-media auto-resolution
   - Telegram native polls -> bb-agent.taste learning loop
   - Morning Eileen Zine (win-ledger + ready bead + inline chips)"
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.image-gen :as img]
            [bb-agent.taste :as taste]
            [bb-agent.telegram-delight :as delight]
            [bb-agent.telegram-polls :as polls]
            [bb-agent.telegram-stickers :as stickers]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- with-temp-home [f]
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-spz-"}))]
    (try
      (with-redefs [config/home (fn [] dir)]
        (f dir))
      (finally
        (fs/delete-tree dir)))))

(deftest image-gen-falls-back-across-models-on-503
  (with-temp-home
   (fn [_dir]
     (let [tried (atom [])
           tiny-b64 "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
           res (img/generate!
                {:prompt "crab mascot"}
                {:image/models ["m1-503" "m2-ok"]
                 :providers {:openai-compatible {:base-url "https://api.ex/v1" :api-key "k"}}}
                {:transport (fn [_url req]
                              (let [mdl (:model (json/parse-string (:body req) true))]
                                (swap! tried conj mdl)
                                (if (= mdl "m1-503")
                                  {:status 503 :body "{\"error\":{\"message\":\"no_capacity\"}}"}
                                  {:status 200 :body (json/generate-string {:data [{:b64_json tiny-b64}]})})))})]
       (is (true? (:ok? res)))
       (is (= "m2-ok" (:model res)))
       (is (= ["m1-503" "m2-ok"] @tried))))))

(deftest stickers-registry-persists-and-feeds-maybe-celebrate
  (with-temp-home
   (fn [_dir]
     (stickers/save-mood-stickers! {:shipped {:kind :sticker :ref "STK_SHIPPED_1" :emoji "🚀"}})
     (is (= "STK_SHIPPED_1" (get-in (stickers/load-mood-stickers) [:shipped :ref])))
     (let [sent (atom nil)]
       (delight/maybe-celebrate! {:token "t"} 42 :shipped
                                 {:transport (fn [url req]
                                               (reset! sent {:url url :body (:body req)})
                                               {:status 200 :body "{\"ok\":true,\"result\":{\"message_id\":88}}"})})
       (is (str/includes? (:url @sent) "/sendSticker"))
       (is (str/includes? (:body @sent) "STK_SHIPPED_1"))))))

(deftest telegram-poll-sends-and-records-vote-into-taste
  (with-temp-home
   (fn [_dir]
     (let [send-res (polls/send-poll!
                     {:token "t"} 42 "Which UI direction?" ["Minimal dark" "Neon arcade"]
                     {:taste-domain :ui-style
                      :transport (fn [url _req]
                                   (is (str/includes? url "/sendPoll"))
                                   {:status 200
                                    :body (json/generate-string
                                           {:ok true
                                            :result {:message_id 55
                                                     :poll {:id "poll-abc-1"}}})})})]
       (is (= "poll-abc-1" (:poll-id send-res)))
       (let [ans (polls/handle-poll-answer!
                  {} {:poll_id "poll-abc-1" :user {:id 1608111860} :option_ids [0]})
             rules (taste/list-rules)]
         (is (true? (:recorded? ans)))
         (is (= ["Minimal dark"] (:chosen ans)))
         (is (some #(str/includes? (str (:rule %)) "Minimal dark") rules)))))))

(deftest eileen-zine-combines-wins-and-curiosity-keyboard
  (let [zine (delight/build-eileen-zine
              {:wins {[:scientific-debugger :codemode] {:wins 5 :avg-tool-calls 3.0}}
               :ready-beads [{:id "bd-42" :title "Wire live sticker pack"}]})]
    (is (str/includes? (:text zine) "Eileen Zine"))
    (is (str/includes? (:text zine) "scientific-debugger"))
    (is (str/includes? (:text zine) "bd-42"))
    (is (seq (get-in zine [:reply-markup :inline_keyboard])))))
