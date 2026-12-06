(ns bb-agent.session-test
  (:require [bb-agent.config :as config]
            [bb-agent.session :as session]
            [clojure.java.io]
            [clojure.string]
            [clojure.test :refer [deftest is use-fixtures]])
  (:import (java.nio.file Files)))

(def ^:private ^:dynamic *tmp* nil)

(defn- tmp-home-fixture [f]
  (let [dir (str (Files/createTempDirectory "theseus-session-test"
                                            (into-array java.nio.file.attribute.FileAttribute [])))]
    (with-redefs [config/home (constantly dir)]
      (binding [*tmp* dir]
        (f)))))

(use-fixtures :each tmp-home-fixture)

(deftest append-turn-caps-fat-tool-results
  (let [fat (apply str (repeat 40000 "x"))
        turn {:session/id "s1"
              :assistant/final "done"
              :tool/results [{:name "shell" :status :ok :stdout fat :stderr "tiny"}]}]
    (session/append-turn! "s1" turn)
    (let [persisted (first (session/load-turns "s1"))
          stdout (-> persisted :tool/results first :stdout)]
      (is (<= (count stdout) 33000) "the fat field is capped at persistence")
      (is (clojure.string/includes? stdout "truncated") "the marker keeps the cut visible")
      (is (clojure.string/includes? stdout "7232") "the marker reports the dropped count")
      (is (= "tiny" (-> persisted :tool/results first :stderr)) "small fields pass through")
      (is (= "done" (:assistant/final persisted)) "non-result fields are untouched"))))

(deftest medium-results-pass-through-untouched
  ;; 20k chars used to be chopped at the old 8192 cap (the prime suspect in
  ;; the 2026-12-06 truncation report); the cap is now 32768, so a 20k
  ;; result must survive persistence byte-for-byte, no marker.
  (let [body (apply str (repeat 20000 "y"))
        turn {:session/id "s1b"
              :tool/results [{:name "read_file" :status :ok :stdout body}]}]
    (session/append-turn! "s1b" turn)
    (let [persisted (first (session/load-turns "s1b"))
          stdout (-> persisted :tool/results first :stdout)]
      (is (= 20000 (count stdout)) "a 20k result is no longer capped")
      (is (not (clojure.string/includes? stdout "truncated")) "no persistence marker on a 20k result"))))

(deftest append-turn-leaves-small-results-alone
  (let [turn {:session/id "s2"
              :tool/results [{:name "shell" :status :ok :stdout "hello"}]}]
    (session/append-turn! "s2" turn)
    (is (= "hello" (-> (session/load-turns "s2") first :tool/results first :stdout)))))

(deftest cap-handles-empty-and-missing-results
  (session/append-turn! "s3" {:session/id "s3" :assistant/final "no tools"})
  (is (= 1 (count (session/load-turns "s3"))) "a turn without results persists fine"))

(deftest list-metadata-ignores-stray-and-corrupt-files
  (session/touch-metadata! "good-session" {:provider :fake :model "m"})
  (let [dir (session/metadata-dir)]
    (spit (str (clojure.java.io/file (str dir) ".DS_Store")) "binary junk")
    (spit (str (clojure.java.io/file (str dir) "broken.edn")) "{unterminated")
    (let [rows (session/list-metadata)]
      (is (= 1 (count rows)))
      (is (= "good-session" (:session/id (first rows)))))
    (is (nil? (session/load-metadata "broken")))))
