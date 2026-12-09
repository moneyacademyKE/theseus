(ns bb-agent.vision-resume-test
  "A photo turn interrupted by a daemon restart must come back with its photo.

   2026-12-09 red: pending-turns/record-start! persisted the prompt text but
   dropped :user/images, and resume-pending-turn! rebuilt a synthetic message
   with no images. The resumed model therefore read a prompt that said \"image
   attached\" while carrying nothing to attach, and answered about an image it
   could not see."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.pending-turns :as pending-turns]
            [bb-agent.telegram-intake :as intake]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- temp-home []
  (let [dir (str (fs/temp-dir) "/theseus-vision-resume-" (random-uuid))]
    (fs/create-dirs dir)
    dir))

(def ^:private photo
  {:kind :photo :path "/tmp/a.jpg" :mime-type "image/jpeg" :bytes 10})

(deftest record-start-keeps-the-images
  (let [home (temp-home)]
    (with-redefs [config/home (constantly home)]
      (testing "images ride the journal entry"
        (let [rec (pending-turns/record-start!
                   {:session/id "tg-img-1"
                    :channel :telegram
                    :prompt "what does this chart say?"
                    :images [photo]})]
          (is (= [{:kind :photo :path "/tmp/a.jpg" :mime-type "image/jpeg"}]
                 (:user/images rec)))))
      (testing "a text-only turn carries no images key"
        (let [rec (pending-turns/record-start!
                   {:session/id "tg-text-1" :channel :telegram :prompt "hello"})]
          (is (nil? (:user/images rec)))))
      (testing "the resume bump preserves the images"
        (let [bumped (pending-turns/bump-resume! "tg-img-1")]
          (is (= 1 (:resume-count bumped)))
          (is (= "/tmp/a.jpg" (:path (first (:user/images bumped))))))))))

(deftest resume-attaches-only-images-that-still-exist
  (let [home (temp-home)
        live (str (fs/temp-dir) "/live-" (random-uuid) ".jpg")
        gone (str (fs/temp-dir) "/gone-" (random-uuid) ".jpg")]
    (spit live "not-really-a-jpeg")
    (with-redefs [config/home (constantly home)]
      (let [images [{:kind :photo :path live :mime-type "image/jpeg"}
                    {:kind :photo :path gone :mime-type "image/jpeg"}]
            surviving (#'intake/surviving-images images)]
        (testing "the file on disk survives, the vanished one drops"
          (is (= 1 (count surviving)))
          (is (= live (:path (first surviving))))))
      (testing "no path, no image"
        (is (empty? (#'intake/surviving-images [{:kind :photo}])))))))

(deftest a-resumed-photo-turn-carries-a-viewable-image
  (let [home (temp-home)
        live (str (fs/temp-dir) "/live-" (random-uuid) ".jpg")]
    (spit live "not-really-a-jpeg")
    (with-redefs [config/home (constantly home)]
      (pending-turns/record-start! {:session/id "tg-img-2"
                                    :channel :telegram
                                    :prompt "what does this chart say?"
                                    :images [{:kind :photo :path live :mime-type "image/jpeg"}]})
      (let [bumped (pending-turns/bump-resume! "tg-img-2")
            synthetic (cond-> {:text (pending-turns/continuation-prompt bumped)}
                        (seq (:user/images bumped))
                        (assoc :user/images (#'intake/surviving-images (:user/images bumped))))]
        (testing "the resumed prompt still describes an attached image"
          (is (str/includes? (:text synthetic) "what does this chart say?")))
        (testing "and the vision lane actually gets the file"
          (is (= live (:path (first (:user/images synthetic))))))))))
