(ns bb-agent.v133-hardening-test
  "Red/Green TDD tests for v1.33.0 (ADR 0049):
   1. Active Unicode smuggling stripper & data-taint envelopes (security + autonomy-wiring)
   2. Self-healing tool-outputs TTL garbage collection (self-heal)"
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.config :as config]
            [bb-agent.security :as sec]
            [bb-agent.self-heal :as heal]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-v133-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest active-unicode-smuggling-stripper-and-taint-envelopes
  (let [tag-char (String. (Character/toChars 0xE0020))
        smuggled (str "Hello" "\u200B" "\u2066" tag-char "World")]
    (testing "sanitize-untrusted-text strips zero-width, bidi isolates, and Unicode tag smuggling"
      (let [res (sec/sanitize-untrusted-text smuggled {:tool "web_search" :wrap? true})]
        (is (= 3 (:stripped-count res)))
        (is (true? (:suspicious? res)))
        (is (contains? (set (:signals res)) :zero-width-chars))
        (is (str/includes? (:text res) "<untrusted_tool_output tool=\"web_search\">"))
        (is (str/includes? (:text res) "HelloWorld"))
        (is (not (str/includes? (:text res) "\u200B")))
        (is (not (str/includes? (:text res) tag-char)))))
    (testing "post-tool-pipeline sanitizes and wraps external web_search output without touching read_file"
      (let [ext (aw/post-tool-pipeline
                 {:tool/name "web_search" :tool/args {:query "test"}}
                 {:tool/name "web_search" :status :ok :output smuggled}
                 {:hooks/enabled? false})
            loc (aw/post-tool-pipeline
                 {:tool/name "read_file" :tool/args {:path "a.clj"}}
                 {:tool/name "read_file" :status :ok :output smuggled}
                 {:hooks/enabled? false})]
        (is (str/includes? (:output ext) "<untrusted_tool_output tool=\"web_search\">"))
        (is (not (str/includes? (:output ext) tag-char)))
        (is (= 3 (:security/stripped-chars ext)))
        (is (= smuggled (:output loc)) "local file reads stay byte-exact")))))

(deftest self-heal-prunes-stale-tool-outputs-by-ttl
  (let [home (tmp-dir "tgc")
        day-ms (* 24 3600 1000)
        now (* 30 day-ms)
        out-dir (fs/path home "state" "tool-outputs")]
    (fs/create-dirs out-dir)
    (let [old-file (str (fs/path out-dir "old-1.txt"))
          fresh-file (str (fs/path out-dir "fresh-1.txt"))]
      (spit old-file "stale stdout")
      (spit fresh-file "fresh stdout")
      (fs/set-last-modified-time old-file (- now (* 10 day-ms)))
      (fs/set-last-modified-time fresh-file (- now (* 1 day-ms)))
      (with-redefs [config/home (constantly home)]
        (let [diag (heal/diagnose {:now-ms now})
              rep (heal/heal! {:apply? true :now-ms now})]
          (is (= [old-file] (:stale-tool-outputs diag)))
          (is (= 1 (:pruned-tool-outputs rep)))
          (is (not (fs/exists? old-file)))
          (is (fs/exists? fresh-file)))))))
