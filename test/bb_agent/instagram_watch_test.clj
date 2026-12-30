(ns bb-agent.instagram-watch-test
  (:require [babashka.fs :as fs]
            [bb-agent.instagram-watch :as ig]
            [clojure.string :as str]
            [cheshire.core :as json]
            [clojure.test :refer [deftest is testing]]))

(defn- sample-embed-html [media]
  (let [ctx {:context {:username "rcnairobisouth"
                       :id "12345"
                       :graphql_media media}}
        inner (json/generate-string ctx)
        escaped (json/generate-string inner)]
    (str "<html><script>{\"contextJSON\":" escaped "}</script></html>")))

(deftest public-embed-parses-image-carousel-and-video-fallback
  (let [html (sample-embed-html
              [{:shortcode_media
                {:__typename "GraphSidecar"
                 :id "101"
                 :shortcode "ABC123"
                 :is_video false
                 :taken_at_timestamp 1797589291
                 :display_url "https://instagram.fnbo10-1.fna.fbcdn.net/cover.jpg"
                 :edge_media_to_caption {:edges [{:node {:text "Rotary gift"}}]}
                 :edge_sidecar_to_children
                 {:edges [{:node {:id "101a" :is_video false :display_url "https://instagram.fnbo10-1.fna.fbcdn.net/1.jpg"}}
                          {:node {:id "101b" :is_video false :display_url "https://instagram.fnbo10-1.fna.fbcdn.net/2.jpg"}}]}}}
               {:shortcode_media
                {:__typename "GraphVideo"
                 :id "102"
                 :shortcode "VID456"
                 :is_video true
                 :taken_at_timestamp 1797589300
                 :display_url "https://instagram.fnbo10-1.fna.fbcdn.net/poster.jpg"
                 :edge_media_to_caption {:edges [{:node {:text "Reel update"}}]}}}])
        parsed (ig/parse-public-embed-html html "rcnairobisouth")
        [p1 p2] (:posts parsed)]
    (is (= "rcnairobisouth" (get-in parsed [:account :username])))
    (is (= 2 (count (:posts parsed))))
    (is (= "CAROUSEL_ALBUM" (:media_type p1)))
    (is (= 2 (count (get-in p1 [:children :data]))))
    (is (= "https://www.instagram.com/p/ABC123/" (:permalink p1)))
    (testing "GraphVideo without video_url degrades cleanly to poster IMAGE + permalink"
      (is (= "IMAGE" (:media_type p2)))
      (is (= "https://instagram.fnbo10-1.fna.fbcdn.net/poster.jpg" (:media_url p2))))))

(deftest public-embed-resolves-flagged-video-via-post-embed
  (let [profile (sample-embed-html
                  [{:shortcode_media
                    {:__typename "GraphVideo"
                     :id "301"
                     :shortcode "VID999"
                     :is_video true
                     :taken_at_timestamp 1797589300
                     :display_url "https://instagram.fnbo10-1.fna.fbcdn.net/poster.jpg"
                     :edge_media_to_caption {:edges [{:node {:text "Reel"}}]}}}])
        inner (json/generate-string
                {:gql_data {:shortcode_media
                 {:__typename "GraphVideo"
                  :id "301"
                  :shortcode "VID999"
                  :is_video true
                  :video_url "https://instagram.fnbo10-1.fna.fbcdn.net/real.mp4"
                  :display_url "https://instagram.fnbo10-1.fna.fbcdn.net/poster.jpg"
                  :taken_at_timestamp 1797589300
                   :edge_media_to_caption {:edges [{:node {:text "Reel"}}]}}}})
        post-html (str "<html>{\"contextJSON\":" (json/generate-string inner) "}</html>")
        setter (fn [& args]
                 (let [{:keys [uri]} (last args)]
                   {:status 200
                    :body (if (str/includes? (str uri) "/embed/captioned/")
                            post-html
                            profile)}))
        feed (ig/fetch-public-embed! setter "rcnairobisouth")
        post (first (:posts feed))
        batch (first (ig/post-batches post))]
    (is (= "VIDEO" (:media_type post)))
    (is (= "https://instagram.fnbo10-1.fna.fbcdn.net/real.mp4" (:media_url post)))
    (is (= "sendVideo" (:method batch)))
    (is (= "https://instagram.fnbo10-1.fna.fbcdn.net/real.mp4" (get-in batch [:payload "video"])))))

(deftest public-embed-rejects-malformed-profile-json
  (testing "Both the outer JSON string and its decoded profile fail with the same typed error"
    (doseq [html ["{\"contextJSON\":\"\\q\"}" "{\"contextJSON\":\"{\"}"]]
      (let [result (try
                     (ig/parse-public-embed-html html "rcnairobisouth")
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= :instagram-embed-parse-error (:reason result)))))))

(deftest public-embed-run-once-baselines-then-delivers-new-posts-without-login
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-ig-embed-"}))
        state-file (str (fs/path dir "state.edn"))
        sent (atom [])
        feed (atom [{:shortcode_media
                     {:__typename "GraphImage"
                      :id "201"
                      :shortcode "OLD1"
                      :is_video false
                      :taken_at_timestamp 1797500000
                      :display_url "https://instagram.fnbo10-1.fna.fbcdn.net/old.jpg"
                      :edge_media_to_caption {:edges [{:node {:text "Baseline post"}}]}}}])
        req-fn (fn [_] {:status 200 :body (sample-embed-html @feed)})
        send-fn (fn [method payload chat-id]
                  (swap! sent conj {:method method :payload payload :chat-id chat-id}))
        base-opts {:settings {:mode :public-embed :expected-username "rcnairobisouth"}
                   :telegram-config {:telegram {:token "fake-token" :allowed-user-ids [1608111860]}}
                   :route {:chat-id -1003893041237 :destination-kind :channel :publisher-id 1608111860}
                   :path state-file
                   :request-fn req-fn
                   :send-fn send-fn}]
    (try
      (let [r1 (ig/run-once! base-opts)]
        (is (= :initialized (:status r1)))
        (is (= :public-embed (:mode r1)))
        (is (= 1 (:baseline-posts r1)))
        (is (empty? @sent) "baseline poll must never backfill old posts"))
      (swap! feed conj {:shortcode_media
                        {:__typename "GraphImage"
                         :id "202"
                         :shortcode "NEW2"
                         :is_video false
                         :taken_at_timestamp 1797600000
                         :display_url "https://instagram.fnbo10-1.fna.fbcdn.net/new.jpg"
                         :edge_media_to_caption {:edges [{:node {:text "Fresh Rotary post"}}]}}})
      (let [r2 (ig/run-once! base-opts)]
        (is (= :ok (:status r2)))
        (is (= 1 (:new-posts r2)))
        (is (= 1 (count @sent)))
        (is (= "sendPhoto" (:method (first @sent))))
        (is (= -1003893041237 (:chat-id (first @sent)))))
      (let [r3 (ig/run-once! base-opts)]
        (is (= :ok (:status r3)))
        (is (= 0 (:new-posts r3)))
        (is (= 1 (count @sent)) "already-delivered post must not resend"))
      (finally
        (fs/delete-tree dir)))))
