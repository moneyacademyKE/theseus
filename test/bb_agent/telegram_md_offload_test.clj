(ns bb-agent.telegram-md-offload-test
  "ADR 0144: Red/Green TDD for mechanical `.md` offload backstop on long
   Telegram turn replies (chat = compass, Markdown = map)."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-upload :as upload]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest plan-md-offload-defaults-to-full-inline-and-supports-opt-in
  (let [short-txt "Done — the dial stays put. All 4 checks green."
        short-plan (delivery/plan-md-offload short-txt {})
        long-txt (str "The posting clock no longer grades its own homework.\n\n"
                      "## Detailed Audit\n\n"
                      (apply str (repeat 2200 "x")))
        default-long (delivery/plan-md-offload long-txt {})
        opt-in-long (delivery/plan-md-offload long-txt {:md-offload? true})]
    (is (false? (:offload? short-plan)))
    (is (false? (:offload? default-long))
        "default delivery must never truncate or offload long replies")
    (is (= long-txt (:text default-long)))
    (is (true? (:offload? opt-in-long)))
    (is (str/includes? (:compass-text opt-in-long) "posting clock"))
    (is (str/includes? (:compass-text opt-in-long) ".md"))
    (is (< (count (:compass-text opt-in-long)) 900))
    (is (= long-txt (:full-markdown opt-in-long)))
    (is (not= (:filename opt-in-long) (:filename (delivery/plan-md-offload long-txt {:md-offload? true}))))))

(deftest deliver-turn-reply-sends-full-untruncated-inline-by-default
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-mdoff-def-"}))
        uploaded (atom nil)
        sent-html (atom nil)]
    (try
      (with-redefs [config/home (fn [] dir)
                    upload/send-file! (fn [_cfg _chat path kind opts]
                                        (reset! uploaded {:path path :kind kind :opts opts})
                                        {:attempts 1 :message-id 101})
                    delivery/send-html! (fn [_cfg _chat html _opts]
                                          (reset! sent-html html)
                                          [{:attempts 1 :message-id 102}])]
        (let [long-txt (str "Full inline verdict.\n\n" (apply str (repeat 2500 "a")))
              res (upload/deliver-turn-reply! {:token "t"} 42 long-txt {:thread-id 7 :reply-to-message-id 9})]
          (is (= 1 (count res)))
          (is (nil? @uploaded) "default delivery must not offload to attachment")
          (is (> (count @sent-html) 2500) "full reply must be delivered inline without truncation")))
      (finally
        (fs/delete-tree dir)))))

(deftest deliver-turn-reply-uploads-md-and-sends-compass-html-when-opted-in
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-mdoff-"}))
        uploaded (atom nil)
        sent-html (atom nil)]
    (try
      (with-redefs [config/home (fn [] dir)
                    upload/send-file! (fn [_cfg _chat path kind opts]
                                        (reset! uploaded {:path path :kind kind :opts opts :body (slurp path)})
                                        {:attempts 1 :message-id 101})
                    delivery/send-html! (fn [_cfg _chat html _opts]
                                          (reset! sent-html html)
                                          [{:attempts 1 :message-id 102}])]
        (let [long-txt (str "Short verdict up top.\n\n" (apply str (repeat 2000 "a")))
              res (upload/deliver-turn-reply! {:token "t"} 42 long-txt {:thread-id 7 :reply-to-message-id 9 :md-offload? true})]
          (is (= 1 (count res)))
          (is (= :document (:kind @uploaded)))
          (is (= long-txt (:body @uploaded)))
          (is (str/includes? @sent-html "Short verdict up top"))
          (is (< (count @sent-html) 1000))))
      (finally
        (fs/delete-tree dir)))))

(deftest report-summary-replies-to-the-confirmed-document-in-the-same-topic
  (let [dir (fs/create-temp-dir {:prefix "theseus-report-pointer-"})
        cfg {:token "test-token" :base-url "https://telegram.test"
             :outbox-root (str (fs/path dir "outbox"))}
        markdown (str "Short verdict.\n\n" (apply str (repeat 2000 "a")))
        reports (atom {})
        summaries (atom [])
        keyboard {:inline_keyboard [[{:text "OK" :callback_data "ok"}]]}
        transport (fn [url {:keys [multipart body]}]
                    (cond
                      (str/ends-with? url "/sendDocument")
                      (let [fields (into {} (map (juxt :name :content)) multipart)
                            file (get fields "document")]
                        (swap! reports assoc 101 {:chat (get fields "chat_id")
                                                  :topic (get fields "message_thread_id")
                                                  :reply (some-> (get fields "reply_parameters")
                                                                 (json/parse-string keyword))
                                                  :markdown (slurp file)})
                        {:status 200 :body "{\"ok\":true,\"result\":{\"message_id\":101}}"})

                      (str/ends-with? url "/sendMessage")
                      (do
                        (swap! summaries conj (json/parse-string body keyword))
                        {:status 200 :body "{\"ok\":true,\"result\":{\"message_id\":102}}"})

                      :else (throw (ex-info "unexpected request" {:url url}))))]
    (try
      (with-redefs [config/home (constantly (str dir))
                    delivery/default-runtime (assoc delivery/default-runtime :transport transport)]
        (is (= [{:attempts 1 :message-id 102}]
               (upload/deliver-turn-reply! cfg -10042 markdown
                                           {:thread-id 7 :reply-to-message-id 9
                                            :reply-markup keyboard
                                            :md-offload? true}))))
      ;; Model losing all bot-side state. The reference is in Telegram's copy
      ;; of the summary, not a lookup in the bot process or local filesystem.
      (fs/delete-tree dir)
      (let [summary (first @summaries)
            report (get @reports (get-in summary [:reply_parameters :message_id]))]
        (is (= 1 (count @summaries)))
        (is (= -10042 (:chat_id summary)))
        (is (= 7 (:message_thread_id summary)))
        (is (= keyboard (json/parse-string (:reply_markup summary) keyword)))
        (is (str/includes? (:text summary) "Full report attached"))
        (is (= {:chat "-10042" :topic "7" :reply {:message_id 9} :markdown markdown} report)))
      (finally (fs/delete-tree dir)))))

(deftest blocked-markdown-is-not-resent-inline
  (let [dir (fs/create-temp-dir {:prefix "theseus-mdblocked-"})
        calls (atom 0)
        fake-key (str "sk-" (apply str (repeat 80 "A")))
        markdown (str "# Report\n\n" (apply str (repeat 2000 "z")) "\n\nkey=" fake-key)]
    (try
      (with-redefs [config/home (constantly (str dir))
                    delivery/default-runtime (assoc delivery/default-runtime :transport
                                                    (fn [& _] (swap! calls inc)))]
        (let [failure (try
                        (upload/deliver-turn-reply! {:token "test"} 42 markdown {:md-offload? true})
                        nil
                        (catch clojure.lang.ExceptionInfo e (ex-data e)))]
          (is (:preflight/blocked failure))
          (is (zero? @calls))))
      (finally (fs/delete-tree dir)))))

(deftest deliver-turn-reply-falls-back-to-html-when-upload-fails
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-mdoff-fb-"}))
        sent-html (atom nil)]
    (try
      (with-redefs [config/home (fn [] dir)
                    upload/send-file! (fn [& _] (throw (ex-info "upload failed" {})))
                    delivery/send-html! (fn [_cfg _chat html _opts]
                                          (reset! sent-html html)
                                          [{:attempts 1 :message-id 202}])]
        (let [long-txt (str "Fallback verdict.\n\n" (apply str (repeat 2000 "z")))
              res (upload/deliver-turn-reply! {:token "t"} 42 long-txt {:md-offload? true})]
          (is (= 1 (count res)))
          (is (str/includes? @sent-html "Fallback verdict"))
          (is (> (count @sent-html) 1800))))
      (finally
        (fs/delete-tree dir)))))
