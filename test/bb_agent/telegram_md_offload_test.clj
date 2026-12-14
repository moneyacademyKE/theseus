(ns bb-agent.telegram-md-offload-test
  "ADR 0144: Red/Green TDD for mechanical `.md` offload backstop on long
   Telegram turn replies (chat = compass, Markdown = map)."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-upload :as upload]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest plan-md-offload-spares-short-replies-and-splits-long-ones
  (let [short-txt "Done — the dial stays put. All 4 checks green."
        short-plan (delivery/plan-md-offload short-txt {})
        long-txt (str "The posting clock no longer grades its own homework.\n\n"
                      "## Detailed Audit\n\n"
                      (apply str (repeat 2200 "x")))
        long-plan (delivery/plan-md-offload long-txt {})
        disabled-plan (delivery/plan-md-offload long-txt {:md-offload? false})]
    (is (false? (:offload? short-plan)))
    (is (true? (:offload? long-plan)))
    (is (str/includes? (:compass-text long-plan) "posting clock"))
    (is (str/includes? (:compass-text long-plan) ".md"))
    (is (< (count (:compass-text long-plan)) 900))
    (is (= long-txt (:full-markdown long-plan)))
    (is (false? (:offload? disabled-plan)))))

(deftest deliver-turn-reply-uploads-md-and-sends-compass-html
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
              res (upload/deliver-turn-reply! {:token "t"} 42 long-txt {:thread-id 7 :reply-to-message-id 9})]
          (is (= 1 (count res)))
          (is (= :document (:kind @uploaded)))
          (is (= long-txt (:body @uploaded)))
          (is (str/includes? @sent-html "Short verdict up top"))
          (is (< (count @sent-html) 1000))))
      (finally
        (fs/delete-tree dir)))))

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
              res (upload/deliver-turn-reply! {:token "t"} 42 long-txt {})]
          (is (= 1 (count res)))
          (is (str/includes? @sent-html "Fallback verdict"))
          (is (> (count @sent-html) 1800))))
      (finally
        (fs/delete-tree dir)))))
