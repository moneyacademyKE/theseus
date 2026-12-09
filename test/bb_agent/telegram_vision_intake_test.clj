(ns bb-agent.telegram-vision-intake-test
  "Image intake: a photo must reach the vision model on BOTH the single
   message and album paths, and its attachment note must say the image is
   viewable instead of reporting a text-extraction failure (2026-12-09:
   albums never set :user/images and the vision head answered blank)."
  (:require [bb-agent.telegram-intake :as intake]
            [bb-agent.telegram-attachment :as attachment]
            [bb-agent.telegram-media :as media]
            [bb-agent.telegram-group :as group]
            [bb-agent.telegram-group-context :as gctx]
            [bb-agent.telegram-guard :as guard]
            [clojure.test :refer [deftest is testing]]))

(def ^:private photo
  {:kind :photo :path "/tmp/a.jpg" :mime-type "image/jpeg" :bytes 10})

(def ^:private doc
  {:kind :document :path "/tmp/a.pdf" :mime-type "application/pdf" :bytes 10})

(deftest attachment-context-names-images-as-viewable
  (testing "a photo is attached for viewing, not a failed text extraction"
    (let [ctx (intake/attachment-context {} photo)]
      (is (.contains ^String ctx "image attached"))
      (is (not (.contains ^String ctx "text extraction unavailable")))))
  (testing "the image note never names text extraction at all"
    ;; 2026-12-09: the note read "image attached — view it directly; text
    ;; extraction does not apply to images". The bytes were riding the vision
    ;; lane and were perfectly readable, but the model read the words "text
    ;; extraction" and answered "I can't extract text from the attached
    ;; photo" — four times in a row. Naming a failure mode in the prompt is
    ;; how you cause it; say what to do with the image instead.
    (let [ctx (intake/attachment-context {} photo)]
      (is (not (re-find #"(?i)text extraction" ctx))
          "the prompt must not teach the model that images cannot be read")
      (is (re-find #"(?i)image" ctx))))
  (testing "a voice note still routes through the transcriber seam"
    (is (.contains ^String (intake/attachment-context {} {:kind :voice :path "/tmp/a.ogg"
                                                          :mime-type "audio/ogg" :bytes 1})
                    "Telegram attachment"))))

(deftest image-descriptors-filters-and-caps
  (let [[imgs skipped] (#'intake/image-descriptors {:vision/max-images 2}
                                                   [photo doc photo photo])]
    (is (= 2 (count imgs)) "bounded by vision/max-images")
    (is (= 1 skipped) "the third image is reported, not silently dropped")
    (is (every? #(= "image/jpeg" (:mime-type %)) imgs) "documents never ride the vision lane"))
  (testing "default cap is six"
    (let [[imgs _] (#'intake/image-descriptors {} (repeat 9 photo))]
      (is (= 6 (count imgs))))))

(deftest a-photo-rides-the-vision-lane-even-with-a-generic-mime
  (testing "Telegram reports some photos as application/octet-stream"
    (let [[imgs skipped] (#'intake/image-descriptors {} [{:kind :photo :path "/tmp/a.jpg"
                                                          :mime-type "application/octet-stream"
                                                          :bytes 10}])]
      (is (= 1 (count imgs)) "a photo must not vanish from the vision lane")
      (is (= "image/jpeg" (:mime-type (first imgs))) "mime inferred from the extension")
      (is (zero? skipped))))
  (testing "a photo with no mime at all still rides the lane"
    (let [[imgs _] (#'intake/image-descriptors {} [{:kind :photo :path "/tmp/b.png"}])]
      (is (= 1 (count imgs)))
      (is (= "image/png" (:mime-type (first imgs))))))
  (testing "a photo with an unknown extension still defaults to jpeg, not dropped"
    (let [[imgs _] (#'intake/image-descriptors {} [{:kind :photo :path "/tmp/c"}])]
      (is (= 1 (count imgs)))
      (is (= "image/jpeg" (:mime-type (first imgs))))))
  (testing "a real document is still excluded"
    (let [[imgs _] (#'intake/image-descriptors {} [doc])]
      (is (empty? imgs)))))

(deftest album-turn-attaches-images
  (let [captured (atom nil)
        batch {:messages [{:chat {:id 42 :type "private"}
                           :message_id 7
                           :text "look at these"}]}]
    (with-redefs [guard/message-allowed? (constantly true)
                  group/should-respond? (constantly true)
                  group/session-id (constantly "s-album")
                  group/topic-id (constantly nil)
                  gctx/history-block (constantly "")
                  media/activation-text (constantly "look at these")
                  attachment/persist-batch! (fn [_ _ _]
                                              {:persisted [photo photo doc]
                                               :skipped 0 :total-bytes 30})]
      (with-redefs-fn {#'intake/run-telegram-turn!
                       (fn [_cfg _bot _tcfg _flow input-message _reply-to]
                         (reset! captured input-message))}
        (fn [] (intake/process-album! {} {:username "b"} batch))))
    (is (some? @captured) "the album produced a turn")
    (is (= 2 (count (:user/images @captured))) "both photos ride :user/images")
    (is (every? :path (:user/images @captured)))))

(deftest photo-with-generic-or-missing-mime-still-reads-as-an-image
  (testing "a photo whose mime came back generic is viewable, not unreadable"
    (let [ctx (intake/attachment-context {} {:kind :document
                                             :path "/tmp/a.jpg"
                                             :mime-type "application/octet-stream"
                                             :bytes 10})]
      (is (.contains ^String ctx "image attached"))
      (is (not (.contains ^String ctx "text extraction unavailable")))))
  (testing "a photo with no mime at all is viewable"
    (let [ctx (intake/attachment-context {} {:kind :photo :path "/tmp/a.PNG" :bytes 10})]
      (is (.contains ^String ctx "image attached"))
      (is (not (.contains ^String ctx "text extraction unavailable")))))
  (testing "a real document still takes the extraction path"
    (let [ctx (intake/attachment-context {} {:kind :document
                                             :path "/tmp/a.pdf"
                                             :mime-type "application/pdf"
                                             :bytes 10})]
      (is (.contains ^String ctx "Telegram attachment"))
      (is (not (.contains ^String ctx "image attached"))))))
